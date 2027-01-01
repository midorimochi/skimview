package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.ArrayList;
import java.util.List;
import com.mojang.datafixers.util.Either;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.stratrixa.skimview.ChunkSystemCheck;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.Dimensions;
import net.stratrixa.skimview.Features;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.Tuning;

/**
 * Stand-in chunks. Around "active" players (fast, or slowed down but with real chunks still missing around
 * them) the server thread gets a read-only copy of a chunk instead of waiting for the real one to load. Everything here
 * runs on the server thread; the hooks check that themselves where the caller may be another thread.
 */
public final class StandIns {
    /** True while any zone exists. The hooks read only this (the getChunk hook also the physics depth) when there is none. Server thread. */
    public static boolean ACTIVE;
    /**
     * Depth of physics calls of a ship mod that read blocks, on the server thread. While above 0, stand-ins are handed out
     * outside the zones too. (Nothing calls enterPhysicsRead on 1.20.1; see ShipSupport.)
     */
    private static int physicsReadDepth;
    /** Above 0 while deferred block updates of a chunk outside every zone are applied (server thread). */
    private static int replayDepth;

    private static MinecraftServer server;
    private static BuildPool pool;
    /** The ship mod that is installed, or null. */
    @Nullable
    private static ShipSupport ships;
    /** Where stand-in contents come from when a chunk has no full chunk on disk. null until the preview exists (M2). */
    @Nullable
    private static FallbackSource fallback;

    private static final Reference2ObjectOpenHashMap<ServerLevel, StandInStore> STORES = new Reference2ObjectOpenHashMap<>();
    private static final Reference2ObjectOpenHashMap<ChunkMap, Lifter> LIFTERS = new Reference2ObjectOpenHashMap<>();
    /** True while any lifter has chunks (the status-change hook reads only this otherwise). */
    private static boolean anyLifted;

    // zones of this tick: centre chunk of each active player
    private static final ReferenceArrayList<ServerLevel> zoneLevel = new ReferenceArrayList<>();
    /**
     * The player of each zone. Players move on their client in real time and their packets are handled between ticks: after a
     * slow tick one may be many chunks away from where the last tick saw it, and the server thread reads the chunks there.
     */
    private static final ReferenceArrayList<ServerPlayer> zonePlayer = new ReferenceArrayList<>();
    private static int[] zoneX = new int[8];
    private static int[] zoneZ = new int[8];
    /** Radius of each zone: zoneRadius while flying, the whole view while the real chunks come back after slowing down. */
    private static int[] zoneR = new int[8];
    private static int zoneCount;
    // active players handed in by the feeder for this tick
    private static final List<ServerPlayer> activePlayers = new ArrayList<>();
    private static final it.unimi.dsi.fastutil.doubles.DoubleArrayList activeVx = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
    private static final it.unimi.dsi.fastutil.doubles.DoubleArrayList activeVz = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
    private static final it.unimi.dsi.fastutil.ints.IntArrayList activeRadius = new it.unimi.dsi.fastutil.ints.IntArrayList();
    private static final it.unimi.dsi.fastutil.ints.IntArrayList activeZone = new it.unimi.dsi.fastutil.ints.IntArrayList();
    private static final Reference2ObjectOpenHashMap<ServerLevel, Deferred> DEFERRED = new Reference2ObjectOpenHashMap<>();

    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();
    private static volatile boolean loggedWrite;

    // statistics (server thread)
    public static long handedDisk;
    public static long handedPreview;
    public static long syncBuilds;
    public static long syncNanos;
    public static long syncMaxNanos;
    public static long setBlockWaits;
    public static long setBlockNanos;
    public static long setBlockMaxNanos;
    public static long sectionsSwapped;
    /** Stand-ins handed out outside every zone while a ship mod's physics read blocks. */
    public static long physicsReads;
    public static long postProcessScopes;
    public static long prefetchRequests;
    /** Builds ahead that were withdrawn before they started (the player went past them). */
    public static long prefetchWithdrawn;
    /** Structure lookups answered from the saved structure data of a chunk saved part way (status line). */
    public static long protoStructureAnswers;
    /** Updates in a replay scope put off because they read or changed a chunk that only has inexact contents. */
    public static long inexactDeferrals;
    /** Reads of preview contents inside a replay scope (outside a ship mod's physics). Must stay 0. */
    public static long previewReadsInScope;
    /**
     * Updates in a replay scope that were stopped part way by a chunk without exact contents (not seen by the check of the
     * neighbours beforehand): what they had changed stays, the rest runs again later. Should stay 0.
     */
    public static long partWayStops;
    /** Queued neighbour / shape updates (vanilla's CollectingNeighborUpdater) put off for an inexact chunk instead of dropped. */
    public static long queuedPutOff;
    /** Exact checks of replay scopes that found the stand-in not made yet (counted inexact, made in the background). */
    public static long exactNotReady;
    /** Physics reads outside the zones answered with air because the stand-in was not made yet. */
    public static long physicsAir;
    /** Chunks answered with air, and how many of them were swapped in the physics once their stand-in was made. */
    public static long airChunksSeen;
    public static long airSwappedReady;
    /** Chunk that the read of the queued neighbour update being run hit (NO_CHUNK = none). Server thread. */
    private static long pendingNeighbor = Long.MAX_VALUE;
    /** partWayStops by where they were caught: 0 the whole post-processing, 1 a fluid tick, 2 a shape update, 3 a replayed update. */
    public static final long[] PART_WAY_AT = new long[4];
    /** The farthest (in chunks, from the update's own chunk) that a part-way stop reached. */
    public static int partWayFarthest;
    /** Chunks checked for exact contents in the current replay scope (true = exact). Server thread. */
    private static final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap EXACT_SEEN = new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
    /** How far (blocks, horizontally) an update in a replay scope may read or change around its position. */
    public static final int REPLAY_REACH = 6;
    public static final long NO_CHUNK = Long.MAX_VALUE;

    /**
     * Thrown inside a replay scope when an update reads or changes a chunk that is not loaded and whose stand-in would not
     * be exact (preview terrain, or nothing). Caught where the update started (Deferred.apply, the post-processing of a
     * position), which puts the update off until that chunk is FULL.
     */
    public static final class ReplayDefer extends RuntimeException {
        public final long key;

        ReplayDefer(long key) {
            super(null, null, false, true); // with its stack: the first part-way stop of each kind logs where it came from
            this.key = key;
        }
    }

    private StandIns() {}

    // ---------------------------------------------------------------- lifecycle

    public static void start(MinecraftServer srv) {
        // left over only if the last world did not stop properly
        LOGGED.clear();
        loggedWrite = false;
        pendingNeighbor = NO_CHUNK;
        SyncStats.READS_OUT.set(0);
        resetStats();
        server = srv;
        pool = new BuildPool(Tuning.previewThreads(), Config.WORKER_NICE.get());
        EarlyClasses.load(pool);
        if (Features.foreignChunkSystem()) {
            RegionReads.start();
        }
        ships = ShipSupport.find();
        SkimView.LOGGER.info("skimview: stand-in chunks {} ({} thread(s){})", Features.standIn() ? "on" : "off",
                Tuning.previewThreads(), ships != null ? ", ships: " + ships.shipMod() : "");
    }

    /** Server stopping (before the levels save): every lifted chunk back to its real state, everything forgotten. */
    public static void stop() {
        ACTIVE = false;
        physicsReadDepth = 0;
        replayDepth = 0;
        zoneCount = 0;
        zoneLevel.clear();
        zonePlayer.clear();
        startCount = 0;
        startLevel.clear();
        startPlayer.clear();
        startPlayers.clear();
        activePlayers.clear();
        pendingNeighbor = NO_CHUNK;
        for (Lifter l : LIFTERS.values()) {
            l.releaseAll();
        }
        LIFTERS.clear();
        anyLifted = false;
        for (StandInStore s : STORES.values()) {
            s.clear();
        }
        STORES.clear();
        StandInStore.READS.clear();
        for (Deferred d : DEFERRED.values()) {
            try {
                d.applyAllNow();
            } catch (Throwable t) {
                logOnce("applying deferred block updates at shutdown failed", t);
            }
        }
        DEFERRED.clear();
        // applying them may have made stores again
        for (StandInStore s : STORES.values()) {
            s.clear();
        }
        STORES.clear();
        StandInStore.READS.clear();
        if (pool != null) {
            pool.shutdown();
            pool = null;
        }
        RegionReads.stop();
        ships = null;
        server = null;
    }

    public static void resetStats() {
        handedDisk = handedPreview = 0;
        syncBuilds = syncNanos = syncMaxNanos = 0;
        setBlockWaits = setBlockNanos = setBlockMaxNanos = 0;
        sectionsSwapped = 0;
        physicsReads = 0;
        postProcessScopes = 0;
        prefetchRequests = 0;
        prefetchWithdrawn = 0;
        protoStructureAnswers = 0;
        inexactDeferrals = 0;
        previewReadsInScope = 0;
        partWayStops = 0;
        queuedPutOff = 0;
        exactNotReady = 0;
        physicsAir = 0;
        startHandouts = 0;
        biomeAnswers = 0;
        airChunksSeen = 0;
        airSwappedReady = 0;
        SyncStats.resetStats();
        java.util.Arrays.fill(PART_WAY_AT, 0);
        partWayFarthest = 0;
        EXACT_SEEN.clear();
    }

    /** For M2: the source of stand-in contents for chunks that are not generated. */
    public static void setFallbackSource(@Nullable FallbackSource source) {
        fallback = source;
        for (StandInStore s : STORES.values()) {
            // The store goes away with what it handed out: swap those sections now, or they would stay stand-in terrain.
            if (ships != null && (!s.handedOut.isEmpty() || !s.pendingSwaps.isEmpty())) {
                try {
                    LongOpenHashSet keys = new LongOpenHashSet(s.handedOut);
                    keys.addAll(s.pendingSwaps);
                    LongOpenHashSet preview = new LongOpenHashSet(s.handedOutPreview);
                    preview.addAll(s.pendingSwapsPreview);
                    sectionsSwapped += ships.swapSections(s.level, new LongArrayList(keys), preview);
                } catch (Throwable t) {
                    logOnce("swapping physics sections failed", t);
                }
            }
            s.clear();
        }
        STORES.clear();
    }

