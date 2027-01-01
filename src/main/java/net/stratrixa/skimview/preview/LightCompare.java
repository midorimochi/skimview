package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.lighting.LayerLightEventListener;

/**
 * Light of preview chunks against the real ones, for /skimview compare: the air blocks (in both) that touch a solid block
 * (in both), so what the faces of that block are drawn with. Blocks without any light in both are left out: they are
 * closed caves and rooms that nobody sees. Only chunks whose 8 neighbours are real as well: others may miss their light.
 */
final class LightCompare {
    /** Blocks from the chunk border that count as the border strip. */
    private static final int STRIP = 2;
    private static final int LARGE = 4;

    private final PreviewBuilder b;
    private final Map<Long, PreviewChunk> prev = new HashMap<>();
    private final Map<Long, LevelChunk> real = new HashMap<>();
    private final LayerLightEventListener sky;
    private final LayerLightEventListener block;

    /** [sky, block] x [interior, border strip]. */
    private static final class Counts {
        final long[][] n = new long[4][5];

        /** [compared, sum of real - preview, sum of |real - preview|, much darker, much brighter] */
        void add(int which, int real, int preview) {
            long[] c = n[which];
            c[0]++;
            c[1] += real - preview;
            c[2] += Math.abs(real - preview);
            c[3] += real - preview >= LARGE ? 1 : 0;
            c[4] += preview - real >= LARGE ? 1 : 0;
        }

        String text() {
            return part("shaded sky inside", 0) + "; border " + part("", 1) + " | block light inside" + part("", 2) + "; border" + part("", 3);
        }

        private String part(String name, int i) {
            long[] c = n[i];
            double d = Math.max(1, c[0]);
            return String.format("%s n=%d diff %.2f (real-preview %+.2f) darker %.1f%% brighter %.1f%%", name, c[0], c[2] / d, c[1] / d,
                    100 * c[3] / d, 100 * c[4] / d);
        }
    }

    LightCompare(PreviewStore store, List<PreviewChunk> previews, List<LevelChunk> reals) {
        this.b = store.builder;
        for (int i = 0; i < previews.size(); i++) {
            prev.put(reals.get(i).getPos().toLong(), previews.get(i));
            real.put(reals.get(i).getPos().toLong(), reals.get(i));
        }
        ServerLevel level = store.level;
        settle(level, reals);
        sky = level.getLightEngine().getLayerListener(LightLayer.SKY);
        block = level.getLightEngine().getLayerListener(LightLayer.BLOCK);
    }

