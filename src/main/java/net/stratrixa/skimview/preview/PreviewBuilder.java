package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowyDirtBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.ticks.ProtoChunkTicks;
import net.stratrixa.skimview.SkimView;

/**
 * Computes the terrain shape of a chunk from the seed: biomes, noise and surface of the dimension's
 * NoiseBasedChunkGenerator, like real generation but without blending, carvers or neighbours. Structures (and the ground
 * around them), trees and other surface features are added by {@link PreviewVegetation}. Pure: runs on any thread and never loads chunks or writes to the level.
 *
 * <p>In dimensions with a tall, open noise range (the overworld) only a slice of sections around the surface is
 * computed; everything below the slice is filled with the stone of the dimension (deepslate below Y 0 in the overworld),
 * everything above with air.
 */
public final class PreviewBuilder {
    enum Mode {
        /** The surface slice (the normal way). */
        PREVIEW,
        /** The whole noise height, as a reference for compare. */
        FULL
    }

    private static final Heightmap.Types[] TYPES = {
            Heightmap.Types.WORLD_SURFACE, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES};
    private static final int MAX_RETRIES = 4;
    /** Time split for previewtest: [estimate, biomes, noise, surface, finish] in ns, and density evaluations. */
    static final java.util.concurrent.atomic.LongAdder[] PHASE = {
            new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder(),
            new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder(), new java.util.concurrent.atomic.LongAdder()};

    final ServerLevel level;
    private final NoiseBasedChunkGenerator gen;
    private final NoiseGeneratorSettings settings;
    /** The noise range of the generator, clamped to the level. */
    private final NoiseSettings noise;
    final RandomState random;
    final Registry<Biome> biomes;
    private final BiomeSource biomeSource;
    private final Aquifer.FluidPicker fluids;
    private final StructureManager noStructures;
    private final WorldGenerationContext genContext;
    private final long biomeZoomSeed;
    final int levelMinY;
    final int levelHeight;
    final int sectionsCount;
    private final int seaLevel;
    /** A tall, open range: only the slice around the surface need be computed, if {@link #slices()} finds nothing against it. */
    private final boolean tall;
    /** Null until it is known. */
    @Nullable
    private volatile Boolean slices;
    /**
     * Overworld-like: a real fluid up to a sea level well inside the range. Then a slice need not reach below the sea floor
     * that can be seen, and the slice of open sea is only its water. Elsewhere the slice goes down to the ground wherever that is,
     * and the whole height is computed if it is not found.
     */
    private final boolean ordinarySea;
    /** The generator has only air to place (orbits): there is nothing to compute but the biomes. */
    private final boolean onlyAir;
    final boolean skyLight;
    /** Lowest Y the slice may start at when the chunk is sea (water down to Y 32). */
    private final int seaFloorY;
    private final BlockState fillStone;
    /** Below Y 0. */
    private final BlockState fillDeepslate;
    private final BlockState fillFluid;
    /** Those not in use. */
    private final ConcurrentLinkedQueue<SliceProbe> probes = new ConcurrentLinkedQueue<>();
    /** False once a probe failed: another mod's noise (the compiled one of C2ME) needs a real NoiseChunk. */
    private volatile boolean lightProbe = true;
    @Nullable
    final PreviewStructures structures;
    @Nullable
    final TwilightForest twilightForest;

