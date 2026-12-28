package net.stratrixa.skimview.preview;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import javax.annotation.Nullable;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Sky light and block light of a preview chunk, by the rules of the game's light engine: sky light goes straight down
 * undimmed through clear blocks, all other light loses at least 1 per block, and slabs, stairs and the like stop it on
 * their closed faces.
 *
 * <p>Light crosses chunk borders, so the blocks of the 8 chunks around are part of it: their bare terrain and what the
 * 3 x 3 chunks place there, which the build of the chunk has at hand anyway (only trees that reach in from further away
 * are missing). Two neighbours work with the same blocks, so their light fits together at the border. Light that cannot
 * reach the chunk in the middle any more is not followed.
 *
 * <p>All in flat arrays that each worker thread keeps: 48 x 48 blocks per layer, the highest layer first.
 */
final class PreviewLight {
    private static final int SIDE = 48;
    private static final int LAYER = SIDE * SIDE;
    private static final int SECTION = LAYER * 16;
    /** Columns further out than this cannot light the chunk in the middle. */
    private static final int FIRST = 2;
    private static final int LAST = SIDE - 3;

    private static final int DOWN = Direction.DOWN.ordinal();
    private static final int SOUTH = Direction.SOUTH.ordinal();
    private static final int WEST = Direction.WEST.ordinal();
    private static final int NORTH = Direction.NORTH.ordinal();
    private static final int EAST = Direction.EAST.ordinal();
    /** Index steps by direction ordinal: down, up, north, south, west, east. */
    private static final int[] STEP = {LAYER, -LAYER, -SIDE, SIDE, -1, 1};
    /** Steps from each column to the chunk in the middle. */
    private static final byte[] DISTANCE = new byte[LAYER];
    private static final byte[] BRIGHT = new byte[2048];

    static {
        for (int z = 0; z < SIDE; z++) {
            for (int x = 0; x < SIDE; x++) {
                DISTANCE[z * SIDE + x] = (byte) (Math.max(0, Math.max(16 - x, x - 31)) + Math.max(0, Math.max(16 - z, z - 31)));
            }
        }
        Arrays.fill(BRIGHT, (byte) -1);
    }

    /** Time, for previewtest. */
    static final LongAdder NANOS = new LongAdder();

    /**
     * The 3 x 3 chunks around the one that is lit, index (dx + 1) + (dz + 1) * 3.
     *
     * @param terrain null where it is not known: no light comes in from there
     */
    record Around(Terrain[] terrain, List<Overlay> overlays) {}

    /** One array per section of the dimension, null where it is dark (sky: also null above the sections that are sent). */
    record Result(byte[][] sky, byte[][] block) {}

    private static final ThreadLocal<PreviewLight> SCRATCH = ThreadLocal.withInitial(PreviewLight::new);

    /** The blocks as {@link LightCodes}. */
    private char[] codes = new char[SECTION * 6];
    private byte[] light = new byte[SECTION * 6];
    /** Blocks whose light still has to spread, by its level. */
    private final int[][] waiting = new int[16][256];
    private final int[] waitingCount = new int[16];
    private final byte[] column = new byte[LAYER];
    private final int[] values = new int[4096];
    private char[] palette = new char[256];
    /** End of the layers in use. */
    private int to;

    private PreviewLight() {}

    /**
     * @param sections the finished blocks of the chunk
     * @param top      its highest section with a block, -1 if there is none
     */
    static Result compute(PreviewBuilder b, LevelChunkSection[] sections, int top, @Nullable Around around) {
        long t0 = System.nanoTime();
        Result r = SCRATCH.get().run(b.skyLight, sections, top, around);
        NANOS.add(System.nanoTime() - t0);
        return r;
    }

