package net.stratrixa.skimview.preview;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.Dimensions;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.BuildPool;
import net.stratrixa.skimview.standin.FallbackSource;
import net.stratrixa.skimview.standin.StandInContent;
import net.stratrixa.skimview.standin.StandIns;

/**
 * Preview terrain: one {@link PreviewStore} per handled dimension with a noise-based generator, the source of
 * stand-in contents where nothing is generated, and chunk packets for fast players (used by the feeder).
 */
public final class Previews {
    /** Stores are made on the server thread; workers only look them up. Empty = the dimension cannot have previews. */
    private static final Map<ServerLevel, Optional<PreviewStore>> STORES = new ConcurrentHashMap<>();
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();
    private static boolean sourceSet;

    // statistics (any thread)
    static final AtomicLong BUILT = new AtomicLong();
    static final AtomicLong BUILD_NANOS = new AtomicLong();
    static final AtomicLong BUILD_MAX_NANOS = new AtomicLong();
    static final AtomicLong RETRIED = new AtomicLong();
    static final AtomicLong DROPPED = new AtomicLong();
    static final AtomicLong FAILED = new AtomicLong();
    static final AtomicLong PACKETS = new AtomicLong();
    static final AtomicLong PACKET_BYTES = new AtomicLong();
    static final AtomicInteger QUEUED = new AtomicInteger();
    static final AtomicInteger WARMED = new AtomicInteger();
    /** Preview packets the feeder sent (server thread). */
    public static long sent;
    /** Chunks sent again because a structure turned up in them (server thread). */
    public static long shownAgain;

    private static final FallbackSource SOURCE = new FallbackSource() {
        @Nullable
        @Override
        public StandInContent build(ServerLevel level, ChunkPos pos) {
            PreviewStore s = existing(level);
            return s == null ? null : s.getOrBuild(pos.toLong()).toStandIn();
        }

        @Override
        public boolean canBuild(ServerLevel level) {
            return supports(level);
        }

    };

    private Previews() {}

    /** Mod construction. */
    public static void register() {
        MinecraftForge.EVENT_BUS.addListener(Previews::onTick);
        MinecraftForge.EVENT_BUS.addListener(Previews::onChunkLoad);
        MinecraftForge.EVENT_BUS.addListener(Previews::onLevelUnload);
    }

    /**
     * Dimensions whose warm-up has not started. Server thread. In singleplayer the first seconds of a world are the busiest
     * of all (generation around the player, meshing), so it waits until a player has been in that dimension for a while,
     * and the code stays compiled for the next worlds of the same game. A dedicated server begins at its start, but with
     * mods there may be dozens of dimensions that nobody visits (each would take seconds of every worker and keep what it
     * made): all but the Overworld and the End wait for the first player there.
     */
    private static final java.util.ArrayList<ServerLevel> warmUpWaiting = new java.util.ArrayList<>();
    private static final Set<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>> WARMED_ONCE = ConcurrentHashMap.newKeySet();
    private static final int WARM_UP_AFTER_TICKS = 300;

    private static void warmUpWhenQuiet() {
        for (int i = warmUpWaiting.size() - 1; i >= 0; i--) {
            ServerLevel level = warmUpWaiting.get(i);
            boolean dedicated = !net.stratrixa.skimview.Tuning.integrated();
            boolean now = dedicated && (level.dimension() == net.minecraft.world.level.Level.OVERWORLD || level.dimension() == net.minecraft.world.level.Level.END);
            for (net.minecraft.server.level.ServerPlayer p : level.players()) {
                now |= dedicated || p.tickCount > WARM_UP_AFTER_TICKS;
            }
            if (now) {
                warmUpWaiting.remove(i);
                PreviewStore s = existing(level);
                if (s != null && WARMED_ONCE.add(level.dimension())) {
                    warmUp(level, s);
                }
            }
        }
    }

