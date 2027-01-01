package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

/** The structure part of {@code /skimview compare}, and {@code /skimview structures}. */
final class StructureCompare {
    private static final int MAX_LINES = 60;

    private StructureCompare() {}

    /** Starts in the square of start chunks around (x, z), by kind; up to 3 of each kind, nearest first. Any thread but the server's. */
    static List<String> list(PreviewStore store, int x, int z, int radius) {
        long t0 = System.nanoTime();
        int cx = x >> 4;
        int cz = z >> 4;
        List<PreviewStructures.Start> all = store.builder.structures.startsIn(cx - radius, cz - radius, cx + radius, cz + radius);
        double secs = (System.nanoTime() - t0) / 1e9;
        Map<String, List<PreviewStructures.Start>> byId = new TreeMap<>();
        for (PreviewStructures.Start s : all) {
            byId.computeIfAbsent(s.info().id(), k -> new ArrayList<>()).add(s);
        }
        List<String> lines = new ArrayList<>();
        lines.add(String.format("structures starting within %d chunks of (%d, %d): %d, found in %.2f s", radius, x, z, all.size(), secs));
        lines.add("  cost since the last reset: " + PreviewStructures.costs());
        ChunkPos center = new ChunkPos(cx, cz);
        byId.forEach((id, list) -> {
            list.sort(Comparator.comparingInt(s -> {
                ChunkPos p = s.start().getChunkPos();
                return (p.x - center.x) * (p.x - center.x) + (p.z - center.z) * (p.z - center.z);
            }));
            lines.add("  " + id + " x" + list.size() + ": " + list.stream().limit(3).map(s -> {
                BlockPos c = s.start().getBoundingBox().getCenter();
                return "(" + c.getX() + " " + c.getZ() + " floor " + s.start().getPieces().get(0).getBoundingBox().minY() + " pieces "
                        + s.start().getPieces().size() + ")";
            }).collect(Collectors.joining(" ")));
        });
        return lines;
    }

    private static final class Pair {
        PreviewStructures.Start preview;
        StructureStart real;
        String id;
    }

