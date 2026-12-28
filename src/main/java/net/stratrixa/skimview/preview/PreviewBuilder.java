package net.stratrixa.skimview.preview;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.network.FriendlyByteBuf;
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
import net.minecraft.world.level.chunk.PalettedContainerRO;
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

/**
 * Computes the terrain shape of a chunk from the seed: biomes, noise and surface of the dimension's
 * NoiseBasedChunkGenerator, like real generation but without blending, carvers or neighbours. The ground is shaped around
 * the structures of {@link PreviewStructures}; the structures themselves, trees and other surface features are added by
 * {@link PreviewVegetation}. Pure: runs on any thread and never loads chunks or writes to the level.
 *
 * <p>In dimensions with a tall, open noise range (the overworld) only a slice of sections around the surface is
 * computed; everything below the slice is filled with stone (deepslate below Y 0), everything above with air.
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
    /** Overworld-like: compute only the slice around the surface. */
    final boolean slices;
    final boolean skyLight;
    /** Lowest Y the slice may start at when the chunk is sea (water down to Y 32). */
    private final int seaFloorY;
    private final BlockState fillStone = Blocks.STONE.defaultBlockState();
    private final BlockState fillDeepslate = Blocks.DEEPSLATE.defaultBlockState();
    private final BlockState fillFluid;
    @Nullable
    final PreviewStructures structures;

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
        this.slices = noise.height() >= 256 && !level.dimensionType().hasCeiling() && noise.minY() % 16 == 0
                && noise.height() % 16 == 0 && seaLevel > noise.minY() + 32;
        this.seaFloorY = Math.max(noise.minY(), Math.floorDiv(seaLevel, 16) * 16 - 16);
        this.fillFluid = settings.defaultFluid();
        this.structures = structures;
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
        java.util.Arrays.fill(owned, true);
        return finish(pos, t, t.sections, owned, List.of(), t0);
    }

    /** @param forFeatures also compute what features ask for (heights, biomes) */
    Terrain terrain(ChunkPos pos, Mode mode, boolean forFeatures) {
        int noiseMin = noise.minY();
        int noiseTop = noise.minY() + noise.height();
        Long2IntOpenHashMap surfaceCache = PreviewNoiseChunk.newSurfaceCache();
        PreviewStructures.References found = structures == null ? PreviewStructures.References.NONE : structures.references(pos);
        List<PreviewStructures.Start> refs = found.starts();
        PreviewStructures.Ground ground = refs.isEmpty() ? null : structures.ground(pos, refs);
        DensityFunctions.BeardifierOrMarker beard = ground == null ? DensityFunctions.BeardifierMarker.INSTANCE : ground.beard();
        int minY;
        int top;
        boolean ocean = false;
        boolean useSlices = slices && mode == Mode.PREVIEW;
        if (!useSlices) {
            minY = noiseMin;
            top = noiseTop;
        } else {
            long e0 = System.nanoTime();
            int[] range = estimateSlice(pos, surfaceCache, found.near() ? noiseMin : seaFloorY, ground, beard);
            PHASE[0].add(System.nanoTime() - e0);
            minY = range[0];
            top = range[1];
            ocean = range[2] != 0;
        }

        ProtoChunk proto;
        int retries = 0;
        while (true) {
            proto = fill(pos, useSlices ? minY : levelMinY, useSlices ? top : levelMinY + levelHeight, surfaceCache, beard);
            if (!useSlices || retries >= MAX_RETRIES) {
                break;
            }
            boolean up = top < noiseTop && layerHasBlock(proto, top - 1);
            boolean down = minY > noiseMin && hasOpenColumn(proto, minY, top);
            if (!up && !down) {
                break;
            }
            retries++;
            if (up) {
                top = Math.min(noiseTop, top + 32);
            }
            if (down) {
                minY = Math.max(noiseMin, minY - 32);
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
        for (int i = 0; i < first; i++) {
            int y0 = levelMinY + i * 16;
            BlockState fill = y0 < 0 ? fillDeepslate : fillStone;
            if (ocean && y0 >= seaFloorY && y0 < seaLevel) {
                fill = fillFluid;
            }
            sections[i] = new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, fill, PalettedContainer.Strategy.SECTION_STATES),
                    copyBiomes(sections[first]));
        }
        for (int i = first + count; i < sectionsCount; i++) {
            sections[i] = new LevelChunkSection(new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                    PalettedContainer.Strategy.SECTION_STATES), copyBiomes(sections[first + count - 1]));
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
        return new Terrain(sections, refs, computedMin, computedTop, retries, ocean,
                forFeatures ? Terrain.heights(sections, levelMinY) : null, set);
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

    /**
     * [minY, top, ocean] of the slice to compute. Per cell-corner column (x and z every second cell), the preliminary
     * surface gives a start; the final density at the corners then finds the highest solid corner, searching up until
     * {@link #CLEAR_ROWS} rows in a row are free (overhangs and low land the preliminary surface misses), and the ground.
     *
     * @param floorY the lowest Y the slice may start at: that of the sea floor filler, or lower where a structure stands
     *               (shipwrecks and ruins take their height from the real sea floor)
     */
    private int[] estimateSlice(ChunkPos pos, Long2IntOpenHashMap surfaceCache, int floorY, @Nullable PreviewStructures.Ground around,
                                DensityFunctions.BeardifierOrMarker beard) {
        int bx = pos.getMinBlockX();
        int bz = pos.getMinBlockZ();
        int noiseMin = noise.minY();
        int noiseTop = noise.minY() + noise.height();
        int cw = noise.getCellWidth();
        int ch = noise.getCellHeight();
        int probeMin = Math.max(noiseMin, Math.floorDiv(seaLevel, 16) * 16);
        PreviewNoiseChunk probe = noiseChunk(bx, bz, LevelHeightAccessor.create(probeMin, 16), surfaceCache, beard);
        int lo = Integer.MAX_VALUE;
        int hi = Integer.MIN_VALUE;
        // every second corner column (3 x 3): the density is costly; the checks of the computed slice catch the rest
        for (int x = 0; x <= 16; x += 2 * cw) {
            for (int z = 0; z <= 16; z += 2 * cw) {
                int px = bx + x;
                int pz = bz + z;
                int p = probe.preliminarySurfaceLevel(px, pz);
                int y = p == Integer.MAX_VALUE ? Math.floorDiv(seaLevel, ch) * ch : Math.floorDiv(p, ch) * ch;
                y = Mth.clamp(y, noiseMin, noiseTop - ch);
                int ground;
                if (probe.density(px, y, pz) > 0.0) {
                    while (y + ch < noiseTop && probe.density(px, y + ch, pz) > 0.0) {
                        y += ch;
                    }
                    ground = y;
                } else {
                    while (y - ch >= floorY && probe.density(px, y - ch, pz) <= 0.0) {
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
                lo = Math.min(lo, ground);
                hi = Math.max(hi, highest);
            }
        }
        if (around != null) {
            // the ground is raised to the pieces, or dug down to them (cellars far below stay outside)
            hi = Math.max(hi, around.highest());
            lo = Math.min(lo, Math.max(around.lowest(), lo - 32));
        }
        int seaTop = Math.floorDiv(seaLevel, 16) * 16 + 16;
        // the surface lies between the highest solid corner and the corner above it
        boolean ocean = hi + ch <= seaLevel;
        int minY = Math.max(floorY, Math.floorDiv(lo - 4, 16) * 16);
        int top = ocean ? seaTop : Math.max(seaTop, Math.floorDiv(hi + ch + 8 + 15, 16) * 16);
        minY = Mth.clamp(minY, noiseMin, noiseTop - 16);
        top = Mth.clamp(top, minY + 16, noiseTop);
        return new int[] {minY, top, ocean ? 1 : 0};
    }

    private PreviewNoiseChunk noiseChunk(int bx, int bz, LevelHeightAccessor slice, Long2IntOpenHashMap surfaceCache,
                                         DensityFunctions.BeardifierOrMarker beard) {
        NoiseSettings ns = settings.noiseSettings().clampToHeightAccessor(slice);
        return new PreviewNoiseChunk(16 / ns.getCellWidth(), random, bx, bz, ns, settings, fluids, noise, surfaceCache, beard);
    }

    /** Biomes, noise and surface of the blocks minY (inclusive) to top (exclusive), as a ProtoChunk of that height. */
    private ProtoChunk fill(ChunkPos pos, int minY, int top, Long2IntOpenHashMap surfaceCache, DensityFunctions.BeardifierOrMarker beard) {
        LevelHeightAccessor height = LevelHeightAccessor.create(minY, top - minY);
        ProtoChunk proto = new ProtoChunk(pos, UpgradeData.EMPTY, height, biomes, null);
        PreviewNoiseChunk nc = noiseChunk(pos.getMinBlockX(), pos.getMinBlockZ(), height, surfaceCache, beard);
        proto.getOrCreateNoiseChunk(c -> nc);
        long p0 = System.nanoTime();
        gen.doCreateBiomes(Blender.empty(), random, noStructures, proto);
        proto.setPersistedStatus(ChunkStatus.BIOMES);
        long p1 = System.nanoTime();
        PHASE[1].add(p1 - p0);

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
        PHASE[3].add(System.nanoTime() - p2);
        return proto;
    }

    /** True if any block of the layer y is not air. */
    private static boolean layerHasBlock(ProtoChunk proto, int y) {
        LevelChunkSection s = proto.getSection(proto.getSectionIndex(y));
        if (s.hasOnlyAir()) {
            return false;
        }
        int ly = y & 15;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                if (!s.getBlockState(x, ly, z).isAir()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True if a column has no block at all in the slice: its surface lies below the slice. */
    private static boolean hasOpenColumn(ProtoChunk proto, int minY, int top) {
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                boolean any = false;
                for (int y = top - 1; y >= minY && !any; y--) {
                    LevelChunkSection s = proto.getSection(proto.getSectionIndex(y));
                    if (s.hasOnlyAir()) {
                        y = (y & ~15);
                        continue;
                    }
                    any = !s.getBlockState(x, y & 15, z).isAir();
                }
                if (!any) {
                    return true;
                }
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainerRO<Holder<Biome>> copyBiomes(LevelChunkSection s) {
        PalettedContainerRO<Holder<Biome>> b = s.getBiomes();
        return b instanceof PalettedContainer<?> pc ? (PalettedContainer<Holder<Biome>>) pc.copy() : b;
    }

    record BlockEntityAt(int x, int y, int z, BlockEntityType<?> type) {}

    /**
     * Snow and ice, heightmaps, sky light and the network form of the sections.
     *
     * @param sections the finished blocks; changed here
     * @param owned    which of them belong to this build alone (the others are the terrain's: copied before a change)
     * @param start    System.nanoTime when the build of this chunk started
     */
    PreviewChunk finish(ChunkPos pos, Terrain terrain, LevelChunkSection[] sections, boolean[] owned, List<BlockEntityAt> blockEntities,
                        long start) {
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
        // sky light: straight down from 15, minus each block's light-block value (logs count as leaves); no spreading sideways
        int lightSections = skyLight ? Math.min(sectionsCount, topSection + 2) : 0;
        byte[][] sky = new byte[lightSections][];
        int startY = levelMinY + (topSection + 1) * 16 - 1;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int col = x + z * 16;
                int found = 0;
                for (int t = 0; t < TYPES.length; t++) {
                    heights[t][col] = levelMinY;
                }
                int light = 15;
                if (skyLight && lightSections > topSection + 1) {
                    // the section above the highest block: all 15
                    int s = topSection + 1;
                    for (int ly = 0; ly < 16; ly++) {
                        sky[s] = setNibble(sky[s], x, ly, z, 15);
                    }
                }
                for (int y = startY; y >= levelMinY; y--) {
                    int si = (y - levelMinY) >> 4;
                    BlockState state = sections[si].getBlockState(x, y & 15, z);
                    if (found != (1 << TYPES.length) - 1) {
                        for (int t = 0; t < TYPES.length; t++) {
                            if ((found & (1 << t)) == 0 && preds.get(t).test(state)) {
                                heights[t][col] = y + 1;
                                found |= 1 << t;
                            }
                        }
                    }
                    if (skyLight && light > 0) {
                        int opacity = state.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                        // Real light comes in from the side below a branch; without this there are black spots under trees.
                        if (opacity > 1 && (state.is(net.minecraft.tags.BlockTags.LOGS) || state.is(net.minecraft.world.level.block.Blocks.MUSHROOM_STEM)
                                || state.is(net.minecraft.world.level.block.Blocks.BROWN_MUSHROOM_BLOCK)
                                || state.is(net.minecraft.world.level.block.Blocks.RED_MUSHROOM_BLOCK))) {
                            opacity = 1;
                        }
                        light = Math.max(0, light - opacity);
                        if (light > 0) {
                            sky[si] = setNibble(sky[si], x, y & 15, z, light);
                        }
                    }
                    if (found == (1 << TYPES.length) - 1 && (!skyLight || light == 0)) {
                        break;
                    }
                }
            }
        }

        Map<Heightmap.Types, long[]> raw = new EnumMap<>(Heightmap.Types.class);
        CompoundTag client = new CompoundTag();
        int bits = Mth.ceillog2(levelHeight + 1);
        for (int t = 0; t < TYPES.length; t++) {
            SimpleBitStorage storage = new SimpleBitStorage(bits, 256);
            for (int i = 0; i < 256; i++) {
                storage.set(i, heights[t][i] - levelMinY);
            }
            long[] data = storage.getRaw();
            raw.put(TYPES[t], data);
            if (TYPES[t].sendToClient()) {
                client.put(TYPES[t].getSerializationKey(), new LongArrayTag(data.clone()));
            }
        }

        // light masks: light section index = section index + 1; below the world and all-dark sections are "empty"
        BitSet skyMask = new BitSet();
        BitSet emptySky = new BitSet();
        List<byte[]> skyArrays = new ArrayList<>();
        if (skyLight && lightSections > 0) {
            emptySky.set(0);
            for (int s = 0; s < lightSections; s++) {
                if (sky[s] != null) {
                    skyMask.set(s + 1);
                    skyArrays.add(sky[s]);
                } else {
                    emptySky.set(s + 1);
                }
            }
        }

        // network form of the sections (LevelChunkSection#write, as ClientboundLevelChunkPacketData does)
        ByteBuf buf = Unpooled.buffer(4096 * sectionsCount / 4);
        byte[] sectionBytes;
        try {
            FriendlyByteBuf fb = new FriendlyByteBuf(buf);
            // sections (and biomes) shared with the terrain: writing one from two threads at once throws
            synchronized (terrain) {
                for (LevelChunkSection s : sections) {
                    s.write(fb);
                }
            }
            sectionBytes = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), sectionBytes);
        } finally {
            buf.release();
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
        return new PreviewChunk(pos.x, pos.z, sections, raw, client, sectionBytes, skyMask, emptySky, skyArrays, xz, ys, types,
                terrain.computedMinY, terrain.computedTop, terrain.retries, terrain.ocean, now - start);
    }

    private static byte[] setNibble(@Nullable byte[] data, int x, int y, int z, int value) {
        if (data == null) {
            data = new byte[2048];
        }
        int index = y << 8 | z << 4 | x;
        int i = index >> 1;
        int shift = (index & 1) * 4;
        data[i] = (byte) (data[i] & ~(15 << shift) | (value & 15) << shift);
        return data;
    }
}
