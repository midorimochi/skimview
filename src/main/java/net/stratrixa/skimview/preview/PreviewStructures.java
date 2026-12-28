package net.stratrixa.skimview.preview;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.EndCityStructure;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.structures.OceanMonumentStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.stratrixa.skimview.Features;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.BuildPool;

/**
 * The structures of one dimension for its preview terrain, as real generation would make them: the same structure sets,
 * the same pick among the entries of a set and the same {@link Structure#generate} arguments (ChunkGenerator.createStructures),
 * cached per start chunk. {@link PreviewVegetation} places them with the features, step by step; {@link PreviewBuilder}
 * shapes the ground around those that adapt the terrain.
 *
 * <p>The starts are our own: nothing here is read from or given to real chunks. Generating a start waits for nothing but
 * other starts being made, and the server thread never generates or waits for one ({@link #references}).
 */
public final class PreviewStructures {
    /** Held around EndCityPieces.startHouseTower (see EndCityPiecesMixin). */
    public static final Object END_CITY_LOCK = new Object();
    /** Same reach as ChunkGenerator.createReferences. */
    static final int REACH = 8;
    /** How many chunks further than needed starts are made in advance. */
    private static final int AHEAD = 10;
    /** How often the layout of one structure is given up because real generation waits for it. */
    private static final int MAKE_WAY = 12;
    private static final long MAKE_WAY_NANOS = 20_000_000L;
    /** Chunks looked at in one go while scouting. */
    private static final int SCOUT_BITE = 512;
    /** Start chunks remembered (most hold nothing). */
    private static final int CACHE_LIMIT = 1 << 16;
    /** Steps that nobody sees from above: structures of these steps are left out (and strongholds, whose step is the surface). */
    private static final java.util.Set<GenerationStep.Decoration> HIDDEN_STEPS = java.util.EnumSet.of(
            GenerationStep.Decoration.UNDERGROUND_STRUCTURES, GenerationStep.Decoration.STRONGHOLDS,
            GenerationStep.Decoration.UNDERGROUND_ORES, GenerationStep.Decoration.UNDERGROUND_DECORATION);
    /** A start this many blocks below the ground or the sea level still shows. */
    private static final int NEAR_SURFACE = 6;
    private static final Map<Block, Optional<BlockEntityType<?>>> BE_TYPES = new ConcurrentHashMap<>();

    /** Structures that failed in a preview, by id: not tried again in this game session (any dimension). */
    private static final Map<String, String> DISABLED = new ConcurrentHashMap<>();
    // statistics (any thread)
    static final AtomicLong MADE = new AtomicLong();
    static final AtomicLong MADE_NANOS = new AtomicLong();
    static final AtomicLong TRIED = new AtomicLong();
    /** Layouts given up for real generation. */
    static final AtomicLong MADE_WAY = new AtomicLong();
    static final AtomicLong PLACED = new AtomicLong();
    static final AtomicLong PLACED_NANOS = new AtomicLong();
    /** Per structure id: tries, ns, longest ns. */
    private static final Map<String, AtomicLong[]> COST = new ConcurrentHashMap<>();
    private static final Object SLOWEST_LOCK = new Object();
    private static long slowestNanos;
    private static String slowest = "-";

    /** What is known about one structure of the registry. {@code index} is its place among those of its step (part of the seed). */
    record Info(Structure structure, String id, int step, int index, boolean modded, boolean visible) {}

    private record Candidates(String id, StructurePlacement placement, List<StructureSet.StructureSelectionEntry> entries) {}

    /** A start of ours. {@code shared}: its pieces do not change while they are placed, so several threads may place it. */
    record Start(Info info, StructureStart start, boolean shared, boolean modded) {}

    /** The starts of one start chunk: done, being made by the thread that took it, or not taken yet. */
    private static final class Slot extends CompletableFuture<List<Start>> {
        @Nullable
        private final ChunkPos pos;
        private final List<Candidates> here;
        private final AtomicBoolean taken = new AtomicBoolean();
        /** Makes it on the pool (see {@link #pending}). Written under the slot's lock. */
        @Nullable
        private volatile BuildPool.Job job;

