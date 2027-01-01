package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import java.util.stream.Stream;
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
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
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
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.EndCityStructure;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.structures.OceanMonumentStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.stratrixa.skimview.Features;
import net.stratrixa.skimview.SkimView;

/**
 * The structures of one dimension for its preview terrain, as real generation would make them: the same structure sets,
 * the same pick among the entries of a set and the same {@link Structure#generate} arguments (ChunkGenerator.createStructures),
 * cached per start chunk. {@link PreviewVegetation} places them with the features, step by step; {@link PreviewBuilder}
 * shapes the ground around those that adapt the terrain.
 *
 * <p>The starts are our own: nothing here is read from or given to real chunks. They are laid out by a thread of their own
 * ({@link StructureFinder}); previews take those that are known and wait for none. When a start turns out to reach into
 * chunks, those are made again with it.
  */
public final class PreviewStructures {
    /** Held around EndCityPieces.startHouseTower (see EndCityPiecesMixin). */
    public static final Object END_CITY_LOCK = new Object();
    /** How often the layout of one structure is given up because real generation waits for it. */
    private static final int MAKE_WAY = 12;
    private static final long MAKE_WAY_NANOS = 20_000_000L;
    /** Steps that nobody sees from above: structures of these steps are left out (and strongholds, whose step is the surface). */
    private static final Set<GenerationStep.Decoration> HIDDEN_STEPS = java.util.EnumSet.of(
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
    /** Structures not placed at once because real generation held the lock. */
    static final AtomicLong PUT_OFF = new AtomicLong();
    static final AtomicLong PLACED = new AtomicLong();
    /** Layouts made again because placing had used up the last one ({@link Placed}). */
    static final AtomicLong LAID_AGAIN = new AtomicLong();
    static final AtomicLong LAID_AGAIN_NANOS = new AtomicLong();
    static final AtomicLong PLACED_NANOS = new AtomicLong();
    /** Per structure id: tries, ns, longest ns. */
    private static final Map<String, AtomicLong[]> COST = new ConcurrentHashMap<>();
    private static final Object SLOWEST_LOCK = new Object();
    private static long slowestNanos;
    private static String slowest = "-";

    /** What is known about one structure of the registry. {@code index} is its place among those of its step (part of the seed). */
    record Info(Structure structure, String id, int step, int index, boolean modded, boolean visible) {}

    private record Candidates(String id, StructurePlacement placement, List<StructureSet.StructureSelectionEntry> entries) {}

    /**
     * A start of ours. {@code shared}: its pieces do not change while they are placed, so several threads may place it.
     *
     * @param placed what was placed of it; null for vanilla's
     */
    record Start(Info info, StructureStart start, boolean shared, boolean modded, @Nullable Placed placed) {}

    /**
     * A mod's pieces may use themselves up: they forget each block they have placed, and a chunk that is made again would lack
     * them. Such a structure is laid out anew for that, once for all of its chunks. Guarded by the lock that a modded structure
     * is placed under.
     */
    private static final class Placed {
        /** The start to place from. */
        StructureStart now;
        /** The chunks in which {@link #now} changed blocks. */
        final LongOpenHashSet chunks = new LongOpenHashSet(4);

        Placed(StructureStart start) {
            now = start;
        }
    }

    /** Structures of which a second placement gave nothing where the first gave something, by id. */
    private static final Set<String> USED_UP = ConcurrentHashMap.newKeySet();

    /** The starts of one start chunk: done, being made by the thread that took it, or not taken yet. */
    static final class Slot extends CompletableFuture<List<Start>> {
        final ChunkPos pos;
        private final List<Candidates> here;
        private final AtomicBoolean taken = new AtomicBoolean();

        Slot(ChunkPos pos, List<Candidates> here) {
            this.pos = pos;
            this.here = here;
        }

        /** A thread is making it. */
        boolean busy() {
            return taken.get();
        }
    }

    private final ServerLevel level;
    private final NoiseBasedChunkGenerator gen;
    private final ChunkGeneratorStructureState state;
    private final RandomState random;
    private PreviewTemplates templates;
    private final RegistryAccess access;
    private final LevelHeightAccessor height;
    private final Map<Structure, Info> infos;
    private final List<Candidates> sets;
    /** Why a structure of this dimension is not shown, by id. */
    private final Map<String, String> leftOut;
    /** Start chunks that may hold something (where a set of {@link #sets} is placed). */
    private final ConcurrentHashMap<Long, Slot> starts = new ConcurrentHashMap<>();
    /** The visible starts that reach into a chunk, in the order they are placed. */
    private final ConcurrentHashMap<Long, List<Start>> touching = new ConcurrentHashMap<>();
    private final StructureFinder finder;
    /** Told which chunks look different now. */
    @Nullable
    private volatile Consumer<long[]> onFound;
    /** The bare ground of a chunk if it is known. */
    @Nullable
    private volatile LongFunction<Terrain> ground;

    private PreviewStructures(ServerLevel level, NoiseBasedChunkGenerator gen, Map<Structure, Info> infos, List<Candidates> sets,
                              Map<String, String> leftOut) {
        this.level = level;
        this.gen = gen;
        this.state = level.getChunkSource().getGeneratorState();
        this.random = level.getChunkSource().randomState();
        this.access = level.registryAccess();
        this.height = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        this.infos = infos;
        this.sets = sets;
        this.leftOut = leftOut;
        this.finder = new StructureFinder(this, level.dimension().location().getPath());
        FeatureLock.useForStructures();
    }

    /** Begins to look for structures. Server thread. */
    void start(Consumer<long[]> onFound, LongFunction<Terrain> ground) {
        this.onFound = onFound;
        this.ground = ground;
        finder.start();
    }

    /** The world stops. Waits for a layout that is going on. */
    void close() {
        finder.end();
        starts.clear();
        touching.clear();
    }

    StructureFinder finder() {
        return finder;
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

    private static final Comparator<Start> ORDER = Comparator.comparingInt((Start s) -> s.info.step).thenComparingInt(s -> s.info.index)
            .thenComparingLong(s -> s.start.getChunkPos().toLong());

    /** The known starts that reach into the chunk, in the order they are placed (as ChunkGenerator.createReferences finds them). */
    List<Start> touching(ChunkPos pos) {
        return touching.getOrDefault(pos.toLong(), List.of());
    }

    /** The slot of a start chunk; null if no structure is placed there. */
    @Nullable
    Slot slot(int cx, int cz) {
        Long key = ChunkPos.asLong(cx, cz);
        Slot s = starts.get(key);
        if (s != null) {
            return s;
        }
        List<Candidates> here = null;
        for (Candidates c : sets) {
            if (c.placement.isStructureChunk(state, cx, cz)) {
                here = here == null ? new ArrayList<>(2) : here;
                here.add(c);
            }
        }
        if (here == null) {
            return null;
        }
        Slot mine = new Slot(new ChunkPos(cx, cz), here);
        s = starts.putIfAbsent(key, mine);
        return s != null ? s : mine;
    }

    /** Forgets a start chunk far from every player. */
    void drop(Slot slot) {
        starts.remove(slot.pos.toLong(), slot);
        if (slot.isDone()) {
            for (Start s : slot.join()) {
                for (long chunk : chunks(s)) {
                    touching.computeIfPresent(chunk, (k, list) -> {
                        List<Start> left = list.stream().filter(x -> x != s).toList();
                        return left.isEmpty() ? null : left;
                    });
                }
            }
        }
    }

    /** Makes the starts of a slot on this thread, unless another thread has it. */
    void make(Slot slot) {
        if (slot.isDone() || !slot.taken.compareAndSet(false, true)) {
            return;
        }
        List<Start> made = new ArrayList<>(1);
        int c0 = Cost.start(Cost.Part.LAYOUT);
        try {
            Set<Holder<Biome>> biomes = biomesAround(slot.pos);
            for (Candidates c : slot.here) {
                if (c.entries.stream().anyMatch(e -> made.stream().anyMatch(m -> m.info.structure == e.structure().value()))) {
                    continue; // as createStructures: another set already put one of them here
                }
                Start start = pick(c, slot.pos, biomes);
                if (start != null) {
                    made.add(start);
                }
            }
            made.removeIf(s -> !s.info.visible);
            if (!made.isEmpty() && !finder.ending()) {
                LongOpenHashSet all = new LongOpenHashSet();
                for (Start s : made) {
                    for (long chunk : chunks(s)) {
                        all.add(chunk);
                        touching.merge(chunk, List.of(s), (a, b) -> Stream.concat(a.stream(), b.stream()).sorted(ORDER).toList());
                    }
                }
                showAgain(all.toLongArray());
            }
        } catch (Throwable t) {
            Previews.logOnce("finding the preview structures of a chunk failed", t);
        } finally {
            Cost.end(c0);
            slot.complete(List.copyOf(made));
        }
    }

    /** Previews of these chunks made so far lack a structure. */
    void showAgain(long[] chunks) {
        Consumer<long[]> to = onFound;
        if (to != null) {
            to.accept(chunks);
        }
    }

    /** The chunks in which the start places blocks or changes the ground. */
    private static long[] chunks(Start s) {
        LongOpenHashSet set = new LongOpenHashSet();
        int around = GroundShape.applies(s) ? GroundShape.REACH : 0;
        for (StructurePiece p : s.start.getPieces()) {
            BoundingBox b = p.getBoundingBox();
            for (int x = b.minX() - around >> 4; x <= b.maxX() + around >> 4; x++) {
                for (int z = b.minZ() - around >> 4; z <= b.maxZ() + around >> 4; z++) {
                    set.add(ChunkPos.asLong(x, z));
                }
            }
        }
        return set.toLongArray();
    }

    /**
     * The surface biomes at and around a start chunk. Real generation makes a structure up to its first piece and then asks
     * for the biome there; one whose biomes are nowhere near need not be tried. (High up in the air the biome is that of the
     * surface: caves have theirs below the ground.)
     */
    private Set<Holder<Biome>> biomesAround(ChunkPos pos) {
        Set<Holder<Biome>> set = new HashSet<>();
        int y = QuartPos.fromBlock(Math.min(height.getMaxBuildHeight() - 1, gen.getSeaLevel() + 192));
        for (int n = 0; n < 9; n++) {
            set.add(gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(pos.getBlockX(8) + 24 * (n % 3 - 1)), y,
                    QuartPos.fromBlock(pos.getBlockZ(8) + 24 * (n / 3 - 1)), random.sampler()));
        }
        return set;
    }

    /**
     * For the layout of a structure: the height that NoiseBasedChunkGenerator.getBaseHeight would compute from a new
     * NoiseChunk each time, taken from the ground of the preview where that is there already.
     *
     * @return Integer.MIN_VALUE if it is not known
     */
    public static int knownHeight(int x, int z, Heightmap.Types type) {
        if (!(Thread.currentThread() instanceof StructureFinder f)) {
            return Integer.MIN_VALUE;
        }
        LongFunction<Terrain> known = f.structures().ground;
        Terrain t = known == null ? null : known.apply(ChunkPos.asLong(x >> 4, z >> 4));
        if (t == null || t.heights == null || t.altered) {
            return Integer.MIN_VALUE;
        }
        int y = t.heights[Terrain.kind(type)][(x & 15) + (z & 15) * 16];
        // the filler below the computed ground is not real
        return y > t.computedMinY ? y : Integer.MIN_VALUE;
    }

    /** The pick of ChunkGenerator.createStructures: by weight, and the next one if a structure does not fit there. */
    @Nullable
    private Start pick(Candidates c, ChunkPos pos, Set<Holder<Biome>> biomes) {
        if (c.entries.size() == 1) {
            return generate(infos.get(c.entries.getFirst().structure().value()), pos, biomes).start;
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
            Made m = generate(infos.get(e.structure().value()), pos, biomes);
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

    private Made generate(Info i, ChunkPos pos, Set<Holder<Biome>> biomes) {
        if (DISABLED.containsKey(i.id)) {
            return Made.UNKNOWN;
        }
        // one that may stand in a cave biome (a ruined portal deep down) has to be tried: if it is there, no other of its set is
        if (biomes.stream().noneMatch(i.structure.biomes()::contains)
                && i.structure.biomes().stream().noneMatch(b -> b.is(net.neoforged.neoforge.common.Tags.Biomes.IS_UNDERGROUND))) {
            return Made.NONE;
        }
        if (i.structure.getClass() == OceanMonumentStructure.class && !seaAt(pos)) {
            return Made.NONE;
        }
        for (int way = 0; way < MAKE_WAY; way++) {
            try {
                return layout(i, pos, new FeatureLock.LayoutHeight(height, finder::ending));
            } catch (FeatureLock.MakeWay e) {
                if (finder.ending()) {
                    return Made.UNKNOWN;
                }
                MADE_WAY.incrementAndGet();
                // real generation often comes back for the next chunk: a little later each time
                java.util.concurrent.locks.LockSupport.parkNanos((way + 1) * MAKE_WAY_NANOS);
            }
        }
        return layout(i, pos, height);
    }

    private static boolean gaveUp(LevelHeightAccessor height) {
        return height instanceof FeatureLock.LayoutHeight h && h.gaveUp;
    }

    private synchronized StructureTemplateManager templates() {
        ResourceManager now = level.getServer().getResourceManager();
        if (templates == null || !templates.isFrom(now)) {
            templates = PreviewTemplates.create(level.getServer(), now);
        }
        return templates;
    }

    private Made layout(Info i, ChunkPos pos, LevelHeightAccessor height) {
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
            if (!i.visible) {
                // only part of the pick among the structures of its set: all of its pieces are not needed
                boolean there = i.structure.findValidGenerationPoint(new Structure.GenerationContext(access, gen, gen.getBiomeSource(), random, templates(),
                        state.getLevelSeed(), pos, height, i.structure.biomes()::contains)).isPresent();
                if (gaveUp(height)) {
                    throw new FeatureLock.MakeWay();
                }
                return there ? new Made(new Start(i, StructureStart.INVALID_START, true, false, null), false) : Made.NONE;
            }
            // the arguments of ChunkGenerator.tryGenerateStructure for a chunk without a start
            s = i.structure.generate(access, gen, gen.getBiomeSource(), random, templates(), state.getLevelSeed(), pos, 0, height,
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
        return new Made(new Start(i, s, shared, modded, modded && !shared ? new Placed(s) : null), false);
    }

    // ---------------------------------------------------------------- placing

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

    /**
     * StructureStart.placeInChunk into a preview. A structure whose code fails is taken back and left out from then on.
     * Mobs need the real level, which a preview does not give: a vanilla piece ends there (it makes its mobs last).
     */
    void place(Start s, FeatureRegion region, StructureManager manager, WorldgenRandom random, ChunkPos pos, int lowest, boolean wait) {
        if (DISABLED.containsKey(s.info.id)) {
            return;
        }
        if (s.modded && wait) {
            FeatureLock.lockStructuresAlone();
        } else if (s.modded && !FeatureLock.tryLockStructuresAlone()) {
            // real generation is at such a structure: this chunk is made again with it in a moment
            PUT_OFF.incrementAndGet();
            finder.later(pos.toLong());
            return;
        }
        int c = Cost.start(Cost.Part.PLACE);
        long t0 = System.nanoTime();
        int mark = region.mark();
        FeatureLock.enter();
        region.structures(true);
        try {
            if (s.placed != null) {
                placeOwn(s, region, manager, random, pos, lowest, wait);
            } else if (s.shared) {
                placeInChunk(s, s.start, region, manager, random, pos, lowest);
            } else {
                // template and code-built pieces move themselves to the ground when they are placed
                synchronized (s.start) {
                    placeInChunk(s, s.start, region, manager, random, pos, lowest);
                }
            }
            region.settleShapes();
        } catch (FeatureLock.MakeWay e) {
            region.rollback(mark);
            PUT_OFF.incrementAndGet();
            finder.later(pos.toLong());
        } catch (Exception | LinkageError | StackOverflowError | AssertionError t) {
            region.rollback(mark);
            disable(s.info.id, "placed", t);
        } finally {
            region.structures(false);
            FeatureLock.exit();
            if (s.modded) {
                FeatureLock.unlockStructuresAlone();
            }
            Cost.end(c);
            PLACED.incrementAndGet();
            PLACED_NANOS.addAndGet(System.nanoTime() - t0);
        }
    }

    /** A mod's structure, whose pieces may change while they are placed. Under its lock. */
    private void placeOwn(Start s, FeatureRegion region, StructureManager manager, WorldgenRandom random, ChunkPos pos, int lowest, boolean wait) {
        Placed p = s.placed;
        long key = pos.toLong();
        if (USED_UP.contains(s.info.id) && p.chunks.contains(key)) {
            layAgain(s, wait);
        }
        int mark = region.mark();
        placeInChunk(s, p.now, region, manager, random, pos, lowest);
        if (region.mark() == mark && p.chunks.contains(key)) {
            USED_UP.add(s.info.id);
            layAgain(s, wait);
            placeInChunk(s, p.now, region, manager, random, pos, lowest);
        }
        if (region.mark() != mark) {
            p.chunks.add(key);
        }
    }

    /** The same start as if it had never been placed: its layout comes from the seed alone. */
    private void layAgain(Start s, boolean wait) {
        LevelHeightAccessor h = wait ? height : new FeatureLock.LayoutHeight(height, finder::ending);
        long t0 = System.nanoTime();
        StructureStart made = s.info.structure.generate(access, gen, gen.getBiomeSource(), random, templates(), state.getLevelSeed(), s.start.getChunkPos(), 0, h,
                s.info.structure.biomes()::contains);
        if (gaveUp(h)) {
            throw new FeatureLock.MakeWay();
        }
        LAID_AGAIN.incrementAndGet();
        LAID_AGAIN_NANOS.addAndGet(System.nanoTime() - t0);
        s.placed.chunks.clear();
        if (made.isValid()) {
            made.getBoundingBox();
            s.placed.now = made;
        }
    }

    private void placeInChunk(Start s, StructureStart start, FeatureRegion region, StructureManager manager, WorldgenRandom random, ChunkPos pos, int lowest) {
        List<StructurePiece> pieces = start.getPieces();
        BoundingBox first = pieces.getFirst().getBoundingBox();
        BlockPos center = first.getCenter();
        BlockPos pivot = new BlockPos(center.getX(), first.minY(), center.getZ());
        for (StructurePiece p : pieces) {
            BoundingBox box = writable(pos);
            // what lies wholly in the filler below the computed ground cannot be seen
            if (!p.getBoundingBox().intersects(box) || p.getBoundingBox().maxY() < lowest) {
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

    /** Another world may have other structures under the same names. */
    static void forgetDisabled() {
        DISABLED.clear();
        USED_UP.clear();
    }

    static void resetStats() {
        MADE.set(0);
        MADE_NANOS.set(0);
        TRIED.set(0);
        MADE_WAY.set(0);
        PUT_OFF.set(0);
        PLACED.set(0);
        LAID_AGAIN.set(0);
        LAID_AGAIN_NANOS.set(0);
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
        return String.format("preview structures on: %d found in %d tries (avg %.1f ms, longest %.1f ms %s), placed into chunks %d times (avg %.2f ms), laid out again %d times (avg %.1f ms),"
                        + " made way for real generation %d times (put off %d), failed and left out %d%s", MADE.get(), tried, tried == 0 ? 0.0 : MADE_NANOS.get() / 1e6 / tried, slowestNanos / 1e6, slowest,
                placed, placed == 0 ? 0.0 : PLACED_NANOS.get() / 1e6 / placed, LAID_AGAIN.get(),
                LAID_AGAIN_NANOS.get() / 1e6 / Math.max(1, LAID_AGAIN.get()), MADE_WAY.get(), PUT_OFF.get(), DISABLED.size(), DISABLED.isEmpty() ? "" : " " + new TreeMap<>(DISABLED).keySet());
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
                if (slot == null) {
                    continue;
                }
                make(slot);
                list.addAll(slot.join());
            }
        }
        return list;
    }
}