    private PreviewBuilder(ServerLevel level, NoiseBasedChunkGenerator gen, @Nullable PreviewStructures structures) {
        this.level = level;
        this.gen = gen;
        this.settings = gen.generatorSettings().value();
        this.noise = settings.noiseSettings().clampToHeightAccessor(level);
        this.random = level.getChunkSource().randomState();
        this.biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        this.biomeSource = gen.getBiomeSource();
        this.fluids = gen.globalFluidPicker.get();
        this.noStructures = new NoStructures(level);
        this.genContext = new WorldGenerationContext(gen, level);
        this.biomeZoomSeed = BiomeManager.obfuscateSeed(level.getSeed());
        this.levelMinY = level.getMinBuildHeight();
        this.levelHeight = level.getHeight();
        this.sectionsCount = level.getSectionsCount();
        this.seaLevel = settings.seaLevel();
        this.skyLight = level.dimensionType().hasSkyLight();
        boolean fluid = !settings.defaultFluid().getFluidState().isEmpty();
        boolean seaBelowTop = seaLevel < noise.minY() + noise.height() - 32;
        this.ordinarySea = fluid && seaLevel > noise.minY() + 32 && seaBelowTop;
        this.tall = noise.height() >= 256 && !level.dimensionType().hasCeiling() && noise.minY() % 16 == 0
                && noise.height() % 16 == 0 && (!fluid || seaBelowTop);
        // the fluid picker puts lava below Y -54
        this.onlyAir = settings.defaultBlock().isAir() && settings.defaultFluid().isAir() && !settings.oreVeinsEnabled()
                && noise.minY() >= Math.min(-54, seaLevel);
        this.seaFloorY = ordinarySea ? Math.floorDiv(seaLevel, 16) * 16 - 16 : noise.minY();
        this.slices = !tall || onlyAir ? Boolean.FALSE : ordinarySea ? Boolean.TRUE : null;
        this.fillStone = settings.defaultBlock();
        this.fillDeepslate = ordinarySea && fillStone.is(Blocks.STONE) ? Blocks.DEEPSLATE.defaultBlockState() : fillStone;
        this.fillFluid = settings.defaultFluid();
        this.structures = structures;
        this.twilightForest = TwilightForest.create(level, biomeSource.possibleBiomes());
    }

    /** Server thread. null if the dimension's generator is not noise based. */
    @Nullable
    static PreviewBuilder create(ServerLevel level, boolean withStructures) {
        ChunkGenerator g = level.getChunkSource().getGenerator();
        if (!(g instanceof NoiseBasedChunkGenerator gen)) {
            return null;
        }
        return new PreviewBuilder(level, gen, withStructures ? PreviewStructures.create(level, gen) : null);
    }

    /** Never finds a structure: no beards, no blending. */
    private static final class NoStructures extends StructureManager {
        NoStructures(ServerLevel level) {
            super(level, level.getServer().getWorldData().worldGenOptions(), null);
        }

        @Override
        public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<Structure> test) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- build

    PreviewChunk build(ChunkPos pos) {
        return build(pos, Mode.PREVIEW);
    }

    /** Bare terrain only; with trees and structures: {@link PreviewVegetation#build}. */
    PreviewChunk build(ChunkPos pos, Mode mode) {
        long t0 = System.nanoTime();
        Terrain t = terrain(pos, mode, false);
        boolean[] owned = new boolean[sectionsCount];
        for (int i = 0; i < sectionsCount; i++) {
            // the filler is one section in several places: copied before a change
            owned[i] = (i == 0 || t.sections[i - 1] != t.sections[i]) && (i == sectionsCount - 1 || t.sections[i + 1] != t.sections[i]);
        }
        return finish(pos, t, t.sections, owned, List.of(), true, null, t0);
    }