        Slot(@Nullable ChunkPos pos, List<Candidates> here) {
            this.pos = pos;
            this.here = here;
        }
    }

    private static final Slot NOTHING = new Slot(null, List.of());

    static {
        NOTHING.complete(List.of());
    }

    private final ServerLevel level;
    private final NoiseBasedChunkGenerator gen;
    private final ChunkGeneratorStructureState state;
    private final RandomState random;
    private final StructureTemplateManager templates;
    private final RegistryAccess access;
    private final LevelHeightAccessor height;
    private final Map<Structure, Info> infos;
    private final List<Candidates> sets;
    /** Why a structure of this dimension is not shown, by id. */
    private final Map<String, String> leftOut;
    private final ConcurrentHashMap<Long, Slot> starts = new ConcurrentHashMap<>();
    private final AtomicBoolean scouting = new AtomicBoolean();

    private PreviewStructures(ServerLevel level, NoiseBasedChunkGenerator gen, Map<Structure, Info> infos, List<Candidates> sets,
                              Map<String, String> leftOut) {
        this.level = level;
        this.gen = gen;
        this.state = level.getChunkSource().getGeneratorState();
        this.random = level.getChunkSource().randomState();
        this.templates = level.getStructureManager();
        this.access = level.registryAccess();
        this.height = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        this.infos = infos;
        this.sets = sets;
        this.leftOut = leftOut;
        FeatureLock.useForStructures();
    }

