package net.stratrixa.skimview.preview;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.BuildPool;
import net.stratrixa.skimview.standin.StandIns;

/**
 * {@code /skimview previewtest} and {@code /skimview compare}. Coordinates are blocks; the area is the
 * square of {@code side} x {@code side} chunks whose corner chunk holds (x, z).
 */
public final class PreviewCommands {
    private static final net.minecraft.server.level.TicketType<ChunkPos> COMPARE_TICKET =
            net.minecraft.server.level.TicketType.create("skimview_compare", java.util.Comparator.comparingLong(ChunkPos::toLong));

    private PreviewCommands() {}

    public static LiteralArgumentBuilder<CommandSourceStack> previewtest() {
        return Commands.literal("previewtest").then(area(PreviewCommands::previewtest));
    }

    public static LiteralArgumentBuilder<CommandSourceStack> compare() {
        return Commands.literal("compare").then(area(PreviewCommands::compare));
    }

    /** The structures of the previews, from the seed alone: how many are shown, and those starting in a square around a place. */
    public static LiteralArgumentBuilder<CommandSourceStack> structures() {
        return Commands.literal("structures").executes(PreviewCommands::structureSummary)
                .then(Commands.argument("x", IntegerArgumentType.integer())
                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 256)).executes(PreviewCommands::structureList))));
    }

    private static int structureSummary(CommandContext<CommandSourceStack> c) {
        PreviewStore store = Previews.store(c.getSource().getLevel());
        if (store == null || store.builder.structures == null) {
            c.getSource().sendFailure(Component.literal("skimview: previews show no structures in this dimension"));
            return 0;
        }
        List<String> lines = new ArrayList<>();
        lines.add("preview structures of " + store.level.dimension().location() + ": " + store.builder.structures.summary());
        store.builder.structures.leftOut().forEach((id, why) -> lines.add("  left out: " + id + ": " + why));
        reply(c.getSource(), lines);
        return 1;
    }

    private static int structureList(CommandContext<CommandSourceStack> c) {
        CommandSourceStack src = c.getSource();
        PreviewStore store = Previews.store(src.getLevel());
        if (store == null || store.builder.structures == null) {
            src.sendFailure(Component.literal("skimview: previews show no structures in this dimension"));
            return 0;
        }
        int x = IntegerArgumentType.getInteger(c, "x");
        int z = IntegerArgumentType.getInteger(c, "z");
        int radius = IntegerArgumentType.getInteger(c, "radius");
        MinecraftServer server = src.getServer();
        Thread t = new Thread(() -> {
            List<String> lines = new ArrayList<>();
            try {
                lines.addAll(StructureCompare.list(store, x, z, radius));
            } catch (Throwable e) {
                SkimView.LOGGER.error("skimview structures failed", e);
                lines.add("structures failed: " + e);
            }
            server.execute(() -> reply(src, lines));
        }, "skimview-structures");
        t.setDaemon(true);
        t.start();
        return 1;
    }

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, Integer> area(
            com.mojang.brigadier.Command<CommandSourceStack> run) {
        return Commands.argument("x", IntegerArgumentType.integer())
                .then(Commands.argument("z", IntegerArgumentType.integer())
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64)).executes(run)));
    }

    private static void reply(CommandSourceStack src, List<String> lines) {
        for (String line : lines) {
            SkimView.LOGGER.info(line);
            src.sendSuccess(() -> Component.literal(line), false);
        }
    }

    private static List<ChunkPos> square(CommandContext<CommandSourceStack> c) {
        int x = IntegerArgumentType.getInteger(c, "x") >> 4;
        int z = IntegerArgumentType.getInteger(c, "z") >> 4;
        int side = IntegerArgumentType.getInteger(c, "side");
        List<ChunkPos> list = new ArrayList<>();
        for (int i = 0; i < side; i++) {
            for (int j = 0; j < side; j++) {
                list.add(new ChunkPos(x + i, z + j));
            }
        }
        return list;
    }

    /** The previews of an area wait for no structure, but a test wants them all. @return the number of starts */
    private static int findStructures(PreviewBuilder b, List<ChunkPos> chunks) {
        if (b.structures == null) {
            return 0;
        }
        ChunkPos a = chunks.get(0);
        ChunkPos z = chunks.get(chunks.size() - 1);
        return b.structures.startsIn(a.x - 9, a.z - 9, z.x + 9, z.z + 9).size();
    }

    // ---------------------------------------------------------------- previewtest

    /** Builds the area without loading anything: one thread, then the whole worker pool. Runs off the server thread. */
    private static int previewtest(CommandContext<CommandSourceStack> c) {
        CommandSourceStack src = c.getSource();
        ServerLevel level = src.getLevel();
        PreviewStore store = Previews.store(level);
        BuildPool pool = StandIns.pool();
        if (store == null || pool == null) {
            src.sendFailure(Component.literal("skimview: no preview in this dimension (or not running)"));
            return 0;
        }
        List<ChunkPos> chunks = square(c);
        MinecraftServer server = src.getServer();
        Thread t = new Thread(() -> {
            List<String> lines = new ArrayList<>();
            try {
                lines.addAll(runPreviewTest(store, pool, chunks));
            } catch (Throwable e) {
                SkimView.LOGGER.error("skimview previewtest failed", e);
                lines.add("previewtest failed: " + e);
            }
            server.execute(() -> reply(src, lines));
        }, "skimview-previewtest");
        t.setDaemon(true);
        t.start();
        src.sendSuccess(() -> Component.literal("skimview previewtest started (" + chunks.size() + " chunks); the result is also written to the log"), false);
        return 1;
    }

    private static List<String> runPreviewTest(PreviewStore store, BuildPool pool, List<ChunkPos> chunks) throws InterruptedException {
        PreviewBuilder b = store.builder;
        int n = chunks.size();
        List<String> lines = new ArrayList<>();
        lines.add("previewtest " + store.level.dimension().location() + " " + n + " chunks from " + chunks.get(0) + " ("
                + (b.slices() ? "surface slices" : "full height") + (b.structures != null ? ", with structures" : "") + ")");

        long s0 = System.nanoTime();
        int starts = findStructures(b, chunks);
        if (b.structures != null) {
            lines.add(String.format("structures around the area: %d, found in %.2f s", starts, (System.nanoTime() - s0) / 1e9));
        }
        for (var a : PreviewBuilder.PHASE) {
            a.reset();
        }
        PreviewLight.NANOS.reset();
        long t0 = System.nanoTime();
        int retries = 0;
        int ocean = 0;
        long sections = 0;
        for (ChunkPos p : chunks) {
            PreviewChunk pc = b.build(p);
            retries += pc.retries > 0 ? 1 : 0;
            ocean += pc.ocean ? 1 : 0;
            sections += (pc.computedTop - pc.computedMinY) / 16;
        }
        double one = (System.nanoTime() - t0) / 1e9;
        lines.add(String.format("1 thread: %.2f s = %.0f chunks/s (%.2f ms each); slice widened in %d, sea-only %d, computed sections avg %.1f",
                one, n / one, one * 1000 / n, retries, ocean, (double) sections / n));
        lines.add(String.format("  per chunk: estimate %.2f ms (%.0f density evaluations), biomes %.2f, noise %.2f, surface %.2f, heightmaps/light/encode %.2f ms (light %.2f)",
                PreviewBuilder.PHASE[0].sum() / 1e6 / n, PreviewBuilder.PHASE[5].sum() / (double) n, PreviewBuilder.PHASE[1].sum() / 1e6 / n,
                PreviewBuilder.PHASE[2].sum() / 1e6 / n, PreviewBuilder.PHASE[3].sum() / 1e6 / n, PreviewBuilder.PHASE[4].sum() / 1e6 / n,
                PreviewLight.NANOS.sum() / 1e6 / n));

        AtomicReferenceArray<PreviewChunk> built = new AtomicReferenceArray<>(n);
        double all = runOnPool(pool, chunks, p -> b.build(p), built);
        lines.add(String.format("pool (%d threads): %.2f s = %.0f chunks/s (%.2f ms each)", poolThreads(), all, n / all, all * 1000 / n));
        if (store.vegetation != null) {
            // caches of its own, so nothing is ready before; the chunks around the area add terrain (2 rows) and overlays (1 row)
            PreviewVegetation v1 = new PreviewVegetation(b, true);
            PreviewVegetation.resetCost();
            PreviewVegetation.profile = true;
            PreviewLight.NANOS.reset();
            long v0 = System.nanoTime();
            for (ChunkPos p : chunks) {
                v1.build(p);
            }
            double vOne = (System.nanoTime() - v0) / 1e9;
            PreviewVegetation.profile = false;
            var cost = PreviewVegetation.COST;
            double terrainMs = cost[1].sum() / 1e6 / Math.max(1, cost[0].sum());
            double overlayMs = cost[3].sum() / 1e6 / Math.max(1, cost[2].sum());
            double mergeMs = cost[5].sum() / 1e6 / Math.max(1, cost[4].sum());
            lines.add(String.format("with vegetation, 1 thread: %.2f s = %.0f chunks/s (%.2f ms each); terrain %.2f ms x %d, features %.2f ms x %d, merge/finish %.2f ms (light %.2f) x %d;"
                            + " one of each = %.2f ms",
                    vOne, n / vOne, vOne * 1000 / n, terrainMs, cost[0].sum(), overlayMs, cost[2].sum(), mergeMs, PreviewLight.NANOS.sum() / 1e6 / n, cost[4].sum(),
                    terrainMs + overlayMs + mergeMs));
            long overlays = Math.max(1, cost[2].sum());
            lines.add("  features, ms per chunk: " + PreviewVegetation.PROFILE.entrySet().stream()
                    .sorted((x, y) -> Long.compare(y.getValue().sum(), x.getValue().sum())).limit(12)
                    .map(e -> String.format("%s %.3f", e.getKey(), e.getValue().sum() / 1e6 / overlays)).collect(Collectors.joining(", ")));
            PreviewVegetation v4 = new PreviewVegetation(b, true);
            built = new AtomicReferenceArray<>(n);
            double vAll = runOnPool(pool, chunks, v4::build, built);
            lines.add(String.format("with vegetation, pool (%d threads): %.2f s = %.0f chunks/s (%.2f ms each)", poolThreads(), vAll, n / vAll,
                    vAll * 1000 / n));
        }
        if (Cost.ON && store.vegetation != null) {
            for (int threads : new int[] {1, 2, 4, 6, 8, 12, 8, 6, 4, 2, 1}) {
                BuildPool own = new BuildPool(threads, 0);
                Thread.sleep(300);
                PreviewVegetation v = new PreviewVegetation(b, true);
                double secs = runOnPool(own, chunks, v::build, new AtomicReferenceArray<>(n));
                own.shutdown();
                lines.add(String.format("SCALE %d threads: %.2f s = %.0f chunks/s", threads, secs, n / secs));
            }
        }
        if (b.slices() || b.islands()) {
            double full = runOnPool(pool, chunks, p -> b.build(p, PreviewBuilder.Mode.FULL), new AtomicReferenceArray<>(n));
            lines.add(String.format("pool, whole noise height (reference): %.2f s = %.0f chunks/s", full, n / full));
            if (b.islands()) {
                long other = 0;
                for (ChunkPos p : chunks) {
                    LevelChunkSection[] is = b.terrain(p, PreviewBuilder.Mode.PREVIEW, false).sections;
                    LevelChunkSection[] whole = b.terrain(p, PreviewBuilder.Mode.FULL, false).sections;
                    for (int i = 0; i < is.length; i++) {
                        for (int k = 0; k < 4096; k++) {
                            other += is[i].getBlockState(k & 15, k >> 8, k >> 4 & 15) == whole[i].getBlockState(k & 15, k >> 8, k >> 4 & 15) ? 0 : 1;
                        }
                    }
                }
                lines.add("islands: " + other + " blocks of the terrain are not those of the whole noise height");
            }
        }

        // packets: decode them as the client would and check the shape
        int ok = 0;
        long bytes = 0;
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            PreviewChunk pc = built.get(i);
            PreviewChunk.Packet p = pc.packet(store.level.registryAccess(), true);
            bytes += p.bytes();
            String err = checkPacket(store, pc, p);
            if (err == null) {
                ok++;
            } else if (bad.size() < 5) {
                bad.add("[" + pc.x + "," + pc.z + "] " + err);
            }
        }
        lines.add(String.format("packets: %d/%d read back like the client reads them, avg %d bytes", ok, n, bytes / n));
        lines.addAll(bad);
        return lines;
    }

    private static int poolThreads() {
        return net.stratrixa.skimview.Tuning.previewThreads();
    }

    private static double runOnPool(BuildPool pool, List<ChunkPos> chunks, java.util.function.Function<ChunkPos, PreviewChunk> make,
                                    AtomicReferenceArray<PreviewChunk> out) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(chunks.size());
        long t0 = System.nanoTime();
        for (int i = 0; i < chunks.size(); i++) {
            int idx = i;
            ChunkPos p = chunks.get(i);
            pool.submit(new BuildPool.Job(BuildPool.CLASS_TEST, i, pool.nextSeq()) {
                @Override
                protected void compute() {
                    try {
                        out.set(idx, make.apply(p));
                    } catch (Throwable e) {
                        Previews.logOnce("previewtest build failed", e);
                    } finally {
                        latch.countDown();
                    }
                }

                @Override
                protected void onCancelled() {
                    latch.countDown();
                }
            });
        }
        latch.await();
        return (System.nanoTime() - t0) / 1e9;
    }

    /** null if the packet reads back exactly like the client reads it, otherwise what is wrong. */
    private static String checkPacket(PreviewStore store, PreviewChunk pc, PreviewChunk.Packet p) {
        PreviewBuilder b = store.builder;
        ClientboundLevelChunkPacketData cd = p.packet().getChunkData();
        ClientboundLightUpdatePacketData ld = p.packet().getLightData();
        if (p.packet().getX() != pc.x || p.packet().getZ() != pc.z) {
            return "position";
        }
        // sections, as ClientChunkCache.replaceWithPacketData -> LevelChunk.replaceWithPacketData reads them
        LevelChunkSection[] read = new LevelChunkSection[b.sectionsCount];
        FriendlyByteBuf buf = cd.getReadBuffer();
        try {
            for (int i = 0; i < read.length; i++) {
                read[i] = new LevelChunkSection(b.biomes);
                read[i].read(buf);
            }
            if (buf.readableBytes() != 0) {
                return "sections: " + buf.readableBytes() + " bytes left over";
            }
        } catch (Throwable e) {
            return "sections: " + e;
        } finally {
            ((ByteBuf) buf).release();
        }
        for (int i = 0; i < read.length; i++) {
            for (int k = 0; k < 4096; k++) {
                if (read[i].getBlockState(k & 15, k >> 8, (k >> 4) & 15) != pc.sections[i].getBlockState(k & 15, k >> 8, (k >> 4) & 15)) {
                    return "block differs in section " + i;
                }
            }
            for (int k = 0; k < 64; k++) {
                if (!read[i].getNoiseBiome(k & 3, k >> 4, (k >> 2) & 3).equals(pc.sections[i].getNoiseBiome(k & 3, k >> 4, (k >> 2) & 3))) {
                    return "biome differs in section " + i;
                }
            }
        }
        // heightmaps: the types the client gets, the right length, and the heights of the blocks read back
        CompoundTag hm = cd.getHeightmaps();
        int bits = Mth.ceillog2(b.levelHeight + 1);
        int longs = (256 + 64 / bits - 1) / (64 / bits);
        for (Heightmap.Types type : Heightmap.Types.values()) {
            if (!type.sendToClient()) {
                continue;
            }
            if (!hm.contains(type.getSerializationKey(), Tag.TAG_LONG_ARRAY)) {
                return "heightmap " + type + " missing";
            }
            long[] raw = hm.getLongArray(type.getSerializationKey());
            if (raw.length != longs) {
                return "heightmap " + type + " has " + raw.length + " longs, expected " + longs;
            }
            SimpleBitStorage st = new SimpleBitStorage(bits, 256, raw);
            Predicate<BlockState> pred = type.isOpaque();
            for (int col = 0; col < 256; col++) {
                int expect = b.levelMinY;
                for (int y = b.levelMinY + b.levelHeight - 1; y >= b.levelMinY; y--) {
                    if (pred.test(read[(y - b.levelMinY) >> 4].getBlockState(col & 15, y & 15, col >> 4))) {
                        expect = y + 1;
                        break;
                    }
                }
                if (st.get(col) + b.levelMinY != expect) {
                    return "heightmap " + type + " column " + col + " is " + (st.get(col) + b.levelMinY) + ", blocks say " + expect;
                }
            }
        }
        // light: masks inside the light sections, one 2048-byte array per mask bit, no overlap
        BitSet sky = ld.getSkyYMask();
        String bad = checkLight("sky", sky, ld.getEmptySkyYMask(), ld.getSkyUpdates(), b.sectionsCount + 2);
        if (bad == null) {
            bad = checkLight("block", ld.getBlockYMask(), ld.getEmptyBlockYMask(), ld.getBlockUpdates(), b.sectionsCount + 2);
        }
        if (bad != null) {
            return bad;
        }
        if (!b.skyLight && !sky.isEmpty()) {
            return "sky light in a dimension without sky light";
        }
        if (b.skyLight) {
            // the section above the highest block must be lit (15 above it on the client)
            int top = -1;
            for (int i = read.length - 1; i >= 0; i--) {
                if (!read[i].hasOnlyAir()) {
                    top = i;
                    break;
                }
            }
            if (top + 1 < b.sectionsCount && !sky.get(top + 2)) {
                return "no sky light for the section above the highest block";
            }
        }
        int[] beCount = {0};
        cd.getBlockEntitiesTagsConsumer(pc.x, pc.z).accept((pos, type, tag) -> beCount[0]++);
        if (beCount[0] != pc.blockEntityCount()) {
            return "block entities " + beCount[0] + " vs " + pc.blockEntityCount();
        }
        return null;
    }

    private static String checkLight(String kind, BitSet mask, BitSet empty, List<byte[]> arrays, int lightCount) {
        if (mask.length() > lightCount || empty.length() > lightCount) {
            return kind + " light mask beyond the light sections";
        }
        if (mask.cardinality() != arrays.size()) {
            return kind + " mask has " + mask.cardinality() + " bits but " + arrays.size() + " arrays";
        }
        if (mask.intersects(empty)) {
            return kind + " and empty " + kind + " masks overlap";
        }
        for (byte[] a : arrays) {
            if (a.length != 2048) {
                return kind + " array of " + a.length + " bytes";
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- compare

    /** Server thread, blocking: loads (or generates) the real chunks. */
    private static int compare(CommandContext<CommandSourceStack> c) {
        CommandSourceStack src = c.getSource();
        ServerLevel level = src.getLevel();
        PreviewStore store = Previews.store(level);
        if (store == null) {
            src.sendFailure(Component.literal("skimview: no preview in this dimension"));
            return 0;
        }
        try {
            reply(src, runCompare(store, square(c)));
        } catch (Throwable e) {
            SkimView.LOGGER.error("skimview compare failed", e);
            src.sendFailure(Component.literal("compare failed: " + e));
        }
        return 1;
    }

    private static List<String> runCompare(PreviewStore store, List<ChunkPos> chunks) {
        ServerLevel level = store.level;
        PreviewBuilder b = store.builder;
        int n = chunks.size();
        List<String> lines = new ArrayList<>();

        findStructures(b, chunks);
        // previews (and the whole-height reference) on a few threads of their own
        ExecutorService ex = Executors.newFixedThreadPool(4);
        List<CompletableFuture<PreviewChunk>> pf = new ArrayList<>();
        List<CompletableFuture<PreviewChunk>> ff = new ArrayList<>();
        List<CompletableFuture<PreviewChunk>> vf = new ArrayList<>();
        PreviewVegetation veg = store.vegetation == null ? null : new PreviewVegetation(b, true);
        try {
            for (ChunkPos p : chunks) {
                pf.add(CompletableFuture.supplyAsync(() -> b.build(p), ex));
                if (veg != null) {
                    vf.add(CompletableFuture.supplyAsync(() -> veg.build(p), ex));
                }
                if (b.slices() || b.islands()) {
                    ff.add(CompletableFuture.supplyAsync(() -> b.build(p, PreviewBuilder.Mode.FULL), ex));
                }
            }
            CompletableFuture<?>[] all = java.util.stream.Stream.of(pf, ff, vf).flatMap(List::stream).toArray(CompletableFuture[]::new);
            // not join(): a mod's feature in real generation may ask this thread for something while the previews wait for it
            level.getServer().managedBlock(CompletableFuture.allOf(all)::isDone);
        } finally {
            ex.shutdown();
        }

        // real chunks: was each one on disk before?
        int onDisk = 0;
        for (ChunkPos p : chunks) {
            Optional<CompoundTag> tag = net.stratrixa.skimview.standin.StandIns.readSaved(level, p).join();
            if (tag.isPresent() && "minecraft:full".equals(tag.get().getString("Status"))) {
                onDisk++;
            }
        }
        // all at once (like a region ticket per chunk), so missing ones generate in parallel; the server thread waits
        long t0 = System.nanoTime();
        var cache = level.getChunkSource();
        for (ChunkPos p : chunks) {
            cache.addRegionTicket(COMPARE_TICKET, p, 0, p);
        }
        List<LevelChunk> real = new ArrayList<>(n);
        try {
            for (ChunkPos p : chunks) {
                LevelChunk rc = level.getChunk(p.x, p.z);
                if (rc instanceof net.stratrixa.skimview.standin.StandInChunk) {
                    // a fast player's zone covers the area: getChunk hands out stand-ins (the preview itself)
                    return List.of("compare: chunk " + p + " is a stand-in (a fast player is near); try again when nobody is flying there");
                }
                real.add(rc);
            }
        } finally {
            for (ChunkPos p : chunks) {
                cache.removeRegionTicket(COMPARE_TICKET, p, 0, p);
            }
        }
        double realSecs = (System.nanoTime() - t0) / 1e9;

        long prevNs = 0;
        int widened = 0;
        int sea = 0;
        for (CompletableFuture<PreviewChunk> f : pf) {
            PreviewChunk pc = f.join();
            prevNs += pc.buildNanos;
            widened += pc.retries > 0 ? 1 : 0;
            sea += pc.ocean ? 1 : 0;
        }
        lines.add(String.format("compare %s %d chunks from %s: preview avg %.1f ms (widened %d, sea-only %d); real: %d were on disk, %d generated now, %.1f s (%.0f chunks/s)",
                level.dimension().location(), n, chunks.get(0), prevNs / 1e6 / n, widened, sea, onDisk, n - onDisk, realSecs, n / realSecs));

        int cols = 0;
        int fSame = 0, fNear = 0, fTop = 0;
        TreeMap<Integer, Integer> fDiffs = new TreeMap<>();
        int same = 0, near = 0, gSame = 0, gNear = 0, topSame = 0, waterP = 0, waterR = 0, waterF = 0, biomeSame = 0;
        TreeMap<Integer, Integer> diffs = new TreeMap<>();
        TreeMap<Integer, Integer> gDiffs = new TreeMap<>();
        Object2IntOpenHashMap<String> bigReal = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> bigPrev = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> gBigReal = new Object2IntOpenHashMap<>();
        List<Object[]> samples = new ArrayList<>();
        List<String> fSamples = new ArrayList<>();
        int big = 0;
        int gBig = 0;

        for (int i = 0; i < n; i++) {
            PreviewChunk pc = pf.get(i).join();
            PreviewChunk full = b.slices() || b.islands() ? ff.get(i).join() : null;
            LevelChunk rc = real.get(i);
            int bx = rc.getPos().getMinBlockX();
            int bz = rc.getPos().getMinBlockZ();
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    cols++;
                    int hp = top(b, pc, x, z);
                    int hr = rc.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                    BlockState sp = block(b, pc, x, hp, z);
                    BlockState sr = rc.getBlockState(new net.minecraft.core.BlockPos(bx + x, hr, bz + z));
                    if (full != null) {
                        int hf = top(b, full, x, z);
                        fSame += hf == hp ? 1 : 0;
                        fNear += Math.abs(hf - hp) <= 1 ? 1 : 0;
                        fTop += block(b, full, x, hf, z) == sp ? 1 : 0;
                        fDiffs.merge(Mth.clamp(hf - hp, -30, 30), 1, Integer::sum);
                        if (Math.abs(hf - hp) > 1 && fSamples.size() < 6) {
                            fSamples.add(String.format("(%d,%d) whole height top %d %s, preview top %d %s; preview slice %d..%d widened %d sea %s",
                                    bx + x, bz + z, hf, name(block(b, full, x, hf, z)), hp, name(sp), pc.computedMinY, pc.computedTop,
                                    pc.retries, pc.ocean));
                        }
                        waterF += !block(b, full, x, hf, z).getFluidState().isEmpty() ? 1 : 0;
                    }
                    int d = hr - hp;
                    same += d == 0 ? 1 : 0;
                    near += Math.abs(d) <= 1 ? 1 : 0;
                    diffs.merge(Mth.clamp(d, -30, 30), 1, Integer::sum);
                    topSame += sp == sr ? 1 : 0;
                    waterP += !sp.getFluidState().isEmpty() ? 1 : 0;
                    waterR += !sr.getFluidState().isEmpty() || sr.is(Blocks.ICE) ? 1 : 0;
                    int by = Math.max(b.levelMinY, hp);
                    Holder<Biome> bp = pc.sections[(by - b.levelMinY) >> 4].getNoiseBiome(x >> 2, (by >> 2) & 3, z >> 2);
                    Holder<Biome> br = rc.getNoiseBiome(QuartPos.fromBlock(bx + x), QuartPos.fromBlock(by), QuartPos.fromBlock(bz + z));
                    biomeSame += bp.equals(br) ? 1 : 0;
                    if (Math.abs(d) > 1) {
                        big++;
                        bigReal.addTo(name(sr), 1);
                        bigPrev.addTo(name(sp), 1);
                    }
                    // the real ground: from the top down past trees, plants and snow
                    int g = hr;
                    BlockState gs = sr;
                    while (g > b.levelMinY && isDecoration(gs)) {
                        g--;
                        gs = rc.getBlockState(new net.minecraft.core.BlockPos(bx + x, g, bz + z));
                    }
                    int gd = g - hp;
                    gSame += gd == 0 ? 1 : 0;
                    gNear += Math.abs(gd) <= 1 ? 1 : 0;
                    gDiffs.merge(Mth.clamp(gd, -30, 30), 1, Integer::sum);
                    if (Math.abs(gd) > 1) {
                        gBig++;
                        gBigReal.addTo(name(gs) + "/" + name(sp), 1);
                        // keep the largest differences
                        String text = String.format("(%d,%d) real ground %d %s (top %d %s), preview %d %s", bx + x, bz + z, g, name(gs), hr,
                                name(sr), hp, name(sp));
                        samples.add(new Object[] {Math.abs(gd), text});
                        samples.sort((a, b2) -> Integer.compare((Integer) b2[0], (Integer) a[0]));
                        if (samples.size() > 8) {
                            samples.remove(samples.size() - 1);
                        }
                    }
                }
            }
        }
        if (veg != null) {
            List<PreviewChunk> withTrees = new ArrayList<>();
            vf.forEach(f -> withTrees.add(f.join()));
            lines.addAll(compareVegetation(b, withTrees, real));
            LightCompare light = new LightCompare(store, withTrees, real);
            lines.addAll(light.all());
            if (b.structures != null) {
                lines.addAll(StructureCompare.run(store, withTrees, real, light));
            }
        }
        if (b.slices() || b.islands()) {
            lines.add(String.format("vs whole noise height: sameHeight=%.2f%% within1=%.2f%% sameTopBlock=%.2f%% water %.1f%% diffs(full-preview)=%s",
                    pct(fSame, cols), pct(fNear, cols), pct(fTop, cols), pct(waterF, cols), fDiffs));
            lines.addAll(fSamples);
        }
        lines.add(String.format("vs real: sameHeight=%.1f%% within1=%.1f%% sameTopBlock=%.1f%% water preview %.1f%% real %.1f%% sameBiome=%.1f%% diffs(real-preview)=%s",
                pct(same, cols), pct(near, cols), pct(topSame, cols), pct(waterP, cols), pct(waterR, cols), pct(biomeSame, cols), diffs));
        lines.add(String.format("real top differs by >1 in %d columns; real top: %s; preview top: %s", big, top(bigReal), top(bigPrev)));
        lines.add(String.format("vs real ground (below trees/plants/snow): same=%.1f%% within1=%.1f%% diffs(ground-preview)=%s; >1 in %d columns (real ground/preview top): %s",
                pct(gSame, cols), pct(gNear, cols), gDiffs, gBig, top(gBigReal)));
        for (Object[] s : samples) {
            lines.add((String) s[1]);
        }
        return lines;
    }

    private static final int LOGS = 0;
    private static final int LEAVES = 1;
    private static final int PLANTS = 2;
    private static final int OTHER = 3;

    /** Wood and mushroom stems, leaves and mushroom caps, other plants; -1 for terrain, air and fluids. */
    private static int vegetationKind(BlockState s) {
        if (s.isAir()) {
            return -1;
        }
        if (s.is(BlockTags.LOGS) || s.is(Blocks.MUSHROOM_STEM) || s.is(Blocks.MANGROVE_ROOTS)) {
            return LOGS;
        }
        if (s.is(BlockTags.LEAVES) || s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(Blocks.RED_MUSHROOM_BLOCK)) {
            return LEAVES;
        }
        if (s.is(Blocks.PACKED_ICE) || s.is(Blocks.BLUE_ICE) || s.is(Blocks.MOSSY_COBBLESTONE)) {
            return OTHER;
        }
        return !s.is(Blocks.SNOW) && s.getFluidState().isEmpty() && isDecoration(s) || s.is(Blocks.SEAGRASS) || s.is(Blocks.TALL_SEAGRASS)
                || s.is(Blocks.KELP) || s.is(Blocks.KELP_PLANT) || s.is(Blocks.LILY_PAD) ? PLANTS : -1;
    }

    /** Block by block, above the lowest computed Y of each preview chunk: same block at the same place, missing, extra. */
    private static List<String> compareVegetation(PreviewBuilder b, List<PreviewChunk> prev, List<LevelChunk> real) {
        String[] names = {"logs", "leaves", "plants", "ice/boulders"};
        int[] nReal = new int[4];
        int[] nPrev = new int[4];
        int[] match = new int[4];
        int cols = 0;
        int sameTop = 0;
        int nearTop = 0;
        int sameBlock = 0;
        int trunksReal = 0;
        int trunksPrev = 0;
        int trunksMatch = 0;
        long ns = 0;
        Object2IntOpenHashMap<String> missing = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> extra = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> other = new Object2IntOpenHashMap<>();
        List<String> samples = new ArrayList<>();
        net.minecraft.core.BlockPos.MutableBlockPos p = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (int i = 0; i < prev.size(); i++) {
            PreviewChunk pc = prev.get(i);
            LevelChunk rc = real.get(i);
            ns += pc.buildNanos;
            int bx = rc.getPos().getMinBlockX();
            int bz = rc.getPos().getMinBlockZ();
            int topY = b.levelMinY + Math.max(rc.getHighestFilledSectionIndex() + 1, 1) * 16;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int hp = top(b, pc, x, z);
                    int hr = rc.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                    cols++;
                    sameTop += hp == hr ? 1 : 0;
                    nearTop += Math.abs(hp - hr) <= 1 ? 1 : 0;
                    BlockState topReal = rc.getBlockState(p.set(bx + x, hr, bz + z));
                    BlockState topPrev = block(b, pc, x, hp, z);
                    sameBlock += topPrev.getBlock() == topReal.getBlock() ? 1 : 0;
                    if (hp == hr && topPrev.getBlock() != topReal.getBlock()) {
                        other.addTo(name(topReal) + "<-" + name(topPrev), 1);
                    }
                    boolean belowR = false;
                    boolean belowP = false;
                    for (int y = pc.computedMinY; y < Math.max(topY, hp + 1); y++) {
                        BlockState r = rc.getBlockState(p.set(bx + x, y, bz + z));
                        BlockState q = block(b, pc, x, y, z);
                        int kr = vegetationKind(r);
                        int kq = vegetationKind(q);
                        // the lowest log of a column stands for its trunk
                        boolean tr = kr == LOGS && !belowR;
                        boolean tq = kq == LOGS && !belowP;
                        belowR |= kr == LOGS;
                        belowP |= kq == LOGS;
                        trunksReal += tr ? 1 : 0;
                        trunksPrev += tq ? 1 : 0;
                        trunksMatch += tr && tq ? 1 : 0;
                        if (kr >= 0) {
                            nReal[kr]++;
                        }
                        if (kq >= 0) {
                            nPrev[kq]++;
                        }
                        if (kr >= 0 && r.getBlock() == q.getBlock()) {
                            match[kr]++;
                        } else {
                            if (kr >= 0) {
                                missing.addTo(name(r) + "<-" + name(q), 1);
                            }
                            if (kq >= 0) {
                                extra.addTo(name(q) + "->" + name(r), 1);
                            }
                        }
                        if (tr != tq && samples.size() < 12) {
                            samples.add(String.format("%s (%d,%d,%d) real %s, preview %s", tr ? "missing" : "extra", bx + x, y, bz + z, name(r), name(q)));
                        }
                    }
                }
            }
        }
        List<String> lines = new ArrayList<>();
        StringBuilder sb = new StringBuilder("vegetation (same block, same place):");
        for (int k = 0; k < 4; k++) {
            sb.append(String.format(" %s real %d, preview has %.1f%%, extra %.1f%%;", names[k], nReal[k], pct(match[k], nReal[k]),
                    pct(nPrev[k] - match[k], Math.max(1, nReal[k]))));
        }
        lines.add(sb.toString());
        lines.add(String.format("vegetation: trunk columns real %d, preview has %.1f%%, extra %.1f%%; with vegetation vs real top: sameHeight=%.1f%% within1=%.1f%% sameTopBlock=%.1f%%; build avg %.1f ms",
                trunksReal, pct(trunksMatch, trunksReal), pct(trunksPrev - trunksMatch, Math.max(1, trunksReal)), pct(sameTop, cols), pct(nearTop, cols),
                pct(sameBlock, cols), ns / 1e6 / prev.size()));
        if (!other.isEmpty()) {
            lines.add("another block at the same height (real<-preview): " + top(other));
        }
        lines.add("vegetation missing (real<-preview): " + top(missing) + "; extra (preview->real): " + top(extra));
        lines.addAll(samples);
        return lines;
    }

    static double pct(int a, int n) {
        return n == 0 ? 0.0 : 100.0 * a / n;
    }

    static String top(Object2IntOpenHashMap<String> m) {
        return m.object2IntEntrySet().stream().sorted((a, b) -> Integer.compare(b.getIntValue(), a.getIntValue())).limit(8)
                .map(e -> e.getKey() + "=" + e.getIntValue()).collect(Collectors.joining(", "));
    }

    static String name(BlockState s) {
        return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
    }

    /** Y of the highest non-air block of a preview column (WORLD_SURFACE - 1). */
    private static int top(PreviewBuilder b, PreviewChunk pc, int x, int z) {
        long[] raw = pc.heightmaps.get(Heightmap.Types.WORLD_SURFACE);
        SimpleBitStorage st = new SimpleBitStorage(Mth.ceillog2(b.levelHeight + 1), 256, raw);
        return st.get(x + z * 16) + b.levelMinY - 1;
    }

    static BlockState block(PreviewBuilder b, PreviewChunk pc, int x, int y, int z) {
        if (y < b.levelMinY || y >= b.levelMinY + b.levelHeight) {
            return Blocks.AIR.defaultBlockState();
        }
        return pc.sections[(y - b.levelMinY) >> 4].getBlockState(x, y & 15, z);
    }

    private static boolean isDecoration(BlockState s) {
        if (s.isAir()) {
            return true;
        }
        if (!s.getFluidState().isEmpty()) {
            return false;
        }
        return s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS) || s.is(BlockTags.FLOWERS) || s.is(BlockTags.SAPLINGS)
                || s.canBeReplaced() || s.is(Blocks.SNOW) || s.is(Blocks.CACTUS) || s.is(Blocks.SUGAR_CANE) || s.is(Blocks.BAMBOO)
                || s.is(Blocks.MUSHROOM_STEM) || s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(Blocks.RED_MUSHROOM_BLOCK)
                || s.is(Blocks.PUMPKIN) || s.is(Blocks.MELON) || s.is(Blocks.BEE_NEST) || s.is(Blocks.COCOA) || s.is(Blocks.VINE)
                || s.is(Blocks.MANGROVE_ROOTS) || s.is(Blocks.MOSS_CARPET) || s.is(Blocks.POINTED_DRIPSTONE) || s.is(Blocks.SWEET_BERRY_BUSH)
                || s.is(Blocks.BIG_DRIPLEAF) || s.is(Blocks.BIG_DRIPLEAF_STEM) || s.is(Blocks.AZALEA) || s.is(Blocks.FLOWERING_AZALEA)
                || s.is(Blocks.CHORUS_PLANT) || s.is(Blocks.CHORUS_FLOWER);
    }
}
