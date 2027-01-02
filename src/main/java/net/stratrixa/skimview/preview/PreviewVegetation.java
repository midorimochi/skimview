package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.SnowAndFreezeFeature;
import net.minecraft.world.level.levelgen.feature.SpikeFeature;
import net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.PlacementModifierType;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.BuildPool;

/**
 * Trees and other surface features, and the structures of {@link PreviewStructures}, for the preview chunks of one
 * dimension, at the places real generation would put them: the same structures and features in the same order with the
 * same seeds as ChunkGenerator.applyBiomeDecoration. So trees see the houses that stand before them.
 *
 * <p>Features reach into the neighbour chunks, so a finished chunk is built from parts that are shared and cached:
 * the bare {@link Terrain} of a chunk, and the {@link Overlay} a chunk's features make (needs the terrain of the 3 x 3
 * chunks around it). Finished chunk = own terrain + the overlays of the 3 x 3 chunks. In flight this adds about one
 * overlay per chunk, and one or two rows of terrain on each side of the view.
 *
 * <p>Whoever needs a part first computes it on its own thread; a thread only waits for a part that another thread is
 * computing right now, never for something queued. Terrain waits for nothing, overlays only for terrain and finished
 * chunks only for both, so this cannot deadlock. The server thread waits for at most one terrain ({@link #buildQuick}).
 * Nobody waits for a structure: an overlay takes those that are known, and is dropped when another one turns up
 * ({@link #forgetOverlay}).
 */
final class PreviewVegetation {
    /**
     * Steps whose features are placed. The others are underground, are structures, or do not show (ores, springs): of those
     * only what belongs to the surface all the same ({@link #onSurface}), and the features of mods that reach it ({@link Deep}).
     */
    private static final Set<Integer> SHOWN = Set.of(
            GenerationStep.Decoration.RAW_GENERATION.ordinal(), GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal(),
            GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal(), GenerationStep.Decoration.VEGETAL_DECORATION.ordinal());
    private static final int ORES = GenerationStep.Decoration.UNDERGROUND_ORES.ordinal();
    /** Snow and ice, which are not placed as a feature ({@link PreviewBuilder#finish}), and what some packs add to it. */
    private static final int LAST = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
    private static final int STEPS = LAST + 1;
    private static final Plan NO_FEATURES = new Plan(new Entry[STEPS][0], new int[STEPS]);

    /**
     * BCLib (with BetterEnd) turns the seed of the decoration by one more bit for each structure and feature of a chunk in
     * turn, in all dimensions. Without that every tree would stand elsewhere. Seen by what its mixin adds to the class.
     */
    static final boolean SEED_TURNS = Arrays.stream(ChunkGenerator.class.getDeclaredMethods())
            .anyMatch(m -> m.getName().contains("bclib") && m.getName().endsWith("updateFeatureSeed"));

    /**
     * The Aether keeps its trees out of its dungeons with a placement filter that looks them up in the real level, and that
     * refuses every place if it is not given one. Known by its id, it is answered from our own structures; if there is no
     * such filter, nothing is different.
     */
    private static final ResourceLocation DUNGEON_FILTER = ResourceLocation.fromNamespaceAndPath("aether", "dungeon_blacklist_filter");
    private static final TagKey<Structure> DUNGEONS = TagKey.create(Registries.STRUCTURE, ResourceLocation.fromNamespaceAndPath("aether", "dungeons"));

    /** Features that failed in a preview, by id: not tried again in this game session (any dimension). */
    private static final Map<String, String> DISABLED = new ConcurrentHashMap<>();

    // statistics (any thread)
    static final AtomicLong QUICK = new AtomicLong();
    static final AtomicLong QUICK_MISSING = new AtomicLong();
    /** Terrain, overlay and merge: count and ns, for previewtest. */
    static final LongAdder[] COST = {new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()};
    /** ns per feature id while {@link #profile} is on. */
    static final Map<String, LongAdder> PROFILE = new ConcurrentHashMap<>();
    static volatile boolean profile;