    private Result run(boolean skyLight, LevelChunkSection[] sections, int top, @Nullable Around around) {
        int count = sections.length;
        byte[][] sky = new byte[count][];
        byte[][] block = new byte[count][];
        LevelChunkSection[][] chunks = new LevelChunkSection[9][];
        for (int i = 0; i < 9; i++) {
            Terrain t = around == null ? null : around.terrain[i];
            chunks[i] = i == 4 ? sections : t == null ? null : t.sections;
        }

        // the sections to look at
        int high;
        int low;
        if (skyLight) {
            high = top;
            for (int i = 0; i < 9; i++) {
                if (i != 4 && chunks[i] != null) {
                    int s = count - 1;
                    while (s > high && chunks[i][s].hasOnlyAir()) {
                        s--;
                    }
                    high = Math.max(high, s);
                    for (int j = 0; j < 9; j++) {
                        int target = target(j, i);
                        if (target >= 0) {
                            high = Math.max(high, around.overlays.get(j).top()[target] >> 4);
                        }
                    }
                }
            }
            low = 0;
            while (low < high && uniform(sections[low]) == LightCodes.OPAQUE) {
                low++;
            }
        } else {
            // only block light: around what gives light
            high = -1;
            low = count;
            for (int i = 0; i < 9; i++) {
                for (int s = 0; chunks[i] != null && s < count; s++) {
                    if ((s < low || s > high) && gives(chunks[i][s])) {
                        low = Math.min(low, s);
                        high = Math.max(high, s);
                    }
                }
                for (int j = 0; around != null && i != 4 && j < 9; j++) {
                    int target = target(j, i);
                    int[] at = target < 0 ? null : around.overlays.get(j).pos()[target];
                    for (int k = 0; at != null && k < at.length; k++) {
                        if ((around.overlays.get(j).light()[target][k] & 0xF0) != 0) {
                            low = Math.min(low, Overlay.y(at[k]) >> 4);
                            high = Math.max(high, Overlay.y(at[k]) >> 4);
                        }
                    }
                }
            }
            if (high < 0) {
                return new Result(sky, block);
            }
            low = Math.max(0, low - 1);
        }
        high = Math.min(count - 1, high + 1);

        int size = (high - low + 1) * SECTION;
        if (codes.length < size) {
            codes = new char[size];
            light = new byte[size];
        }
        to = size;
        int giving = 0;
        for (int i = 0; i < 9; i++) {
            giving |= read(i, chunks[i], low, high, around) ? 1 << i : 0;
        }

        if (skyLight) {
            Arrays.fill(light, 0, size, (byte) 0);
            shine();
            spread();
            int last = Math.min(high, top + 1);
            for (int s = low; s <= last; s++) {
                sky[s] = pack((high - s) * SECTION);
            }
        }
        if (giving != 0) {
            Arrays.fill(light, 0, size, (byte) 0);
            glow(giving);
            spread();
            for (int s = low; s <= high; s++) {
                block[s] = pack((high - s) * SECTION);
            }
        }
        return new Result(sky, block);
    }

    /** The index of chunk {@code i} in the overlay of chunk {@code j} (both in the 3 x 3), -1 if it does not reach there. */
    private static int target(int j, int i) {
        int dx = i % 3 - j % 3;
        int dz = i / 3 - j / 3;
        return dx < -1 || dx > 1 || dz < -1 || dz > 1 ? -1 : dx + 1 + (dz + 1) * 3;
    }

    // ---------------------------------------------------------------- blocks

    /** The code of a section that is one block throughout, else -1. */
    private static int uniform(LevelChunkSection s) {
        PalettedContainer.Data<BlockState> d = s.getStates().data;
        return d.configuration().bits() == 0 ? LightCodes.of(d.palette().valueFor(0)) : -1;
    }

    private static boolean gives(LevelChunkSection s) {
        return !s.hasOnlyAir() && s.getStates().maybeHas(state -> (LightCodes.of(state) & 0xF0) != 0);
    }

