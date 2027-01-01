package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;

/**
 * What a feature sees while it decorates one preview chunk: the {@link Terrain} of the chunk and its 8 neighbours, with
 * the blocks placed so far, answering like vanilla's WorldGenRegion in the FEATURES step. Sections are copied on the
 * first write, so the shared terrain is never changed; every write is remembered and becomes the chunk's
 * {@link Overlay}. One thread only.
 *
 * <p>Nothing here reaches the real chunks. What cannot be answered (the ServerLevel, the raw contents of a section) throws,
 * and the caller then drops that feature.
 */
public final class FeatureRegion implements WorldGenLevel {
    private static final ResourceLocation RANDOM_NAME = ResourceLocation.withDefaultNamespace("worldgen_region_random");
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState VOID_AIR = Blocks.VOID_AIR.defaultBlockState();

    private final PreviewBuilder b;
    private final ServerLevel level;
    private final int cx;
    private final int cz;
    /** Index (dx + 1) + (dz + 1) * 3. */
    private final Terrain[] terrain;
    private final LevelChunkSection[][] sections = new LevelChunkSection[9][];
    private final boolean[][] owned = new boolean[9][];
    /** Live heights by {@link Terrain#kind}; the _WG types stay those of the terrain, as in vanilla. */
    private final int[][][] heights = new int[9][][];
    /** What the _WG types answer: the ground before structures and features. */
    private final int[][][] groundHeights = new int[9][][];
    private final RegionChunk[] chunks = new RegionChunk[9];
    private final BiomeManager biomeManager;
    private final int minY;
    private final int maxY;
    @Nullable
    private RandomSource random;
    private long subTick;
    /** A structure is being placed: block entities answer (their random numbers count) and shapes are settled after it. */
    private boolean structures;
    private final IntArrayList unsettled = new IntArrayList();

    // write log: chunk index << 24 | packed position, and the state it replaced
    private final IntArrayList written = new IntArrayList();
    private final List<BlockState> replaced = new ArrayList<>();

    FeatureRegion(PreviewBuilder b, ChunkPos center, Terrain[] terrain) {
        this.b = b;
        this.level = b.level;
        this.cx = center.x;
        this.cz = center.z;
        this.terrain = terrain;
        this.minY = b.levelMinY;
        this.maxY = b.levelMinY + b.levelHeight;
        for (int i = 0; i < 9; i++) {
            sections[i] = terrain[i].sections;
            heights[i] = terrain[i].heights;
            groundHeights[i] = terrain[i].heights;
        }
        this.biomeManager = new BiomeManager(this, BiomeManager.obfuscateSeed(level.getSeed()));
    }

    // ---------------------------------------------------------------- blocks

    /** -1 if outside the 3 x 3 chunks. */
    private int index(int blockX, int blockZ) {
        int dx = (blockX >> 4) - cx + 1;
        int dz = (blockZ >> 4) - cz + 1;
        return (dx | dz) < 0 || dx > 2 || dz > 2 ? -1 : dx + dz * 3;
    }

    private BlockState state(int x, int y, int z) {
        if (y < minY || y >= maxY) {
            return VOID_AIR;
        }
        int i = index(x, z);
        // further out vanilla sees chunks that hold no blocks yet
        return i < 0 ? AIR : sections[i][(y - minY) >> 4].getBlockState(x & 15, y & 15, z & 15);
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return state(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return state(pos.getX(), pos.getY(), pos.getZ()).getFluidState();
    }

    @Override
    public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> test) {
        return test.test(getBlockState(pos));
    }