    private final PreviewBuilder b;
    private final boolean waits;
    private final ChunkGenerator generator;
    private final List<FeatureSorter.StepFeatureData> steps;
    private final boolean readable;
    private final Function<Holder<Biome>, net.minecraft.world.level.biome.BiomeGenerationSettings> settings;
    private final Registry<PlacedFeature> placedFeatures;
    private final Set<Holder<Biome>> possibleBiomes;
    /** The type of {@link #DUNGEON_FILTER}. */
    @Nullable
    private final PlacementModifierType<?> dungeonFilter = BuiltInRegistries.PLACEMENT_MODIFIER_TYPE.get(DUNGEON_FILTER);
    private final List<Structure> dungeons;
    /** Structures of the registry by step; all 0 if the world has none. */
    private final int[] structuresIn = new int[STEPS];
    private final Map<Set<Holder<Biome>>, Plan> plans = new ConcurrentHashMap<>();
    /** Null until the first tree of that mod. Made under its lock. */
    @Nullable
    private volatile Optional<DynamicTrees> dynamicTrees;
    private final Parts<Terrain> terrains = new Parts<>();
    private final Parts<Overlay> overlays = new Parts<>();

    /**
     * A placed feature: its index in the step (part of the seed), whether any part of it is a mod's, and whether it is placed
     * because of its step or its placement.
     */
    private record Entry(PlacedFeature feature, String id, boolean modded, int index, boolean shown, Deep deep, int nth) {}

    /**
     * The features to place by step.
     *
     * @param before how many structures and features the game has gone through before each step ({@link #SEED_TURNS})
     */
    private record Plan(Entry[][] steps, int[] before) {}

    /**
     * Whether a mod's feature changes the surface though it is placed far below it (the snow on the Mars of Cosmonautics
     * Expansion does). Few do, and some are placed hundreds of times in the rock of each chunk, so each is tried out in the
     * first chunks that have it, and only those that reach the surface are placed down there.
     */
    private static final class Deep {
        static final int CHUNKS = 4;
        static final int PLACES = 8;
        final AtomicInteger tried = new AtomicInteger();
        volatile boolean reachesSurface;
    }

    /** By placed feature. */
    private final Map<PlacedFeature, Deep> deep = new ConcurrentHashMap<>();

    /** @param waits a test: structures that real generation is busy with are waited for, not put off */
    PreviewVegetation(PreviewBuilder b, boolean waits) {
        this.b = b;
        this.waits = waits;
        this.generator = b.level.getChunkSource().getGenerator();
        List<FeatureSorter.StepFeatureData> list = List.of();
        boolean ok = false;
        try {
            list = generator.featuresPerStep.get();
            ok = true;
        } catch (Throwable t) {
            if (b.structures == null) {
                throw t;
            }
            Previews.logOnce("reading the features of " + b.level.dimension().location() + " failed; previews there have no trees", t);
        }
        this.steps = list;
        this.readable = ok;
        this.settings = generator.generationSettingsGetter;
        this.placedFeatures = b.level.registryAccess().registryOrThrow(Registries.PLACED_FEATURE);
        this.possibleBiomes = Set.copyOf(generator.getBiomeSource().possibleBiomes());
        this.dungeons = dungeonFilter == null ? List.of() : b.level.registryAccess().registryOrThrow(Registries.STRUCTURE).getTag(DUNGEONS)
                .map(t -> t.stream().map(Holder::value).toList()).orElse(List.of());
        if (b.level.getServer().getWorldData().worldGenOptions().generateStructures()) {
            for (Structure s : b.level.registryAccess().registryOrThrow(Registries.STRUCTURE)) {
                structuresIn[s.step().ordinal()]++;
            }
        }
        FeatureLock.use();
    }

    // ---------------------------------------------------------------- shared parts

    private static final class Part<T> extends CompletableFuture<T> {
        final AtomicBoolean taken = new AtomicBoolean();
        /** The thread that computes it. */
        @Nullable
        volatile Thread maker;

        /**
         * Waits for the thread that has it. A worker of low priority (it builds something that is only looked at) goes on at
         * normal priority for one that is not: the server thread, or a worker on the ground next to a player. The pool sets
         * the priority again for its next job.
         */
        T await() {
            Thread t = maker;
            if (!isDone() && t != null && t.getPriority() < Thread.NORM_PRIORITY && Thread.currentThread().getPriority() >= Thread.NORM_PRIORITY) {
                t.setPriority(Thread.NORM_PRIORITY);
            }
            if (isDone()) {
                return join();
            }
            int c = Cost.start(Cost.Part.WAIT);
            try {
                return BuildPool.await(this);
            } finally {
                Cost.end(c);
            }
        }
    }