    /** @param forFeatures also compute what features ask for (heights, biomes) */
    Terrain terrain(ChunkPos pos, Mode mode, boolean forFeatures) {
        int noiseMin = noise.minY();
        int noiseTop = noise.minY() + noise.height();
        Long2IntOpenHashMap surfaceCache = PreviewNoiseChunk.newSurfaceCache();
        int minY;
        int top;
        boolean ocean = false;
        // what structures change in the ground, if another mod is there that has such (empty: nothing)
        List<PreviewStructures.Start> starts = twilightForest == null || structures == null ? List.of() : structures.touching(pos);
        List<DensityFunction> shapes = starts.isEmpty() || !twilightForest.shapes(starts) ? List.of()
                : twilightForest.shapes(structures.manager(pos, starts), pos);
        // hollows under a hill are not looked for by the search for the slice
        boolean useSlices = mode == Mode.PREVIEW && slices() && shapes.isEmpty();
        if (!useSlices) {
            minY = noiseMin;
            top = noiseTop;
        } else {
            long e0 = System.nanoTime();
            int c = Cost.start(Cost.Part.ESTIMATE);
            int[] range = estimateSlice(pos, surfaceCache);
            Cost.end(c);
            PHASE[0].add(System.nanoTime() - e0);
            minY = range[0];
            top = range[1];
            ocean = range[2] != 0;
        }

        ProtoChunk proto;
        BiomeManager[] biomesAt = new BiomeManager[1];
        int retries = 0;
        while (true) {
            int c = Cost.start(Cost.Part.FILL);
            proto = fill(pos, useSlices ? minY : levelMinY, useSlices ? top : levelMinY + levelHeight, surfaceCache, shapes, biomesAt);
            Cost.end(c);
            if (!useSlices || (ordinarySea && retries >= MAX_RETRIES)) {
                break;
            }
            boolean up = top < noiseTop && layerHasBlock(proto, top - 1);
            boolean down = minY > noiseMin && hasOpenColumn(proto, minY, top);
            if (!up && !down) {
                break;
            }
            if (retries++ >= MAX_RETRIES) {
                useSlices = false;
                continue;
            }
            if (up) {
                top = Math.min(noiseTop, top + 32);
            }
            if (down) {
                minY = Math.max(noiseMin, minY - 32);
            }
        }

        boolean altered = !shapes.isEmpty();
        List<TwilightForest.Blanket> blankets = twilightForest == null || onlyAir ? List.of() : twilightForest.blankets(proto);
        if (!blankets.isEmpty()) {
            ProtoChunk made = blanket(proto, blankets, biomesAt[0], starts);
            if (made == null) { // failed half way, and is off now
                made = fill(pos, proto.getMinBuildHeight(), proto.getMaxBuildHeight(), surfaceCache, shapes, biomesAt);
            } else {
                altered = true;
            }
            proto = made;
            if (useSlices) {
                top = proto.getMaxBuildHeight();
            }
        }

        // the dimension's sections: the slice, filler below, air above
        LevelChunkSection[] sections = new LevelChunkSection[sectionsCount];
        int first;
        int count;
        if (useSlices) {
            first = (minY - levelMinY) >> 4;
            count = (top - minY) >> 4;
        } else {
            first = 0;
            count = sectionsCount;
        }
        for (int i = 0; i < count; i++) {
            sections[first + i] = proto.getSection(i);
        }
        // the same section wherever the filler is the same: nobody changes a section of a terrain, and these are most of its objects
        BlockState last = null;
        for (int i = 0; i < first; i++) {
            int y0 = levelMinY + i * 16;
            BlockState fill = y0 < 0 ? fillDeepslate : fillStone;
            if (ocean && y0 >= seaFloorY && y0 < seaLevel) {
                fill = fillFluid;
            }
            sections[i] = fill == last ? sections[i - 1] : filler(fill, sections[first]);
            last = fill;
        }
        for (int i = first + count; i < sectionsCount; i++) {
            sections[i] = i > first + count ? sections[i - 1] : filler(Blocks.AIR.defaultBlockState(), sections[i - 1]);
        }

        int computedMin = useSlices ? minY : noiseMin;
        int computedTop = useSlices ? top : noiseTop;
        java.util.Set<Holder<Biome>> set = null;
        if (forFeatures) {
            set = new java.util.HashSet<>();
            for (int i = first; i < first + count; i++) {
                sections[i].getBiomes().getAll(set::add);
            }
        }
        return new Terrain(sections, computedMin, computedTop, retries, ocean, altered,
                forFeatures ? Terrain.heights(sections, levelMinY) : null, set == null ? null : java.util.Set.copyOf(set));
    }