    @Override
    public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> test) {
        return test.test(getFluidState(pos));
    }

    @Override
    public boolean ensureCanWrite(BlockPos pos) {
        return index(pos.getX(), pos.getZ()) >= 0;
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
        int i = index(pos.getX(), pos.getZ());
        if (i < 0) {
            return false;
        }
        int y = pos.getY();
        if (y < minY || y >= maxY) {
            return true;
        }
        int x = pos.getX() & 15;
        int z = pos.getZ() & 15;
        BlockState old = put(i, x, y, z, state);
        if (old != state) {
            written.add(i << 24 | Overlay.pack(x, y - minY, z));
            replaced.add(old);
        }
        return true;
    }

    private BlockState put(int i, int x, int y, int z, BlockState state) {
        int si = (y - minY) >> 4;
        LevelChunkSection s = sections[i][si];
        BlockState old = s.getBlockState(x, y & 15, z);
        if (old == state) {
            return old;
        }
        if (owned[i] == null) {
            owned[i] = new boolean[sections[i].length];
            sections[i] = sections[i].clone();
            heights[i] = heights[i].clone(); // each of them is copied when it changes
        }
        if (!owned[i][si]) {
            owned[i][si] = true;
            s = PreviewBuilder.copySection(s);
            sections[i][si] = s;
        }
        s.setBlockState(x, y & 15, z, state, false);
        // Heightmap.update
        int col = x + z * 16;
        for (int k = 0; k < Terrain.KINDS; k++) {
            int[] h = heights[i][k];
            int first = h[col];
            if (y <= first - 2) {
                continue;
            }
            if (Terrain.counts(k, state)) {
                if (y >= first) {
                    ownHeights(i, k)[col] = y + 1;
                }
            } else if (first - 1 == y) {
                int yy = y - 1;
                while (yy >= minY && !Terrain.counts(k, sections[i][(yy - minY) >> 4].getBlockState(x, yy & 15, z))) {
                    yy--;
                }
                ownHeights(i, k)[col] = yy + 1;
            }
        }
        return old;
    }

    private int[] ownHeights(int i, int k) {
        int[] h = heights[i][k];
        if (h == terrain[i].heights[k]) {
            h = h.clone();
            heights[i][k] = h;
        }
        return h;
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean moving) {
        return setBlock(pos, AIR, 3);
    }

    @Override
    public boolean destroyBlock(BlockPos pos, boolean drop, @Nullable Entity entity, int recursion) {
        return !getBlockState(pos).isAir() && setBlock(pos, AIR, 3, recursion);
    }

    /**
     * Block entities have no contents in a preview; the finished chunk gets their type and position from the blocks.
     * Structures get a new one each time, as filling a chest takes a random number that the next pieces would miss.
     */
    @Nullable
    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        if (!structures) {
            return null;
        }
        BlockState s = getBlockState(pos);
        return s.hasBlockEntity() && s.getBlock() instanceof EntityBlock e && FeatureLock.isVanilla(s.getBlock().getClass())
                ? e.newBlockEntity(pos.immutable(), s) : null;
    }

    // ---------------------------------------------------------------- structures

    /** The blocks written so far belong to the ground. */
    void groundDone() {
        int[][] h = new int[Terrain.KINDS][];
        for (int k = 0; k < Terrain.KINDS; k++) {
            h[k] = heights[4][k].clone();
        }
        groundHeights[4] = h;
    }

    void structures(boolean on) {
        structures = on;
        unsettled.clear();
    }

    /** What a real chunk does with the marked positions when it is finished: fences, stairs, panes and torches join up. */
    void settleShapes() {
        for (int n = 0; n < unsettled.size(); n++) {
            int w = unsettled.getInt(n);
            int i = w >>> 24;
            BlockPos p = new BlockPos((cx - 1 + i % 3) * 16 + Overlay.x(w), minY + Overlay.y(w), (cz - 1 + i / 3) * 16 + Overlay.z(w));
            BlockState now = getBlockState(p);
            if (!(now.getBlock() instanceof LiquidBlock)) {
                setBlock(p, Block.updateFromNeighbourShapes(now, this, p), 20);
            }
        }
        unsettled.clear();
    }

    private void unsettled(BlockPos pos) {
        int i = index(pos.getX(), pos.getZ());
        if (structures && i >= 0 && pos.getY() >= minY && pos.getY() < maxY) {
            unsettled.add(i << 24 | Overlay.pack(pos.getX() & 15, pos.getY() - minY, pos.getZ() & 15));
        }
    }

    /** Something asked for the ServerLevel, mostly to make a mob. */
    static final class NoLevel extends UnsupportedOperationException {
        NoLevel() {
            super("no ServerLevel in a preview");
        }
    }

    /** For vanilla code that only wants the seed from it (CappedProcessorMixin). */
    public ServerLevel levelForSeed() {
        return level;
    }

    // ---------------------------------------------------------------- the write log

    int mark() {
        return written.size();
    }

    /** A write since {@link #mark} was above this Y. */
    boolean wroteAbove(int mark, int y) {
        for (int n = mark; n < written.size(); n++) {
            if (minY + Overlay.y(written.getInt(n)) > y) {
                return true;
            }
        }
        return false;
    }

    /** Takes back every write since {@link #mark}. */
    void rollback(int mark) {
        for (int n = written.size() - 1; n >= mark; n--) {
            int w = written.getInt(n);
            put(w >>> 24, Overlay.x(w), minY + Overlay.y(w), Overlay.z(w), replaced.get(n));
            replaced.remove(n);
        }
        written.size(mark);
    }

    Overlay overlay() {
        if (written.isEmpty()) {
            return Overlay.EMPTY;
        }
        Overlay.Collector[] parts = new Overlay.Collector[9];
        IntOpenHashSet seen = new IntOpenHashSet(written.size());
        for (int n = 0; n < written.size(); n++) {
            int w = written.getInt(n);
            if (!seen.add(w)) {
                continue;
            }
            int i = w >>> 24;
            int si = Overlay.y(w) >> 4;
            int ly = Overlay.y(w) & 15;
            BlockState now = sections[i][si].getBlockState(Overlay.x(w), ly, Overlay.z(w));
            if (now == terrain[i].sections[si].getBlockState(Overlay.x(w), ly, Overlay.z(w))) {
                continue;
            }
            if (parts[i] == null) {
                parts[i] = new Overlay.Collector();
            }
            parts[i].add(w & 0xFFFFFF, now);
        }
        Overlay.Part[] done = new Overlay.Part[9];
        for (int i = 0; i < 9; i++) {
            done[i] = parts[i] == null ? null : parts[i].done();
        }
        return new Overlay(done);
    }

    // ---------------------------------------------------------------- heights, biomes

    @Override
    public int getHeight(Heightmap.Types type, int x, int z) {
        int i = index(x, z);
        if (i < 0) {
            return minY;
        }
        int[][] h = type == Heightmap.Types.WORLD_SURFACE_WG || type == Heightmap.Types.OCEAN_FLOOR_WG ? groundHeights[i] : heights[i];
        return h[Terrain.kind(type)][(x & 15) + (z & 15) * 16];
    }

    @Override
    public int getHeight() {
        return b.levelHeight;
    }

    @Override
    public int getMinBuildHeight() {
        return minY;
    }

    @Override
    public BiomeManager getBiomeManager() {
        return biomeManager;
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z) {
        int i = index(QuartPos.toBlock(x), QuartPos.toBlock(z));
        if (i < 0) {
            return getUncachedNoiseBiome(x, y, z);
        }
        if (y <= QuartPos.fromBlock(minY) + 1 && terrain[i].computedMinY > minY + 8) {
            // features that find their own height have their biome checked at the bottom of the world
            return getUncachedNoiseBiome(x, y, z);
        }
        int yy = Math.max(0, Math.min(b.levelHeight - 1, QuartPos.toBlock(y) - minY));
        return terrain[i].sections[yy >> 4].getNoiseBiome(x & 3, (yy & 15) >> 2, z & 3);
    }

    @Override
    public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) {
        return level.getUncachedNoiseBiome(x, y, z);
    }

    // ---------------------------------------------------------------- chunks

    @Override
    public boolean hasChunk(int x, int z) {
        return Math.max(Math.abs(x - cx), Math.abs(z - cz)) <= 8;
    }

    @Nullable
    @Override
    public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
        int i = index(x << 4, z << 4);
        if (i < 0) {
            if (structures && hasChunk(x, z)) {
                // vanilla has a chunk without blocks there; processors look at the whole template, also at what lies outside
                return new RegionChunk(new ChunkPos(x, z));
            }
            throw new UnsupportedOperationException("chunk " + x + ", " + z + " is too far from the decorated chunk");
        }
        if (chunks[i] == null) {
            chunks[i] = new RegionChunk(new ChunkPos(x, z));
        }
        return chunks[i];
    }

    /** Null (all air) outside the 3 x 3 chunks. */
    @Nullable
    private LevelChunkSection[] sectionsOf(ChunkPos pos) {
        int i = index(pos.getMinBlockX(), pos.getMinBlockZ());
        return i < 0 ? null : terrain[i].sections;
    }

    /** A chunk of the region for code that goes through the chunk: blocks and heights only. */
    private final class RegionChunk extends ProtoChunk {
        RegionChunk(ChunkPos pos) {
            super(pos, UpgradeData.EMPTY, sectionsOf(pos), new net.minecraft.world.ticks.ProtoChunkTicks<>(),
                    new net.minecraft.world.ticks.ProtoChunkTicks<>(), level, b.biomes, null);
        }

        private BlockPos inChunk(BlockPos pos) {
            return new BlockPos(getPos().getMinBlockX() + (pos.getX() & 15), pos.getY(), getPos().getMinBlockZ() + (pos.getZ() & 15));
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return FeatureRegion.this.getBlockState(inChunk(pos));
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return FeatureRegion.this.getFluidState(inChunk(pos));
        }

        @Nullable
        @Override
        public BlockState setBlockState(BlockPos pos, BlockState state, boolean moving) {
            BlockPos p = inChunk(pos);
            BlockState old = FeatureRegion.this.getBlockState(p);
            FeatureRegion.this.setBlock(p, state, 2);
            return old;
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            return FeatureRegion.this.getHeight(type, getPos().getMinBlockX() + (x & 15), getPos().getMinBlockZ() + (z & 15)) - 1;
        }

        @Override
        public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            return FeatureRegion.this.getNoiseBiome(x, y, z);
        }

        @Override
        public void markPosForPostprocessing(BlockPos pos) {
            unsettled(inChunk(pos));
        }

        @Override
        public boolean hasPrimedHeightmap(Heightmap.Types type) {
            return true;
        }

        @Override
        public Heightmap getOrCreateHeightmapUnprimed(Heightmap.Types type) {
            return new LiveHeights(this, type);
        }

        /** Writing to a section directly would change the shared terrain: these pass everything on to the region. */
        @Override
        public LevelChunkSection[] getSections() {
            if (views == null) {
                LevelChunkSection[] v = new LevelChunkSection[b.sectionsCount];
                for (int i = 0; i < v.length; i++) {
                    v[i] = new SectionView(getPos().getMinBlockX(), minY + i * 16, getPos().getMinBlockZ());
                }
                views = v;
            }
            return views;
        }

        @Nullable
        private LevelChunkSection[] views;
    }

    /** The heights of a chunk of the region, as they are when asked for. */
    private final class LiveHeights extends Heightmap {
        private final Types type;
        private final int bx;
        private final int bz;

        LiveHeights(RegionChunk chunk, Types type) {
            super(chunk, type);
            this.type = type;
            this.bx = chunk.getPos().getMinBlockX();
            this.bz = chunk.getPos().getMinBlockZ();
        }

        @Override
        public int getFirstAvailable(int x, int z) {
            return FeatureRegion.this.getHeight(type, bx + (x & 15), bz + (z & 15));
        }

        @Override
        public int getHighestTaken(int x, int z) {
            return getFirstAvailable(x, z) - 1;
        }

        @Override
        public boolean update(int x, int y, int z, BlockState state) {
            return false;
        }
    }

    /** A section of the region for code that goes through the sections (ores): reads and writes blocks of the region. */
    private final class SectionView extends LevelChunkSection {
        private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        private final int bx;
        private final int by;
        private final int bz;

        SectionView(int bx, int by, int bz) {
            super(b.biomes);
            this.bx = bx;
            this.by = by;
            this.bz = bz;
        }

        @Override
        public BlockState getBlockState(int x, int y, int z) {
            return state(bx + x, by + y, bz + z);
        }

        @Override
        public FluidState getFluidState(int x, int y, int z) {
            return getBlockState(x, y, z).getFluidState();
        }

        @Override
        public BlockState setBlockState(int x, int y, int z, BlockState state, boolean lock) {
            BlockState old = getBlockState(x, y, z);
            setBlock(at.set(bx + x, by + y, bz + z), state, 2);
            return old;
        }

        @Nullable
        private LevelChunkSection now() {
            int i = index(bx, bz);
            return i < 0 ? null : sections[i][(by - minY) >> 4];
        }

        @Override
        public boolean hasOnlyAir() {
            LevelChunkSection s = now();
            return s == null || s.hasOnlyAir();
        }

        @Override
        public boolean maybeHas(Predicate<BlockState> test) {
            LevelChunkSection s = now();
            return s == null ? test.test(AIR) : s.maybeHas(test);
        }

        @Override
        public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            return FeatureRegion.this.getNoiseBiome(QuartPos.fromBlock(bx) + x, QuartPos.fromBlock(by) + y, QuartPos.fromBlock(bz) + z);
        }

        @Override
        public void acquire() {}

        @Override
        public void release() {}

        @Override
        public PalettedContainer<BlockState> getStates() {
            throw new UnsupportedOperationException("no raw sections in a preview");
        }
    }

    /** The chunks of the region; null further out. */
    private final class RegionSource extends ChunkSource {
        @Nullable
        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
            return index(x << 4, z << 4) < 0 ? null : FeatureRegion.this.getChunk(x, z, status, load);
        }

        @Override
        public void tick(BooleanSupplier hasTime, boolean tickChunks) {}

        @Override
        public String gatherStats() {
            return "preview";
        }

        @Override
        public int getLoadedChunksCount() {
            return 9;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return level.getLightEngine();
        }

        @Override
        public BlockGetter getLevel() {
            return FeatureRegion.this;
        }
    }

    // ---------------------------------------------------------------- the rest of the level, as WorldGenRegion

    @Override
    public ServerLevel getLevel() {
        if (LevelUse.onlyReads()) {
            return level;
        }
        throw new NoLevel();
    }

    @Override
    public ChunkSource getChunkSource() {
        return new RegionSource();
    }

    @Nullable
    @Override
    public MinecraftServer getServer() {
        return level.getServer();
    }

    @Override
    public long getSeed() {
        return level.getSeed();
    }

    @Override
    public RandomSource getRandom() {
        if (random == null) {
            random = b.random.getOrCreateRandomFactory(RANDOM_NAME).at(new ChunkPos(cx, cz).getWorldPosition());
        }
        return random;
    }

    @Override
    public RegistryAccess registryAccess() {
        return level.registryAccess();
    }

    @Override
    public FeatureFlagSet enabledFeatures() {
        return level.enabledFeatures();
    }

    @Override
    public LevelData getLevelData() {
        return level.getLevelData();
    }

    @Override
    public DimensionType dimensionType() {
        return level.dimensionType();
    }

    @Override
    public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
        return new DifficultyInstance(level.getDifficulty(), level.getDayTime(), 0L, level.getMoonBrightness());
    }

    @Override
    public WorldBorder getWorldBorder() {
        return level.getWorldBorder();
    }

    @Deprecated
    @Override
    public int getSeaLevel() {
        return level.getSeaLevel();
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return level.getLightEngine();
    }

    @Override
    public float getShade(Direction direction, boolean shade) {
        return 1.0F;
    }

    @Override
    public int getSkyDarken() {
        return 0;
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    @Override
    public long nextSubTickCount() {
        return subTick++;
    }

    @Override
    public LevelTickAccess<Block> getBlockTicks() {
        return BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public LevelTickAccess<Fluid> getFluidTicks() {
        return BlackholeTickAccess.emptyLevelList();
    }

    /** Entities are not part of a preview. */
    @Override
    public boolean addFreshEntity(Entity entity) {
        return true;
    }

    @Override
    public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> type, AABB box, Predicate<? super T> test) {
        return Collections.emptyList();
    }

    @Override
    public List<Entity> getEntities(@Nullable Entity except, AABB box, @Nullable Predicate<? super Entity> test) {
        return Collections.emptyList();
    }

    @Override
    public List<Player> players() {
        return Collections.emptyList();
    }

    @Nullable
    @Override
    public Player getNearestPlayer(double x, double y, double z, double distance, @Nullable Predicate<Entity> test) {
        return null;
    }

    @Override
    public void playSound(@Nullable Player player, BlockPos pos, SoundEvent sound, SoundSource source, float volume, float pitch) {}

    @Override
    public void addParticle(ParticleOptions particle, double x, double y, double z, double dx, double dy, double dz) {}

    @Override
    public void levelEvent(@Nullable Player player, int type, BlockPos pos, int data) {}

    @Override
    public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) {}
}