    private static void onTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        try {
            if (!warmUpWaiting.isEmpty()) {
                warmUpWhenQuiet();
            }
            // Only offer the source while previews are on, or stand-ins would drop PLAYER tickets over terrain that
            // then never shows up.
            boolean want = Config.PREVIEW_TERRAIN.get() && Config.ENABLED.get();
            if (want != sourceSet) {
                sourceSet = want;
                StandIns.setFallbackSource(want ? SOURCE : null);
            }
            if (want) {
                for (ServerLevel level : event.getServer().getAllLevels()) {
                    if (Dimensions.handled(level)) {
                        store(level);
                    }
                }
            }
        } catch (Throwable t) {
            logOnce("preview tick failed", t);
        }
    }

    /** Chunks whose previews lack a structure that was found just now; {@code nanos}: System.nanoTime after they were dropped. */
    public record Change(ServerLevel level, long[] chunks, long nanos) {}

    static final java.util.concurrent.ConcurrentLinkedQueue<Change> CHANGES = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** The next change, or null. Server thread. */
    @Nullable
    public static Change nextChange() {
        return CHANGES.poll();
    }

    /**
     * Where a player looks, for the structures around it. One that has just come into the world is left alone for 15 s while
     * that loads, unless it flies.
     *
     * @param fx where it is heading for (chunks)
     */
    public static void look(ServerLevel level, net.minecraft.server.level.ServerPlayer player, int x, int z, double fx, double fz, int view, boolean flying) {
        PreviewStore s = existing(level);
        if (s != null && s.builder.structures != null && Config.PREVIEW_TERRAIN.get()) {
            s.builder.structures.finder().look(player.getUUID(), x, z, fx, fz, view, flying);
        }
    }

    /** The player left, or is in another dimension now. */
    public static void lookAway(java.util.UUID player) {
        for (Optional<PreviewStore> s : STORES.values()) {
            if (s.isPresent() && s.get().builder.structures != null) {
                s.get().builder.structures.finder().forget(player);
            }
        }
    }

    /** The world stops (called by SkimView after the worker pool ended). Nothing may stay for the next world of the game. */
    public static void stop() {
        for (Optional<PreviewStore> s : STORES.values()) {
            s.ifPresent(PreviewStore::clear);
        }
        STORES.clear();
        warmUpWaiting.clear();
        CHANGES.clear();
        LOGGED.clear();
        PreviewVegetation.forgetDisabled();
        PreviewStructures.forgetDisabled();
        QUEUED.set(0);
        if (sourceSet) {
            sourceSet = false;
            StandIns.setFallbackSource(null);
        }
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) {
            PreviewStore s = existing(level);
            if (s != null) {
                s.onRealLoad(event.getChunk().getPos().toLong());
            }
        }
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            Optional<PreviewStore> s = STORES.remove(level);
            if (s != null) {
                s.ifPresent(PreviewStore::clear);
            }
        }
    }

    /** Server thread: the store, made on first use; null if the dimension's generator is not noise based. */
    @Nullable
    static PreviewStore store(ServerLevel level) {
        Optional<PreviewStore> s = STORES.get(level);
        if (s == null) {
            PreviewStore made = null;
            try {
                PreviewBuilder b = PreviewBuilder.create(level, Config.PREVIEW_STRUCTURES.get());
                if (b != null) {
                    PreviewVegetation veg = null;
                    try {
                        veg = new PreviewVegetation(b, false);
                    } catch (Throwable t) {
                        logOnce("reading the features of " + level.dimension().location() + " failed; previews there have no trees", t);
                    }
                    made = new PreviewStore(level, b, veg);
                }
            } catch (Throwable t) {
                logOnce("setting up the preview of " + level.dimension().location() + " failed", t);
            }
            s = Optional.ofNullable(made);
            STORES.put(level, s);
            if (made != null) {
                warmUpWaiting.add(level);
            }
            SkimView.LOGGER.info("skimview: preview terrain for {}: {}", level.dimension().location(),
                    made == null ? "not possible (generator is not noise based)"
                            : made.builder.shape()
                            + (made.builder.structures != null && made.vegetation != null ? ", with structures (" + made.builder.structures.summary() + ")" : "")
                            + (made.withVegetation() ? ", with vegetation" : ""));
        }
        return s.orElse(null);
    }

    /**
     * Builds previewWarmupChunks preview chunks (with their packet and stand-in contents) on the pool, behind all other
     * work, and throws them away: the first fast flight after a start otherwise runs while the JIT compiles this code
     * (measured: 2 to 3 cores for 10 s, and builds 10 times slower). Pure computation; nothing is stored.
     */
    private static void warmUp(ServerLevel level, PreviewStore s) {
        int n = Config.PREVIEW_WARMUP_CHUNKS.get();
        BuildPool pool = StandIns.pool();
        if (n <= 0 || pool == null) {
            return;
        }
        net.minecraft.core.RegistryAccess access = level.registryAccess();
        int side = (int) Math.ceil(Math.sqrt(n));
        // any place will do; away from spawn so it is not where a player usually is
        int x0 = 1000;
        int z0 = 1000;
        // singleplayer: one after another on one thread, as the client needs the CPU
        int lanes = net.stratrixa.skimview.Tuning.integrated() ? 1 : n;
        for (int i = 0; i < lanes; i++) {
            warmUpOne(s, access, pool, i, lanes, n, side, x0, z0);
        }
    }

    private static void warmUpOne(PreviewStore s, net.minecraft.core.RegistryAccess access, BuildPool pool, int i, int lanes, int n, int side, int x0, int z0) {
        ChunkPos p = new ChunkPos(x0 + i % side, z0 + i / side);
        pool.submit(new BuildPool.Job(BuildPool.CLASS_TEST, i, pool.nextSeq()) {
            @Override
            protected void compute() {
                try {
                    PreviewChunk pc = s.make(p);
                    pc.packet(access, true);
                    pc.toStandIn();
                    WARMED.incrementAndGet();
                } catch (Throwable e) {
                    logOnce("warming up the preview failed", e);
                }
                if (i + lanes < n && StandIns.pool() == pool) {
                    try {
                        warmUpOne(s, access, pool, i + lanes, lanes, n, side, x0, z0);
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        // the world is stopping
                    }
                }
            }

            @Override
            protected void onCancelled() {}
        });
    }

    @Nullable
    private static PreviewStore existing(ServerLevel level) {
        Optional<PreviewStore> s = STORES.get(level);
        return s == null ? null : s.orElse(null);
    }

    // ---------------------------------------------------------------- for the feeder (server thread)

    /** True if previews are on and can be made in this dimension. */
    public static boolean supports(ServerLevel level) {
        return Config.PREVIEW_TERRAIN.get() && Config.ENABLED.get() && store(level) != null;
    }

    /** True if the chunk is known to have no full chunk on disk (forgotten when the real chunk loads). */
    public static boolean knownUngenerated(ServerLevel level, long key) {
        if (!Config.PREVIEW_TERRAIN.get()) {
            return false;
        }
        PreviewStore s = existing(level);
        return s != null && s.knownUngenerated(key);
    }

    public static void markUngenerated(ServerLevel level, long key) {
        // with previews off nothing is remembered (1.1.0 behaviour: every request reads the disk)
        PreviewStore s = Config.PREVIEW_TERRAIN.get() ? store(level) : null;
        if (s != null) {
            s.markUngenerated(key);
        }
    }

    /**
     * Asks for a preview chunk packet. {@code done} runs exactly once, on any thread (also at once on cancel).
     *
     * @param near the chunk is next to the player or just ahead of it: built before anything else
     * @param score lower is built first within its class
     * @return null if no preview can be made (not supported, or no worker pool)
     */
    @Nullable
    public static PreviewTicket requestPacket(ServerLevel level, long key, boolean near, double score, boolean includeBlockEntities,
                                              Consumer<PreviewTicket.Outcome> done) {
        PreviewStore s = supports(level) ? store(level) : null;
        if (s != null && s.builder.structures != null) {
            s.builder.structures.finder().asked(net.minecraft.world.level.ChunkPos.getX(key), net.minecraft.world.level.ChunkPos.getZ(key));
        }
        return s == null ? null : s.requestPacket(key, near ? BuildPool.CLASS_NEAR : BuildPool.CLASS_VISUAL, score, includeBlockEntities, done);
    }

    /** The chunk of a ticket that is still waiting became part of the ground next to the player. Server thread. */
    public static void promoteNear(PreviewTicket t, double score) {
        PreviewStore.promote(t, BuildPool.CLASS_NEAR, score);
    }

    // ---------------------------------------------------------------- statistics

    static void countBuild(PreviewChunk pc) {
        BUILT.incrementAndGet();
        BUILD_NANOS.addAndGet(pc.buildNanos);
        BUILD_MAX_NANOS.accumulateAndGet(pc.buildNanos, Math::max);
        if (pc.retries > 0) {
            RETRIED.incrementAndGet();
        }
    }

    static void countPacket(int bytes) {
        PACKETS.incrementAndGet();
        PACKET_BYTES.addAndGet(bytes);
    }

    public static void resetStats() {
        BUILT.set(0);
        BUILD_NANOS.set(0);
        BUILD_MAX_NANOS.set(0);
        RETRIED.set(0);
        DROPPED.set(0);
        FAILED.set(0);
        PACKETS.set(0);
        PACKET_BYTES.set(0);
        sent = 0;
        PreviewVegetation.QUICK.set(0);
        PreviewVegetation.QUICK_MISSING.set(0);
        shownAgain = 0;
        PreviewStructures.resetStats();
    }

    public static List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        int cached = 0;
        int ungenerated = 0;
        for (Optional<PreviewStore> s : STORES.values()) {
            if (s.isPresent()) {
                cached += s.get().size();
                ungenerated += s.get().ungeneratedCount();
            }
        }
        long built = BUILT.get();
        long packets = PACKETS.get();
        BuildPool pool = StandIns.pool();
        lines.add(String.format("preview %s: built %d (avg %.1f ms, max %.1f ms, slice widened %d), waiting for a worker %d (pool queue %d),"
                        + " dropped unwanted %d, failed %d, packets %d (avg %d bytes), sent %d, cached %d, known not generated %d, warm-up built %d",
                Config.PREVIEW_TERRAIN.get() ? "on" : "off", built, built == 0 ? 0.0 : BUILD_NANOS.get() / 1e6 / built,
                BUILD_MAX_NANOS.get() / 1e6, RETRIED.get(), QUEUED.get(), pool == null ? 0 : pool.queued(), DROPPED.get(), FAILED.get(),
                packets, packets == 0 ? 0 : PACKET_BYTES.get() / packets, sent, cached, ungenerated, WARMED.get()));
        if (Config.PREVIEW_VEGETATION.get()) {
            List<String> off = PreviewVegetation.disabled();
            lines.add(String.format("preview vegetation on: built at once for the server thread %d (trees of a neighbour not ready in %d),"
                            + " features left out %d%s", PreviewVegetation.QUICK.get(), PreviewVegetation.QUICK_MISSING.get(), off.size(),
                    off.isEmpty() ? "" : " " + off));
        }
        if (STORES.values().stream().anyMatch(s -> s.isPresent() && s.get().builder.structures != null)) {
            lines.add(PreviewStructures.statusLine() + "; chunks shown again for a structure found later " + shownAgain);
        }
        return lines;
    }

    static void logOnce(String what, Throwable t) {
        String key = what + ": " + t;
        if (LOGGED.size() < 1000 && LOGGED.add(key)) {
            SkimView.LOGGER.error("skimview: {} (further identical errors are not logged)", what, t);
        }
    }

    /** A saved chunk is being read from disk. Only told next to Dynamic Trees. Any thread. */
    public static void savedChunkRead(ServerLevel level, ChunkPos pos) {
        Optional<PreviewStore> s = STORES.get(level);
        if (s != null && s.isPresent() && s.get().vegetation != null) {
            s.get().vegetation.savedChunkRead(pos);
        }
    }
}