    /** Waits until the light engine has done what is queued (a chunk is full before its neighbours' light has reached it). */
    private static void settle(ServerLevel level, List<LevelChunk> chunks) {
        ThreadedLevelLightEngine engine = level.getChunkSource().getLightEngine();
        long end = System.nanoTime() + 30_000_000_000L;
        for (int round = 0; round < 2; round++) {
            CompletableFuture<?> all = CompletableFuture.allOf(chunks.stream()
                    .map(c -> waitForPendingTasks(engine, c.getPos())).toArray(CompletableFuture[]::new));
            while (!all.isDone() && System.nanoTime() < end) {
                engine.tryScheduleUpdate();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** ThreadedLevelLightEngine.waitForPendingTasks of later versions: done after what is queued for the chunk now. */
    private static CompletableFuture<?> waitForPendingTasks(ThreadedLevelLightEngine engine, ChunkPos pos) {
        return CompletableFuture.runAsync(() -> {}, r -> engine.addTask(pos.x, pos.z, ThreadedLevelLightEngine.TaskType.POST_UPDATE, r));
    }

    List<String> all() {
        Counts c = new Counts();
        for (Long key : prev.keySet()) {
            ChunkPos p = new ChunkPos(key);
            compare(c, new BoundingBox(p.getMinBlockX(), Integer.MIN_VALUE, p.getMinBlockZ(), p.getMaxBlockX(), Integer.MAX_VALUE, p.getMaxBlockZ()));
        }
        List<String> lines = new ArrayList<>();
        lines.add("LIGHT " + c.text());
        lines.add(giving());
        lines.add(rules());
        return lines;
    }

    /** Which blocks that give light are only in the real chunks or only in the previews (above the lowest computed Y). */
    private String giving() {
        Object2IntOpenHashMap<String> missing = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> extra = new Object2IntOpenHashMap<>();
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        prev.forEach((key, pc) -> {
            ChunkPos p = new ChunkPos(key);
            LevelChunk rc = real.get(key);
            for (int y = Math.max(pc.computedMinY, b.levelMinY); y < b.levelMinY + (rc.getHighestFilledSectionIndex() + 1) * 16; y++) {
                for (int col = 0; col < 256; col++) {
                    BlockState r = rc.getBlockState(at.set(p.getMinBlockX() + (col & 15), y, p.getMinBlockZ() + (col >> 4)));
                    BlockState q = PreviewCommands.block(b, pc, col & 15, y, col >> 4);
                    if ((LightCodes.of(r) & 0xF0) != (LightCodes.of(q) & 0xF0)) {
                        if ((LightCodes.of(r) & 0xF0) != 0) {
                            missing.addTo(PreviewCommands.name(r), 1);
                        }
                        if ((LightCodes.of(q) & 0xF0) != 0) {
                            extra.addTo(PreviewCommands.name(q), 1);
                        }
                    }
                }
            }
        });
        return "LIGHT given only by real blocks: " + PreviewCommands.top(missing) + "; only by preview blocks: " + PreviewCommands.top(extra);
    }

    /** {@link PreviewLight} on the real blocks: the light must come out as the real one, block for block. */
    private String rules() {
        List<Overlay> nothing = Collections.nCopies(9, Overlay.EMPTY);
        long n = 0;
        long[] wrong = new long[2];
        long[] far = new long[2];
        String first = "";
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (LevelChunk rc : real.values()) {
            ChunkPos p = rc.getPos();
            if (!inside(p.x, p.z)) {
                continue;
            }
            Terrain[] around = new Terrain[9];
            for (int i = 0; i < 9; i++) {
                around[i] = new Terrain(real.get(ChunkPos.asLong(p.x + i % 3 - 1, p.z + i / 3 - 1)).getSections(), 0, 0, 0, false, false, null, null);
            }
            int top = rc.getHighestFilledSectionIndex();
            PreviewLight.Result lit = PreviewLight.compute(b, rc.getSections(), top, null, new PreviewLight.Around(around, nothing));
            for (int y = 0; y < (top + 1) * 16; y++) {
                for (int col = 0; col < 256; col++) {
                    at.set(p.getMinBlockX() + (col & 15), b.levelMinY + y, p.getMinBlockZ() + (col >> 4));
                    n++;
                    for (int k = b.skyLight ? 0 : 1; k < 2; k++) {
                        byte[] data = (k == 0 ? lit.sky() : lit.block())[y >> 4];
                        int own = data == null ? 0 : PreviewChunk.nibble(data, col & 15, y & 15, col >> 4);
                        int r = (k == 0 ? sky : block).getLightValue(at);
                        if (own != r) {
                            wrong[k]++;
                            far[k] += Math.abs(own - r) >= LARGE ? 1 : 0;
                            if (first.isEmpty()) {
                                first = String.format("; first: %s light at %s is %d, not %d, in %s", k == 0 ? "sky" : "block", at.toShortString(), r, own,
                                        rc.getBlockState(at));
                            }
                        }
                    }
                }
            }
        }
        return String.format("LIGHT rules on the real blocks: %d blocks, sky differs in %d (by 4 or more in %d), block light in %d (%d)%s", n, wrong[0], far[0],
                wrong[1], far[1], first);
    }

    /** The light in and right around the pieces of a structure. */
    String around(List<BoundingBox> pieces) {
        Counts c = new Counts();
        List<BoundingBox> boxes = pieces.stream().map(x -> x.inflatedBy(1)).toList();
        for (int i = 0; i < boxes.size(); i++) {
            compare(c, boxes.get(i), boxes.subList(0, i));
        }
        return c.text();
    }

    private void compare(Counts out, BoundingBox box) {
        compare(out, box, List.of());
    }

    private void compare(Counts out, BoundingBox box, List<BoundingBox> done) {
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                if (!inside(cx, cz)) {
                    continue;
                }
                PreviewChunk pc = prev.get(ChunkPos.asLong(cx, cz));
                LevelChunk rc = real.get(ChunkPos.asLong(cx, cz));
                int lo = Math.max(Math.max(box.minY(), pc.computedMinY), b.levelMinY);
                int hi = Math.min(box.maxY(), b.levelMinY + (rc.getHighestFilledSectionIndex() + 2) * 16 - 1);
                for (int x = Math.max(box.minX(), cx << 4); x <= Math.min(box.maxX(), (cx << 4) + 15); x++) {
                    for (int z = Math.max(box.minZ(), cz << 4); z <= Math.min(box.maxZ(), (cz << 4) + 15); z++) {
                        int edge = Math.min(Math.min(x & 15, 15 - (x & 15)), Math.min(z & 15, 15 - (z & 15)));
                        for (int y = lo; y <= hi; y++) {
                            at.set(x, y, z);
                            if (!PreviewCommands.block(b, pc, x & 15, y, z & 15).isAir() || !rc.getBlockState(at).isAir()
                                    || !done.isEmpty() && in(done, at) || !touchesSolid(x, y, z, at)) {
                                continue;
                            }
                            at.set(x, y, z);
                            int strip = edge < STRIP ? 1 : 0;
                            if (b.skyLight) {
                                int r = sky.getLightValue(at);
                                int p = pc.skyLight(x & 15, y - b.levelMinY, z & 15);
                                if ((r > 0 || p > 0) && (r < 15 || p < 15)) {
                                    out.add(strip, r, p);
                                }
                            }
                            int r = block.getLightValue(at);
                            int p = pc.blockLight(x & 15, y - b.levelMinY, z & 15);
                            if (r > 0 || p > 0) {
                                out.add(2 + strip, r, p);
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean in(List<BoundingBox> boxes, BlockPos at) {
        for (BoundingBox x : boxes) {
            if (x.isInside(at)) {
                return true;
            }
        }
        return false;
    }

    private boolean inside(int cx, int cz) {
        for (int i = 0; i < 9; i++) {
            if (!real.containsKey(ChunkPos.asLong(cx + i % 3 - 1, cz + i / 3 - 1))) {
                return false;
            }
        }
        return true;
    }

    private boolean touchesSolid(int x, int y, int z, BlockPos.MutableBlockPos at) {
        for (Direction d : Direction.values()) {
            int nx = x + d.getStepX();
            int ny = y + d.getStepY();
            int nz = z + d.getStepZ();
            long key = ChunkPos.asLong(nx >> 4, nz >> 4);
            BlockState p = PreviewCommands.block(b, prev.get(key), nx & 15, ny, nz & 15);
            if (p.blocksMotion() && real.get(key).getBlockState(at.set(nx, ny, nz)).blocksMotion()) {
                return true;
            }
        }
        return false;
    }
}