    /** An LRU of parts, finished or being computed. */
    private static final class Parts<T> {
        private final Long2ObjectLinkedOpenHashMap<Part<T>> map = new Long2ObjectLinkedOpenHashMap<>();

        synchronized Part<T> get(long key) {
            Part<T> p = map.getAndMoveToLast(key);
            if (p == null) {
                p = new Part<>();
                map.putAndMoveToLast(key, p);
                // a build uses up to 25 terrains; dropping one in use only means it may be computed again
                int cap = Math.max(256, Config.PREVIEW_CACHE_CHUNKS.get());
                while (map.size() > cap) {
                    map.removeFirst();
                }
            }
            return p;
        }

        /** The part if it is finished, without changing anything. */
        @Nullable
        synchronized T finished(long key) {
            Part<T> p = map.get(key);
            return p != null && p.isDone() && !p.isCompletedExceptionally() ? p.join() : null;
        }

        synchronized void forget(long key, Part<T> p) {
            if (map.get(key) == p) {
                map.remove(key);
            }
        }

        synchronized void forget(long key) {
            map.remove(key);
        }

        synchronized void clear() {
            map.clear();
        }

        synchronized int size() {
            return map.size();
        }

        /** Computes the part on this thread unless another thread has it. */
        void computeIfFree(long key, Part<T> p, Function<ChunkPos, T> make) {
            if (!p.isDone() && p.taken.compareAndSet(false, true)) {
                p.maker = Thread.currentThread();
                try {
                    p.complete(make.apply(new ChunkPos(key)));
                } catch (Throwable t) {
                    forget(key, p);
                    p.completeExceptionally(t);
                    throw t;
                }
            }
        }
    }

    /** The parts of the 3 x 3 chunks around (cx, cz): first computes those no thread has, then waits for the others. */
    private static <T> List<T> around(Parts<T> parts, int cx, int cz, Function<ChunkPos, T> make) {
        List<Part<T>> list = new ArrayList<>(9);
        for (int i = 0; i < 9; i++) {
            list.add(parts.get(ChunkPos.asLong(cx + i % 3 - 1, cz + i / 3 - 1)));
        }
        for (int i = 0; i < 9; i++) {
            parts.computeIfFree(ChunkPos.asLong(cx + i % 3 - 1, cz + i / 3 - 1), list.get(i), make);
        }
        List<T> out = new ArrayList<>(9);
        for (Part<T> p : list) {
            out.add(p.await());
        }
        return out;
    }

    void clear() {
        terrains.clear();
        overlays.clear();
    }

    /** The ground of a chunk if it is there. */
    @Nullable
    Terrain knownTerrain(long key) {
        return terrains.finished(key);
    }

    /** Another structure turned up in the chunk: whoever needs its overlay from now on makes a new one. */
    void forgetOverlay(long key) {
        overlays.forget(key);
        if (b.twilightForest != null) {
            Terrain t = terrains.finished(key);
            if (t == null || t.altered || b.twilightForest.shapes(b.structures.touching(new ChunkPos(key)))) {
                terrains.forget(key);
            }
        }
    }

    // ---------------------------------------------------------------- build

    /** Features are placed (else only structures). */
    private boolean features() {
        return readable && Config.PREVIEW_VEGETATION.get();
    }

    /** The finished preview chunk, computing the missing parts on this thread. */
    PreviewChunk build(ChunkPos pos) {
        long t0 = System.nanoTime();
        List<Overlay> around = around(overlays, pos.x, pos.z, this::overlay);
        Terrain[] terrain = new Terrain[9];
        for (int i = 0; i < 9; i++) {
            // the overlays needed them, so they are there unless the cache is too small
            terrain[i] = i == 4 ? terrain(pos) : terrains.finished(ChunkPos.asLong(pos.x + i % 3 - 1, pos.z + i / 3 - 1));
        }
        return merge(pos, terrain[4], around, new PreviewLight.Around(terrain, around), t0);
    }