    /** Server thread: the real chunks are loaded. */
    static List<String> run(PreviewStore store, List<PreviewChunk> prev, List<LevelChunk> real, LightCompare light) {
        ServerLevel level = store.level;
        PreviewStructures ps = store.builder.structures;
        Map<Long, PreviewChunk> prevAt = new HashMap<>();
        Map<Long, LevelChunk> realAt = new HashMap<>();
        Map<String, Pair> pairs = new TreeMap<>();
        for (int i = 0; i < prev.size(); i++) {
            ChunkPos pos = real.get(i).getPos();
            prevAt.put(pos.toLong(), prev.get(i));
            realAt.put(pos.toLong(), real.get(i));
            for (PreviewStructures.Start s : ps.startsIn(pos.x - 8, pos.z - 8, pos.x + 8, pos.z + 8)) {
                if (s.start().getBoundingBox().intersects(pos.getMinBlockX(), pos.getMinBlockZ(), pos.getMaxBlockX(), pos.getMaxBlockZ())) {
                    Pair p = pairs.computeIfAbsent(s.info().id() + " " + s.start().getChunkPos(), k -> new Pair());
                    p.preview = s;
                    p.id = s.info().id();
                }
            }
            for (Map.Entry<Structure, LongSet> e : real.get(i).getAllReferences().entrySet()) {
                PreviewStructures.Info info = ps.info(e.getKey());
                for (long at : e.getValue()) {
                    ChunkPos sp = new ChunkPos(at);
                    ChunkAccess holder = level.getChunk(sp.x, sp.z, ChunkStatus.STRUCTURE_STARTS);
                    StructureStart start = holder.getStartForStructure(e.getKey());
                    if (start != null && start.isValid() && info != null) {
                        Pair p = pairs.computeIfAbsent(info.id() + " " + sp, k -> new Pair());
                        p.real = start;
                        p.id = info.id();
                    }
                }
            }
        }
        Map<String, String> leftOut = ps.leftOut();
        List<String> lines = new ArrayList<>();
        TreeSet<String> skipped = new TreeSet<>();
        int both = 0;
        int onlyReal = 0;
        int onlyPrev = 0;
        long[] sum = new long[COUNTS];
        for (Map.Entry<String, Pair> e : pairs.entrySet()) {
            Pair p = e.getValue();
            if (p.preview == null) {
                if (leftOut.containsKey(p.id)) {
                    skipped.add(p.id);
                } else {
                    onlyReal++;
                    lines.add("STRUCTURE only real: " + e.getKey() + " " + p.real.getBoundingBox());
                }
                continue;
            }
            if (p.real == null) {
                onlyPrev++;
                lines.add("STRUCTURE only preview: " + e.getKey() + " " + p.preview.start().getBoundingBox());
                continue;
            }
            both++;
            List<StructurePiece> a = p.preview.start().getPieces();
            List<StructurePiece> b = p.real.getPieces();
            int sameBox = 0;
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                sameBox += a.get(i).getBoundingBox().equals(b.get(i).getBoundingBox()) ? 1 : 0;
            }
            long[] n = new long[COUNTS];
            Object2IntOpenHashMap<String> wrong = new Object2IntOpenHashMap<>();
            blocks(store.builder, prevAt, realAt, a, b, n, wrong);
            for (int i = 0; i < COUNTS; i++) {
                sum[i] += n[i];
            }
            lines.add("STRUCTURE " + e.getKey() + ": pieces " + a.size() + "/" + b.size() + ", same place " + sameBox
                    + (sameBox == 0 ? " (preview " + a.get(0).getBoundingBox() + ", real " + b.get(0).getBoundingBox() + ")" : "") + "; " + text(n)
                    + "; " + ground(store.builder, prevAt, realAt, a) + "; wrong (real<-preview): "
                    + wrong.object2IntEntrySet().stream().sorted((x, y) -> y.getIntValue() - x.getIntValue()).limit(5)
                    .map(w -> w.getKey() + "=" + w.getIntValue()).collect(Collectors.joining(", ")));
            lines.add("  LIGHT " + e.getKey() + ": " + light.around(b.stream().map(StructurePiece::getBoundingBox).toList()));
        }
        if (lines.size() > MAX_LINES) {
            lines.subList(MAX_LINES, lines.size()).clear();
        }
        lines.add(0, String.format("STRUCTURES reaching the area: in both %d, only real %d, only preview %d, left out on purpose %s; all together: %s",
                both, onlyReal, onlyPrev, skipped, text(sum)));
        return lines;
    }

    private static final int COUNTS = 6;

    /** [all, same state, building blocks real, same block, same state, building blocks only in the preview] */
    private static String text(long[] n) {
        return String.format("blocks in the pieces %d, same %.2f%%; building blocks %d, same block %.2f%%, same state %.2f%%, extra %d", n[0], pct(n[1], n[0]),
                n[2], pct(n[3], n[2]), pct(n[4], n[2]), n[5]);
    }

    private static double pct(long a, long n) {
        return n == 0 ? 0.0 : 100.0 * a / n;
    }

    private static void blocks(PreviewBuilder b, Map<Long, PreviewChunk> prevAt, Map<Long, LevelChunk> realAt, List<StructurePiece> pa, List<StructurePiece> pb,
                               long[] n, Object2IntOpenHashMap<String> wrong) {
        List<BoundingBox> boxes = new ArrayList<>();
        pa.forEach(p -> boxes.add(p.getBoundingBox()));
        pb.forEach(p -> boxes.add(p.getBoundingBox()));
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (Long key : prevAt.keySet()) {
            ChunkPos c = new ChunkPos(key);
            List<BoundingBox> here = boxes.stream()
                    .filter(x -> x.intersects(c.getMinBlockX(), c.getMinBlockZ(), c.getMaxBlockX(), c.getMaxBlockZ())).toList();
            if (here.isEmpty()) {
                continue;
            }
            PreviewChunk pc = prevAt.get(key);
            LevelChunk rc = realAt.get(key);
            int lo = here.stream().mapToInt(BoundingBox::minY).min().getAsInt();
            int hi = here.stream().mapToInt(BoundingBox::maxY).max().getAsInt();
            for (int x = c.getMinBlockX(); x <= c.getMaxBlockX(); x++) {
                for (int z = c.getMinBlockZ(); z <= c.getMaxBlockZ(); z++) {
                    for (int y = lo; y <= hi; y++) {
                        at.set(x, y, z);
                        boolean in = false;
                        for (int i = 0; i < here.size() && !in; i++) {
                            in = here.get(i).isInside(at);
                        }
                        if (!in) {
                            continue;
                        }
                        BlockState r = rc.getBlockState(at);
                        BlockState q = PreviewCommands.block(b, pc, x & 15, y, z & 15);
                        n[0]++;
                        n[1] += r == q ? 1 : 0;
                        if (!natural(r)) {
                            n[2]++;
                            n[3] += r.getBlock() == q.getBlock() ? 1 : 0;
                            n[4] += r == q ? 1 : 0;
                            if (r != q) {
                                wrong.addTo(r.getBlock() == q.getBlock() ? r + "<-" + q
                                        : PreviewCommands.name(r) + "<-" + PreviewCommands.name(q), 1);
                            }
                        } else if (!natural(q)) {
                            n[5]++;
                            wrong.addTo(PreviewCommands.name(r) + "<-" + PreviewCommands.name(q), 1);
                        }
                    }
                }
            }
        }
    }

    /** Terrain with its ores, plants and trees (logs count as building blocks: many houses are made of them). */
    private static boolean natural(BlockState s) {
        return s.isAir() || s.liquid() || s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.SAND)
                || s.is(BlockTags.LEAVES) || s.is(BlockTags.OVERWORLD_CARVER_REPLACEABLES) && !s.is(BlockTags.TERRACOTTA) || s.canBeReplaced()
                || s.is(BlockTags.FLOWERS) || s.is(Blocks.SNOW) || s.is(BlockTags.ICE) || s.is(Blocks.END_STONE) || s.is(Blocks.CHORUS_PLANT)
                || s.is(Blocks.CHORUS_FLOWER) || s.is(Blocks.SEAGRASS) || s.is(Blocks.TALL_SEAGRASS) || s.is(Blocks.KELP) || s.is(Blocks.KELP_PLANT)
                || s.is(Blocks.VINE) || s.is(BlockTags.SAPLINGS) || s.is(net.minecraftforge.common.Tags.Blocks.ORES) || s.is(Blocks.BROWN_MUSHROOM) || s.is(Blocks.RED_MUSHROOM);
    }

    /** How high the floors of the rigid pieces lie over the ground just outside them: 0 = level with it. */
    private static String ground(PreviewBuilder b, Map<Long, PreviewChunk> prevAt, Map<Long, LevelChunk> realAt, List<StructurePiece> pieces) {
        double prevSum = 0;
        double realSum = 0;
        int columns = 0;
        int same = 0;
        int near = 0;
        for (StructurePiece p : pieces) {
            if (p instanceof PoolElementStructurePiece pe && pe.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) {
                continue;
            }
            BoundingBox x = p.getBoundingBox();
            int floor = x.minY() + (p instanceof PoolElementStructurePiece pe ? pe.getGroundLevelDelta() : 0);
            for (int i = x.minX() - 1; i <= x.maxX() + 1; i++) {
                for (int k = x.minZ() - 1; k <= x.maxZ() + 1; k++) {
                    if (i >= x.minX() && i <= x.maxX() && k >= x.minZ() && k <= x.maxZ()) {
                        continue;
                    }
                    PreviewChunk pc = prevAt.get(ChunkPos.asLong(i >> 4, k >> 4));
                    LevelChunk rc = realAt.get(ChunkPos.asLong(i >> 4, k >> 4));
                    if (pc == null) {
                        continue;
                    }
                    int fx = i;
                    int fz = k;
                    int gp = groundAt(y -> PreviewCommands.block(b, pc, fx & 15, y, fz & 15), floor);
                    int gr = groundAt(y -> rc.getBlockState(new BlockPos(fx, y, fz)), floor);
                    columns++;
                    same += gp == gr ? 1 : 0;
                    near += Math.abs(gp - gr) <= 1 ? 1 : 0;
                    prevSum += floor - gp;
                    realSum += floor - gr;
                }
            }
        }
        return columns == 0 ? "no rigid pieces here" : String.format("ground at the walls: same %.1f%%, within 1 %.1f%%, floor over ground avg preview %.2f real %.2f",
                pct(same, columns), pct(near, columns), prevSum / columns, realSum / columns);
    }

    /** First free Y above the solid block nearest to the floor, looking from 12 above to 24 below. */
    private static int groundAt(java.util.function.IntFunction<BlockState> at, int floor) {
        for (int y = floor + 12; y >= floor - 24; y--) {
            BlockState s = at.apply(y);
            if (s.blocksMotion() && !s.is(BlockTags.LEAVES) && !s.is(BlockTags.LOGS)) {
                return y + 1;
            }
        }
        return floor - 24;
    }
}
