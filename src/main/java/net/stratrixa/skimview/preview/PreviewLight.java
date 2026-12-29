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
    /** Full light everywhere. */
    static final byte[] BRIGHT = new byte[2048];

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
    /** Per column the index its layer starts at: of its highest block, of the first below full sky light, of the first dark (or useless) one. */
    private final int[] start = new int[LAYER];
    private final int[] open = new int[LAYER];
    private final int[] lit = new int[LAYER];
    private char[] palette = new char[256];
    /** End of the layers in use. */
    private int to;

    private PreviewLight() {}

    /**
     * @param sections the finished blocks of the chunk
     * @param top      its highest section with a block, -1 if there is none
     * @param surface  the first Y above the highest block, by column (x + z * 16); null if not known
     */
    static Result compute(PreviewBuilder b, LevelChunkSection[] sections, int top, @Nullable int[] surface, @Nullable Around around) {
        long t0 = System.nanoTime();
        Result r = SCRATCH.get().run(b, sections, top, surface, around);
        NANOS.add(System.nanoTime() - t0);
        return r;
    }

    private Result run(PreviewBuilder b, LevelChunkSection[] sections, int top, @Nullable int[] surface, @Nullable Around around) {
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
        if (b.skyLight) {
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
                            Overlay.Part part = around.overlays.get(j).parts()[target];
                            high = part == null ? high : Math.max(high, part.top >> 4);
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
                    Overlay.Part part = target < 0 ? null : around.overlays.get(j).parts()[target];
                    for (int k = 0; part != null && k < part.size(); k++) {
                        if ((part.light(k) & 0xF0) != 0) {
                            low = Math.min(low, Overlay.y(part.pos(k)) >> 4);
                            high = Math.max(high, Overlay.y(part.pos(k)) >> 4);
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
        Arrays.fill(waitingCount, 0); // in case the last chunk on this thread failed on the way
        int giving = 0;
        for (int i = 0; i < 9; i++) {
            giving |= read(i, chunks[i], low, high, around) ? 1 << i : 0;
        }

        if (b.skyLight) {
            Arrays.fill(light, 0, size, (byte) 0);
            for (int i = 0; i < 9; i++) {
                Terrain t = around == null ? null : around.terrain[i];
                surface(i, i == 4 ? surface : t == null || t.heights == null ? null : t.heights[0], b.levelMinY, high, around);
            }
            shine();
            spread();
            int last = Math.min(high, top + 1);
            for (int s = low; s <= last; s++) {
                sky[s] = pack((high - s) * SECTION);
            }
        }
        if (giving != 0) {
            Arrays.fill(light, 0, size, (byte) 0);
            Arrays.fill(open, 0);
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
            int bits = d.configuration().bits();
            boolean global = bits >= 9; // the values are the ids of all blocks
            int n = global ? 0 : d.palette().getSize();
            if (palette.length < n) {
                palette = new char[n];
            }
            for (int p = 0; p < n; p++) {
                palette[p] = LightCodes.of(d.palette().valueFor(p));
                gives |= (palette[p] & 0xF0) != 0;
            }
            bits = d.storage().getBits();
            long[] raw = d.storage().getRaw();
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1;
            int row = 0;
            int at = base + 15 * LAYER;
            int x = 0;
            for (long l : raw) {
                for (int k = 0; k < perLong && row < 256; k++) {
                    int v = (int) (l & mask);
                    l >>>= bits;
                    char c;
                    if (global) {
                        c = LightCodes.ofId(v);
                        gives |= (c & 0xF0) != 0;
                    } else {
                        c = palette[v];
                    }
                    codes[at + x] = c;
                    if (++x == 16) {
                        x = 0;
                        row++;
                        at = base + (15 - (row >> 4)) * LAYER + (row & 15) * SIDE;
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
            Overlay.Part part = target < 0 ? null : around.overlays.get(j).parts()[target];
            if (part == null) {
                continue;
            }
            for (int k = 0; k < part.size(); k++) {
                int pos = part.pos(k);
                int layer = (high << 4) + 15 - Overlay.y(pos);
                if (layer >= 0 && layer * LAYER < to) {
                    char c = part.light(k);
                    codes[layer * LAYER + corner + Overlay.z(pos) * SIDE + Overlay.x(pos)] = c;
                    gives |= (c & 0xF0) != 0;
                }
            }
        }
        return gives;
    }

    // ---------------------------------------------------------------- light

    /** Where the highest block of each column of chunk {@code i} is; too high does no harm. */
    private void surface(int i, @Nullable int[] heights, int minY, int high, @Nullable Around around) {
        int corner = i / 3 * 16 * SIDE + i % 3 * 16;
        int highest = (high << 4) + 15;
        for (int col = 0; col < 256; col++) {
            start[corner + (col >> 4) * SIDE + (col & 15)] = heights == null ? 0 : (highest - (heights[col] - minY - 1)) * LAYER;
        }
        for (int j = 0; i != 4 && heights != null && j < 9; j++) {
            int target = target(j, i);
            Overlay.Part part = target < 0 ? null : around.overlays.get(j).parts()[target];
            for (int k = 0; part != null && k < part.size(); k++) {
                if (part.light(k) != 0) {
                    int pos = part.pos(k);
                    int col = corner + Overlay.z(pos) * SIDE + Overlay.x(pos);
                    start[col] = Math.min(start[col], (highest - Overlay.y(pos)) * LAYER);
                }
            }
        }
    }

    /** Sky light straight down, and every place where it goes on sideways. */
    private void shine() {
        for (int z = FIRST; z <= LAST; z++) {
            for (int col = z * SIDE + FIRST, end = z * SIDE + LAST; col <= end; col++) {
                int l = 15;
                char above = 0;
                int i = start[col] + col;
                open[col] = to;
                while (i < to) {
                    char c = codes[i];
                    int opacity = c & 15;
                    int n = opacity > 0 ? l - opacity : l == 15 ? 15 : l - 1;
                    if (n > 0 && (c | above) > 0xFF && LightCodes.closed(above, c, DOWN)) {
                        n = 0;
                    }
                    if (l == 15 && n < 15) {
                        open[col] = i - col;
                    }
                    if (n <= DISTANCE[col]) {
                        break; // dark, or too far away to matter
                    }
                    l = n;
                    if (l < 15) {
                        light[i] = (byte) l;
                    }
                    above = c;
                    i += LAYER;
                }
                lit[col] = Math.min(to, i - col);
            }
        }
        for (int z = FIRST; z <= LAST; z++) {
            for (int col = z * SIDE + FIRST, end = z * SIDE + LAST; col <= end; col++) {
                if (col < end) {
                    sideways(col, col + 1, EAST);
                    sideways(col + 1, col, WEST);
                }
                if (z < LAST) {
                    sideways(col, col + SIDE, SOUTH);
                    sideways(col + SIDE, col, NORTH);
                }
            }
        }
    }

    /** The straight light of column a goes into the darker blocks of column b next to it. */
    private void sideways(int a, int b, int direction) {
        for (int base = open[b]; base < lit[a]; base += LAYER) {
            int l = base < open[a] ? 15 : light[base + a];
            if (l > light[base + b] + 1) {
                step(base + a, base + b, direction, l);
            }
        }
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
        int col = next % LAYER;
        if (n <= light[next] || n <= DISTANCE[col] || next < open[col]) {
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
            int layer = base + (15 - y) * LAYER;
            for (int z = 0; z < 16; z++) {
                int col = (16 + z) * SIDE + 16;
                for (int x = 0; x < 16; x += 2, col += 2) {
                    int v = (layer < open[col] ? 15 : light[layer + col]) | (layer < open[col + 1] ? 15 : light[layer + col + 1]) << 4;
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