    /**
     * The blocks of a chunk for a ship's physics that is handed its terrain ({@link ShipSupport#giveTerrain}): the real chunk if
     * it is loaded, else its stand-in if that is made. Else null, and the stand-in is being made. Never waits.
     */
    @Nullable
    static LevelChunk shipTerrain(ServerLevel level, long key) {
        ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(key);
        if (h != null && full(h) instanceof LevelChunk real) {
            return real;
        }
        StandInStore s = store(level);
        StandInChunk c = readyOrLive(level, s, key);
        if (c == null) {
            int x = ChunkPos.getX(key);
            int z = ChunkPos.getZ(key);
            int d = zoneDistance(level, x, z);
            boolean near = d <= Config.ZONE_RADIUS.get();
            if (s.prefetch(key, near ? BuildPool.CLASS_CRITICAL : BuildPool.CLASS_STAND_IN,
                    near ? nearScore(d, 0, server.getTickCount()) : d == Integer.MAX_VALUE ? 1e9 : (double) d * d, Config.STAND_IN_CACHE_CHUNKS.get())) {
                prefetchRequests++;
            }
        }
        return c;
    }

    /** True if stand-ins can be made where nothing is generated (only then may PLAYER tickets be dropped there). */
    public static boolean canServeUngenerated(ServerLevel level) {
        FallbackSource fb = fallback;
        return fb != null && fb.canBuild(level);
    }

    /** The worker pool (null while no server runs). Other users queue behind the stand-in contents. */
    @Nullable
    public static BuildPool pool() {
        return pool;
    }

    public static void logOnce(String what, Throwable t) {
        String key = what + ": " + t;
        if (LOGGED.size() < 1000 && LOGGED.add(key)) {
            SkimView.LOGGER.error("skimview: {} (further identical errors are not logged)", what, t);
        }
    }

    public static void logInfoOnce(String what) {
        if (LOGGED.size() < 1000 && LOGGED.add(what)) {
            SkimView.LOGGER.info("skimview: {}", what);
        }
    }

    static void logWarnOnce(String what) {
        if (LOGGED.size() < 1000 && LOGGED.add(what)) {
            SkimView.LOGGER.warn("skimview: {}", what);
        }
    }

    static void logWriteOnce(String what) {
        if (!loggedWrite) {
            loggedWrite = true;
            SkimView.LOGGER.warn("skimview: {}; further dropped writes are not logged", what, new Throwable("stack of the first dropped write"));
        }
    }

    static int physicsDepth() {
        return physicsReadDepth;
    }

    static int replayDepthNow() {
        return replayDepth;
    }

    /** skimview's disk reads of the level that have not finished (feeder and stand-ins). */
    public static int readsInFlight(ServerLevel level) {
        java.util.concurrent.atomic.AtomicInteger n = StandInStore.READS.get(level);
        return n == null ? 0 : n.get();
    }

    /** chunkMap.read for the feeder, counted with skimview's unfinished reads. */
    public static CompletableFuture<Optional<CompoundTag>> feederRead(ServerLevel level, ChunkPos pos) {
        return StandInStore.countedRead(level, pos, false);
    }

    /** The saved chunk, for the commands. */
    public static CompletableFuture<Optional<CompoundTag>> readSaved(ServerLevel level, ChunkPos pos) {
        return StandInStore.readSaved(level, pos, false);
    }

    static void countSyncBuild(long nanos) {
        syncBuilds++;
        syncNanos += nanos;
        syncMaxNanos = Math.max(syncMaxNanos, nanos);
    }

    // ---------------------------------------------------------------- per tick (called by the feeder)

    /** Start of the feeder's tick: forget last tick's active players. */
    public static void beginTick() {
        // in case a physics call threw and never reached its end
        physicsReadDepth = 0;
        replayDepth = 0;
        activePlayers.clear();
        activeVx.clear();
        activeVz.clear();
        activeRadius.clear();
        activeZone.clear();
        startPlayers.clear();
        startVx.clear();
        startVz.clear();
    }

    /**
     * An active player this tick, with its smoothed speed in chunks per second and the radius its PLAYER tickets reach
     * (-1: none).
     *
     * @param zone chunks around the player in which stand-ins are handed out
     */
    /**
     * A player that is about to become fast (the feeder treats it as fast already, it has no zone yet). Its critical path
     * is made ahead, and a chunk on it that the server thread asks for gets its stand-in if one is made already (vanilla
     * otherwise generates it and the tick waits).
     */
    public static void addStarting(ServerPlayer player, double vx, double vz) {
        startPlayers.add(player);
        startVx.add(vx);
        startVz.add(vz);
    }

    private static final ReferenceArrayList<ServerPlayer> startPlayers = new ReferenceArrayList<>();
    private static final it.unimi.dsi.fastutil.doubles.DoubleArrayList startVx = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
    private static final it.unimi.dsi.fastutil.doubles.DoubleArrayList startVz = new it.unimi.dsi.fastutil.doubles.DoubleArrayList();
    /** The starting players of the tick that ended (positions taken at its end). */
    private static final ReferenceArrayList<ServerLevel> startLevel = new ReferenceArrayList<>();
    private static final ReferenceArrayList<ServerPlayer> startPlayer = new ReferenceArrayList<>();
    private static int[] startX = new int[4];
    private static int[] startZ = new int[4];
    private static double[] startSvx = new double[4];
    private static double[] startSvz = new double[4];
    private static int startCount;
    /** Stand-ins handed out on the critical path of a starting player. */
    public static long startHandouts;
    /** Biome lookups of chunks vanilla was loading, answered from a stand-in. */
    public static long biomeAnswers;

    public static void addActive(ServerPlayer player, double vx, double vz, int loadRadius, int zone) {
        activePlayers.add(player);
        activeVx.add(vx);
        activeVz.add(vz);
        activeRadius.add(loadRadius);
        activeZone.add(zone);
    }

    /** End of the feeder's fast-travel step: zones, building ahead, lifting, the swap of physics sections. */
    public static void endTick() {
        if (server == null) {
            return;
        }
        zoneLevel.clear();
        zonePlayer.clear();
        zoneCount = 0;
        for (StandInStore st : STORES.values()) {
            st.airChunks.clear();
        }
        for (int i = 0; i < activePlayers.size(); i++) {
            ServerPlayer p = activePlayers.get(i);
            ChunkPos c = p.chunkPosition();
            if (zoneCount == zoneX.length) {
                zoneX = java.util.Arrays.copyOf(zoneX, zoneCount * 2);
                zoneR = java.util.Arrays.copyOf(zoneR, zoneCount * 2);
                zoneZ = java.util.Arrays.copyOf(zoneZ, zoneCount * 2);
            }
            zoneLevel.add(p.serverLevel());
            zonePlayer.add(p);
            zoneX[zoneCount] = c.x;
            zoneR[zoneCount] = activeZone.getInt(i);
            zoneZ[zoneCount] = c.z;
            zoneCount++;
        }
        ACTIVE = zoneCount > 0;
        startLevel.clear();
        startPlayer.clear();
        startCount = 0;
        for (int i = 0; i < startPlayers.size(); i++) {
            ServerPlayer p = startPlayers.get(i);
            if (startCount == startX.length) {
                startX = java.util.Arrays.copyOf(startX, startCount * 2);
                startZ = java.util.Arrays.copyOf(startZ, startCount * 2);
                startSvx = java.util.Arrays.copyOf(startSvx, startCount * 2);
                startSvz = java.util.Arrays.copyOf(startSvz, startCount * 2);
            }
            ChunkPos c = p.chunkPosition();
            startLevel.add(p.serverLevel());
            startPlayer.add(p);
            startX[startCount] = c.x;
            startZ[startCount] = c.z;
            startSvx[startCount] = startVx.getDouble(i);
            startSvz[startCount] = startVz.getDouble(i);
            startCount++;
        }

        try {
            prefetch();
        } catch (Throwable t) {
            logOnce("building stand-ins ahead failed", t);
        }
        try {
            lift();
        } catch (Throwable t) {
            logOnce("lifting chunks failed", t);
        }
        if (ships != null) {
            ships.giveTerrain(new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>(zoneLevel));
        }
        try {
            swap();
        } catch (Throwable t) {
            logOnce("swapping physics sections failed", t);
        }
        for (Deferred d : DEFERRED.values()) {
            try {
                d.replay();
            } catch (Throwable t) {
                logOnce("applying deferred block updates failed", t);
            }
        }
    }

    /** Chebyshev radius of the ground around a fast player that is built and sent before anything else (the 9x9). */
    public static final int NEAR_RADIUS = 4;
    /** The ground also reaches this far ahead along the path (seconds at the current speed, at most NEAR_AHEAD_MAX chunks), 3 wide. */
    private static final double NEAR_AHEAD_SECONDS = 1.0;
    private static final int NEAR_AHEAD_MAX = 8;

    /** Ticks per generation of near scores, and how much one generation outweighs distance (more than any near d²). */
    private static final int NEAR_GEN_TICKS = 4;
    private static final double NEAR_GEN_WEIGHT = 256.0;

    /**
     * Pool score of a chunk of the ground next to a player ({@code dx}, {@code dz} from its chunk) asked for at server
     * tick {@code tick}: what is near now goes before what was near a moment ago, then nearest first. Scores of jobs that
     * are still near are renewed every generation (they are promoted), so only the ground the player left behind keeps
     * an old, worse score (after a jump of many chunks in a few ticks the old ground does not go first).
     */
    public static double nearScore(int dx, int dz, int tick) {
        return dx * dx + dz * dz - NEAR_GEN_WEIGHT * (tick / NEAR_GEN_TICKS);
    }

    /** Seconds (at most CRITICAL_AHEAD_MAX chunks) of the path ahead whose stand-ins are made before anything else, 3 wide. */
    private static final double CRITICAL_AHEAD_SECONDS = 1.0;
    private static final int CRITICAL_AHEAD_MAX = 16;