    /**
     * For the server thread, which must not compute 9 overlays or wait for them: own terrain (computed here or waited for,
     * if a worker is at it) plus the overlays that are finished. Trees of the others are missing. No light: the client
     * never gets this one.
     */
    PreviewChunk buildQuick(ChunkPos pos) {
        long t0 = System.nanoTime();
        List<Overlay> around = new ArrayList<>(9);
        int missing = 0;
        for (int i = 0; i < 9; i++) {
            Overlay o = overlays.finished(ChunkPos.asLong(pos.x + i % 3 - 1, pos.z + i / 3 - 1));
            missing += o == null ? 1 : 0;
            around.add(o == null ? Overlay.EMPTY : o);
        }
        QUICK.incrementAndGet();
        if (missing > 0) {
            QUICK_MISSING.incrementAndGet();
        }
        return merge(pos, terrain(pos), around, null, t0);
    }

    private Terrain terrain(ChunkPos pos) {
        long key = pos.toLong();
        Part<Terrain> p = terrains.get(key);
        terrains.computeIfFree(key, p, this::makeTerrain);
        return p.await();
    }

    private Terrain makeTerrain(ChunkPos pos) {
        long t0 = System.nanoTime();
        int c = Cost.start(Cost.Part.TERRAIN_REST);
        Terrain t = b.terrain(pos, PreviewBuilder.Mode.PREVIEW, true);
        Cost.end(c);
        COST[0].increment();
        COST[1].add(System.nanoTime() - t0);
        return t;
    }

    private PreviewChunk merge(ChunkPos pos, Terrain t, List<Overlay> around, @Nullable PreviewLight.Around lit, long t0) {
        long m0 = System.nanoTime();
        int c = Cost.start(Cost.Part.MERGE);
        LevelChunkSection[] sections = t.sections.clone();
        boolean[] owned = new boolean[sections.length];
        List<PreviewBuilder.BlockEntityAt> blockEntities = new ArrayList<>();
        // own features first, then the neighbours'
        for (int n = 0; n < 9; n++) {
            int i = n == 0 ? 4 : n <= 4 ? n - 1 : n;
            // the chunk's place as seen from neighbour i
            Overlay.Part part = around.get(i).parts()[8 - i];
            if (part == null) {
                continue;
            }
            for (int k = 0; k < part.size(); k++) {
                int at = part.pos(k);
                BlockState state = part.state(k);
                int x = Overlay.x(at);
                int y = Overlay.y(at);
                int z = Overlay.z(at);
                int si = y >> 4;
                BlockState now = sections[si].getBlockState(x, y & 15, z);
                BlockState bare = t.sections[si].getBlockState(x, y & 15, z);
                if (now != bare && Overlay.rank(state) <= Overlay.rank(now)) {
                    continue;
                }
                if (!owned[si]) {
                    owned[si] = true;
                    sections[si] = PreviewBuilder.copySection(sections[si]);
                }
                sections[si].setBlockState(x, y & 15, z, state, false);
                if (state.hasBlockEntity()) {
                    BlockEntityType<?> type = PreviewStructures.blockEntityType(state);
                    if (type != null) {
                        blockEntities.add(new PreviewBuilder.BlockEntityAt(pos.getMinBlockX() + x, b.levelMinY + y, pos.getMinBlockZ() + z, type));
                    }
                }
            }
        }
        // a later write may have replaced a block entity's block (or the block at a position was written twice)
        if (!blockEntities.isEmpty()) {
            Set<BlockPos> seen = new HashSet<>();
            blockEntities.removeIf(be -> {
                int y = be.y() - b.levelMinY;
                BlockState s = sections[y >> 4].getBlockState(be.x() & 15, y & 15, be.z() & 15);
                return !s.hasBlockEntity() || !be.type().isValid(s) || !seen.add(new BlockPos(be.x(), be.y(), be.z()));
            });
        }
        PreviewChunk done = b.finish(pos, t, sections, owned, blockEntities, lit != null, lit, t0);
        Cost.end(c);
        COST[4].increment();
        COST[5].add(System.nanoTime() - m0);
        return done;
    }

    // ---------------------------------------------------------------- features