    /** Reads the blocks of one of the 9 chunks. @return whether any of them may give light */
    private boolean read(int i, @Nullable LevelChunkSection[] sections, int low, int high, @Nullable Around around) {
        int corner = i / 3 * 16 * SIDE + i % 3 * 16;
        boolean gives = false;
        for (int s = low; s <= high; s++) {
            int base = (high - s) * SECTION + corner;
            int same = sections == null ? LightCodes.OPAQUE : sections[s].hasOnlyAir() ? 0 : uniform(sections[s]);
            if (same >= 0) {
                for (int k = 0; k < 16; k++) {
                    for (int z = 0; z < 16; z++) {
                        int at = base + k * LAYER + z * SIDE;
                        Arrays.fill(codes, at, at + 16, (char) same);
                    }
                }
                gives |= (same & 0xF0) != 0;
                continue;
            }
            PalettedContainer.Data<BlockState> d = sections[s].getStates().data;
            d.storage().unpack(values);
            int n = d.configuration().bits() < 9 ? d.palette().getSize() : 0; // else the values are the global ids
            if (palette.length < n) {
                palette = new char[n];
            }
            for (int p = 0; p < n; p++) {
                palette[p] = LightCodes.of(d.palette().valueFor(p));
                gives |= (palette[p] & 0xF0) != 0;
            }
            int v = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    int at = base + (15 - y) * LAYER + z * SIDE;
                    for (int x = 0; x < 16; x++, v++) {
                        char c;
                        if (n > 0) {
                            c = palette[values[v]];
                        } else {
                            c = LightCodes.ofId(values[v]);
                            gives |= (c & 0xF0) != 0;
                        }
                        codes[at + x] = c;
                    }
                }
            }
        }
        if (i == 4 || sections == null || around == null) {
            return gives;
        }
        // what the chunks around place there, its own things last
        for (int n = 0; n < 9; n++) {
            int j = n == 8 ? i : n < i ? n : n + 1;
            int target = target(j, i);
            int[] pos = target < 0 ? null : around.overlays.get(j).pos()[target];
            if (pos == null) {
                continue;
            }
            char[] c = around.overlays.get(j).light()[target];
            for (int k = 0; k < pos.length; k++) {
                int layer = (high << 4) + 15 - Overlay.y(pos[k]);
                if (layer >= 0 && layer * LAYER < to) {
                    codes[layer * LAYER + corner + Overlay.z(pos[k]) * SIDE + Overlay.x(pos[k])] = c[k];
                    gives |= (c[k] & 0xF0) != 0;
                }
            }
        }
        return gives;
    }

    // ---------------------------------------------------------------- light

    /** Sky light straight down, and every place where it goes on sideways. */
    private void shine() {
        Arrays.fill(column, (byte) 15);
        boolean open = true;
        for (int base = 0; base < to; base += LAYER) {
            if (base % SECTION == 0 && open && clear(base)) {
                Arrays.fill(light, base, base + SECTION, (byte) 15);
                base += SECTION - LAYER;
                continue;
            }
            boolean any = false;
            open = true;
            for (int z = FIRST; z <= LAST; z++) {
                for (int col = z * SIDE + FIRST, end = z * SIDE + LAST; col <= end; col++) {
                    int l = column[col];
                    if (l == 0) {
                        open = false;
                        continue;
                    }
                    int i = base + col;
                    char c = codes[i];
                    char above = base == 0 ? 0 : codes[i - LAYER];
                    if (l != 15 || c != 0 || above > 0xFF) {
                        int opacity = c & 15;
                        l = opacity == 0 ? l == 15 ? 15 : l - 1 : Math.max(0, l - opacity);
                        if (l > 0 && (c | above) > 0xFF && LightCodes.closed(above, c, DOWN)) {
                            l = 0;
                        }
                        column[col] = (byte) l;
                    }
                    light[i] = (byte) l;
                    any |= l > 0;
                    open &= l == 15;
                }
            }
            if (!any) {
                break;
            }
            if (open) {
                continue;
            }
            for (int z = FIRST; z <= LAST; z++) {
                for (int col = z * SIDE + FIRST, end = z * SIDE + LAST; col <= end; col++) {
                    int l = column[col];
                    if (col < end) {
                        int e = column[col + 1];
                        if (l > e + 1) {
                            step(base + col, base + col + 1, EAST, l);
                        } else if (e > l + 1) {
                            step(base + col + 1, base + col, WEST, e);
                        }
                    }
                    if (z < LAST) {
                        int s = column[col + SIDE];
                        if (l > s + 1) {
                            step(base + col, base + col + SIDE, SOUTH, l);
                        } else if (s > l + 1) {
                            step(base + col + SIDE, base + col, NORTH, s);
                        }
                    }
                }
            }
        }
    }

    private boolean clear(int base) {
        for (int i = base - (base == 0 ? 0 : LAYER); i < base + SECTION; i++) {
            if (codes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** The blocks that give light. */
    private void glow(int giving) {
        for (int i = 0; i < 9; i++) {
            if ((giving & 1 << i) == 0) {
                continue;
            }
            int corner = i / 3 * 16 * SIDE + i % 3 * 16;
            for (int base = 0; base < to; base += LAYER) {
                for (int z = 0; z < 16; z++) {
                    int col = corner + z * SIDE;
                    for (int x = 0; x < 16; x++, col++) {
                        int l = codes[base + col] >> 4 & 15;
                        if (l > DISTANCE[col]) {
                            light[base + col] = (byte) l;
                            push(l, base + col);
                        }
                    }
                }
            }
        }
    }

    /** From the brightest down, so every block is done once, with its final light. */
    private void spread() {
        for (int l = 15; l > 1; l--) {
            int[] list = waiting[l];
            int n = waitingCount[l];
            waitingCount[l] = 0;
            for (int k = 0; k < n; k++) {
                int i = list[k];
                if (light[i] != l) {
                    continue; // brighter by now
                }
                for (int d = 0; d < 6; d++) {
                    int next = i + STEP[d];
                    if (next >= 0 && next < to && light[next] < l - 1) {
                        step(i, next, d, l);
                    }
                }
            }
        }
        waitingCount[1] = 0;
    }

    /** Light of level l goes from one block into the next. */
    private void step(int i, int next, int direction, int l) {
        char c = codes[next];
        int n = l - Math.max(1, c & 15);
        if (n <= light[next] || n <= DISTANCE[next % LAYER]) {
            return;
        }
        if ((c | codes[i]) > 0xFF && LightCodes.closed(codes[i], c, direction)) {
            return;
        }
        light[next] = (byte) n;
        if (n > 1) {
            push(n, next);
        }
    }

    private void push(int l, int i) {
        int n = waitingCount[l]++;
        if (n == waiting[l].length) {
            waiting[l] = Arrays.copyOf(waiting[l], n * 2);
        }
        waiting[l][n] = i;
    }

    /** The light of the chunk in the middle, in the form of the packet; null if there is none. */
    @Nullable
    private byte[] pack(int base) {
        byte[] out = null;
        boolean bright = true;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                int at = base + (15 - y) * LAYER + (16 + z) * SIDE + 16;
                for (int x = 0; x < 16; x += 2) {
                    int v = light[at + x] | light[at + x + 1] << 4;
                    if (v != 0) {
                        if (out == null) {
                            out = new byte[2048];
                        }
                        out[(y << 8 | z << 4 | x) >> 1] = (byte) v;
                    }
                    bright &= v == 0xFF;
                }
            }
        }
        return bright ? BRIGHT : out;
    }
}