    /**
     * True if the server thread will soon need the stand-in of a chunk {@code dx}, {@code dz} from the player's chunk: it
     * is next to the player (Chebyshev 1: the player, its seat and its ship, entity movement and collisions), or on its
     * path just ahead, 3 wide. {@code vx}, {@code vz}: speed in chunks per second.
     */
    public static boolean isCritical(int dx, int dz, double vx, double vz) {
        if (Math.max(Math.abs(dx), Math.abs(dz)) <= 1) {
            return true;
        }
        double sp = Math.sqrt(vx * vx + vz * vz);
        if (sp < 1e-6) {
            return false;
        }
        double along = (dx * vx + dz * vz) / sp;
        double cross = Math.abs(dx * vz - dz * vx) / sp;
        return along > 0 && along <= Math.min(CRITICAL_AHEAD_MAX, sp * CRITICAL_AHEAD_SECONDS) + 0.5 && cross <= 1.5;
    }

    /**
     * True if a chunk {@code dx}, {@code dz} from the player's chunk is part of the ground next to it: within
     * NEAR_RADIUS, or on its path just ahead. {@code vx}, {@code vz}: speed in chunks per second.
     */
    public static boolean isNear(int dx, int dz, double vx, double vz) {
        if (Math.max(Math.abs(dx), Math.abs(dz)) <= NEAR_RADIUS) {
            return true;
        }
        double sp = Math.sqrt(vx * vx + vz * vz);
        if (sp < 1e-6) {
            return false;
        }
        double along = (dx * vx + dz * vz) / sp;
        double cross = Math.abs(dx * vz - dz * vx) / sp;
        return along > 0 && along <= Math.min(NEAR_AHEAD_MAX, sp * NEAR_AHEAD_SECONDS) + 0.5 && cross <= 1.5;
    }

    /**
     * Around each active player and along its path 1.5 s ahead, nearest first. The radius is 3, or one more than the
     * chunks vanilla fully loads around the player (ticket radius + 2), whose block ticks read their neighbours. The
     * ground next to the player goes ahead of everything else in the pool; builds that have not started and are no
     * longer wanted (the player went past them) are withdrawn.
     */
    private static void prefetch() {
        if (activePlayers.isEmpty() && startCount == 0) {
            for (StandInStore s : STORES.values()) {
                s.retain(key -> ships != null && ships.wantsTerrain(s.level, key), key -> false);
            }
            return;
        }
        int capacity = Config.STAND_IN_CACHE_CHUNKS.get();
        // Keep the set well inside the cache, or the players' areas push each other out every tick.
        int limit = Math.max(1, capacity * 3 / 4 / Math.max(1, activePlayers.size()));
        Reference2ObjectOpenHashMap<StandInStore, LongOpenHashSet> wanted = new Reference2ObjectOpenHashMap<>();
        int tick = server.getTickCount();
        for (int i = 0; i < activePlayers.size(); i++) {
            ServerPlayer p = activePlayers.get(i);
            ServerLevel level = p.serverLevel();
            StandInStore store = store(level);
            LongOpenHashSet wantedHere = wanted.computeIfAbsent(store, k -> new LongOpenHashSet());
            ChunkPos c = p.chunkPosition();
            // a foreign chunk system loads what it can keep up with, whatever the radius of the tickets says
            int pr = Features.foreignChunkSystem() ? Math.min(Config.ZONE_RADIUS.get(), 3)
                    : Math.min(Config.ZONE_RADIUS.get(), Math.max(3, activeRadius.getInt(i) + 3));
            double svx = activeVx.getDouble(i);
            double svz = activeVz.getDouble(i);
            double vx = svx * 1.5;
            double vz = svz * 1.5;
            int steps = Math.max(1, (int) Math.ceil(Math.sqrt(vx * vx + vz * vz)));
            Long2DoubleOpenHashMap want = new Long2DoubleOpenHashMap();
            int lastX = 0;
            int lastZ = 0;
            for (int s = 0; s <= steps; s++) {
                int px = c.x + (int) Math.round(vx * s / steps);
                int pz = c.z + (int) Math.round(vz * s / steps);
                for (int x = px - pr; x <= px + pr; x++) {
                    for (int z = pz - pr; z <= pz + pr; z++) {
                        if (s > 0 && Math.abs(x - lastX) <= pr && Math.abs(z - lastZ) <= pr) {
                            continue; // the step before had it
                        }
                        double dx = x - c.x;
                        double dz = z - c.z;
                        want.put(ChunkPos.asLong(x, z), dx * dx + dz * dz);
                    }
                }
                lastX = px;
                lastZ = pz;
            }
            // the critical path reaches further ahead than the rest: those come first in the list (score below 0)
            double sp = Math.sqrt(svx * svx + svz * svz);
            double ahead = Math.min(CRITICAL_AHEAD_MAX, sp * CRITICAL_AHEAD_SECONDS) + 1;
            int csteps = Math.max(1, (int) Math.ceil(ahead));
            for (int s = 0; s <= csteps; s++) {
                double f = sp < 1e-6 ? 0 : ahead * s / csteps / sp;
                int px = c.x + (int) Math.round(svx * f);
                int pz = c.z + (int) Math.round(svz * f);
                for (int x = px - 1; x <= px + 1; x++) {
                    for (int z = pz - 1; z <= pz + 1; z++) {
                        if (isCritical(x - c.x, z - c.z, svx, svz)) {
                            double dx = x - c.x;
                            double dz = z - c.z;
                            want.put(ChunkPos.asLong(x, z), dx * dx + dz * dz - 1e6);
                        }
                    }
                }
            }
            long[] keys = want.keySet().toLongArray();
            if (keys.length > limit) {
                // nearest first
                it.unimi.dsi.fastutil.longs.LongArrays.quickSort(keys, (a, b) -> Double.compare(want.get(a), want.get(b)));
            }
            ChunkMap map = level.getChunkSource().chunkMap;
            for (int k = 0; k < keys.length && k < limit; k++) {
                long key = keys[k];
                wantedHere.add(key);
                if (nothingToBuild(level, map, store, key)) {
                    continue;
                }
                int kdx = ChunkPos.getX(key) - c.x;
                int kdz = ChunkPos.getZ(key) - c.z;
                boolean critical = isCritical(kdx, kdz, svx, svz);
                boolean near = !critical && isNear(kdx, kdz, svx, svz);
                if (store.prefetch(key, critical ? BuildPool.CLASS_CRITICAL : near ? BuildPool.CLASS_NEAR : BuildPool.CLASS_STAND_IN,
                        critical || near ? nearScore(kdx, kdz, tick) : want.get(key), capacity)) {
                    prefetchRequests++;
                }
            }
        }
        // starting players: only their critical path
        for (int i = 0; i < startCount; i++) {
            ServerLevel level = startLevel.get(i);
            StandInStore store = store(level);
            LongOpenHashSet wantedHere = wanted.computeIfAbsent(store, k -> new LongOpenHashSet());
            ChunkMap map = level.getChunkSource().chunkMap;
            double svx = startSvx[i];
            double svz = startSvz[i];
            double sp = Math.sqrt(svx * svx + svz * svz);
            double ahead = Math.min(CRITICAL_AHEAD_MAX, sp * CRITICAL_AHEAD_SECONDS) + 1;
            int csteps = Math.max(1, (int) Math.ceil(ahead));
            for (int s = 0; s <= csteps; s++) {
                double f = sp < 1e-6 ? 0 : ahead * s / csteps / sp;
                int px = startX[i] + (int) Math.round(svx * f);
                int pz = startZ[i] + (int) Math.round(svz * f);
                for (int x = px - 1; x <= px + 1; x++) {
                    for (int z = pz - 1; z <= pz + 1; z++) {
                        int kdx = x - startX[i];
                        int kdz = z - startZ[i];
                        long key = ChunkPos.asLong(x, z);
                        if (!isCritical(kdx, kdz, svx, svz) || !wantedHere.add(key) || nothingToBuild(level, map, store, key)) {
                            continue;
                        }
                        if (store.prefetch(key, BuildPool.CLASS_CRITICAL, nearScore(kdx, kdz, tick), capacity)) {
                            prefetchRequests++;
                        }
                    }
                }
            }
        }
        for (StandInStore s : STORES.values()) {
            LongOpenHashSet w = wanted.get(s);
            s.lastWanted = w != null ? w : new LongOpenHashSet();
            prefetchWithdrawn += s.retain(key -> (w != null && w.contains(key)) || (ships != null && ships.wantsTerrain(s.level, key)),
                    key -> inZone(s.level, ChunkPos.getX(key), ChunkPos.getZ(key)));
        }
    }

    /** The chunk needs no stand-in built ahead: the real one is there, or its stand-in comes from the chunk in memory. */
    private static boolean nothingToBuild(ServerLevel level, ChunkMap map, StandInStore store, long key) {
        if (Features.foreignChunkSystem()) {
            // C2ME locks the holders, and its low priority threads may hold such a lock for long: not one is asked for here that
            // is not needed. A known entry is dropped when its chunk loads; else the holders published once per tick will do
            // (a chunk in memory goes before what is built here, see readyOrLive).
            if (store.contains(key)) {
                return false;
            }
            ChunkHolder h = map.visibleChunkMap.get(key);
            return h != null && full(h) instanceof LevelChunk;
        }
        // in memory below FULL: newer than the disk may be, and needs no read
        return useReal(map, key) || (!store.contains(key) && fromLive(level, store, key) != null);
    }