    /** Server thread. Null when no structure can be shown in this dimension. */
    @Nullable
    static PreviewStructures create(ServerLevel level, NoiseBasedChunkGenerator gen) {
        if (!level.getServer().getWorldData().worldGenOptions().generateStructures()) {
            return null;
        }
        ChunkGeneratorStructureState st = level.getChunkSource().getGeneratorState();
        st.ensureStructuresGenerated();
        Registry<Structure> registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE);
        // the index within the step as ChunkGenerator.applyBiomeDecoration counts it
        Map<Structure, Info> infos = new IdentityHashMap<>();
        Map<GenerationStep.Decoration, Integer> count = new EnumMap<>(GenerationStep.Decoration.class);
        for (Structure s : registry) {
            GenerationStep.Decoration step = s.step();
            int index = count.merge(step, 1, Integer::sum) - 1;
            infos.put(s, new Info(s, String.valueOf(registry.getKey(s)), step.ordinal(), index, !FeatureLock.isVanilla(s.getClass()),
                    !(s instanceof StrongholdStructure) && (!HIDDEN_STEPS.contains(step) || atSurface(s, gen, level))));
        }
        List<Candidates> sets = new ArrayList<>();
        Map<String, String> leftOut = new java.util.concurrent.ConcurrentSkipListMap<>();
        for (Holder<StructureSet> set : st.possibleStructureSets()) {
            List<StructureSet.StructureSelectionEntry> entries = set.value().structures();
            String name = set.unwrapKey().map(k -> k.location().toString()).orElse("?");
            String whole = null;
            boolean any = false;
            for (StructureSet.StructureSelectionEntry e : entries) {
                Info i = infos.get(e.structure().value());
                if (i == null) {
                    whole = "a structure of the set " + name + " is not registered";
                    continue;
                }
                // the pick among the entries needs each of them made, so one of these takes its whole set with it
                if (i.structure instanceof EndCityStructure && !Features.endCityLock()) {
                    whole = "EndCityPieces could not be locked";
                } else if (i.modded && !Features.structureLock()) {
                    whole = "its code cannot be kept apart from real generation (missing hook)";
                }
                any |= i.visible;
            }
            for (StructureSet.StructureSelectionEntry e : entries) {
                Info i = infos.get(e.structure().value());
                if (i != null && !i.visible) {
                    leftOut.put(i.id, HIDDEN_STEPS.contains(i.structure.step()) ? "underground (step " + i.structure.step().getName() + ")" : "underground");
                } else if (i != null && whole != null) {
                    leftOut.put(i.id, whole);
                }
            }
            if (whole == null && any) {
                sets.add(new Candidates(name, set.value().placement(), entries));
            }
        }
        return sets.isEmpty() ? null : new PreviewStructures(level, gen, infos, sets, leftOut);
    }

    /**
     * Some packs give structures an underground step though they stand on the surface (villages on the sea). A jigsaw
     * structure tells where it starts: near the ground or the sea level counts as visible.
     */
    private static boolean atSurface(Structure s, NoiseBasedChunkGenerator gen, ServerLevel level) {
        if (!(s instanceof JigsawStructure j)) {
            return false;
        }
        WorldGenerationContext context = new WorldGenerationContext(gen, level);
        WorldgenRandom r = new WorldgenRandom(new LegacyRandomSource(0L));
        int lowest = Integer.MAX_VALUE;
        for (int n = 0; n < 8; n++) {
            lowest = Math.min(lowest, j.startHeight.sample(r, context));
        }
        return lowest >= (j.projectStartToHeightmap.isPresent() ? 0 : gen.getSeaLevel()) - NEAR_SURFACE;
    }

    // ---------------------------------------------------------------- starts

    /**
     * The starts that reach into the chunk, in the order they are placed (as ChunkGenerator.createReferences finds them).
     * Workers make the missing ones. The server thread gets those that are ready and never waits.
     */
    References references(ChunkPos pos) {
        boolean wait = !level.getServer().isSameThread();
        List<Slot> busy = null;
        Found out = new Found(pos);
        for (int cx = pos.x - REACH; cx <= pos.x + REACH; cx++) {
            for (int cz = pos.z - REACH; cz <= pos.z + REACH; cz++) {
                Slot s = wait ? slot(cx, cz) : starts.get(ChunkPos.asLong(cx, cz));
                if (s == NOTHING || s == null) {
                    continue;
                }
                if (!s.isDone()) {
                    if (wait) {
                        busy = busy == null ? new ArrayList<>() : busy;
                        busy.add(s);
                    }
                    continue;
                }
                out.look(s.join());
            }
        }
        if (busy != null) {
            for (Slot s : busy) {
                make(s);
            }
            // the others are being made by another thread right now
            for (Slot s : busy) {
                BuildPool.Job j = s.job;
                if (!s.isDone() && j != null) {
                    j.hurry();
                }
                out.look(s.join());
            }
        }
        if (out.list == null) {
            return out.near ? References.NEAR : References.NONE;
        }
        out.list.sort(Comparator.comparingInt((Start s) -> s.info.step).thenComparingInt(s -> s.info.index)
                .thenComparingLong(s -> s.start.getChunkPos().toLong()));
        return new References(out.list, true);
    }

    /** @param near a piece that stands on the ground by itself may ask for the ground of this chunk (a wreck, a ruin) */
    record References(List<Start> starts, boolean near) {
        static final References NONE = new References(List.of(), false);
        static final References NEAR = new References(List.of(), true);
    }

    private static final class Found {
        private final int minX;
        private final int minZ;
        private List<Start> list;
        private boolean near;

        Found(ChunkPos pos) {
            minX = pos.getMinBlockX();
            minZ = pos.getMinBlockZ();
        }

        void look(List<Start> starts) {
            for (Start s : starts) {
                if (!s.info.visible || DISABLED.containsKey(s.info.id)) {
                    continue;
                }
                BoundingBox box = s.start.getBoundingBox();
                if (box.intersects(minX, minZ, minX + 15, minZ + 15)) {
                    list = list == null ? new ArrayList<>(2) : list;
                    list.add(s);
                } else if (!s.shared) {
                    near |= box.intersects(minX - 32, minZ - 32, minX + 47, minZ + 47);
                }
            }
        }
    }

    /** True if every start around the chunk has been made. */
    boolean ready(ChunkPos pos) {
        for (int cx = pos.x - REACH; cx <= pos.x + REACH; cx++) {
            for (int cz = pos.z - REACH; cz <= pos.z + REACH; cz++) {
                Slot s = starts.get(ChunkPos.asLong(cx, cz));
                if (s == null || !s.isDone()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * For a chunk that is about to be built on the pool: the starts around it (and the chunks it takes terrain from) that
     * are not made yet, each put on the pool as a job of its own. A big village takes a tenth of a second or more; the
     * other workers build something else meanwhile instead of all waiting for it. For the ground next to a player those a
     * little further out are put on the pool too, behind the rest and not waited for: a fast player gets there soon.
     *
     * @param wanted the class of the build. The starts go at normal thread priority even if it is only looked at: dozens
     *               of chunks can wait for one of them
     * @return done when they are made; null if nothing is missing
     */
    @Nullable
    CompletableFuture<Void> pending(ChunkPos pos, BuildPool pool, int wanted) {
        List<Slot> missing = null;
        int need = REACH + 2;
        int reach = wanted < BuildPool.CLASS_VISUAL ? need + AHEAD : need;
        for (int cx = pos.x - reach; cx <= pos.x + reach; cx++) {
            for (int cz = pos.z - reach; cz <= pos.z + reach; cz++) {
                Slot s = slot(cx, cz);
                if (s != NOTHING && !s.isDone()) {
                    int d = Math.max(Math.abs(cx - pos.x), Math.abs(cz - pos.z));
                    if (d > need) {
                        if (s.job == null) {
                            order(s, BuildPool.CLASS_VISUAL, d, pool);
                        }
                        continue;
                    }
                    missing = missing == null ? new ArrayList<>() : missing;
                    missing.add(s);
                }
            }
        }
        if (missing == null) {
            return null;
        }
        for (Slot s : missing) {
            order(s, Math.min(wanted, BuildPool.CLASS_STAND_IN), Double.NEGATIVE_INFINITY, pool);
        }
        return CompletableFuture.allOf(missing.toArray(new CompletableFuture[0]));
    }

    /**
     * Finds the structures around a player that is not flying yet, nearest first, behind all other work and one after
     * another: the world is still loading then, and the client needs the CPU. A take-off needs hundreds of preview chunks
     * at once, and each of them all the starts around it. Server thread; cheap.
     *
     * @return false if the last look is still going on
     */
    boolean scout(ChunkPos center, int radius, BuildPool pool) {
        if (!scouting.compareAndSet(false, true)) {
            return false;
        }
        scoutOn(center, radius, 0, pool);
        return true;
    }

    /** One start (or a bite of chunks without any), then back into the queue. */
    private void scoutOn(ChunkPos center, int radius, int from, BuildPool pool) {
        int side = 2 * radius + 1;
        BuildPool.Job job = new BuildPool.Job(BuildPool.CLASS_TEST, 0.0, pool.nextSeq()) {
            @Override
            protected void compute() {
                int i = from;
                boolean more = false;
                try {
                    boolean made = false;
                    for (int end = Math.min(side * side, from + SCOUT_BITE); i < end && !made; i++) {
                        long at = spiral(i);
                        Slot s = slot(center.x + ChunkPos.getX(at), center.z + ChunkPos.getZ(at));
                        if (s != NOTHING && !s.isDone() && s.job == null) {
                            make(s);
                            made = true;
                        }
                    }
                    more = i < side * side;
                } catch (Throwable t) {
                    Previews.logOnce("looking for structures around a player failed", t);
                }
                if (more) {
                    scoutOn(center, radius, i, pool);
                } else {
                    scouting.set(false);
                }
            }

            @Override
            protected void onCancelled() {
                scouting.set(false);
            }
        };
        try {
            pool.submit(job);
        } catch (Throwable t) {
            scouting.set(false);
        }
    }

    /** The i-th chunk of a square spiral around (0, 0). */
    static long spiral(int i) {
        if (i == 0) {
            return ChunkPos.asLong(0, 0);
        }
        int r = (int) Math.ceil((Math.sqrt(i + 1.0) - 1) / 2);
        int at = i - (2 * r - 1) * (2 * r - 1);
        int side = at / (2 * r);
        int k = at % (2 * r);
        return switch (side) {
            case 0 -> ChunkPos.asLong(-r + k, -r);
            case 1 -> ChunkPos.asLong(r, -r + k);
            case 2 -> ChunkPos.asLong(r - k, r);
            default -> ChunkPos.asLong(-r, r - k);
        };
    }

    private void order(Slot s, int cls, double score, BuildPool pool) {
        BuildPool.Job job;
        boolean fresh = false;
        synchronized (s) {
            if (s.job == null) {
                s.job = new StartJob(s, cls, score, pool.nextSeq());
                fresh = true;
            }
            job = s.job;
        }
        if (fresh) {
            pool.submit(job);
        } else {
            pool.promote(job, cls, score);
        }
    }

    private final class StartJob extends BuildPool.Job {
        private final Slot slot;

        StartJob(Slot slot, int cls, double score, long seq) {
            super(cls, score, seq);
            this.slot = slot;
        }

        @Override
        protected void compute() {
            make(slot);
        }

        @Override
        protected void onCancelled() {}
    }

    /** The slot of a start chunk. */
    private Slot slot(int cx, int cz) {
        Long key = ChunkPos.asLong(cx, cz);
        Slot s = starts.get(key);
        if (s != null) {
            return s;
        }
        if (starts.size() > CACHE_LIMIT) {
            starts.clear();
        }
        List<Candidates> here = null;
        for (Candidates c : sets) {
            if (c.placement.isStructureChunk(state, cx, cz)) {
                here = here == null ? new ArrayList<>(2) : here;
                here.add(c);
            }
        }
        if (here == null) {
            starts.put(key, NOTHING);
            return NOTHING;
        }
        Slot mine = new Slot(new ChunkPos(cx, cz), here);
        s = starts.putIfAbsent(key, mine);
        return s != null ? s : mine;
    }

    /** Makes the starts of a slot on this thread, unless another thread has it. */
    private void make(Slot slot) {
        if (slot.isDone() || !slot.taken.compareAndSet(false, true)) {
            return;
        }
        List<Start> made = new ArrayList<>(1);
        try {
            for (Candidates c : slot.here) {
                if (c.entries.stream().anyMatch(e -> made.stream().anyMatch(m -> m.info.structure == e.structure().value()))) {
                    continue; // as createStructures: another set already put one of them here
                }
                Start start = pick(c, slot.pos);
                if (start != null) {
                    made.add(start);
                }
            }
        } catch (Throwable t) {
            Previews.logOnce("finding the preview structures of a chunk failed", t);
        } finally {
            if (made.isEmpty()) {
                starts.replace(slot.pos.toLong(), slot, NOTHING);
            }
            slot.complete(List.copyOf(made));
        }
    }

    /** The pick of ChunkGenerator.createStructures: by weight, and the next one if a structure does not fit there. */
    @Nullable
    private Start pick(Candidates c, ChunkPos pos) {
        if (c.entries.size() == 1) {
            return generate(infos.get(c.entries.getFirst().structure().value()), pos).start;
        }
        List<StructureSet.StructureSelectionEntry> left = new ArrayList<>(c.entries);
        WorldgenRandom r = new WorldgenRandom(new LegacyRandomSource(0L));
        r.setLargeFeatureSeed(state.getLevelSeed(), pos.x, pos.z);
        int total = 0;
        for (StructureSet.StructureSelectionEntry e : left) {
            total += e.weight();
        }
        while (!left.isEmpty()) {
            int j = r.nextInt(total);
            int k = 0;
            for (StructureSet.StructureSelectionEntry e : left) {
                j -= e.weight();
                if (j < 0) {
                    break;
                }
                k++;
            }
            StructureSet.StructureSelectionEntry e = left.get(k);
            Made m = generate(infos.get(e.structure().value()), pos);
            if (m.start != null || m.unknown) {
                return m.start; // one that failed here may well be the real one: then nothing is shown rather than another
            }
            left.remove(k);
            total -= e.weight();
        }
        return null;
    }

    /** @param unknown it could not be found out whether the structure is here */
    private record Made(@Nullable Start start, boolean unknown) {
        static final Made NONE = new Made(null, false);
        static final Made UNKNOWN = new Made(null, true);
    }

    /**
     * An ocean monument looks at more than 3000 biome positions around it, and one that is not sea is enough to say no
     * (OceanMonumentStructure.findGenerationPoint). Some of the same positions first: on land that is the answer already.
     */
    private boolean seaAt(ChunkPos pos) {
        int x = pos.getBlockX(9);
        int z = pos.getBlockZ(9);
        int y = QuartPos.fromBlock(gen.getSeaLevel());
        for (int n = 0; n < 5; n++) {
            int dx = n == 0 ? 0 : (n & 1) == 0 ? 28 : -28;
            int dz = n == 0 ? 0 : n < 3 ? 28 : -28;
            if (!gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(x + dx), y, QuartPos.fromBlock(z + dz), random.sampler())
                    .is(BiomeTags.REQUIRED_OCEAN_MONUMENT_SURROUNDING)) {
                return false;
            }
        }
        return true;
    }

    private Made generate(Info i, ChunkPos pos) {
        if (DISABLED.containsKey(i.id)) {
            return Made.UNKNOWN;
        }
        if (i.structure.getClass() == OceanMonumentStructure.class && !seaAt(pos)) {
            return Made.NONE;
        }
        for (int way = 0; i.modded && way < MAKE_WAY; way++) {
            try {
                return generate(i, pos, new FeatureLock.LayoutHeight(height));
            } catch (FeatureLock.MakeWay e) {
                MADE_WAY.incrementAndGet();
                // real generation often comes back for the next chunk: a little later each time
                java.util.concurrent.locks.LockSupport.parkNanos((way + 1) * MAKE_WAY_NANOS);
            }
        }
        return generate(i, pos, height);
    }

    private static boolean gaveUp(LevelHeightAccessor height) {
        return height instanceof FeatureLock.LayoutHeight h && h.gaveUp;
    }

    private Made generate(Info i, ChunkPos pos, LevelHeightAccessor height) {
        if (DISABLED.containsKey(i.id)) {
            return Made.UNKNOWN;
        }
        StructureStart s;
        if (i.modded) {
            FeatureLock.lockStructuresAlone();
        }
        long t0 = System.nanoTime();
        FeatureLock.enter();
        try {
            // the arguments of ChunkGenerator.tryGenerateStructure for a chunk without a start
            s = i.structure.generate(access, gen, gen.getBiomeSource(), random, templates, state.getLevelSeed(), pos, 0, height,
                    i.structure.biomes()::contains);
            if (s.isValid()) {
                s.getBoundingBox(); // computed once and kept: before other threads see the start
            }
            if (gaveUp(height)) {
                throw new FeatureLock.MakeWay(); // caught by the mod: this start is not whole
            }
        } catch (FeatureLock.MakeWay e) {
            throw e;
        } catch (Exception | LinkageError | StackOverflowError | AssertionError t) {
            if (gaveUp(height)) {
                throw new FeatureLock.MakeWay();
            }
            disable(i.id, "made", t);
            return Made.UNKNOWN;
        } finally {
            FeatureLock.exit();
            if (i.modded) {
                FeatureLock.unlockStructuresAlone();
            }
            long ns = System.nanoTime() - t0;
            TRIED.incrementAndGet();
            MADE_NANOS.addAndGet(ns);
            noteSlow(ns, i.id + " at " + pos);
            AtomicLong[] cost = COST.computeIfAbsent(i.id, k -> new AtomicLong[] {new AtomicLong(), new AtomicLong(), new AtomicLong()});
            cost[0].incrementAndGet();
            cost[1].addAndGet(ns);
            cost[2].accumulateAndGet(ns, Math::max);
        }
        if (!s.isValid()) {
            return Made.NONE;
        }
        MADE.incrementAndGet();
        boolean shared = true;
        for (StructurePiece p : s.getPieces()) {
            shared &= p.getClass() == PoolElementStructurePiece.class;
        }
        boolean modded = i.modded || FeatureLock.moddedPieces(s);
        if (modded && !Features.structureLock()) {
            leftOut.put(i.id, "its pieces cannot be kept apart from real generation (missing hook)");
            return Made.UNKNOWN;
        }
        return new Made(new Start(i, s, shared, modded), false);
    }

    // ---------------------------------------------------------------- ground

    /** What the ground around structures needs: the density term of real generation and the heights it must cover. */
    record Ground(net.minecraft.world.level.levelgen.Beardifier beard, int lowest, int highest) {}

    /** Null if no structure changes the ground of this chunk (nearly all chunks). */
    @Nullable
    Ground ground(ChunkPos pos, List<Start> refs) {
        int lo = Integer.MAX_VALUE;
        int hi = Integer.MIN_VALUE;
        for (Start s : refs) {
            if (s.info.structure.terrainAdaptation() == TerrainAdjustment.NONE) {
                continue;
            }
            for (StructurePiece p : s.start.getPieces()) {
                if (p.isCloseToChunk(pos, 12)) {
                    int y = p.getBoundingBox().minY() + (p instanceof PoolElementStructurePiece pe ? pe.getGroundLevelDelta() : 0);
                    lo = Math.min(lo, y);
                    hi = Math.max(hi, y);
                }
            }
        }
        return hi == Integer.MIN_VALUE ? null
                : new Ground(net.minecraft.world.level.levelgen.Beardifier.forStructuresInChunk(manager(pos, refs), pos), lo, hi);
    }

    /** What structure code may ask about structures: only ours, in this chunk. Never the level. */
    StructureManager manager(ChunkPos pos, List<Start> refs) {
        return new View(level, pos, refs);
    }

    private static final class View extends StructureManager {
        private final ChunkPos pos;
        private final List<Start> refs;

        View(ServerLevel level, ChunkPos pos, List<Start> refs) {
            super(level, level.getServer().getWorldData().worldGenOptions(), null);
            this.pos = pos;
            this.refs = refs;
        }

        @Override
        public List<StructureStart> startsForStructure(ChunkPos at, Predicate<Structure> test) {
            return at.equals(pos) ? refs.stream().filter(s -> test.test(s.info.structure)).map(Start::start).toList() : List.of();
        }

        @Override
        public List<StructureStart> startsForStructure(SectionPos at, Structure structure) {
            return startsForStructure(at.chunk(), s -> s == structure);
        }

        @Override
        public boolean hasAnyStructureAt(BlockPos at) {
            return !startsForStructure(new ChunkPos(at), s -> true).isEmpty();
        }

        @Override
        public StructureManager forWorldGenRegion(net.minecraft.server.level.WorldGenRegion region) {
            return this;
        }
    }

    // ---------------------------------------------------------------- placing

    /**
     * StructureStart.placeInChunk into a preview. A structure whose code fails is taken back and left out from then on.
     * Mobs need the real level, which a preview does not give: a vanilla piece ends there (it makes its mobs last).
     */
    void place(Start s, FeatureRegion region, StructureManager manager, WorldgenRandom random, ChunkPos pos) {
        if (DISABLED.containsKey(s.info.id)) {
            return;
        }
        long t0 = System.nanoTime();
        int mark = region.mark();
        if (s.modded) {
            FeatureLock.lockStructuresAlone();
        }
        FeatureLock.enter();
        region.structures(true);
        try {
            if (s.shared) {
                placeInChunk(s, region, manager, random, pos);
            } else {
                // template and code-built pieces move themselves to the ground when they are placed
                synchronized (s.start) {
                    placeInChunk(s, region, manager, random, pos);
                }
            }
            region.settleShapes();
        } catch (Exception | LinkageError | StackOverflowError | AssertionError t) {
            region.rollback(mark);
            disable(s.info.id, "placed", t);
        } finally {
            region.structures(false);
            FeatureLock.exit();
            if (s.modded) {
                FeatureLock.unlockStructuresAlone();
            }
            PLACED.incrementAndGet();
            PLACED_NANOS.addAndGet(System.nanoTime() - t0);
        }
    }

    private void placeInChunk(Start s, FeatureRegion region, StructureManager manager, WorldgenRandom random, ChunkPos pos) {
        List<StructurePiece> pieces = s.start.getPieces();
        BoundingBox first = pieces.getFirst().getBoundingBox();
        BlockPos center = first.getCenter();
        BlockPos pivot = new BlockPos(center.getX(), first.minY(), center.getZ());
        for (StructurePiece p : pieces) {
            BoundingBox box = writable(pos);
            if (!p.getBoundingBox().intersects(box)) {
                continue;
            }
            try {
                p.postProcess(region, manager, gen, random, box, pos, pivot);
            } catch (FeatureRegion.NoLevel e) {
                if (!FeatureLock.isVanilla(p.getClass())) {
                    throw e;
                }
            }
        }
        s.info.structure.afterPlace(region, manager, gen, random, writable(pos), pos, new PiecesContainer(pieces));
    }

    /** ChunkGenerator.getWritableArea */
    private BoundingBox writable(ChunkPos pos) {
        return new BoundingBox(pos.getMinBlockX(), level.getMinBuildHeight() + 1, pos.getMinBlockZ(), pos.getMaxBlockX(),
                level.getMaxBuildHeight() - 1, pos.getMaxBlockZ());
    }

    // ---------------------------------------------------------------- bookkeeping

    private static void disable(String id, String what, Throwable t) {
        if (DISABLED.putIfAbsent(id, t.toString()) == null) {
            SkimView.LOGGER.warn("skimview: the structure {} cannot be {} for preview terrain and is left out of it from now on"
                    + " (real terrain is not affected)", id, what, t);
        }
    }

    private static void noteSlow(long ns, String what) {
        if (ns > slowestNanos) {
            synchronized (SLOWEST_LOCK) {
                if (ns > slowestNanos) {
                    slowestNanos = ns;
                    slowest = what;
                }
            }
        }
    }

    void clear() {
        starts.clear();
    }

    /** Another world may have other structures under the same names. */
    static void forgetDisabled() {
        DISABLED.clear();
    }

    static void resetStats() {
        MADE.set(0);
        MADE_NANOS.set(0);
        TRIED.set(0);
        MADE_WAY.set(0);
        PLACED.set(0);
        PLACED_NANOS.set(0);
        COST.clear();
        synchronized (SLOWEST_LOCK) {
            slowestNanos = 0;
            slowest = "-";
        }
    }

    /** The most expensive structures to find, since the last reset. */
    static String costs() {
        return COST.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[1].get(), a.getValue()[1].get())).limit(12)
                .map(e -> String.format("%s %.0f ms in %d tries (longest %.0f)", e.getKey(), e.getValue()[1].get() / 1e6, e.getValue()[0].get(),
                        e.getValue()[2].get() / 1e6)).collect(java.util.stream.Collectors.joining(", "));
    }

    static String statusLine() {
        long tried = TRIED.get();
        long placed = PLACED.get();
        return String.format("preview structures on: %d found in %d tries (avg %.1f ms, longest %.1f ms %s), placed into chunks %d times (avg %.2f ms),"
                        + " made way for real generation %d times, failed and left out %d%s", MADE.get(), tried, tried == 0 ? 0.0 : MADE_NANOS.get() / 1e6 / tried, slowestNanos / 1e6, slowest,
                placed, placed == 0 ? 0.0 : PLACED_NANOS.get() / 1e6 / placed, MADE_WAY.get(), DISABLED.size(), DISABLED.isEmpty() ? "" : " " + new TreeMap<>(DISABLED).keySet());
    }

    /** For the log and the structures command: what is shown and what is not, with the reason. */
    String summary() {
        long shown = sets.stream().flatMap(c -> c.entries.stream()).map(e -> e.structure().value()).distinct()
                .filter(s -> infos.get(s).visible).count();
        return shown + " structures of " + sets.size() + " sets, left out " + leftOut.size();
    }

    Map<String, String> leftOut() {
        Map<String, String> m = new TreeMap<>(leftOut);
        DISABLED.forEach((id, why) -> m.put(id, "failed: " + why));
        return m;
    }

    @Nullable
    Info info(Structure s) {
        return infos.get(s);
    }

    @Nullable
    static BlockEntityType<?> blockEntityType(BlockState state) {
        return BE_TYPES.computeIfAbsent(state.getBlock(), b -> {
            for (BlockEntityType<?> t : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
                if (t.isValid(state)) {
                    return Optional.of(t);
                }
            }
            return Optional.empty();
        }).orElse(null);
    }

    /** For the commands: every start in a rectangle of start chunks. Not on the server thread. */
    List<Start> startsIn(int x0, int z0, int x1, int z1) {
        List<Start> list = new ArrayList<>();
        for (int cx = x0; cx <= x1; cx++) {
            for (int cz = z0; cz <= z1; cz++) {
                Slot slot = slot(cx, cz);
                make(slot);
                for (Start s : slot.join()) {
                    if (s.info.visible) {
                        list.add(s);
                    }
                }
            }
        }
        return list;
    }
}