    /** What the structures and features of one chunk place into the 3 x 3 chunks around it. */
    private Overlay overlay(ChunkPos pos) {
        Terrain[] around = around(terrains, pos.x, pos.z, this::makeTerrain).toArray(new Terrain[0]);
        long t0 = System.nanoTime();
        Overlay o;
        try {
            int c = Cost.start(Cost.Part.FEATURES);
            o = decorate(pos, around);
            Cost.end(c);
        } catch (Throwable t) {
            Previews.logOnce("placing the structures and vegetation of a preview chunk failed", t);
            o = Overlay.EMPTY;
        }
        COST[2].increment();
        COST[3].add(System.nanoTime() - t0);
        return o;
    }

    private Overlay decorate(ChunkPos pos, Terrain[] around) {
        List<PreviewStructures.Start> starts = b.structures == null ? List.of() : b.structures.touching(pos);
        boolean features = features();
        if (!features && starts.isEmpty()) {
            return Overlay.EMPTY;
        }
        Plan plan = features || SEED_TURNS && readable ? plan(around) : NO_FEATURES;
        FeatureRegion region = new FeatureRegion(b, pos, around);
        if (!starts.isEmpty() && GroundShape.apply(pos, starts, b.structures.manager(pos, starts), region)) {
            region.groundDone();
        }
        BlockPos origin = new BlockPos(pos.getMinBlockX(), b.levelMinY, pos.getMinBlockZ());
        WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(RandomSupport.generateUniqueSeed()));
        long seed = random.setDecorationSeed(b.level.getSeed(), origin.getX(), origin.getZ());
        // below the computed slice the terrain is only filler: nothing placed there can be seen
        int lowest = around[4].computedMinY;
        boolean timed = profile;
        int next = 0;
        for (int s = 0; s < STEPS; s++) {
            // in each step the structures come before the features
            next = structures(pos, starts, next, s, region, random, seed, lowest, plan.before[s]);
            for (Entry e : plan.steps[s]) {
                if (!features || !DISABLED.isEmpty() && DISABLED.containsKey(e.id)) {
                    continue;
                }
                boolean shown = e.shown;
                if (!shown && !e.deep.reachesSurface && e.deep.tried.get() >= Deep.CHUNKS) {
                    continue;
                }
                random.setFeatureSeed(turned(seed, e.nth), e.index, s);
                int mark = region.mark();
                long f0 = timed ? System.nanoTime() : 0;
                if (e.modded) {
                    int c = Cost.start(Cost.Part.FEATURE_LOCK);
                    FeatureLock.LOCK.writeLock().lock();
                    Cost.end(c);
                }
                FeatureLock.enter();
                try {
                    boolean anywhere = e.deep != null && reachesSurface(e, region, origin, lowest);
                    if (shown || anywhere) {
                        place(e.feature, region, random, origin, lowest, anywhere, pos, starts);
                        if (e.modded && DynamicTrees.is(e.feature.feature().value().feature())) {
                            dynamicTrees(e).ifPresent(d -> d.used(pos));
                        }
                    }
                } catch (Exception | LinkageError | StackOverflowError | AssertionError t) {
                    // a vanilla feature that makes a mob or the like does that last (the obsidian pillars of the End): what stands, stays
                    if (e.modded || !(t instanceof FeatureRegion.NoLevel)) {
                        region.rollback(mark);
                        disable(e.id, t);
                    }
                } finally {
                    FeatureLock.exit();
                    if (e.modded) {
                        FeatureLock.LOCK.writeLock().unlock();
                    }
                }
                if (timed) {
                    PROFILE.computeIfAbsent(e.id, k -> new LongAdder()).add(System.nanoTime() - f0);
                }
            }
        }
        return region.overlay();
    }

    /** Places the starts from number {@code next} on whose step is not after {@code step}. @return the first one left */
    private int structures(ChunkPos pos, List<PreviewStructures.Start> starts, int next, int step, FeatureRegion region, WorldgenRandom random,
                           long seed, int lowest, int before) {
        PreviewStructures.Info last = null;
        while (next < starts.size() && starts.get(next).info().step() <= step) {
            PreviewStructures.Start s = starts.get(next++);
            if (s.info() != last) {
                last = s.info();
                random.setFeatureSeed(turned(seed, before + last.index()), last.index(), last.step());
            }
            b.structures.place(s, region, b.structures.manager(pos, starts), random, pos, lowest, waits);
        }
        return next;
    }

    /** Empty if there is nothing to look after. */
    private Optional<DynamicTrees> dynamicTrees(Entry e) {
        Optional<DynamicTrees> d = dynamicTrees;
        if (d == null) {
            d = Optional.ofNullable(DynamicTrees.create(b.level, e.feature.feature().value().feature()));
            dynamicTrees = d;
        }
        return d;
    }

    void savedChunkRead(ChunkPos pos) {
        Optional<DynamicTrees> d = dynamicTrees;
        if (d != null) {
            d.ifPresent(t -> t.neighbourRead(pos));
        }
    }

    private static long turned(long seed, int nth) {
        return SEED_TURNS ? Long.rotateRight(seed, nth) : seed;
    }

    private Plan plan(Terrain[] around) {
        Set<Holder<Biome>> biomes = new HashSet<>();
        for (Terrain t : around) {
            biomes.addAll(t.biomes);
        }
        Plan plan = plans.get(biomes);
        if (plan == null) {
            plan = plan(biomes);
            if (plans.size() < 4096) {
                plans.put(Set.copyOf(biomes), plan);
            }
        }
        return plan;
    }

    /**
     * PlacedFeature.placeWithBiomeCheck, leaving out positions in the filler below {@code lowest} (the lowest computed
     * Y). A position that is still at the origin's height was not given a height: such a feature finds its own. The order of
     * the random numbers is that of the game's stream: each position goes through all modifiers before the next one is made.
     *
     * @param anywhere leave out nothing ({@link Deep})
     */
    private void place(PlacedFeature feature, FeatureRegion region, WorldgenRandom random, BlockPos origin, int lowest,
                       boolean anywhere, ChunkPos pos, List<PreviewStructures.Start> starts) {
        PlacementContext context = new PlacementContext(region, generator, Optional.of(feature));
        ConfiguredFeature<?, ?> configured = feature.feature().value();
        Consumer<BlockPos> next = p -> {
            if (anywhere || p.getY() > lowest || p.getY() == origin.getY()) {
                configured.place(region, generator, random, p);
            } else if (p.getY() == lowest) {
                // on top of the filler (a sea floor that was not computed): placed only for the random numbers it uses
                int mark = region.mark();
                configured.place(region, generator, random, p);
                region.rollback(mark);
            }
        };
        List<PlacementModifier> modifiers = feature.placement();
        for (int i = modifiers.size() - 1; i >= 0; i--) {
            PlacementModifier m = modifiers.get(i);
            Consumer<BlockPos> after = next;
            if (dungeonFilter != null && m.type() == dungeonFilter) {
                next = p -> {
                    if (!inDungeon(p, pos, starts)) {
                        after.accept(p);
                    }
                };
                continue;
            }
            next = p -> {
                Stream<BlockPos> positions = m.getPositions(context, random, p);
                if (positions != null) { // as flatMap
                    positions.forEach(after);
                }
            };
        }
        next.accept(origin);
    }

    /** Under the lock of the feature. Tries it out if that is not done yet. */
    private boolean reachesSurface(Entry e, FeatureRegion region, BlockPos origin, int lowest) {
        Deep d = e.deep;
        // a cluster just under the ground does not count
        int room = lowest - origin.getY() - 24;
        if (d.reachesSurface || room < 8 || d.tried.get() >= Deep.CHUNKS || d.tried.getAndIncrement() >= Deep.CHUNKS) {
            return d.reachesSurface;
        }
        ConfiguredFeature<?, ?> configured = e.feature.feature().value();
        RandomSource r = RandomSource.create(origin.asLong());
        for (int n = 0; n < Deep.PLACES && !d.reachesSurface; n++) {
            int mark = region.mark();
            try {
                configured.place(region, generator, r, origin.offset(r.nextInt(16), 1 + r.nextInt(room), r.nextInt(16)));
                d.reachesSurface = region.wroteAbove(mark, lowest);
            } catch (RuntimeException | LinkageError t) {
                // then it says so again where it belongs, or it only fails down there
                break;
            } finally {
                region.rollback(mark);
            }
        }
        if (d.reachesSurface) {
            SkimView.LOGGER.info("skimview: the feature {} changes the surface from far below", e.id);
        }
        return d.reachesSurface;
    }

    private boolean inDungeon(BlockPos at, ChunkPos pos, List<PreviewStructures.Start> starts) {
        if (starts.isEmpty()) {
            return false;
        }
        StructureManager known = b.structures.manager(pos, starts);
        for (Structure s : dungeons) {
            if (known.getStructureAt(at, s).isValid()) {
                return true;
            }
        }
        return false;
    }

    private static void disable(String id, Throwable t) {
        if (DISABLED.putIfAbsent(id, t.toString()) == null) {
            SkimView.LOGGER.warn("skimview: the feature {} cannot be placed in preview terrain and is left out of it from now on"
                    + " (real terrain is not affected)", id, t);
        }
    }

    /** The features of the steps for a set of biomes, in the order and with the indices of applyBiomeDecoration. */
    private Plan plan(Set<Holder<Biome>> biomes) {
        Entry[][] plan = new Entry[STEPS][];
        int[] before = new int[STEPS];
        int nth = 0;
        for (int step = 0; step < STEPS; step++) {
            before[step] = nth;
            nth += structuresIn[step];
            TreeSet<Integer> indices = new TreeSet<>();
            if (step < steps.size()) {
                for (Holder<Biome> h : biomes) {
                    if (!possibleBiomes.contains(h)) {
                        continue;
                    }
                    List<HolderSet<PlacedFeature>> list = settings.apply(h).features();
                    if (step < list.size()) {
                        for (Holder<PlacedFeature> f : list.get(step)) {
                            indices.add(steps.get(step).indexMapping().applyAsInt(f.value()));
                        }
                    }
                }
            }
            List<Entry> out = new ArrayList<>();
            for (int index : indices) {
                Entry e = entry(steps.get(step).features().get(index), index, step, nth++);
                if (e.shown || e.deep != null && step != LAST) {
                    out.add(e);
                }
            }
            plan[step] = out.toArray(new Entry[0]);
        }
        return new Plan(plan, before);
    }

    /**
     * Whether a feature of a step that is not shown is on the surface. Packs use the steps for the order only: the trees of a
     * savanna of Terralith are in the one of springs. A place that is taken from a height map or from the top of a layer is
     * the surface; of islands, all but the ores is. The last step counts for islands only: elsewhere it is about the snow. There
     * it has the pillars of the End in some packs, and much that goes through whole chunks to change a few blocks, which is left out.
     */
    private boolean onSurface(PlacedFeature f, int step) {
        if (f.feature().value().feature() instanceof SnowAndFreezeFeature) {
            return false;
        }
        boolean top = f.placement().stream().anyMatch(m -> m instanceof HeightmapPlacement || m instanceof CountOnEveryLayerPlacement);
        if (step == LAST) {
            return b.islands() && (top || f.feature().value().feature() instanceof SpikeFeature);
        }
        return top || step != ORES && b.islands();
    }

    private Entry entry(PlacedFeature f, int index, int step, int nth) {
        String id = placedFeatures.getResourceKey(f).map(k -> k.location().toString()).orElseGet(f::toString);
        boolean modded;
        try {
            modded = f.getFeatures().anyMatch(c -> !FeatureLock.isVanilla(c.feature()));
        } catch (RuntimeException e) {
            modded = true;
        }
        boolean own = !FeatureLock.isVanilla(f.feature().value().feature());
        return new Entry(f, id, modded, index, SHOWN.contains(step) || onSurface(f, step), own ? deep.computeIfAbsent(f, k -> new Deep()) : null, nth);
    }

    // ---------------------------------------------------------------- statistics

    static void resetCost() {
        Arrays.stream(COST).forEach(LongAdder::reset);
        PROFILE.clear();
    }

    /** Another world may have other features under the same names. */
    static void forgetDisabled() {
        DISABLED.clear();
    }

    static List<String> disabled() {
        List<String> l = new ArrayList<>(DISABLED.keySet());
        l.sort(null);
        return l;
    }

    String cacheSizes() {
        return terrains.size() + "/" + overlays.size();
    }
}