    /** Radius 2 around active players, plus the chunks under ships in a zone. */
    private static void lift() {
        if (activePlayers.isEmpty() && !anyLifted) {
            return;
        }
        // Rewrite vanilla's notifications already while the sets change (a listener may cause more of them).
        anyLifted = true;
        Reference2ObjectOpenHashMap<ServerLevel, LongOpenHashSet> targets = new Reference2ObjectOpenHashMap<>();
        for (int i = 0; i < activePlayers.size(); i++) {
            ServerPlayer p = activePlayers.get(i);
            LongOpenHashSet set = targets.computeIfAbsent(p.serverLevel(), k -> new LongOpenHashSet());
            around(set, p.chunkPosition(), 2);
            if (p.isPassenger()) { // its position follows the vehicle's only once per tick
                around(set, p.getRootVehicle().chunkPosition(), 2);
            }
        }
        for (Lifter l : LIFTERS.values()) { // a vehicle that got onto stand-ins before its rider counts as active
            for (ServerPlayer p : l.isEmpty() ? List.<ServerPlayer>of() : l.level.players()) {
                if (p.isPassenger() && l.contains(p.getRootVehicle().chunkPosition().toLong()) && !activePlayers.contains(p)) {
                    around(targets.computeIfAbsent(l.level, k -> new LongOpenHashSet()), p.getRootVehicle().chunkPosition(), 1);
                }
            }
        }
        if (ships != null) {
            for (Map.Entry<ServerLevel, LongOpenHashSet> e : targets.entrySet()) {
                try {
                    ships.addShipChunks(e.getKey(), e.getValue());
                } catch (Throwable t) {
                    logOnce("reading the ships failed", t);
                }
            }
        }
        // levels that had lifted chunks and now have none
        for (Lifter l : LIFTERS.values()) {
            if (!targets.containsKey(l.level) && !l.isEmpty()) {
                l.update(new LongOpenHashSet());
            }
        }
        for (Map.Entry<ServerLevel, LongOpenHashSet> e : targets.entrySet()) {
            ChunkMap map = e.getKey().getChunkSource().chunkMap;
            Lifter l = LIFTERS.get(map);
            if (l == null) {
                l = new Lifter(e.getKey());
                LIFTERS.put(map, l);
            }
            l.update(e.getValue());
        }
        boolean any = false;
        for (Lifter l : LIFTERS.values()) {
            any |= !l.isEmpty();
        }
        anyLifted = any;
    }

    private static void around(LongOpenHashSet set, ChunkPos c, int r) {
        for (int x = c.x - r; x <= c.x + r; x++) {
            for (int z = c.z - r; z <= c.z + r; z++) {
                set.add(ChunkPos.asLong(x, z));
            }
        }
    }

    /**
     * The server is about to move the vehicle a player steers to x, z. In a chunk that only has a stand-in the entity manager
     * would hide it, and the client would lose it while the player still sits in it on the server (players themselves are
     * never hidden). So the chunks on the way are lifted first: {@link #lift} runs once per tick and goes by the
     * position the player had then, and after a pause of the server many moves come in one tick.
     */
    public static void beforeVehicleMove(ServerPlayer player, double x, double z) {
        if (zoneCount == 0 && startCount == 0) {
            return;
        }
        try {
            ServerLevel level = player.serverLevel();
            ChunkPos from = player.getRootVehicle().chunkPosition();
            int tx = SectionPos.blockToSectionCoord(x);
            int tz = SectionPos.blockToSectionCoord(z);
            if (!activePlayers.contains(player) && !inZone(level, tx, tz) && !(startCount > 0 && onStartPath(level, tx, tz))) {
                return;
            }
            if (Math.abs(tx - from.x) > 16 || Math.abs(tz - from.z) > 16) {
                from = new ChunkPos(tx, tz); // moved by something else
            }
            Lifter l = LIFTERS.computeIfAbsent(level.getChunkSource().chunkMap, k -> new Lifter(level));
            anyLifted = true;
            for (int cx = Math.min(from.x, tx) - 1; cx <= Math.max(from.x, tx) + 1; cx++) {
                for (int cz = Math.min(from.z, tz) - 1; cz <= Math.max(from.z, tz) + 1; cz++) {
                    l.add(ChunkPos.asLong(cx, cz));
                }
            }
        } catch (Throwable t) {
            logOnce("keeping a vehicle visible failed", t);
        }
    }

    /** The server has moved the vehicle: its riders follow at once, as chunk loading goes by the position of the player. */
    public static void afterVehicleMove(ServerPlayer player) {
        if (!anyLifted) {
            return;
        }
        try {
            Lifter l = LIFTERS.get(player.serverLevel().getChunkSource().chunkMap);
            Entity v = player.getRootVehicle();
            if (l != null && l.contains(v.chunkPosition().toLong())) {
                seat(v);
            }
        } catch (Throwable t) {
            logOnce("moving the riders of a vehicle failed", t);
        }
    }

    private static void seat(Entity vehicle) {
        for (Entity rider : vehicle.getPassengers()) {
            vehicle.positionRider(rider);
            seat(rider);
        }
    }

    private static void swap() {
        for (StandInStore s : STORES.values()) {
            if (!s.airPending.isEmpty()) {
                airReady(s);
            }
            if (s.pendingSwaps.isEmpty()) {
                continue;
            }
            LongArrayList keys = new LongArrayList(s.pendingSwaps);
            LongOpenHashSet preview = new LongOpenHashSet(s.pendingSwapsPreview);
            s.pendingSwaps.clear();
            s.pendingSwapsPreview.clear();
            if (ships != null) {
                sectionsSwapped += ships.swapSections(s.level, keys, preview);
            }
        }
    }