    /** A section of one block, with the biomes of another one (shared: they never change). */
    private static LevelChunkSection filler(BlockState fill, LevelChunkSection biomes) {
        return new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, fill, PalettedContainer.Strategy.SECTION_STATES), biomes.getBiomes());
    }

    /**
     * A copy whose blocks may be changed (the biomes are shared). Not PalettedContainer.copy(): the palette of that copy
     * still reports to the original when it is full, so adding blocks to the copy would change the original.
     */
    static LevelChunkSection copySection(LevelChunkSection s) {
        PalettedContainer.Data<BlockState> d = s.getStates().data;
        int n = d.palette().getSize();
        List<BlockState> values = new ArrayList<>();
        if (d.configuration().bits() < 9) {
            for (int i = 0; i < n; i++) {
                values.add(d.palette().valueFor(i));
            }
        } // else the global palette, which has no entries of its own
        return new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, PalettedContainer.Strategy.SECTION_STATES,
                d.configuration(), d.storage().copy(), values), s.getBiomes());
    }

    /**
     * Ice on water and a snow layer in cold places, as the freeze_top_layer feature does (biomes unzoomed): on the
     * highest block that stops movement or is a fluid (so also on leaves), unless a plant stands there.
     */
    private void freezeTop(ChunkPos pos, LevelChunkSection[] sections, boolean[] owned) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int startY = levelMinY + levelHeight - 2;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int y = startY;
                BlockState state = null;
                while (y >= levelMinY) {
                    LevelChunkSection s = sections[(y - levelMinY) >> 4];
                    if (s.hasOnlyAir()) {
                        y = levelMinY + ((y - levelMinY) >> 4) * 16 - 1;
                        continue;
                    }
                    state = s.getBlockState(x, y & 15, z);
                    if (Terrain.counts(2, state)) {
                        break;
                    }
                    y--;
                }
                if (y < levelMinY || state == null) {
                    continue;
                }
                int si = (y - levelMinY) >> 4;
                int ai = (y + 1 - levelMinY) >> 4;
                Biome biome = sections[ai].getNoiseBiome(x >> 2, ((y + 1) & 15) >> 2, z >> 2).value();
                // as Biome.shouldFreeze (only a water source block) and SnowLayerBlock.canSurvive
                if (state.is(Blocks.WATER) && state.getFluidState().isSource()) {
                    if (biome.coldEnoughToSnow(p.set(pos.getMinBlockX() + x, y, pos.getMinBlockZ() + z))) {
                        own(sections, owned, si).setBlockState(x, y & 15, z, Blocks.ICE.defaultBlockState(), false);
                    }
                } else if (biome.coldEnoughToSnow(p.set(pos.getMinBlockX() + x, y + 1, pos.getMinBlockZ() + z))
                        && sections[ai].getBlockState(x, (y + 1) & 15, z).isAir()
                        && !state.is(BlockTags.SNOW_LAYER_CANNOT_SURVIVE_ON)
                        && (state.is(BlockTags.SNOW_LAYER_CAN_SURVIVE_ON)
                        || Block.isFaceFull(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), Direction.UP))) {
                    own(sections, owned, ai).setBlockState(x, (y + 1) & 15, z, Blocks.SNOW.defaultBlockState(), false);
                    if (state.hasProperty(SnowyDirtBlock.SNOWY)) {
                        own(sections, owned, si).setBlockState(x, y & 15, z, state.setValue(SnowyDirtBlock.SNOWY, true), false);
                    }
                }
            }
        }
    }

    private static LevelChunkSection own(LevelChunkSection[] sections, boolean[] owned, int i) {
        if (!owned[i]) {
            owned[i] = true;
            sections[i] = copySection(sections[i]);
        }
        return sections[i];
    }

    /** Consecutive cell rows without any solid corner that end the search upwards. */
    private static final int CLEAR_ROWS = 5;

    /** How many places {@link #slices()} looks at along each side, and the chunks between two of them. */
    private static final int LOOK_PLACES = 8;
    private static final int LOOK_STEP = 37;

    /**
     * Whether previews of this dimension are slices. One like the overworld is taken as it is. In any other, some places far
     * apart are looked at first: a lid or land high over the ground would be missing in a slice, and then the whole height
     * is computed. Some 10 ms the first time.
     */
    boolean slices() {
        Boolean known = slices;
        if (known == null) {
            synchronized (this) {
                known = slices;
                if (known == null) {
                    known = !landOverGround();
                    slices = known;
                    SkimView.LOGGER.info("skimview: preview terrain for {}: {}", level.dimension().location(), known ? "surface slices"
                            : "full height, as there is something solid far above the ground");
                }
            }
        }
        return known;
    }

    /** For the log. */
    String shape() {
        Boolean known = slices;
        return known == null ? "surface slices or full height, seen when the first is made" : known ? "surface slices" : "full height";
    }

    private boolean landOverGround() {
        int ch = noise.getCellHeight();
        int noiseTop = noise.minY() + noise.height();
        int[] rows = new int[2];
        for (int n = 0; n < LOOK_PLACES * LOOK_PLACES; n++) {
            int px = (n % LOOK_PLACES - LOOK_PLACES / 2) * LOOK_STEP * 16;
            int pz = (n / LOOK_PLACES - LOOK_PLACES / 2) * LOOK_STEP * 16;
            boolean above = probe(px, pz, PreviewNoiseChunk.newSurfaceCache(), probe -> {
                groundRows(probe, px, pz, rows);
                for (int y = rows[1] + ch * (CLEAR_ROWS + 1); y < noiseTop; y += ch) {
                    if (probe.density(px, y, pz) > 0.0) {
                        return true;
                    }
                }
                return false;
            });
            if (above) {
                return true;
            }
        }
        return false;
    }

    /** Looks at the density in and around a chunk. {@code look} is run again from the start if the light probe fails. */
    private <T> T probe(int bx, int bz, Long2IntOpenHashMap surfaceCache, Function<GroundProbe, T> look) {
        if (lightProbe) {
            try {
                SliceProbe p = probes.poll();
                if (p == null) {
                    p = new SliceProbe(random, noise);
                }
                p.moveTo(bx, bz, surfaceCache);
                T found = look.apply(p);
                probes.offer(p);
                return found;
            } catch (RuntimeException | LinkageError e) {
                if (lightProbe) {
                    lightProbe = false;
                    SkimView.LOGGER.info("skimview: the noise of {} was changed by another mod; the ground is looked for with whole noise chunks ({})",
                            level.dimension().location(), e.toString());
                }
                probes.clear();
            }
        }
        return look.apply(probeChunk(bx, bz, surfaceCache));
    }

    private PreviewNoiseChunk probeChunk(int bx, int bz, Long2IntOpenHashMap surfaceCache) {
        int probeMin = Mth.clamp(Math.floorDiv(seaLevel, 16) * 16, noise.minY(), noise.minY() + noise.height() - 16);
        return noiseChunk(bx, bz, LevelHeightAccessor.create(probeMin, 16), surfaceCache, DensityFunctions.BeardifierMarker.INSTANCE);
    }

    /**
     * In the column of a cell corner, the highest solid corner of the ground, and the highest one before {@link #CLEAR_ROWS}
     * free ones: into {@code rows}.
     */
    private void groundRows(GroundProbe probe, int px, int pz, int[] rows) {
        int ch = noise.getCellHeight();
        int noiseMin = noise.minY();
        int noiseTop = noise.minY() + noise.height();
        int p = probe.preliminarySurfaceLevel(px, pz);
        int y = p != Integer.MAX_VALUE ? Math.floorDiv(p, ch) * ch : ordinarySea ? Math.floorDiv(seaLevel, ch) * ch : noiseTop;
        y = Mth.clamp(y, noiseMin, noiseTop - ch);
        int ground;
        if (probe.density(px, y, pz) > 0.0) {
            while (y + ch < noiseTop && probe.density(px, y + ch, pz) > 0.0) {
                y += ch;
            }
            ground = y;
        } else {
            while (y - ch >= seaFloorY && probe.density(px, y - ch, pz) <= 0.0) {
                y -= ch;
            }
            ground = y - ch;
        }
        int highest = ground;
        int clear = 0;
        for (int yy = ground + ch; yy < noiseTop && clear < CLEAR_ROWS; yy += ch) {
            if (probe.density(px, yy, pz) > 0.0) {
                highest = yy;
                clear = 0;
            } else {
                clear++;
            }
        }
        rows[0] = ground;
        rows[1] = highest;
    }

    /**
     * [minY, top, ocean] of the slice to compute. Per cell-corner column (x and z every second cell), the preliminary
     * surface gives a start; the final density at the corners then finds the highest solid corner, searching up until
     * {@link #CLEAR_ROWS} rows in a row are free (overhangs and low land the preliminary surface misses), and the ground.
     */
    private int[] estimateSlice(ChunkPos pos, Long2IntOpenHashMap surfaceCache) {
        int bx = pos.getMinBlockX();
        int bz = pos.getMinBlockZ();
        return probe(bx, bz, surfaceCache, probe -> estimateSlice(probe, bx, bz));
    }

    private int[] estimateSlice(GroundProbe probe, int bx, int bz) {
        int noiseMin = noise.minY();
        int noiseTop = noise.minY() + noise.height();
        int cw = noise.getCellWidth();
        int ch = noise.getCellHeight();
        int[] rows = new int[2];
        int lo = Integer.MAX_VALUE;
        int hi = Integer.MIN_VALUE;
        // every second corner column (3 x 3): the density is costly; the checks of the computed slice catch the rest
        for (int x = 0; x <= 16; x += 2 * cw) {
            for (int z = 0; z <= 16; z += 2 * cw) {
                groundRows(probe, bx + x, bz + z, rows);
                lo = Math.min(lo, rows[0]);
                hi = Math.max(hi, rows[1]);
            }
        }
        int seaTop = fillFluid.getFluidState().isEmpty() ? noiseMin : Math.floorDiv(seaLevel, 16) * 16 + 16;
        // the surface lies between the highest solid corner and the corner above it
        boolean ocean = ordinarySea && hi + ch <= seaLevel;
        int minY = Math.max(seaFloorY, Math.floorDiv(lo - 4, 16) * 16);
        int top = ocean ? seaTop : Math.max(seaTop, Math.floorDiv(hi + ch + 8 + 15, 16) * 16);
        minY = Mth.clamp(minY, noiseMin, noiseTop - 16);
        top = Mth.clamp(top, minY + 16, noiseTop);
        return new int[] {minY, top, ocean ? 1 : 0};
    }

    /** What structures add to the density of the ground. */
    private record Shapes(List<DensityFunction> list) implements DensityFunctions.BeardifierOrMarker {
        @Override
        public double compute(DensityFunction.FunctionContext at) {
            double d = 0.0;
            for (DensityFunction f : list) {
                d += f.compute(at);
            }
            return d;
        }

        @Override
        public double minValue() {
            return Double.NEGATIVE_INFINITY;
        }

        @Override
        public double maxValue() {
            return Double.POSITIVE_INFINITY;
        }
    }

    private PreviewNoiseChunk noiseChunk(int bx, int bz, LevelHeightAccessor slice, Long2IntOpenHashMap surfaceCache,
                                         DensityFunctions.BeardifierOrMarker shapes) {
        NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(slice);
        return new PreviewNoiseChunk(16 / ns.getCellWidth(), random, bx, bz, ns, settings, fluids, noise, surfaceCache, shapes);
    }

    /**
     * The chunk with what Twilight Forest lays over its surface, up to the top of the world: a canopy hangs over the ground,
     * maybe above the slice. Null if that failed.
     */
    @Nullable
    private ProtoChunk blanket(ProtoChunk slice, List<TwilightForest.Blanket> blankets, BiomeManager biomesAt, List<PreviewStructures.Start> starts) {
        ProtoChunk proto = slice;
        int levelTop = levelMinY + levelHeight;
        if (slice.getMaxBuildHeight() < levelTop) {
            LevelHeightAccessor height = LevelHeightAccessor.create(slice.getMinBuildHeight(), levelTop - slice.getMinBuildHeight());
            LevelChunkSection[] sections = java.util.Arrays.copyOf(slice.getSections(), height.getSectionsCount());
            for (int i = slice.getSectionsCount(); i < sections.length; i++) {
                sections[i] = filler(Blocks.AIR.defaultBlockState(), sections[i - 1]);
            }
            proto = new ProtoChunk(slice.getPos(), UpgradeData.EMPTY, sections, new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), height, biomes, null);
            proto.setPersistedStatus(ChunkStatus.BIOMES);
            Heightmap.primeHeightmaps(proto, ChunkStatus.BIOMES.heightmapsAfter());
        }
        for (PreviewStructures.Start s : starts) {
            proto.addReferenceForStructure(s.info().structure(), s.start().getChunkPos().toLong());
        }
        return twilightForest.apply(blankets, proto, biomesAt) ? proto : null;
    }

    /**
     * Biomes, noise and surface of the blocks minY (inclusive) to top (exclusive), as a ProtoChunk of that height.
     *
     * @param biomesAt gets the biomes in and around the chunk, as the surface sees them
     */
    private ProtoChunk fill(ChunkPos pos, int minY, int top, Long2IntOpenHashMap surfaceCache, List<DensityFunction> shapes, BiomeManager[] biomesAt) {
        LevelHeightAccessor height = LevelHeightAccessor.create(minY, top - minY);
        ProtoChunk proto = new ProtoChunk(pos, UpgradeData.EMPTY, height, biomes, null);
        PreviewNoiseChunk nc = noiseChunk(pos.getMinBlockX(), pos.getMinBlockZ(), height, surfaceCache,
                shapes.isEmpty() ? DensityFunctions.BeardifierMarker.INSTANCE : new Shapes(shapes));
        proto.getOrCreateNoiseChunk(c -> nc);
        long p0 = System.nanoTime();
        gen.doCreateBiomes(Blender.empty(), random, noStructures, proto);
        proto.setPersistedStatus(ChunkStatus.BIOMES);
        long p1 = System.nanoTime();
        PHASE[1].add(p1 - p0);
        if (onlyAir) {
            return proto;
        }

        // NoiseBasedChunkGenerator.fillFromNoise without the background executor
        NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(height);
        int cellH = ns.getCellHeight();
        int cellMin = Mth.floorDiv(ns.minY(), cellH);
        int cells = Mth.floorDiv(ns.height(), cellH);
        if (cells > 0) {
            int hiIdx = proto.getSectionIndex(cells * cellH - 1 + ns.minY());
            int loIdx = proto.getSectionIndex(ns.minY());
            List<LevelChunkSection> held = new ArrayList<>();
            try {
                for (int i = hiIdx; i >= loIdx; i--) {
                    LevelChunkSection s = proto.getSection(i);
                    s.acquire();
                    held.add(s);
                }
                gen.doFill(Blender.empty(), noStructures, random, proto, cellMin, cells);
            } finally {
                for (LevelChunkSection s : held) {
                    // Noisium with Lithium: doFill writes the blocks without counting them; its caller, not used here, counts
                    if (s.hasOnlyAir() && s.getStates().maybeHas(state -> !state.isAir())) {
                        s.recalcBlockCounts();
                    }
                    s.release();
                }
            }
        }

        // Biomes outside this chunk's slice come from the biome source, as a neighbour's generated biomes would.
        int qx = QuartPos.fromBlock(pos.getMinBlockX());
        int qz = QuartPos.fromBlock(pos.getMinBlockZ());
        int qMin = QuartPos.fromBlock(minY);
        int qMax = QuartPos.fromBlock(top) - 1;
        long p2 = System.nanoTime();
        PHASE[2].add(p2 - p1);
        // (memoized: the surface rules ask for the same quart many times, and the biome source is slow)
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Holder<Biome>> outside = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        BiomeManager bm = new BiomeManager((x, y, z) -> {
            if (x >= qx && x < qx + 4 && z >= qz && z < qz + 4 && y >= qMin && y <= qMax) {
                return proto.getNoiseBiome(x, y, z);
            }
            long k = BlockPos.asLong(x, y, z);
            Holder<Biome> h = outside.get(k);
            if (h == null) {
                h = biomeSource.getNoiseBiome(x, y, z, random.sampler());
                outside.put(k, h);
            }
            return h;
        }, biomeZoomSeed);
        gen.buildSurface(proto, genContext, random, noStructures, bm, biomes, Blender.empty());
        biomesAt[0] = bm;
        PHASE[3].add(System.nanoTime() - p2);
        return proto;
    }

    /** Not something that the check for the ends of the slice looks for: air, and the sea where the slice may end in it. */
    private boolean open(BlockState state) {
        return state.isAir() || !ordinarySea && !state.getFluidState().isEmpty() && !state.blocksMotion();
    }

    /** True if any block of the layer y is not {@link #open}. */
    private boolean layerHasBlock(ProtoChunk proto, int y) {
        LevelChunkSection s = proto.getSection(proto.getSectionIndex(y));
        if (s.hasOnlyAir()) {
            return false;
        }
        int ly = y & 15;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                if (!open(s.getBlockState(x, ly, z))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True if a column has no block at all in the slice: its surface lies below the slice. */
    private boolean hasOpenColumn(ProtoChunk proto, int minY, int top) {
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                boolean any = false;
                for (int y = top - 1; y >= minY && !any; y--) {
                    LevelChunkSection s = proto.getSection(proto.getSectionIndex(y));
                    if (s.hasOnlyAir()) {
                        y = (y & ~15);
                        continue;
                    }
                    any = !open(s.getBlockState(x, y & 15, z));
                }
                if (!any) {
                    return true;
                }
            }
        }
        return false;
    }

    record BlockEntityAt(int x, int y, int z, BlockEntityType<?> type) {}

    /**
     * Snow and ice, heightmaps and light.
     *
     * @param sections the finished blocks; changed here
     * @param owned    which of them belong to this build alone (the others are the terrain's: copied before a change)
     * @param light    false for a chunk that only the server uses
     * @param around   the chunks around it for the light; null if they are not known
     * @param start    System.nanoTime when the build of this chunk started
     */
    PreviewChunk finish(ChunkPos pos, Terrain terrain, LevelChunkSection[] sections, boolean[] owned, List<BlockEntityAt> blockEntities,
                        boolean light, @Nullable PreviewLight.Around around, long start) {
        long f0 = System.nanoTime();
        if (skyLight) {
            freezeTop(pos, sections, owned);
        }
        int topSection = -1;
        for (int i = sectionsCount - 1; i >= 0; i--) {
            if (!sections[i].hasOnlyAir()) {
                topSection = i;
                break;
            }
        }

        // heightmaps: per column, the first block from the top that each type counts
        int[][] heights = new int[TYPES.length][256];
        List<Predicate<BlockState>> preds = new ArrayList<>(TYPES.length);
        for (Heightmap.Types t : TYPES) {
            preds.add(t.isOpaque());
        }
        int all = (1 << TYPES.length) - 1;
        for (int col = 0; col < 256; col++) {
            int found = 0;
            for (int t = 0; t < TYPES.length; t++) {
                heights[t][col] = levelMinY;
            }
            for (int y = topSection * 16 + 15; y >= 0 && found != all; y--) {
                LevelChunkSection s = sections[y >> 4];
                if (s.hasOnlyAir()) {
                    y &= ~15;
                    continue;
                }
                BlockState state = s.getBlockState(col & 15, y & 15, col >> 4);
                if (state.isAir()) {
                    continue;
                }
                for (int t = 0; t < TYPES.length; t++) {
                    if ((found & (1 << t)) == 0 && preds.get(t).test(state)) {
                        heights[t][col] = levelMinY + y + 1;
                        found |= 1 << t;
                    }
                }
            }
        }

        Map<Heightmap.Types, long[]> raw = new EnumMap<>(Heightmap.Types.class);
        int bits = Mth.ceillog2(levelHeight + 1);
        for (int t = 0; t < TYPES.length; t++) {
            SimpleBitStorage storage = new SimpleBitStorage(bits, 256);
            for (int i = 0; i < 256; i++) {
                storage.set(i, heights[t][i] - levelMinY);
            }
            raw.put(TYPES[t], storage.getRaw());
        }

        // light masks: light section index = section index + 1; below the world and all-dark sections are "empty"
        BitSet skyMask = new BitSet();
        BitSet emptySky = new BitSet();
        List<byte[]> skyArrays = new ArrayList<>();
        BitSet blockMask = new BitSet();
        BitSet emptyBlock = new BitSet();
        List<byte[]> blockArrays = new ArrayList<>();
        if (light) {
            int c = Cost.start(Cost.Part.LIGHT);
            PreviewLight.Result lit = PreviewLight.compute(this, sections, topSection, heights[0], around); // WORLD_SURFACE
            Cost.end(c);
            int lightSections = Math.min(sectionsCount, topSection + 2);
            if (skyLight) {
                emptySky.set(0);
                masks(lit.sky(), lightSections, skyMask, emptySky, skyArrays);
            }
            emptyBlock.set(0);
            masks(lit.block(), lightSections, blockMask, emptyBlock, blockArrays);
        }

        int n = blockEntities.size();
        byte[] xz = new byte[n];
        short[] ys = new short[n];
        BlockEntityType<?>[] types = new BlockEntityType<?>[n];
        for (int i = 0; i < n; i++) {
            BlockEntityAt be = blockEntities.get(i);
            xz[i] = PreviewChunk.packXZ(be.x(), be.z());
            ys[i] = (short) be.y();
            types[i] = be.type();
        }
        long now = System.nanoTime();
        PHASE[4].add(now - f0);
        return new PreviewChunk(pos.x, pos.z, sections, raw, terrain.writing, skyMask, emptySky, skyArrays,
                blockMask, emptyBlock, blockArrays, xz, ys, types,
                terrain.computedMinY, terrain.computedTop, terrain.retries, terrain.ocean, now - start);
    }

    /** @param sections up to this section the dark ones are marked too, so nothing old stays there on the client */
    private static void masks(byte[][] light, int sections, BitSet mask, BitSet empty, List<byte[]> arrays) {
        for (int s = 0; s < light.length; s++) {
            if (light[s] != null) {
                mask.set(s + 1);
                arrays.add(PackedLight.pack(light[s]));
            } else if (s < sections) {
                empty.set(s + 1);
            }
        }
    }
}