    /**
     * Chunks the physics of a ship mod got air for: as soon as the stand-in is made, the sections next to them are redone (as when the real
     * chunk loads), so the physics sees the stand-in terrain and not air until the real chunk comes. One whose build went
     * away is asked for again.
     */
    private static void airReady(StandInStore s) {
        ChunkMap map = s.level.getChunkSource().chunkMap;
        LongIterator it = s.airPending.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            if (realLoaded(map, key)) {
                it.remove(); // onRealLoad swaps it
                continue;
            }
            if (s.getIfReady(key) != null) {
                it.remove();
                s.pendingSwaps.add(key);
                s.pendingSwapsPreview.add(key);
                airSwappedReady++;
                continue;
            }
            if (s.failed(key)) {
                it.remove(); // nothing to swap to; the real chunk swaps it when it loads
                continue;
            }
            if (!s.contains(key)) {
                int d = zoneDistance(s.level, ChunkPos.getX(key), ChunkPos.getZ(key));
                if (s.prefetch(key, BuildPool.CLASS_STAND_IN, d == Integer.MAX_VALUE ? 1e9 : (double) d * d, Config.STAND_IN_CACHE_CHUNKS.get())) {
                    s.keep(key);
                    prefetchRequests++;
                }
            }
        }
    }

    // ---------------------------------------------------------------- queries for the feeder

    /** True if every chunk within {@code r} of the centre has its real chunk loaded. */
    public static boolean allRealLoaded(ServerLevel level, int cx, int cz, int r) {
        ChunkMap map = level.getChunkSource().chunkMap;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                if (!realLoaded(map, ChunkPos.asLong(x, z))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** True if the chunk is known to have no full chunk on disk, and its real chunk is not loaded. */
    public static boolean knownUngenerated(ServerLevel level, long key) {
        StandInStore s = STORES.get(level);
        return s != null && !realLoaded(level.getChunkSource().chunkMap, key) && s.knownUngenerated(key);
    }

    // ---------------------------------------------------------------- hooks

    /**
     * ServerChunkCache.getChunk missed its cache on the server thread and is about to wait for the chunk.
     *
     * @return the stand-in to return instead, or null to go on as vanilla
     */
    @Nullable
    public static LevelChunk onChunkMiss(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load) {
        if (status == ChunkStatus.BIOMES) {
            return biomeStandIn(cache, x, z);
        }
        if (!load) {
            return status == ChunkStatus.FULL && Features.foreignChunkSystem() ? pendingStandIn(cache, x, z) : null;
        }
        try {
            ServerLevel level = (ServerLevel) cache.getLevel();
            if (status != ChunkStatus.FULL) {
                // a lower status (e.g. structure lookups): the saved full chunk with its structure data will do
                ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(ChunkPos.asLong(x, z));
                if (h != null && present(h, status) != null) {
                    return null;
                }
                SyncStats.site = SyncStats.SITE_LOWER;
                LevelChunk c = inZone(level, x, z) ? standIn(level, x, z) : inOuterZone(level, x, z) ? readyStandIn(level, x, z) : null;
                if (!(c instanceof StandInChunk sc)) {
                    return null;
                }
                if (sc.origin() == StandInContent.Origin.PREVIEW) {
                    // Nothing saved: answer "no structure here yet" to the question which structures reach into this chunk
                    // (some mods ask it every tick for each player). Starts are not answered, so /locate still works them
                    // out. A chunk saved part way has its references on disk: vanilla reads them from there.
                    if (!sc.protoOnDisk()) {
                        return status == ChunkStatus.STRUCTURE_REFERENCES ? c : null;
                    }
                    // Saved part way: once it got as far as the lookup needs, its saved structure data answers it (vanilla
                    // would load the saved chunk for the same data and wait for the disk).
                    if ((status == ChunkStatus.STRUCTURE_STARTS || status == ChunkStatus.STRUCTURE_REFERENCES) && sc.protoAnswers(status)) {
                        protoStructureAnswers++;
                        return c;
                    }
                    return null;
                }
                return sc.hasStructures() && sc.origin() == StandInContent.Origin.DISK ? c : null;
            }
            if (inReplayScope() && physicsReadsHandled(level)) {
                return exactOrDefer(level, x, z);
            }
            if (!inZone(level, x, z)) {
                if (startCount > 0 && onStartPath(level, x, z)) {
                    LevelChunk c = readyStandIn(level, x, z);
                    if (c != null) {
                        startHandouts++;
                        return c;
                    }
                }
                if (inOuterZone(level, x, z)) {
                    LevelChunk c = readyStandIn(level, x, z);
                    if (c != null) {
                        return c;
                    }
                }
                if ((physicsReadDepth > 0 || replayDepth > 0) && physicsReadsHandled(level)) {
                    // a ship mod's physics reads blocks next to a changed block or a section it adds. At the rim of the loaded
                    // area that is a chunk to generate, whose arrival changes blocks next to the following one, and so
                    // on: it gets a stand-in instead, wherever it is. Only one that is made already: far from every
                    // player it is not worth building on the server thread. Until it is made (in the background), air,
                    // counted as preview terrain (the physics sections next to it are redone once the stand-in is made, and
                    // again when the real chunk loads).
                    LevelChunk c = readyStandIn(level, x, z);
                    if (c == null) {
                        c = airStandIn(level, x, z);
                    }
                    if (c != null) {
                        physicsReads++;
                    }
                    return c;
                }
                return null;
            }
            SyncStats.site = SyncStats.SITE_ZONE;
            return standIn(level, x, z);
        } catch (ReplayDefer d) {
            throw d;
        } catch (Throwable t) {
            logOnce("handing out a stand-in chunk failed", t);
            return null;
        }
    }

    /**
     * The FULL chunk "only if it is loaded" (a mob looking for blocks around it): vanilla waits all the same if the chunk has a
     * ticket and is not finished, and hands it out then. With C2ME many more chunks around the player are in that state, for
     * longer. A stand-in that is made already answers it. Otherwise vanilla's way.
     */
    @Nullable
    private static LevelChunk pendingStandIn(ServerChunkCache cache, int x, int z) {
        try {
            ServerLevel level = (ServerLevel) cache.getLevel();
            if (inReplayScope() || !inOuterZone(level, x, z) || !physicsReadsHandled(level)) {
                return null;
            }
            ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(ChunkPos.asLong(x, z));
            if (h == null || h.getTicketLevel() > ChunkLevel.byStatus(ChunkStatus.FULL)) {
                return null; // vanilla does not wait then: there is no chunk
            }
            return readyStandIn(level, x, z);
        } catch (Throwable t) {
            logOnce("answering a lookup of a chunk that is not finished failed", t);
            return null;
        }
    }

    /**
     * A biome lookup (getNoiseBiome asks for BIOMES, also without loading) of a chunk vanilla is loading or generating
     * right now would wait for it. Near an active player, a stand-in that is made already answers it instead (its biomes
     * are the saved ones, or the ones the generator's biome source gives, as vanilla's). Otherwise vanilla's way.
     */
    @Nullable
    private static LevelChunk biomeStandIn(ServerChunkCache cache, int x, int z) {
        try {
            ServerLevel level = (ServerLevel) cache.getLevel();
            if (server == null || !server.isSameThread() || !(inZone(level, x, z) || inOuterZone(level, x, z)) || !physicsReadsHandled(level)) {
                return null;
            }
            ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(ChunkPos.asLong(x, z));
            if (h == null || present(h, ChunkStatus.BIOMES) != null) {
                return null; // vanilla does not wait then
            }
            LevelChunk c = readyStandIn(level, x, z);
            if (c != null) {
                biomeAnswers++;
            }
            return c;
        } catch (Throwable t) {
            logOnce("answering a biome lookup from a stand-in failed", t);
            return null;
        }
    }

    /**
     * A replay scope reads (or is about to change) a chunk that is not loaded. Only an exact stand-in will do: one made
     * from the saved full chunk or from the chunk in memory. Otherwise the update is put off (ReplayDefer); it must not be
     * decided from preview terrain, and the chunk must not be generated here and waited for.
     *
     * @return null if the real chunk can be had without waiting (vanilla hands it out), else the exact stand-in
     */
    @Nullable
    private static LevelChunk exactOrDefer(ServerLevel level, int x, int z) {
        long key = ChunkPos.asLong(x, z);
        if (useReal(level.getChunkSource().chunkMap, key) || (ships != null && ships.inPlot(level, x, z))) {
            return null;
        }
        StandInStore s = store(level);
        StandInChunk c = exactIfReady(level, s, key);
        if (c != null) {
            handed(s, c, key);
            return c;
        }
        inexactDeferrals++;
        throw new ReplayDefer(key);
    }

    /**
     * The exact stand-in of a chunk that is not loaded (from the saved full chunk, or the chunk in memory), only if it is
     * made already: the server thread does not read or build for a replay scope. If nothing is known yet, it is read and
     * made in the background, and the chunk counts as inexact until then (the update is put off, as for preview terrain).
     */
    @Nullable
    private static StandInChunk exactIfReady(ServerLevel level, StandInStore s, long key) {
        StandInChunk c = readyOrLive(level, s, key);
        if (c == null) {
            // behind the stand-ins around the players (their scores are squared distances within the zone)
            if (!s.knownUngenerated(key) && s.prefetch(key, BuildPool.CLASS_STAND_IN, 1e6, Config.STAND_IN_CACHE_CHUNKS.get())) {
                s.keep(key);
                prefetchRequests++;
            }
            exactNotReady++;
            return null;
        }
        return c.origin() == StandInContent.Origin.DISK ? c : null;
    }

    /**
     * In a replay scope: the first chunk within {@link #REPLAY_REACH} blocks of {@code pos} that has no exact contents
     * (not loaded, and no saved full chunk), or {@link #NO_CHUNK}. An update there is put off until that chunk is FULL
     * before it starts, so it does not stop part way. Server thread.
     */
    public static long firstInexactNear(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel sl) || !inReplayScope() || !physicsReadsHandled(sl)) {
            return NO_CHUNK;
        }
        int x0 = (pos.getX() - REPLAY_REACH) >> 4;
        int x1 = (pos.getX() + REPLAY_REACH) >> 4;
        int z0 = (pos.getZ() - REPLAY_REACH) >> 4;
        int z1 = (pos.getZ() + REPLAY_REACH) >> 4;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                if (!exactNow(sl, x, z)) {
                    inexactDeferrals++;
                    return ChunkPos.asLong(x, z);
                }
            }
        }
        return NO_CHUNK;
    }

    private static boolean exactNow(ServerLevel level, int x, int z) {
        long key = ChunkPos.asLong(x, z);
        if (useReal(level.getChunkSource().chunkMap, key) || (ships != null && ships.inPlot(level, x, z))) {
            return true;
        }
        if (EXACT_SEEN.containsKey(key)) {
            return EXACT_SEEN.get(key);
        }
        StandInStore s = store(level);
        boolean exact = exactIfReady(level, s, key) != null;
        EXACT_SEEN.put(key, exact);
        return exact;
    }

    /** An update in a replay scope was stopped part way (see {@link #partWayStops}). */
    public static void countPartWay(int at, @Nullable BlockPos pos, ReplayDefer d, Throwable t) {
        partWayStops++;
        PART_WAY_AT[at]++;
        if (pos != null) {
            int far = Math.max(Math.abs(ChunkPos.getX(d.key) - (pos.getX() >> 4)), Math.abs(ChunkPos.getZ(d.key) - (pos.getZ() >> 4)));
            partWayFarthest = Math.max(partWayFarthest, far);
        }
        if (LOGGED.size() < 1000 && LOGGED.add("part way " + at)) {
            SkimView.LOGGER.info("skimview: an update in a replay scope stopped part way at chunk {} (update at {}); first of its kind, for diagnosis",
                    new ChunkPos(d.key), pos, t);
        }
    }

    /** A replay scope is open and this is not one of a ship mod's physics reads (which only collide, never change blocks). */
    static boolean inReplayScope() {
        return replayDepth > 0 && physicsReadDepth == 0 && server != null && server.isSameThread();
    }

    /**
     * Deferred updates of a chunk outside every zone are being applied. What they read further out is not loaded (and
     * often not generated); loading it there would wait for it and set off the same next door. So while this lasts, reads
     * get stand-ins and updates that reach unloaded chunks are deferred again, as in a zone.
     */
    static void enterReplay() {
        if (replayDepth++ == 0) {
            EXACT_SEEN.clear();
        }
    }

    /**
     * LevelChunk.postProcessGeneration is about to run: a chunk generated a moment ago becomes ticking and its pending
     * fluids flow. Vanilla loads (generates) the chunk next door for what they touch there and waits for it, and while it
     * waits the next chunk's post-processing runs and does the same. Handled like applying deferred updates.
     *
     * @return true if exitReplay must be called afterwards
     */
    public static boolean enterPostProcess(Level level) {
        if (server == null || !(level instanceof ServerLevel sl) || !physicsReadsHandled(sl)) {
            return false;
        }
        if (replayDepth++ == 0) {
            EXACT_SEEN.clear();
        }
        postProcessScopes++;
        return true;
    }

    /** Closes the replay scope for a moment (vanilla behaviour inside); returns what resumeReplay needs. Server thread. */
    public static int suspendReplay() {
        int d = replayDepth;
        replayDepth = 0;
        return d;
    }

    public static void resumeReplay(int depth) {
        replayDepth = depth;
    }

    public static void exitReplay() {
        if (replayDepth > 0) {
            replayDepth--;
        }
    }

    /** True while a player is about to become fast (see addStarting). */
    public static boolean starting() {
        return startCount > 0;
    }

    /** True if the hooks must look closer: a zone exists, a ship mod's physics is reading blocks, or a replay scope is open. */
    public static boolean hookNeeded() {
        return ACTIVE || startCount > 0 || physicsReadDepth > 0 || replayDepth > 0;
    }

    /** True on the thread of the running server. */
    public static boolean onServerThread() {
        MinecraftServer srv = server;
        return srv != null && srv.isSameThread();
    }

    /** True if a collision check may need a stand-in (see onCollision). */
    public static boolean collisionHookNeeded() {
        return ACTIVE || startCount > 0;
    }

    /** onCollision for Lithium's collision code, which takes the chunk itself. */
    @Nullable
    public static ChunkAccess onLithiumCollision(Level level, int x, int z) {
        return onCollision(level, x, z) instanceof ChunkAccess c ? c : null;
    }

    /** Start of a ship mod's physics call that reads blocks (any thread; only the server thread counts). */
    public static void enterPhysicsRead() {
        MinecraftServer srv = server;
        if (srv != null && srv.isSameThread()) {
            physicsReadDepth++;
        }
    }

    /** End of a ship mod's physics call that reads blocks. */
    public static void exitPhysicsRead() {
        MinecraftServer srv = server;
        if (srv != null && srv.isSameThread() && physicsReadDepth > 0) {
            physicsReadDepth--;
        }
    }

    private static boolean physicsReadsHandled(ServerLevel level) {
        return server != null && server.isSameThread() && Config.ENABLED.get() && Features.standIn()
                && Dimensions.handled(level);
    }

    /**
     * Start of Level.getChunkForCollisions (server thread): in a zone, when the real chunk cannot be had right away, the
     * stand-in. null = go on as vanilla.
     */
    @Nullable
    public static BlockGetter onCollision(Level level, int x, int z) {
        if (!(level instanceof ServerLevel sl) || !sl.getServer().isSameThread()) {
            return null;
        }
        try {
            if (!inZone(sl, x, z)) {
                if (startCount > 0 && onStartPath(sl, x, z)) {
                    LevelChunk c = readyStandIn(sl, x, z);
                    if (c != null) {
                        startHandouts++;
                        return c;
                    }
                }
                return inOuterZone(sl, x, z) ? readyStandIn(sl, x, z) : null;
            }
            SyncStats.site = SyncStats.SITE_COLLISION;
            return standIn(sl, x, z);
        } catch (Throwable t) {
            logOnce("handing out a stand-in chunk for collisions failed", t);
            return null;
        }
    }

    /**
     * Start of Level.setBlock: a write must go to the real chunk, so in a zone the real chunk is loaded first (waiting
     * for it). Without this the change would be dropped by the stand-in.
     */
    public static void beforeSetBlock(Level level, BlockPos pos) {
        if (!(level instanceof ServerLevel sl) || !sl.getServer().isSameThread() || sl.isOutsideBuildHeight(pos)) {
            return;
        }
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        try {
            if (inReplayScope() && physicsReadsHandled(sl)) {
                // a change decided in a replay scope: only to a chunk that is loaded or exactly known (it is loaded
                // from disk then); else the update is put off
                exactOrDefer(sl, x, z);
            }
            if (!(inZone(sl, x, z) || (startCount > 0 && onStartPath(sl, x, z))) || (ships != null && ships.inPlot(sl, x, z))) {
                return;
            }
            ServerChunkCache cache = sl.getChunkSource();
            if (useReal(cache.chunkMap, ChunkPos.asLong(x, z))) {
                return;
            }
            long t0 = System.nanoTime();
            // Does not go through getChunk, so no stand-in is handed out here.
            waitForReal(cache, x, z);
            long ns = System.nanoTime() - t0;
            setBlockWaits++;
            setBlockNanos += ns;
            setBlockMaxNanos = Math.max(setBlockMaxNanos, ns);
            SyncStats.waitedForReal(x, z, ns);
        } catch (ReplayDefer d) {
            throw d;
        } catch (Throwable t) {
            logOnce("loading the real chunk before a block change failed", t);
        }
    }

    /**
     * Loads the real chunk and waits for it. While the server thread waits it runs other chunks' tasks; those are not part of
     * the scopes that are open here. With a foreign chunk system they must not see them: a ReplayDefer thrown inside such a
     * task would make it take that chunk for broken.
     */
    private static CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> waitForReal(ServerChunkCache cache, int x, int z) {
        if (!Features.foreignChunkSystem()) {
            // 1.20.1: asked for a FULL chunk at once, vanilla does not know yet that its neighbours are saved ones too, takes them for
            // chunks to generate and reads all 17x17 chunks around it (0.4 to 1.3 s). With the 3x3 read first it only needs those.
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    cache.getChunkFuture(x + dx, z + dz, ChunkStatus.EMPTY, true);
                }
            }
            return cache.getChunkFuture(x, z, ChunkStatus.FULL, true);
        }
        int replay = replayDepth;
        int physics = physicsReadDepth;
        replayDepth = 0;
        physicsReadDepth = 0;
        try {
            return cache.getChunkFuture(x, z, ChunkStatus.FULL, true);
        } finally {
            replayDepth = replay;
            physicsReadDepth = physics;
        }
    }

    /** The real chunk, loaded now if it is not (waits for it; never a stand-in). null off the server thread or on failure. */
    @Nullable
    static LevelChunk loadReal(ServerLevel level, ChunkPos pos) {
        if (server == null || !server.isSameThread()) {
            return null;
        }
        try {
            // loaded, or being loaded right now (Forge hands that out): no wait
            LevelChunk now = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (now != null && !(now instanceof StandInChunk)) {
                return now;
            }
            long t0 = System.nanoTime();
            // Does not go through getChunk, so no stand-in is handed out here.
            ChunkAccess c = waitForReal(level.getChunkSource(), pos.x, pos.z).join().left().orElse(null);
            long ns = System.nanoTime() - t0;
            setBlockWaits++;
            setBlockNanos += ns;
            setBlockMaxNanos = Math.max(setBlockMaxNanos, ns);
            SyncStats.waitedForReal(pos.x, pos.z, ns);
            return c instanceof LevelChunk lc && !(lc instanceof StandInChunk) ? lc : null;
        } catch (Throwable t) {
            logOnce("loading the real chunk for a block change failed", t);
            return null;
        }
    }

    /** ChunkMap.onFullChunkStatusChange is about to tell its listeners {@code status}. Server thread. */
    public static FullChunkStatus onStatusChange(ChunkMap map, ServerLevel level, ChunkPos pos, FullChunkStatus status) {
        ChunkSystemCheck.onStatus(level, pos, status);
        if (server == null || !server.isSameThread()) {
            return status;
        }
        if (status.isOrAfter(FullChunkStatus.FULL) && realLoaded(map, pos.toLong())) {
            // also a chunk that was FULL before and comes back without ChunkEvent.Load. Not the ENTITY_TICKING the
            // Lifter tells about a chunk whose real chunk is not loaded.
            onRealLoad(level, pos);
        }
        if (!anyLifted) {
            return status;
        }
        Lifter l = LIFTERS.get(map);
        return l == null ? status : l.onStatusChange(pos.toLong(), status);
    }

    /**
     * ChunkMap.save (server thread). A chunk that was in memory below FULL is unloaded without ChunkEvent.Unload; near an
     * active player it becomes the stand-in, like a FULL one does.
     */
    public static void onSave(ServerLevel level, ChunkAccess chunk) {
        if (!ACTIVE || server == null || !(chunk instanceof ImposterProtoChunk imposter)) {
            return;
        }
        try {
            ChunkPos pos = chunk.getPos();
            if (server.isSameThread() && inOuterZone(level, pos.x, pos.z)) {
                store(level).putReady(pos.toLong(), StandInContent.fromLive(imposter.getWrapped()), Config.STAND_IN_CACHE_CHUNKS.get());
            }
        } catch (Throwable t) {
            logOnce("keeping an unloaded chunk as a stand-in failed", t);
        }
    }

    /** ChunkEvent.Load with a foreign chunk system, also before {@link #start}. */
    public static void onAnyLoad(ServerLevel level, long key) {
        RegionReads.onLoad(level, key);
    }

    /** ChunkEvent.Load: the real chunk is there now. */
    public static void onRealLoad(ServerLevel level, ChunkPos pos) {
        StandInStore s = STORES.get(level);
        if (s == null) {
            return;
        }
        long key = pos.toLong();
        s.invalidate(key);
        if (s.handedOut.remove(key)) {
            s.pendingSwaps.add(key);
            if (s.handedOutPreview.remove(key)) {
                s.pendingSwapsPreview.add(key);
            }
        }
    }

    /**
     * A structure turned up in a chunk whose preview may be a stand-in already: it is made again. Where the physics has seen the
     * old one its sections are redone after that. Server thread.
     */
    public static void onPreviewChange(ServerLevel level, long key) {
        StandInStore s = STORES.get(level);
        if (s == null || !s.contains(key) || !s.preview(key)) {
            return;
        }
        s.invalidate(key);
        if (ships != null && s.handedOut.contains(key) && inOuterZone(level, ChunkPos.getX(key), ChunkPos.getZ(key))) {
            s.airPending.add(key);
        }
    }

    /**
     * ChunkEvent.Unload: the saved data changes now. Near an active player the chunk being unloaded becomes the stand-in
     * right away (its blocks are exactly what is being saved), so reading it again needs no disk read.
     */
    public static void onRealUnload(ServerLevel level, LevelChunk chunk) {
        long key = chunk.getPos().toLong();
        StandInStore s = STORES.get(level);
        if (s != null) {
            s.invalidate(key);
        }
        if (ACTIVE && server != null && server.isSameThread() && inOuterZone(level, chunk.getPos().x, chunk.getPos().z)
                && !(chunk instanceof StandInChunk)) {
            store(level).putReady(key, StandInContent.fromLive(chunk), Config.STAND_IN_CACHE_CHUNKS.get());
        }
    }

    // ---------------------------------------------------------------- deferred block updates

    /** True if a block update at {@code pos} would have made vanilla load the chunk: it is only a stand-in now. */
    private static boolean deferTarget(ServerLevel level, BlockPos pos) {
        if (!server.isSameThread() || level.isOutsideBuildHeight(pos)) {
            return false;
        }
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        return (inOuterZone(level, x, z) || (startCount > 0 && onStartPath(level, x, z)) || (replayDepth > 0 && physicsReadsHandled(level)))
                && !useReal(level.getChunkSource().chunkMap, ChunkPos.asLong(x, z))
                && !(ships != null && ships.inPlot(level, x, z));
    }

    /**
     * The post-processing of a new chunk's position {@code pos} read or changed chunk {@code key}, which has no exact
     * contents yet: that part (the fluid tick, or the shape update) runs again when that chunk is FULL.
     */
    public static void deferPostProcess(Level level, BlockPos pos, long key, boolean fluid) {
        if (level instanceof ServerLevel sl) {
            deferred(sl).postProcess(key, pos, fluid);
        }
    }

    /** A neighbour update in a replay scope read or changed chunk {@code key} (no exact contents yet): again when it is FULL. */
    public static void deferNeighborUntil(Level level, long key, BlockPos pos, net.minecraft.world.level.block.Block block, BlockPos from, boolean moved) {
        if (level instanceof ServerLevel sl) {
            deferred(sl).neighborUntil(key, pos, block, from, moved);
        }
    }

    /** A shape update in a replay scope read or changed chunk {@code key}: again when it is FULL. */
    public static void deferShapeUntil(net.minecraft.world.level.LevelAccessor level, long key, BlockPos pos, net.minecraft.core.Direction dir, BlockPos neighbor) {
        if (level instanceof ServerLevel sl) {
            deferred(sl).shapeUntil(key, pos, dir, neighbor);
        }
    }

    /** The read of a queued neighbour update hit chunk {@code key} without exact contents: its update is put off. */
    public static void markNeighborDefer(long key) {
        pendingNeighbor = key;
    }

    /** The chunk marked by markNeighborDefer for the update about to run, or NO_CHUNK; clears it. */
    public static long takeNeighborDefer() {
        long k = pendingNeighbor;
        if (k == NO_CHUNK || server == null || !server.isSameThread()) {
            return NO_CHUNK;
        }
        pendingNeighbor = NO_CHUNK;
        return k;
    }

    public static void deferQueuedNeighbor(Level level, long key, BlockPos pos, net.minecraft.world.level.block.Block block, BlockPos from, boolean moved) {
        queuedPutOff++;
        deferNeighborUntil(level, key, pos, block, from, moved);
    }

    public static void deferQueuedShape(net.minecraft.world.level.LevelAccessor level, long key, BlockPos pos, net.minecraft.core.Direction dir, BlockPos neighbor) {
        queuedPutOff++;
        deferShapeUntil(level, key, pos, dir, neighbor);
    }

    /** True if {@code t} is, or was caused by, a ReplayDefer (some vanilla code wraps what it catches). */
    @Nullable
    public static ReplayDefer replayDeferIn(Throwable t) {
        for (int i = 0; t != null && i < 32; i++, t = t.getCause()) {
            if (t instanceof ReplayDefer d) {
                return d;
            }
        }
        return null;
    }

    private static Deferred deferred(ServerLevel level) {
        Deferred d = DEFERRED.get(level);
        if (d == null) {
            d = new Deferred(level);
            DEFERRED.put(level, d);
        }
        return d;
    }

    /** BlockState.handleNeighborChanged: true = deferred (do not run it now). */
    public static boolean deferNeighbor(Level level, BlockPos pos, net.minecraft.world.level.block.Block block, BlockPos from, boolean moved) {
        if (!(level instanceof ServerLevel sl) || server == null) {
            return false;
        }
        try {
            if (!deferTarget(sl, pos)) {
                return false;
            }
            deferred(sl).neighbor(pos, block, from, moved);
            return true;
        } catch (Throwable t) {
            logOnce("deferring a neighbour update failed", t);
            return false;
        }
    }

    /** BlockState.updateShape: true = deferred (the state stays as it is for now). */
    public static boolean deferShape(net.minecraft.world.level.LevelAccessor level, BlockPos pos, net.minecraft.core.Direction dir, BlockPos neighbor) {
        if (!(level instanceof ServerLevel sl) || server == null) {
            return false;
        }
        try {
            if (!deferTarget(sl, pos)) {
                return false;
            }
            deferred(sl).shape(pos, dir, neighbor);
            return true;
        } catch (Throwable t) {
            logOnce("deferring a shape update failed", t);
            return false;
        }
    }

    /** LevelTicks.schedule found no tick container for the chunk (vanilla drops the tick then). true = deferred. */
    public static boolean deferTick(net.minecraft.world.ticks.LevelTicks<?> ticks, net.minecraft.world.ticks.ScheduledTick<?> tick) {
        if (server == null) {
            return false;
        }
        try {
            for (ServerLevel level : server.getAllLevels()) {
                boolean blocks = level.getBlockTicks() == ticks;
                if (!blocks && level.getFluidTicks() != ticks) {
                    continue;
                }
                if (!deferTarget(level, tick.pos())) {
                    return false;
                }
                if (blocks && tick.type() instanceof net.minecraft.world.level.block.Block b) {
                    deferred(level).blockTick(tick.pos(), b, tick.triggerTick(), tick.priority());
                    return true;
                }
                if (!blocks && tick.type() instanceof net.minecraft.world.level.material.Fluid f) {
                    deferred(level).fluidTick(tick.pos(), f, tick.triggerTick(), tick.priority());
                    return true;
                }
                return false;
            }
        } catch (Throwable t) {
            logOnce("deferring a scheduled tick failed", t);
        }
        return false;
    }

    /** LevelEvent.Unload. */
    public static void onLevelUnload(ServerLevel level) {
        StandInStore s = STORES.remove(level);
        if (s != null) {
            s.clear();
        }
        Lifter l = LIFTERS.remove(level.getChunkSource().chunkMap);
        if (l != null) {
            l.releaseAll();
        }
        if (ships != null) {
            ships.forgetLevel(level);
        }
    }

    // ---------------------------------------------------------------- internals

    /**
     * For a physics read outside every zone whose stand-in is not made yet: a chunk of air (not kept), and the stand-in is
     * made in the background for the next read. null where no stand-in may be handed out (a ship's plot, loaded).
     */
    @Nullable
    private static LevelChunk airStandIn(ServerLevel level, int x, int z) {
        if (ships != null && ships.inPlot(level, x, z)) {
            return null;
        }
        long key = ChunkPos.asLong(x, z);
        if (useReal(level.getChunkSource().chunkMap, key)) {
            return null;
        }
        StandInStore s = store(level);
        if (s.failed(key)) {
            // nothing can be made there (e.g. no preview terrain): vanilla's way, as before
            s.airPending.remove(key);
            return null;
        }
        if (!s.contains(key)) {
            int d = zoneDistance(level, x, z);
            if (s.prefetch(key, BuildPool.CLASS_STAND_IN, d == Integer.MAX_VALUE ? 1e9 : (double) d * d, Config.STAND_IN_CACHE_CHUNKS.get())) {
                s.keep(key);
                prefetchRequests++;
            }
        }
        StandInChunk c = s.airChunks.get(key);
        if (c == null) {
            // one per chunk and tick: physics read block by block
            c = new StandInChunk(level, new ChunkPos(key), s.air(), false, null);
            s.airChunks.put(key, c);
        }
        handed(s, c, key);
        physicsAir++;
        if (s.airPending.add(key)) {
            airChunksSeen++;
        }
        return c;
    }

    /** A stand-in that is already made (no building, no disk read), or null. */
    @Nullable
    private static LevelChunk readyStandIn(ServerLevel level, int x, int z) {
        if (ships != null && ships.inPlot(level, x, z)) {
            return null;
        }
        long key = ChunkPos.asLong(x, z);
        StandInStore s = STORES.get(level);
        if (s == null || useReal(level.getChunkSource().chunkMap, key)) {
            return null;
        }
        StandInChunk c = readyOrLive(level, s, key);
        if (c != null) {
            handed(s, c, key);
        }
        return c;
    }

    /**
     * A chunk that is in memory below FULL (loaded from disk as a neighbour of loading chunks, or FULL before) holds the
     * blocks as they are, which may be newer than the disk: its stand-in is made from it, without a disk read. It is not
     * written before it becomes FULL again, and then the stand-in is dropped (onStatusChange).
     */
    @Nullable
    private static StandInChunk fromLive(ServerLevel level, StandInStore s, long key) {
        LevelChunk chunk = inMemory(level, key);
        if (chunk == null) {
            return null;
        }
        s.putReady(key, StandInContent.fromLive(chunk), Config.STAND_IN_CACHE_CHUNKS.get());
        return s.getIfReady(key);
    }

    /**
     * The stand-in that is made already, or the one of the chunk in memory. A foreign chunk system changes the status of a
     * chunk on other threads and its listeners hear of it later: a chunk may have been FULL, written to, and below FULL again
     * before the stand-in made earlier was dropped. So there the chunk in memory always goes first.
     */
    @Nullable
    private static StandInChunk readyOrLive(ServerLevel level, StandInStore s, long key) {
        StandInChunk c = s.getIfReady(key);
        if (c == null) {
            return fromLive(level, s, key);
        }
        if (Features.foreignChunkSystem()) {
            LevelChunk chunk = inMemory(level, key);
            // made from that very chunk: they share their sections
            if (chunk != null && chunk.getSection(0) != c.getSection(0)) {
                return fromLive(level, s, key);
            }
        }
        return c;
    }

    @Nullable
    private static LevelChunk inMemory(ServerLevel level, long key) {
        ChunkMap map = level.getChunkSource().chunkMap;
        ChunkHolder h = map.visibleChunkMap.get(key);
        if (h == null) {
            h = map.pendingUnloads.get(key);
        }
        if (h == null) {
            return null;
        }
        ChunkAccess latest = latest(h);
        LevelChunk chunk;
        if (latest instanceof ImposterProtoChunk imposter) {
            chunk = imposter.getWrapped();
        } else if (latest instanceof LevelChunk lc && !(lc instanceof StandInChunk)) {
            chunk = lc; // was FULL, now below it: not written until it is FULL again
        } else {
            return null;
        }
        return chunk;
    }

    private static int airWaiting() {
        int n = 0;
        for (StandInStore s : STORES.values()) {
            n += s.airPending.size();
        }
        return n;
    }

    private static void handed(StandInStore s, StandInChunk c, long key) {
        if (c.origin() == StandInContent.Origin.PREVIEW) {
            handedPreview++;
        } else {
            handedDisk++;
        }
        if (ships != null) {
            if (s.handedOut.size() > 100_000) {
                // forgotten, but not before their sections are swapped
                s.pendingSwaps.addAll(s.handedOut);
                s.pendingSwapsPreview.addAll(s.handedOutPreview);
                s.handedOut.clear();
                s.handedOutPreview.clear();
            }
            s.handedOut.add(key);
            if (c.origin() == StandInContent.Origin.PREVIEW) {
                s.handedOutPreview.add(key);
            }
        }
    }

    @Nullable
    private static LevelChunk standIn(ServerLevel level, int x, int z) {
        if (ships != null && ships.inPlot(level, x, z)) {
            return null;
        }
        long key = ChunkPos.asLong(x, z);
        if (useReal(level.getChunkSource().chunkMap, key)) {
            return null;
        }
        StandInStore s = store(level);
        StandInChunk c = readyOrLive(level, s, key);
        if (c == null) {
            c = s.get(key, Config.STAND_IN_CACHE_CHUNKS.get());
        }
        if (c == null) {
            return null;
        }
        handed(s, c, key);
        return c;
    }

    /**
     * True if the real chunk can be had without waiting for a load: it is loaded, or it is being loaded right now (Forge
     * hands it out then, from getChunkNow). A chunk waiting to be unloaded is not: vanilla may have to load it again, and its stand-in is
     * made from what it holds in memory (fromLive).
     */
    static boolean useReal(ChunkMap map, long key) {
        ChunkHolder h = map.visibleChunkMap.get(key);
        return h != null && (h.currentlyLoading != null || full(h) instanceof LevelChunk);
    }

    /**
     * Vanilla is about to have the chunk: its holder got through the features step (only light and spawning are left) or
     * further. A chunk at an earlier step (in the overworld often only structure starts or biomes, made for the
     * generation of a neighbour) does not count: a fast player outruns its generation there. Server thread.
     */
    public static boolean vanillaUnderway(ServerLevel level, long key) {
        ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(key);
        ChunkStatus st = h == null ? null : latestStatus(h);
        return st != null && st.isOrAfter(ChunkStatus.FEATURES);
    }

    /** Diagnostics: the latest generation status vanilla has for the chunk, or null. */
    @Nullable
    public static ChunkStatus vanillaStatus(ServerLevel level, long key) {
        ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(key);
        return h == null ? null : latestStatus(h);
    }

    // ---- 1.20.1: what a holder has is in its futures, one per status

    /** The FULL chunk of a holder whose ticket level still allows it, if it is there now. */
    @Nullable
    private static ChunkAccess full(ChunkHolder h) {
        return ChunkLevel.generationStatus(h.getTicketLevel()).isOrAfter(ChunkStatus.FULL) ? present(h, ChunkStatus.FULL) : null;
    }

    /** The chunk of a holder at a status, whatever its ticket level is now, or null (also where its generation failed). */
    @Nullable
    private static ChunkAccess present(ChunkHolder h, ChunkStatus status) {
        CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> f = h.getFutureIfPresentUnchecked(status);
        return f.isCompletedExceptionally() ? null : f.getNow(ChunkHolder.UNLOADED_CHUNK).left().orElse(null);
    }

    /** The highest status a holder has a chunk for, or null. */
    @Nullable
    private static ChunkStatus latestStatus(ChunkHolder h) {
        for (ChunkStatus s = ChunkStatus.FULL; ; s = s.getParent()) {
            if (present(h, s) != null) {
                return s;
            }
            if (s == ChunkStatus.EMPTY) {
                return null;
            }
        }
    }

    @Nullable
    private static ChunkAccess latest(ChunkHolder h) {
        ChunkStatus s = latestStatus(h);
        return s == null ? null : present(h, s);
    }

    static boolean realLoaded(ServerLevel level, long key) {
        return realLoaded(level.getChunkSource().chunkMap, key);
    }

    private static boolean realLoaded(ChunkMap map, long key) {
        ChunkHolder h = map.visibleChunkMap.get(key);
        return h != null && full(h) instanceof LevelChunk;
    }

    /**
     * The feeder is about to read a saved chunk to send it. In a zone the stand-in needs the same data: one read serves
     * both (whichever started first).
     */
    public static CompletableFuture<Optional<CompoundTag>> sharedRead(ServerLevel level, ChunkPos pos,
                                                                       Supplier<CompletableFuture<Optional<CompoundTag>>> reader) {
        if (!ACTIVE || server == null || !inZone(level, pos.x, pos.z)) {
            return reader.get();
        }
        long key = pos.toLong();
        StandInStore s = store(level);
        CompletableFuture<Optional<CompoundTag>> r = s.pendingRead(key);
        if (r != null) {
            return r;
        }
        r = reader.get();
        if (!s.contains(key) && !useReal(level.getChunkSource().chunkMap, key) && !(ships != null && ships.inPlot(level, pos.x, pos.z))
                && fromLive(level, s, key) == null) {
            int d = zoneDistance(level, pos.x, pos.z);
            if (s.prefetch(key, BuildPool.CLASS_STAND_IN, (double) d * d, Config.STAND_IN_CACHE_CHUNKS.get(), r)) {
                prefetchRequests++;
            }
        }
        return r;
    }

    /** Chebyshev distance to the nearest zone centre in the level (in chunks). */
    private static int zoneDistance(ServerLevel level, int x, int z) {
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < zoneCount; i++) {
            if (zoneLevel.get(i) == level) {
                best = Math.min(best, Math.max(Math.abs(x - zoneX[i]), Math.abs(z - zoneZ[i])));
            }
        }
        return best;
    }

    /** On the critical path (see isCritical) of a starting player. */
    private static boolean onStartPath(ServerLevel level, int x, int z) {
        for (int i = 0; i < startCount; i++) {
            if (startLevel.get(i) != level) {
                continue;
            }
            if (isCritical(x - startX[i], z - startZ[i], startSvx[i], startSvz[i])) {
                return true;
            }
            ServerPlayer p = startPlayer.get(i);
            ChunkPos c = p.chunkPosition();
            if (p.level() == level && isCritical(x - c.x, z - c.z, startSvx[i], startSvz[i])) {
                return true;
            }
        }
        return false;
    }

    /** Twice the zone radius: only stand-ins that are already made are handed out there; block updates are deferred. */
    static boolean inOuterZone(ServerLevel level, int x, int z) {
        for (int i = 0; i < zoneCount; i++) {
            int r = Math.max(Config.ZONE_RADIUS.get() * 2, zoneR[i]);
            if (zoneLevel.get(i) == level && inside(i, x, z, r)) {
                return true;
            }
        }
        return false;
    }

    /** Within {@code r} chunks of where the player was at the end of the last tick, or of where it is now. */
    private static boolean inside(int zone, int x, int z, int r) {
        if (Math.abs(x - zoneX[zone]) <= r && Math.abs(z - zoneZ[zone]) <= r) {
            return true;
        }
        ServerPlayer p = zonePlayer.get(zone);
        ChunkPos c = p.chunkPosition();
        return p.level() == zoneLevel.get(zone) && Math.abs(x - c.x) <= r && Math.abs(z - c.z) <= r;
    }

    static boolean inZone(ServerLevel level, int x, int z) {
        for (int i = 0; i < zoneCount; i++) {
            int r = zoneR[i];
            if (zoneLevel.get(i) == level && inside(i, x, z, r)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if the chunk rectangle touches a zone of this level, taken with the configured zoneRadius (not widened after
     * slowing down, so ships far away are not lifted).
     */
    static boolean zoneIntersects(ServerLevel level, int x0, int z0, int x1, int z1) {
        int r = Config.ZONE_RADIUS.get();
        for (int i = 0; i < zoneCount; i++) {
            if (zoneLevel.get(i) == level && x1 >= zoneX[i] - r && x0 <= zoneX[i] + r && z1 >= zoneZ[i] - r && z0 <= zoneZ[i] + r) {
                return true;
            }
        }
        return false;
    }

    private static StandInStore store(ServerLevel level) {
        StandInStore s = STORES.get(level);
        if (s == null) {
            s = new StandInStore(level, pool, fallback);
            STORES.put(level, s);
        }
        return s;
    }

    // ---------------------------------------------------------------- status

    public static List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        int lifted = 0;
        for (Lifter l : LIFTERS.values()) {
            lifted += l.size();
        }
        int cached = 0;
        for (StandInStore s : STORES.values()) {
            cached += s.size();
        }
        int[] q = pool == null ? new int[BuildPool.CLASSES] : pool.queuedByClass();
        lines.add(String.format("stand-in %s: zones=%d handed out disk=%d preview=%d, cached=%d, built ahead=%d (withdrawn unstarted %d), queue critical=%d near=%d stand-in=%d visual=%d, lifted chunks=%d, physics sections swapped=%d, stand-ins outside zones (physics, post-processing, deferred updates)=%d, post-processing runs=%d, structure lookups answered from part-way saved chunks=%d, replayed updates put off for an inexact chunk=%d, stopped part way=%d (post-processing %d, its fluids %d, its shapes %d, replayed %d; farthest %d chunks away), queued neighbour updates put off=%d, preview reads in replay scopes=%d",
                Features.standIn() ? "on" : "off", zoneCount, handedDisk, handedPreview, cached, prefetchRequests, prefetchWithdrawn,
                q[BuildPool.CLASS_CRITICAL], q[BuildPool.CLASS_NEAR], q[BuildPool.CLASS_STAND_IN], q[BuildPool.CLASS_VISUAL], lifted, sectionsSwapped, physicsReads, postProcessScopes, protoStructureAnswers, inexactDeferrals, partWayStops, PART_WAY_AT[0], PART_WAY_AT[1], PART_WAY_AT[2], PART_WAY_AT[3], partWayFarthest, queuedPutOff, previewReadsInScope));
        long deferred = 0;
        long replayed = 0;
        long droppedDeferred = 0;
        for (Deferred d : DEFERRED.values()) {
            deferred += d.size();
            replayed += d.replayed;
            droppedDeferred += d.dropped;
        }
        lines.add(String.format("deferred block updates waiting=%d applied=%d dropped=%d", deferred, replayed, droppedDeferred));
        lines.add(String.format("built on the server thread %d (total %.1f ms, max %.1f ms), setBlock waited for the real chunk %d (total %.1f ms, max %.1f ms), exact checks not ready (put off) %d, physics reads outside zones answered with air %d (chunks %d, redone once the stand-in was made %d, waiting %d), stand-ins handed out to starting players %d, biome lookups answered from stand-ins %d",
                syncBuilds, syncNanos / 1e6, syncMaxNanos / 1e6, setBlockWaits, setBlockNanos / 1e6, setBlockMaxNanos / 1e6, exactNotReady, physicsAir,
                airChunksSeen, airSwappedReady, airWaiting(), startHandouts, biomeAnswers));
        if (ships != null && ships.statusLine() != null) {
            lines.add(ships.statusLine());
        }
        lines.addAll(SyncStats.lines());
        if (Features.foreignChunkSystem()) {
            lines.add(String.format("saved chunks read from the region files %d, through the chunk system %d", RegionReads.DIRECT.get(), RegionReads.PASSED_ON.get()));
        }
        lines.add(String.format("worker threads: nice +%d %s (set %d, failed %d)", Config.WORKER_NICE.get(),
                ThreadNice.available() ? "(Linux, JNA)" : "(not available here: Java priorities only)", ThreadNice.changes, ThreadNice.failures));
        return lines;
    }
}
