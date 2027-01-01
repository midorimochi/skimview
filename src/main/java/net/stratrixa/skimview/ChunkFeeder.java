package net.stratrixa.skimview;

import com.google.common.collect.MapMaker;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.common.util.FakePlayer;
import net.stratrixa.skimview.preview.PreviewTicket;
import net.stratrixa.skimview.preview.Previews;
import net.stratrixa.skimview.standin.StandIns;

/**
 * Tracks what each player has received and feeds disk-built chunk packets for chunks vanilla has not sent yet.
 * Everything except the read/build pipeline runs on the server thread.
 */
final class ChunkFeeder {
    /** One per request. Made on a worker / IO thread, consumed on the server thread. */
    record Result(PlayerState state, long key, @Nullable ClientboundLevelChunkWithLightPacket packet, BuildReason reason,
                  int bytes, long readNanos, long buildNanos, @Nullable Throwable error, long buildStart, long buildEnd, long done) {
        Result(PlayerState state, long key, @Nullable ClientboundLevelChunkWithLightPacket packet, BuildReason reason,
               int bytes, long readNanos, long buildNanos, @Nullable Throwable error) {
            this(state, key, packet, reason, bytes, readNanos, buildNanos, error, 0L, 0L, System.nanoTime());
        }
    }

    /** Stand-ins stay on around a player at most this long after it stopped being fast (1 minute, longer for a wide view). */
    private static final int ACTIVE_AFTER_FAST_TICKS = 1200;

    private final MinecraftServer server;
    private final ThreadPoolExecutor workers;
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
    private final Map<UUID, PlayerState> states = new HashMap<>();
    private final Map<ResourceKey<Level>, BuildContext> contexts = new HashMap<>();
    private final Set<String> loggedErrors = ConcurrentHashMap.newKeySet();
    /**
     * Disk reads of chunk packets shared by the players of a level: one read and one build serve every player who asks
     * for the chunk while it is being read, or within SHARE_NANOS after it was built. Server thread (the waiters under
     * the entry's lock, as the build finishes on a worker).
     */
    private final Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Shared>> shared = new HashMap<>();
    /** How long a finished disk packet is handed to other players who ask for the same chunk (2 s). */
    private static final long SHARE_NANOS = 2_000_000_000L;

    private static final class Shared {
        final java.util.ArrayList<PlayerState> waiters = new java.util.ArrayList<>(2);
        boolean done;
        @Nullable
        Result result;
        long doneAt;
    }

    // statistics (server thread only)
    long sent;
    /** Of sent: loaded chunks that were sent from memory. */
    long sentFromMemory;
    final EnumMap<BuildReason, Long> failed = new EnumMap<>(BuildReason.class);
    long droppedRealFirst;
    long droppedOutOfView;
    /** Real chunks not sent because the client had exactly the same from us / sent although it had one from us. */
    long realSame;
    /** ... by what was different: nothing known about ours, blocks, block entities, light, block entity data without a packet. */
    final long[] realDiffers = new long[5];
    /** Prints of the packets made from the disk (made on the workers), until the packet is gone. By identity. */
    private final Map<ClientboundLevelChunkWithLightPacket, ChunkPrint> prints = new MapMaker().weakKeys().makeMap();
    long readCount;
    long readNanos;
    long buildCount;
    long buildNanos;
    long bytesCount;
    long bytesSum;
    /** Requests answered by a read another player had started, or by its packet built just before. */
    long sharedJoined;
    long sharedReused;
    /** Requests put off to a later scan because skimview's unfinished disk reads of the level were at maxReadsInFlight. */
    long readCapDeferred;

    ChunkFeeder(MinecraftServer server, int threads) {
        this.server = server;
        AtomicInteger n = new AtomicInteger();
        int nice = Config.WORKER_NICE.get();
        this.workers = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(() -> {
                // disk packets for the view: nobody waits for them on the server thread
                net.stratrixa.skimview.standin.ThreadNice.lowerThisThread(nice);
                r.run();
            }, "skimview-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            return t;
        });
    }

    void shutdown() {
        net.stratrixa.skimview.standin.BuildPool.shutdown(workers);
        for (PlayerState st : states.values()) {
            st.cancelPreviews();
        }
        states.clear();
        contexts.clear();
        results.clear();
        shared.clear();
    }

    /** The real chunk loaded or unloaded: a disk packet built before is not handed out again. Server thread. */
    void onRealChange(ServerLevel level, ChunkPos pos) {
        var m = shared.get(level.dimension());
        if (m != null) {
            Shared sh = m.get(pos.toLong());
            if (sh != null && sh.done) {
                m.remove(pos.toLong());
            }
        }
    }

    /** Drops finished shared packets that are too old (once a second). */
    private void pruneShared() {
        long now = System.nanoTime();
        for (var m : shared.values()) {
            m.values().removeIf(sh -> sh.done && now - sh.doneAt > SHARE_NANOS);
        }
    }

    void resetStats() {
        sent = 0;
        sentFromMemory = 0;
        failed.clear();
        droppedRealFirst = 0;
        droppedOutOfView = 0;
        realSame = 0;
        java.util.Arrays.fill(realDiffers, 0);
        readCount = readNanos = 0;
        buildCount = buildNanos = 0;
        bytesCount = bytesSum = 0;
        sharedJoined = sharedReused = readCapDeferred = 0;
    }

    Map<UUID, PlayerState> states() {
        return states;
    }

    /** Logs a problem once per distinct message so a repeating failure does not flood the log. */
    void logOnce(String what, Throwable t) {
        String key = what + ": " + t;
        if (loggedErrors.size() < 1000 && loggedErrors.add(key)) {
            SkimView.LOGGER.error("skimview: {} (further identical errors are not logged)", what, t);
        }
    }

    BuildContext context(ServerLevel level) {
        return contexts.computeIfAbsent(level.dimension(), k -> BuildContext.of(level));
    }

    // ---------------------------------------------------------------- state

    /** Current state for this player object, made fresh if the player object or dimension changed. */
    private PlayerState stateFor(ServerPlayer player) {
        PlayerState st = states.get(player.getUUID());
        if (st == null || st.player != player || st.dimension != player.serverLevel().dimension()) {
            if (st != null) {
                st.cancelPreviews();
            }
            st = new PlayerState(player);
            states.put(st.id, st);
        }
        return st;
    }

    void clear(UUID id) {
        PlayerState st = states.remove(id);
        if (st != null) {
            st.cancelPreviews();
        }
    }

    /**
     * The player came into a dimension, or is a new player object after a respawn. Vanilla has sent the loaded chunks of the
     * new view already when the event comes (1.20.1 sends them at once), so a state made for them stays.
     */
    void clearStale(ServerPlayer player) {
        PlayerState st = states.get(player.getUUID());
        if (st != null && (st.player != player || st.dimension != player.serverLevel().dimension())) {
            clear(st.id);
        }
    }

    /**
     * Vanilla is about to send a real chunk. True if the client has exactly the same chunk from us: then it is left out. What
     * changed in the chunk since the disk copy was sent makes the prints differ. Server thread.
     */
    boolean clientHasSame(ServerPlayer player, ChunkPos pos, ClientboundLevelChunkWithLightPacket packet) {
        PlayerState st = states.get(player.getUUID());
        if (st == null || st.player != player || st.dimension != player.serverLevel().dimension()) {
            return false;
        }
        long key = pos.toLong();
        if (st.realSent.contains(key) || st.fake.get(key) != PlayerState.SENT) {
            return false;
        }
        ChunkPrint ours = st.prints.get(key);
        if (ours == null) {
            realDiffers[0]++;
            return false;
        }
        ChunkPrint real = ChunkPrint.of(packet);
        if (!ours.sameTerrain(real)) {
            realDiffers[!ours.blocks().equals(real.blocks()) ? 1 : ours.entities() != real.entities() ? 2 : 3]++;
            return false;
        }
        if (real.entityData() && !sendEntityData(player, pos)) {
            realDiffers[4]++;
            return false;
        }
        realSame++;
        return true;
    }

    /**
     * The client has the chunk, but not the data of its block entities (signs, spawners, ...): sends that alone, with the
     * packets each block entity uses when it changes.
     *
     * @return false if one of them has no such packet; then nothing was sent and the whole chunk has to be
     */
    private static boolean sendEntityData(ServerPlayer player, ChunkPos pos) {
        LevelChunk chunk = player.serverLevel().getChunkSource().getChunkNow(pos.x, pos.z);
        if (chunk == null) {
            return false;
        }
        java.util.ArrayList<net.minecraft.network.protocol.Packet<?>> packets = new java.util.ArrayList<>();
        for (net.minecraft.world.level.block.entity.BlockEntity e : chunk.getBlockEntities().values()) {
            if (!e.getUpdateTag().isEmpty()) {
                var p = e.getUpdatePacket();
                if (p == null) {
                    return false;
                }
                packets.add(p);
            }
        }
        packets.forEach(player.connection::send);
        return true;
    }

    private void rememberPrint(PlayerState st, long key, ClientboundLevelChunkWithLightPacket packet) {
        ChunkPrint print = prints.get(packet);
        if (print != null) {
            st.prints.put(key, print);
        } else {
            st.prints.remove(key);
        }
    }

    /** Vanilla sent the real chunk just now, or left it out (ChunkWatchEvent.Watch). */
    void onSent(ServerPlayer player, ServerLevel level, ChunkPos pos) {
        if (player instanceof FakePlayer || player.serverLevel() != level) {
            return;
        }
        // Other mods send chunks far outside the view (the ships of Valkyrien Skies) and take them back without an event.
        if (!ChunkView.of(player).contains(pos.x, pos.z)) {
            return;
        }
        PlayerState st = stateFor(player);
        long key = pos.toLong();
        st.realSent.add(key);
        st.forget(key);
    }

    void onUnWatch(ServerPlayer player, ServerLevel level, ChunkPos pos) {
        PlayerState st = states.get(player.getUUID());
        if (st == null || st.player != player || st.dimension != level.dimension()) {
            return;
        }
        long key = pos.toLong();
        // vanilla has told the client to forget the chunk, whoever sent it
        st.realSent.remove(key);
        st.forget(key);
    }

    /**
     * The view distance got smaller: vanilla only takes back the chunks that have a holder. The others that left the view
     * (sent by us, or real ones unloaded since) are taken back here.
     */
    private void viewDistances() {
        for (PlayerState st : states.values()) {
            if (st.player.isRemoved() || st.player.serverLevel().dimension() != st.dimension) {
                continue;
            }
            ChunkView view = ChunkView.of(st.player);
            int before = st.viewDistance;
            st.viewDistance = view.viewDistance();
            if (view.viewDistance() >= before) {
                continue;
            }
            it.unimi.dsi.fastutil.longs.LongOpenHashSet keys = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(st.realSent);
            keys.addAll(st.fake.keySet());
            keys.addAll(st.waiting.keySet());
            for (long key : keys.toLongArray()) {
                int x = ChunkPos.getX(key);
                int z = ChunkPos.getZ(key);
                if (view.contains(x, z)) {
                    continue;
                }
                if (st.player.isAlive() && (st.realSent.contains(key) || st.fake.get(key) == PlayerState.SENT)) {
                    st.player.connection.send(new ClientboundForgetLevelChunkPacket(x, z));
                }
                st.realSent.remove(key);
                st.forget(key);
            }
        }
    }

    /**
     * The chunk if vanilla sends it (or has sent it) to everyone who sees it, else null: 1.20.1 sends a chunk as soon as it is
     * ticking.
     */
    @Nullable
    private static LevelChunk chunkToSend(ChunkMap chunkMap, long key) {
        ChunkHolder h = chunkMap.visibleChunkMap.get(key);
        return h == null ? null : h.getTickingChunk();
    }

    // ---------------------------------------------------------------- tick

    void tick() {
        run(false);
    }

    /** @param catchUp between two ticks, because the last one is long ago (onClientMove) */
    private void run(boolean catchUp) {
        int tick = server.getTickCount();
        long now = System.nanoTime();
        boolean behind = catchUp || (lastRunNanos != 0L && now - lastRunNanos > BEHIND_NANOS);
        viewDistances();
        fastTravelTick(tick, behind);
        structuresFound();
        drainResults();
        long t1 = System.nanoTime();
        long s0 = sent + Previews.shownAgain;
        processResults(tick);
        long t2 = System.nanoTime();
        if (catchUp || tick % Config.SCAN_INTERVAL_TICKS.get() == 0) {
            scan(tick);
        } else {
            refill();
        }
        if (tick % 20 == 0) {
            logNear(tick, Config.DEBUG_NEAR_LOG.get());
            pruneShared();
        }
        lastRunNanos = System.nanoTime();
        net.stratrixa.skimview.preview.Cost.feeder(lastRunNanos - now, t2 - t1, sent + Previews.shownAgain - s0);
    }

    /** The server is behind when the feeder has not run for this long. */
    private static final long BEHIND_NANOS = 300_000_000L;
    private long lastRunNanos;

    /**
     * A movement packet of a player (or of the vehicle it steers) is about to be handled. Players move on their client, in
     * real time, one packet per client tick. Where the server cannot keep up, each packet that reaches a new chunk waits for
     * that chunk to be generated, and minutes can pass without a server tick; the positions the server knows then creep
     * along behind. So the speed is taken from the packets, and if the last tick is long ago the feeder runs here: the
     * stand-in zone is there before the packet is handled. Server thread, between ticks.
     */
    void onClientMove(ServerPlayer player, double x, double z) {
        if (player instanceof FakePlayer || !Double.isFinite(x) || !Double.isFinite(z)) {
            return;
        }
        PlayerState st = stateFor(player);
        if (st.hasPacketPos) {
            sample(st, x - st.packetX, z - st.packetZ, 1);
        }
        st.hasPacketPos = true;
        st.packetX = x;
        st.packetZ = z;
        st.movePackets++;
        if (lastRunNanos != 0L && System.nanoTime() - lastRunNanos > BEHIND_NANOS) {
            run(true);
        }
    }

    private void drainResults() {
        Result r;
        while ((r = results.poll()) != null) {
            if (r.readNanos() > 0) {
                readCount++;
                readNanos += r.readNanos();
            }
            if (r.buildNanos() > 0) {
                buildCount++;
                buildNanos += r.buildNanos();
            }
            if (r.packet() != null) {
                bytesCount++;
                bytesSum += r.bytes();
            }
            PlayerState cur = states.get(r.state().id);
            if (cur == r.state()) {
                cur.ready.add(r);
            }
            // else: the state was reset (logout / respawn / dimension change); drop the result
        }
    }

    /** Previews that lack a structure found just now: noted for the players that have them, and for the stand-ins. */
    private void structuresFound() {
        Previews.Change c;
        while ((c = Previews.nextChange()) != null) {
            for (long key : c.chunks()) {
                StandIns.onPreviewChange(c.level(), key);
                for (PlayerState st : states.values()) {
                    byte f = st.dimension == c.level().dimension() ? st.fake.get(key) : PlayerState.NONE;
                    if (f == PlayerState.SENT || f == PlayerState.REQUESTED) {
                        st.outdated.put(key, c.nanos());
                    }
                }
            }
        }
    }

    /** Asks for the new previews of the chunks in {@link PlayerState#outdated}, within the limit of requests under way. */
    private void sendAgain(PlayerState st, ServerLevel level, int budget) {
        if (st.outdated.isEmpty()) {
            return;
        }
        for (long key : st.outdated.keySet().toLongArray()) {
            byte f = st.fake.get(key);
            if (f == PlayerState.REQUESTED || st.again.containsKey(key)) {
                continue;
            }
            if (f != PlayerState.SENT || !Previews.knownUngenerated(level, key)) {
                st.outdated.remove(key); // gone, or the client has the saved chunk
                continue;
            }
            if (budget-- <= 0) {
                break;
            }
            st.outdated.remove(key);
            PreviewTicket t = previewTicket(st, level, key, BuildReason.PREVIEW_AGAIN);
            if (t != null) {
                st.again.put(key, t);
                st.inFlight++;
            }
        }
    }

    /** @return true if a packet was sent */
    private boolean handleAgain(PlayerState st, Result r) {
        long key = r.key();
        st.again.remove(key);
        ServerPlayer player = st.player;
        if (r.packet() == null || st.fake.get(key) != PlayerState.SENT || st.realSent.contains(key)
                || chunkToSend(player.serverLevel().getChunkSource().chunkMap, key) != null
                || player.serverLevel().getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) != null) {
            return false;
        }
        player.connection.send(r.packet());
        rememberPrint(st, key, r.packet());
        Previews.shownAgain++;
        return true;
    }

    private void processResults(int tick) {
        int retryTicks = Config.RETRY_TICKS.get();
        Iterator<PlayerState> it = states.values().iterator();
        while (it.hasNext()) {
            PlayerState st = it.next();
            ServerPlayer online = server.getPlayerList().getPlayer(st.id);
            if (online != st.player || online.serverLevel().dimension() != st.dimension) {
                // player gone or changed: results are dropped with the state
                st.cancelPreviews();
                it.remove();
                continue;
            }
            int sends = 0;
            int maxSends = Tuning.sendsPerTick(st.speed(), viewDistance(st));
            if ((st.feedFast() || st.active) && st.ready.size() > 1) {
                nearFirst(st);
            }
            while (sends < maxSends && !st.ready.isEmpty()) {
                Result r = st.ready.poll();
                st.inFlight--;
                try {
                    if (handleResult(st, r, tick, retryTicks)) {
                        sends++;
                    }
                } catch (Throwable t) {
                    logOnce("processing a result failed", t);
                    st.fake.put(r.key(), PlayerState.FAILED);
                    st.retryAt.put(r.key(), tick + retryTicks);
                }
            }
        }
    }

    /**
     * Results for the ground next to the player go to the front of its send queue (otherwise in arrival order), so the
     * per-tick send limit is spent on them first.
     */
    private static void nearFirst(PlayerState st) {
        ChunkPos pc = st.player.chunkPosition();
        java.util.ArrayList<Result> rest = new java.util.ArrayList<>(st.ready.size());
        java.util.ArrayList<Result> near = new java.util.ArrayList<>();
        for (Result r : st.ready) {
            if (StandIns.isNear(ChunkPos.getX(r.key()) - pc.x, ChunkPos.getZ(r.key()) - pc.z, st.vx, st.vz)) {
                near.add(r);
            } else {
                rest.add(r);
            }
        }
        if (near.isEmpty() || rest.isEmpty()) {
            return;
        }
        st.ready.clear();
        st.ready.addAll(near);
        st.ready.addAll(rest);
    }

    /** @return true if a packet was sent */
    private boolean handleResult(PlayerState st, Result r, int tick, int retryTicks) {
        long key = r.key();
        if (r.reason() == BuildReason.CANCELLED) {
            // a withdrawn preview request; the chunk was forgotten (and may have been asked for again since)
            droppedOutOfView++;
            return false;
        }
        if (r.reason() == BuildReason.PREVIEW_AGAIN) {
            return handleAgain(st, r);
        }
        long previewAsked = 0L;
        if (r.reason() == BuildReason.PREVIEW || (r.packet() == null && r.error() != null)) {
            PreviewTicket t = st.previews.remove(key);
            if (t != null) {
                previewAsked = t.created();
            }
        }
        if (st.fake.get(key) != PlayerState.REQUESTED) {
            droppedOutOfView++;
            nearFail(st, key, "DROP_NOT_REQUESTED_" + r.reason());
            return false;
        }
        if (r.packet() == null) {
            if (r.reason() == BuildReason.NO_DATA || r.reason() == BuildReason.STATUS_NOT_FULL) {
                // Not generated: fast (or still active) players get the preview terrain instead.
                ServerLevel level = st.player.serverLevel();
                // If the real chunk loaded while the disk was read, the read is out of date: it is handled as a failure
                // below (tried again later), not dropped, which would read the disk again at the next scan.
                LevelChunk real = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
                if (real == null) {
                    Previews.markUngenerated(level, key);
                    if (previewWanted(st, level) && requestPreview(st, level, key)) {
                        st.inFlight++;
                        return false;
                    }
                } else if (sendFromMemory(st, level, key, real)) {
                    return true;
                }
            }
            if (r.error() != null) {
                logOnce("building a chunk packet failed (" + r.reason() + ")", r.error());
            }
            st.fake.put(key, PlayerState.FAILED);
            st.retryAt.put(key, tick + retryTicks);
            st.requestedAt.remove(key);
            failed.merge(r.reason(), 1L, Long::sum);
            nearFail(st, key, "FAILED_" + r.reason() + (st.player.serverLevel().getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) != null ? "_loaded" : "_notloaded"));
            return false;
        }
        ServerPlayer player = st.player;
        int x = ChunkPos.getX(key);
        int z = ChunkPos.getZ(key);
        // Never send a disk copy when the real chunk has been sent, or is ready to be sent on the server:
        // a disk copy arriving after the real chunk would replace it with older data.
        if (st.realSent.contains(key) || chunkToSend(player.serverLevel().getChunkSource().chunkMap, key) != null) {
            st.fake.remove(key);
            droppedRealFirst++;
            nearFail(st, key, "DROP_REAL_FIRST");
            return false;
        }
        LevelChunk loaded = r.reason() == BuildReason.PREVIEW ? player.serverLevel().getChunkSource().getChunkNow(x, z) : null;
        if (loaded != null) {
            // The real chunk loaded while the preview was built: never send the preview over it. It is not ready to be
            // sent by vanilla yet (chunkToSend is null, checked above), so it is sent from memory; if that cannot be
            // done, try again later instead of reading the disk again at once.
            if (sendFromMemory(st, player.serverLevel(), key, loaded)) {
                return true;
            }
            st.fake.put(key, PlayerState.FAILED);
            st.retryAt.put(key, tick + retryTicks);
            nearFail(st, key, "FAILED_PREVIEW_BUT_LOADED_lightCorrect=" + loaded.isLightCorrect());
            return false;
        }
        if (!ChunkView.of(player).contains(x, z)) {
            st.fake.remove(key);
            droppedOutOfView++;
            return false;
        }
        player.connection.send(r.packet());
        rememberPrint(st, key, r.packet());
        st.fake.put(key, PlayerState.SENT);
        sent++;
        if (r.reason() == BuildReason.PREVIEW) {
            Previews.sent++;
            if (!st.outdated.isEmpty() && st.outdated.containsKey(key) && r.buildStart() > st.outdated.get(key)) {
                st.outdated.remove(key); // made after the structure was found
            }
        }
        long asked = st.requestedAt.remove(key);
        if (asked != 0L) {
            ChunkPos pc = player.chunkPosition();
            if (StandIns.isNear(x - pc.x, z - pc.z, st.vx, st.vz)) {
                countNearLatency(st, asked, previewAsked, r);
            }
        }
        return true;
    }

    /** DIAG: one chunk of the ground next to the player was sent; see PlayerState.nearLatency. */
    private static void countNearLatency(PlayerState st, long asked, long previewAsked, Result r) {
        long now = System.nanoTime();
        long[] a = st.nearLatency;
        long total = now - asked;
        a[0]++;
        a[1] += total;
        if (previewAsked != 0L) {
            a[2] += Math.max(0, previewAsked - asked); // read + way to the preview request
            long start = r.buildStart() >= previewAsked ? r.buildStart() : 0L;
            if (start != 0L) {
                a[4] += start - previewAsked;
                a[5] += Math.max(0, r.buildEnd() - start);
                a[6] += Math.max(0, r.done() - r.buildEnd());
            } else {
                a[6] += Math.max(0, r.done() - previewAsked); // built before it was asked for: encoding only
            }
        } else {
            a[3] += Math.max(0, r.done() - asked); // from disk: read and build
        }
        a[7] += Math.max(0, now - r.done());
        a[8] = Math.max(a[8], total);
    }

    /**
     * A real chunk that is loaded but neither saved yet nor ready to be sent by vanilla (a freshly generated chunk at the
     * rim of the loaded area, which stays there while the load radius is narrowed): the packet vanilla would send is made
     * from it here. Vanilla's own send replaces it later. Server thread.
     *
     * @return true if it was sent
     */
    private boolean sendFromMemory(PlayerState st, ServerLevel level, long key, LevelChunk chunk) {
        ServerPlayer player = st.player;
        try {
            if (chunk.getLevel() != level || chunk.getClass() != LevelChunk.class || !chunk.isLightCorrect()
                    || st.realSent.contains(key)
                    || chunkToSend(level.getChunkSource().chunkMap, key) != null
                    || !ChunkView.of(player).contains(ChunkPos.getX(key), ChunkPos.getZ(key))) {
                return false;
            }
            ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
            player.connection.send(packet);
            st.prints.put(key, ChunkPrint.of(packet));
            st.fake.put(key, PlayerState.SENT);
            sent++;
            sentFromMemory++;
            return true;
        } catch (Throwable t) {
            logOnce("sending a loaded chunk from memory failed", t);
            return false;
        }
    }

    private void scan(int tick) {
        if (!Config.ENABLED.get()) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            try {
                if (player instanceof FakePlayer || !player.isAlive() || player.isRemoved()) {
                    continue;
                }
                ServerLevel level = player.serverLevel();
                if (!Dimensions.handled(level)) {
                    continue;
                }
                scanPlayer(stateFor(player), level, ChunkView.of(player), tick);
            } catch (Throwable t) {
                logOnce("scanning the view of " + player.getGameProfile().getName() + " failed", t);
            }
        }
    }

    /**
     * Every tick, every player in every dimension: smoothed speed, the fast / slow state, and the penalty on the
     * source level of the player ticket tracker (only in {@link Dimensions#handled} dimensions while enabled and fastTravel are on).
     */
    private void fastTravelTick(int tick, boolean behind) {
        FastTravel.registerLevels(server);
        ChunkSystemCheck.tick();
        StandIns.beginTick();
        boolean fastTravel = Config.FAST_TRAVEL.get();
        // without the ticket hooks players still count as fast (what they are sent), only the load radius stays vanilla's
        boolean apply = fastTravel && Features.loadRadius() && Config.ENABLED.get();
        boolean standIn = Features.standIn() && Config.ENABLED.get();
        double fastSpeed = Config.FAST_SPEED.get();
        double slowSpeed = Config.SLOW_SPEED.get();
        int enterTicks = Config.FAST_ENTER_TICKS.get();
        int exitTicks = Config.FAST_EXIT_TICKS.get();
        int fastRadiusCfg = Config.FAST_LOAD_RADIUS.get();
        // -1: no PLAYER tickets while fast, which only makes sense with stand-ins
        boolean noTicketsCfg = fastRadiusCfg < 0 && standIn;
        int fastRadius = Math.max(0, fastRadiusCfg);
        int budget = Config.FAST_LOAD_BUDGET.get();
        int zoneRadius = Config.ZONE_RADIUS.get();
        int restoreStep = Config.RESTORE_STEP_TICKS.get();
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        for (ServerPlayer player : online) {
            try {
                if (player instanceof FakePlayer) {
                    continue;
                }
                PlayerState st = stateFor(player);
                updateSpeed(st, tick);
                boolean wasFast = st.fast;
                boolean wasFeedFast = st.feedFast();
                if (!fastTravel) {
                    st.fast = false;
                    st.early = false;
                    st.slowTicks = 0;
                } else {
                    double speed = Math.sqrt(st.vx * st.vx + st.vz * st.vz);
                    if (!st.fast) {
                        // Far above the threshold the feeder already treats the player as fast (previews, the ground
                        // first, no waitTicks): at n times fastSpeed after fastEnterTicks / n ticks, but not before
                        // min(5, fastEnterTicks) (a jump of a few blocks, e.g. an ender pearl, decays below the threshold
                        // before that). The load radius and the stand-in zone still wait for fastEnterTicks: vanilla keeps
                        // loading the edge of the area around the start, which mods read (structure lookups) as the
                        // player crosses it.
                        int early = enterTicks;
                        if (speed > fastSpeed) {
                            early = Math.max(Math.min(5, enterTicks), (int) Math.ceil(enterTicks * fastSpeed / speed));
                        }
                        st.early = st.fastTicks >= early;
                        // while the server waits for chunks there is no time for the full count
                        if (st.fastTicks >= enterTicks || (behind && st.early)) {
                            st.fast = true;
                            st.slowTicks = 0;
                        }
                    } else {
                        st.slowTicks = speed < slowSpeed ? st.slowTicks + 1 : 0;
                        if (st.slowTicks >= exitTicks) {
                            st.fast = false;
                            st.early = false;
                            st.fastTicks = 0;
                        }
                    }
                }
                if (st.fast) {
                    st.notFastTicks = 0;
                } else if (st.notFastTicks < Integer.MAX_VALUE) {
                    st.notFastTicks++;
                }
                ServerLevel level = player.serverLevel();
                boolean inDims = Dimensions.handled(level);
                if (!wasFeedFast && st.feedFast() && inDims) {
                    retryUngenerated(st, level);
                }
                ChunkPos chunk = player.chunkPosition();
                int vd = FastTravel.viewDistance(level);
                int fullView = FastTravel.serverViewDistance(level);

                // stand-in zone: from becoming fast until the real chunks in the whole view are loaded again, or at most
                // ACTIVE_AFTER_FAST_TICKS after it stopped being fast (a spectator has no tickets, so its view may never
                // load completely)
                if (!standIn || !inDims || !player.isAlive() || player.isRemoved()) {
                    st.active = false;
                } else if (st.fast) {
                    st.active = true;
                } else if (st.active && !wasFast && (st.notFastTicks >= Math.max(ACTIVE_AFTER_FAST_TICKS, (fullView + 4) * restoreStep)
                        || (st.restoreRadius < 0 && StandIns.allRealLoaded(level, chunk.x, chunk.z, fullView)))) {
                    st.active = false;
                }
                // Not while vanilla is already generating (or has) the player's chunk: where it keeps up (the End),
                // dropping the tickets would only turn chunks it was about to finish into stand-ins.
                boolean unknownToDisk = st.active && st.fast && StandIns.knownUngenerated(level, chunk.toLong());
                st.ungenerated = unknownToDisk && (st.noTickets || !StandIns.vanillaUnderway(level, chunk.toLong()));
                if (unknownToDisk && !st.noTickets && Config.DEBUG_NEAR_LOG.get()) {
                    SkimView.LOGGER.info("skimview near {} t={} player chunk {} not on disk; vanilla has it at {}", player.getGameProfile().getName(),
                            tick, chunk, StandIns.vanillaStatus(level, chunk.toLong()));
                }

                int penalty = 0;
                if (apply && st.fast && inDims) {
                    st.restoreRadius = -1;
                    // Over ungenerated terrain no PLAYER tickets at all, but only when stand-ins can be made there
                    // (otherwise nothing would show up and every chunk access would wait for generation).
                    if (noTicketsCfg || (standIn && st.ungenerated && st.ticketTrial == 0 && StandIns.canServeUngenerated(level))) {
                        st.noTickets = true;
                    }
                    if (!noTicketsCfg && Tuning.integrated()) {
                        tryTicketsAgain(st, budget);
                    }
                    if (st.noTickets) {
                        penalty = vd + 1;
                    } else {
                        // The faster the player, the smaller the radius: vanilla fully loads (2 * r + 5) chunk
                        // columns per chunk travelled. Within one fast period the radius only shrinks, so that speed
                        // changes do not make rings of chunks load and unload again and again.
                        int target = fastRadius;
                        double speedNow = Math.sqrt(st.vx * st.vx + st.vz * st.vz);
                        if (budget > 0 && speedNow > 0.0) {
                            int byBudget = (int) Math.floor((budget / speedNow - 5.0) / 2.0);
                            target = Math.max(0, Math.min(fastRadius, byBudget));
                        }
                        st.fastRadius = st.fastRadius < 0 ? target : Math.min(st.fastRadius, target);
                        st.fastRadius = Math.min(st.fastRadius, fastRadius);
                        penalty = Math.max(0, vd - st.fastRadius);
                    }
                } else {
                    if (wasFast && !st.fast && (st.fastRadius >= 0 || st.noTickets) && apply && inDims && standIn
                            && restoreStep > 0) {
                        // Widen the radius from near to far instead of all at once.
                        st.restoreRadius = Math.max(2, st.noTickets ? 0 : st.fastRadius);
                        st.restoreTicks = 0;
                    }
                    if (!st.fast) {
                        st.ticketTrial = 0;
                        st.trialWaited = 0;
                        st.trialAfter = FIRST_TRIAL_AFTER;
                        st.fastRadius = -1;
                        st.noTickets = false;
                    }
                    if (st.restoreRadius >= 0) {
                        if (!apply || !inDims || !standIn || restoreStep == 0) {
                            st.restoreRadius = -1;
                        } else {
                            st.restoreTicks++;
                            if (st.restoreTicks >= restoreStep
                                    || StandIns.allRealLoaded(level, chunk.x, chunk.z, st.restoreRadius)) {
                                st.restoreRadius++;
                                st.restoreTicks = 0;
                            }
                            if (st.restoreRadius >= vd) {
                                st.restoreRadius = -1;
                            } else {
                                penalty = vd - st.restoreRadius;
                            }
                        }
                    }
                }
                if (Config.DEBUG_NEAR_LOG.get() && (wasFast != st.fast || wasFeedFast != st.feedFast() || st.noTickets != st.loggedNoTickets)) {
                    SkimView.LOGGER.info("skimview near {} t={} fast={} early={} noTickets={} penalty={} speed={} chunk={}", player.getGameProfile().getName(),
                            tick, st.fast, st.early, st.noTickets, penalty, String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(st.vx * st.vx + st.vz * st.vz)), chunk);
                }
                st.loggedNoTickets = st.noTickets;
                FastTravel.setPenalty(player, penalty);
                if (!st.active && st.early && !st.fast && standIn && inDims && player.isAlive() && !player.isRemoved()) {
                    // about to become fast: its path ahead is made already, and handed out where vanilla has not loaded it
                    StandIns.addStarting(player, st.vx, st.vz);
                }
                if (st.active) {
                    // After slowing down, new chunks at the rim of the loaded area read and change their neighbours, which
                    // are not generated yet: without stand-ins there each of them would be waited for.
                    StandIns.addActive(player, st.vx, st.vz, Math.max(-1, vd - penalty),
                            st.fast ? zoneRadius : Math.max(zoneRadius, fullView + 3));
                }
            } catch (Throwable t) {
                logOnce("fast travel update of " + player.getGameProfile().getName() + " failed", t);
            }
        }
        try {
            FastTravel.sweep(online);
        } catch (Throwable t) {
            logOnce("fast travel cleanup failed", t);
        }
        try {
            StandIns.endTick();
        } catch (Throwable t) {
            logOnce("stand-in update failed", t);
        }
    }

    /** A singleplayer world tries real chunks again after this many ticks at a speed vanilla may keep up with, then less often. */
    private static final int FIRST_TRIAL_AFTER = 200;
    private static final int MAX_TRIAL_AFTER = 1200;
    private static final int TRIAL_TICKS = 120;
    private static final int TRIAL_RADIUS = 4;

    /**
     * Without tickets nothing real is generated below the player: no villages, no animals. That is right for a ship at
     * 100 m/s, but an elytra flight (2 chunks/s) often loses vanilla only once, at its start. So at such speeds the tickets
     * come back for a while; if vanilla falls behind again they go again, and the next try waits twice as long.
     */
    private static void tryTicketsAgain(PlayerState st, int budget) {
        if (st.ticketTrial > 0) {
            st.ticketTrial--;
        }
        if (!st.noTickets) {
            return;
        }
        boolean slowEnough = budget <= 0 || st.speed() * (2 * TRIAL_RADIUS + 5) <= budget;
        st.trialWaited = slowEnough ? st.trialWaited + 1 : 0;
        if (st.trialWaited >= st.trialAfter) {
            st.trialWaited = 0;
            st.trialAfter = Math.min(MAX_TRIAL_AFTER, st.trialAfter * 2);
            st.ticketTrial = TRIAL_TICKS;
            st.noTickets = false;
            st.fastRadius = -1;
        }
    }

    /** Ticks without a movement packet after which the position on the server is looked at instead. */
    private static final int NO_PACKET_TICKS = 3;

    /** Once per tick: the speed of players whose client sends no movement (standing, or carried by a ship or a seat). */
    private void updateSpeed(PlayerState st, int tick) {
        double x = st.player.getX();
        double z = st.player.getZ();
        if (st.movePackets > 0) {
            st.movePackets = 0;
            st.noPacketTicks = 0;
        } else if (tick > st.lastTick && ++st.noPacketTicks >= NO_PACKET_TICKS) {
            st.hasPacketPos = false;
            if (st.hasLastPos) {
                sample(st, x - st.lastX, z - st.lastZ, tick - st.lastTick);
            }
        }
        st.hasLastPos = true;
        st.lastX = x;
        st.lastZ = z;
        st.lastTick = tick;
    }

    /** The player moved this many blocks in {@code ticks} ticks (its client's, or the server's). */
    private static void sample(PlayerState st, double dx, double dz, int ticks) {
        double dt = ticks / 20.0;
        double ivx = dx / 16.0 / dt;
        double ivz = dz / 16.0 / dt;
        // More than 64 blocks per tick (1280 m/s) is a teleport, not travel: it must not count as speed, or a
        // long /tp would be taken for fast travel and shrink the load radius at the destination.
        if (ivx * ivx + ivz * ivz > 80.0 * 80.0) {
            st.vx = 0.0;
            st.vz = 0.0;
            ivx = 0.0;
            ivz = 0.0;
        }
        // Exponential smoothing that keeps half of the old value per 2 ticks.
        double keep = Math.pow(0.5, ticks / 2.0);
        st.vx = st.vx * keep + ivx * (1.0 - keep);
        st.vz = st.vz * keep + ivz * (1.0 - keep);
        st.fastTicks = st.speed() >= Config.FAST_SPEED.get() ? st.fastTicks + ticks : 0;
    }

    /**
     * Asks for the chunks in view that the client lacks. For a fast (or still active) player the ground next to it
     * (StandIns.isNear: within NEAR_RADIUS, and just ahead on its path) comes first: asked for nearest first, beyond the
     * maxInFlight limit of the rest (up to twice it in all), and what is already asked for and still waits for a worker
     * is moved to the front of the pool. The rest is asked for nearest to the focus point first, within maxInFlight.
     */
    /**
     * Between scans: chunks the last scan put off for the read limit are asked for as reads finish (in the scan's order),
     * so the disk is kept busy without a long queue.
     */
    private void refill() {
        int readCap = Config.MAX_READS_IN_FLIGHT.get();
        if (readCap <= 0) {
            return;
        }
        boolean includeBe = Config.INCLUDE_BLOCK_ENTITIES.get();
        boolean diag = Config.DEBUG_NEAR_LOG.get();
        for (PlayerState st : states.values()) {
            if (st.capDeferred.isEmpty() || st.player.isRemoved() || st.player.serverLevel().dimension() != st.dimension) {
                continue;
            }
            ChunkView view = ChunkView.of(st.player);
            ServerLevel level = st.player.serverLevel();
            var chunkMap = level.getChunkSource().chunkMap;
            BuildContext ctx = context(level);
            int maxInFlight = 2 * Tuning.inFlight(st.speed(), view.viewDistance());
            int i = st.capDeferredAt;
            while (i < st.capDeferred.size() && st.inFlight < maxInFlight && StandIns.readsInFlight(level) < readCap) {
                long key = st.capDeferred.getLong(i++);
                if (st.fake.containsKey(key) || st.realSent.contains(key) || !view.contains(ChunkPos.getX(key), ChunkPos.getZ(key))
                        || chunkToSend(chunkMap, key) != null) {
                    continue;
                }
                request(st, level, ctx, key, includeBe, diag);
            }
            st.capDeferredAt = i;
        }
    }

    private void scanPlayer(PlayerState st, ServerLevel level, ChunkView view, int tick) {
        st.capDeferred.clear();
        st.capDeferredAt = 0;
        // speed is updated every tick in fastTravelTick; fast players get chunks as soon as they come into view
        int waitTicks = st.feedFast() ? 0 : Config.WAIT_TICKS.get();
        int cx = view.center().x;
        int cz = view.center().z;
        int vd = view.viewDistance();
        boolean tiers = st.feedFast() || st.active;
        ChunkPos pc = st.player.chunkPosition();

        double[] focus = focus(st, view);
        double fx = focus[0];
        double fz = focus[1];
        Previews.look(level, st.player, cx, cz, fx, fz, vd, tiers);

        LongArrayList keys = new LongArrayList();
        DoubleArrayList scores = new DoubleArrayList();
        LongArrayList nearKeys = new LongArrayList();
        DoubleArrayList nearScores = new DoubleArrayList();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet nearEligible = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        st.nearScans++;
        var chunkMap = level.getChunkSource().chunkMap;
        int r = vd + 1;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                if (!view.contains(x, z)) {
                    continue;
                }
                long key = ChunkPos.asLong(x, z);
                // DIAG: within 4 of the view centre
                boolean diagNear = Math.abs(x - cx) <= 4 && Math.abs(z - cz) <= 4;
                if (st.realSent.contains(key)) {
                    continue;
                }
                int ndx = x - pc.x;
                int ndz = z - pc.z;
                boolean near = tiers && StandIns.isNear(ndx, ndz, st.vx, st.vz);
                byte f = st.fake.get(key);
                if (f == PlayerState.REQUESTED || f == PlayerState.SENT) {
                    if (f == PlayerState.REQUESTED) {
                        if (diagNear) {
                            st.near[0]++;
                        }
                        if (near) {
                            // asked for earlier, maybe with a place in the pool that is out of date now
                            PreviewTicket t = st.previews.get(key);
                            if (t != null) {
                                Previews.promoteNear(t, StandIns.nearScore(ndx, ndz, tick));
                            }
                        }
                    }
                    continue;
                }
                if (f == PlayerState.FAILED && tick < st.retryAt.get(key)) {
                    if (diagNear) {
                        st.near[1]++;
                    }
                    continue;
                }
                if (chunkToSend(chunkMap, key) != null) {
                    if (diagNear) {
                        st.near[3]++;
                    }
                    continue;
                }
                if (!st.waiting.containsKey(key)) {
                    st.waiting.put(key, tick);
                }
                if (tick - st.waiting.get(key) >= waitTicks) {
                    if (near) {
                        nearKeys.add(key);
                        nearScores.add(StandIns.nearScore(ndx, ndz, tick));
                    } else {
                        double dx = x - fx;
                        double dz = z - fz;
                        keys.add(key);
                        scores.add(dx * dx + dz * dz);
                    }
                    if (diagNear) {
                        nearEligible.add(key);
                    }
                } else if (diagNear) {
                    st.near[4]++;
                }
            }
        }

        int cap = Tuning.inFlight(st.speed(), vd);
        BuildContext ctx = context(level);
        boolean includeBe = Config.INCLUDE_BLOCK_ENTITIES.get();
        boolean diag = Config.DEBUG_NEAR_LOG.get();
        // the ground next to the player first, beyond the limit of the rest
        requestInOrder(st, level, ctx, nearKeys, nearScores, 2 * cap - st.inFlight, includeBe, diag, nearEligible);
        sendAgain(st, level, 2 * cap - st.inFlight);
        requestInOrder(st, level, ctx, keys, scores, cap - st.inFlight, includeBe, diag, nearEligible);
        st.near[6] += nearEligible.size();
    }

    /** Asks for up to {@code budget} of the keys, lowest score first. */
    private void requestInOrder(PlayerState st, ServerLevel level, BuildContext ctx, LongArrayList keys, DoubleArrayList scores,
                                int budget, boolean includeBe, boolean diag, it.unimi.dsi.fastutil.longs.LongOpenHashSet nearEligible) {
        if (budget <= 0 || keys.isEmpty()) {
            return;
        }
        int[] order = new int[keys.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        double[] sc = scores.elements();
        IntArrays.quickSort(order, (a, b) -> Double.compare(sc[a], sc[b]));
        int readCap = Config.MAX_READS_IN_FLIGHT.get();
        int asked = 0;
        for (int i = 0; i < order.length && asked < budget; i++) {
            long key = keys.getLong(order[i]);
            if (readCap > 0 && needsRead(level, key) && StandIns.readsInFlight(level) >= readCap) {
                // the disk is busy: later (nearest first again at the next scan). Vanilla's own loads wait behind
                // every read in the queue, so it is kept short.
                readCapDeferred++;
                st.capDeferred.add(key);
                continue;
            }
            asked++;
            request(st, level, ctx, key, includeBe, diag);
            if (nearEligible.remove(key)) {
                st.near[5]++;
            }
        }
    }

    /** DIAG */
    private static void nearFail(PlayerState st, long key, String why) {
        ChunkView view = ChunkView.of(st.player);
        if (Math.abs(ChunkPos.getX(key) - view.center().x) <= 4 && Math.abs(ChunkPos.getZ(key) - view.center().z) <= 4) {
            st.nearFail.merge(why, 1, Integer::sum);
        }
    }

    /**
     * DIAG (debugNearLog): once a second, why the chunks next to a fast or active player were not there, how long the
     * chunks of the ground next to it took, and where the requests in flight are. The counters are kept either way.
     */
    private void logNear(int tick, boolean log) {
        for (PlayerState st : states.values()) {
            int sum = 0;
            for (int v : st.near) {
                sum += v;
            }
            if (log && (sum > 0 || !st.nearFail.isEmpty() || st.nearLatency[0] > 0)) {
                long[] a = st.nearLatency;
                long n = Math.max(1, a[0]);
                // requests in flight: [no preview ticket yet (disk read, or result not handled), ticket waiting for a
                // worker, ticket being worked on]; the same for the ground next to the player
                int[] fl = new int[6];
                ChunkPos pc = st.player.chunkPosition();
                for (Long2ByteMap.Entry e : st.fake.long2ByteEntrySet()) {
                    if (e.getByteValue() != PlayerState.REQUESTED) {
                        continue;
                    }
                    long key = e.getLongKey();
                    PreviewTicket t = st.previews.get(key);
                    int stage = t == null ? 0 : t.waiting() ? 1 : 2;
                    fl[stage]++;
                    if (StandIns.isNear(ChunkPos.getX(key) - pc.x, ChunkPos.getZ(key) - pc.z, st.vx, st.vz)) {
                        fl[3 + stage]++;
                    }
                }
                var pool = StandIns.pool();
                int[] q = pool == null ? new int[net.stratrixa.skimview.standin.BuildPool.CLASSES] : pool.queuedByClass();
                SkimView.LOGGER.info("skimview near {} t={} scans={} fast={} active={} noTickets={} inFlight={} ready={} | requested={} failedWait={} vanillaPending={} vanillaToSend={} waitTicks={} askedNow={} cutByBudget={} | results {}"
                                + " | groundSent={} ms avg={} max={} [readAndHop={} diskPath={} poolWait={} build={} encode={} sendQueue={}] | inFlight noTicket/waiting/working={}/{}/{} ground {}/{}/{} | pool critical/near/standIn/visual={}/{}/{}/{}",
                        st.player.getGameProfile().getName(), tick, st.nearScans, st.fast, st.active, st.noTickets, st.inFlight, st.ready.size(),
                        st.near[0], st.near[1], st.near[2], st.near[3], st.near[4], st.near[5], st.near[6], st.nearFail,
                        a[0], ms(a[1] / n), ms(a[8]), ms(a[2] / n), ms(a[3] / n), ms(a[4] / n), ms(a[5] / n), ms(a[6] / n), ms(a[7] / n),
                        fl[0], fl[1], fl[2], fl[3], fl[4], fl[5], q[0], q[1], q[2], q[3]);
            }
            java.util.Arrays.fill(st.near, 0);
            java.util.Arrays.fill(st.nearLatency, 0L);
            st.nearScans = 0;
            st.nearFail.clear();
            if (!log) {
                st.requestedAt.clear();
            }
        }
    }

    private static String ms(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.0f", nanos / 1e6);
    }

    private static int viewDistance(PlayerState st) {
        return ChunkView.of(st.player).viewDistance();
    }

    /** Focus point = view centre + speed * lookAhead, offset capped at 0.6 * view radius. */
    private static double[] focus(PlayerState st, ChunkView view) {
        double ox = st.vx * Config.LOOK_AHEAD_SECONDS.get();
        double oz = st.vz * Config.LOOK_AHEAD_SECONDS.get();
        double len = Math.sqrt(ox * ox + oz * oz);
        double cap = view.viewDistance() * 0.6;
        if (len > cap && len > 0) {
            ox = ox / len * cap;
            oz = oz / len * cap;
        }
        return new double[] {view.center().x + ox, view.center().z + oz};
    }

    // ---------------------------------------------------------------- preview terrain

    /** Fast players, and players still active after being fast, get preview terrain where nothing is generated. */
    private static boolean previewWanted(PlayerState st, ServerLevel level) {
        return (st.feedFast() || st.active) && Previews.supports(level);
    }

    /**
     * Asks for a preview packet of a chunk that is REQUESTED and counted in inFlight; its outcome comes back as one
     * Result. Server thread.
     *
     * @return false if no preview can be made (the caller then fails the request as before)
     */
    private boolean requestPreview(PlayerState st, ServerLevel level, long key) {
        PreviewTicket t = previewTicket(st, level, key, BuildReason.PREVIEW);
        if (t == null) {
            return false;
        }
        PreviewTicket old = st.previews.put(key, t);
        if (old != null) {
            old.cancel();
        }
        return true;
    }

    /** @param made the reason of the result if it is made */
    @Nullable
    private PreviewTicket previewTicket(PlayerState st, ServerLevel level, long key, BuildReason made) {
        double score = 0.0;
        ChunkPos pc = st.player.chunkPosition();
        int dx0 = ChunkPos.getX(key) - pc.x;
        int dz0 = ChunkPos.getZ(key) - pc.z;
        boolean near = (st.feedFast() || st.active) && StandIns.isNear(dx0, dz0, st.vx, st.vz);
        if (near) {
            score = StandIns.nearScore(dx0, dz0, server.getTickCount());
        } else {
            double[] f = focus(st, ChunkView.of(st.player));
            double dx = ChunkPos.getX(key) - f[0];
            double dz = ChunkPos.getZ(key) - f[1];
            score = dx * dx + dz * dz;
        }
        try {
            return Previews.requestPacket(level, key, near, score, Config.INCLUDE_BLOCK_ENTITIES.get(), o -> {
                BuildReason reason = o.cancelled() ? BuildReason.CANCELLED : o.packet() != null || made == BuildReason.PREVIEW_AGAIN ? made : BuildReason.ERROR;
                results.add(new Result(st, key, o.packet(), reason, o.bytes(), 0, o.packet() != null ? Math.max(1, o.buildNanos()) : 0, o.error(),
                        o.buildStart(), o.buildEnd(), System.nanoTime()));
            });
        } catch (Throwable e) {
            logOnce("asking for a preview chunk failed", e);
            return null;
        }
    }

    /** Became fast: chunks that failed because they are not generated are asked for again (now as previews). */
    private static void retryUngenerated(PlayerState st, ServerLevel level) {
        if (!Previews.supports(level)) {
            return;
        }
        LongArrayList again = new LongArrayList();
        for (Long2ByteMap.Entry e : st.fake.long2ByteEntrySet()) {
            if (e.getByteValue() == PlayerState.FAILED && Previews.knownUngenerated(level, e.getLongKey())) {
                again.add(e.getLongKey());
            }
        }
        for (int i = 0; i < again.size(); i++) {
            st.fake.remove(again.getLong(i));
            st.retryAt.remove(again.getLong(i));
        }
    }

    /** True if a request for the chunk would read the disk (not known to be ungenerated, no shared read or packet). */
    private boolean needsRead(ServerLevel level, long key) {
        if (Previews.knownUngenerated(level, key) || (Config.PREVIEW_TERRAIN.get() && StandIns.knownUngenerated(level, key))) {
            return false;
        }
        var m = shared.get(level.dimension());
        Shared sh = m == null ? null : m.get(key);
        return sh == null || (sh.done && System.nanoTime() - sh.doneAt > SHARE_NANOS);
    }

    private void request(PlayerState st, ServerLevel level, BuildContext ctx, long key, boolean includeBe, boolean diag) {
        st.fake.put(key, PlayerState.REQUESTED);
        st.retryAt.remove(key);
        st.inFlight++;
        if (diag) {
            st.requestedAt.put(key, System.nanoTime());
        }
        if (!Previews.knownUngenerated(level, key) && Config.PREVIEW_TERRAIN.get() && StandIns.knownUngenerated(level, key)) {
            // the stand-in of this chunk was made already and found nothing full on disk: no second read
            Previews.markUngenerated(level, key);
        }
        if (Previews.knownUngenerated(level, key)) {
            // known not to be on disk: no read
            if (!(previewWanted(st, level) && requestPreview(st, level, key))) {
                results.add(new Result(st, key, null, BuildReason.NO_DATA, 0, 0, 0, null));
            }
            return;
        }
        // another player asked for the same chunk a moment ago: its read (or its packet) serves this one too
        var m = shared.computeIfAbsent(level.dimension(), k -> new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>());
        Shared old = m.get(key);
        if (old != null) {
            synchronized (old) {
                if (!old.done) {
                    old.waiters.add(st);
                    sharedJoined++;
                    return;
                }
            }
            Result r = old.result;
            if (r != null && r.packet() != null && System.nanoTime() - old.doneAt <= SHARE_NANOS) {
                results.add(new Result(st, key, r.packet(), r.reason(), r.bytes(), 0, 0, null));
                sharedReused++;
                return;
            }
            m.remove(key);
        }
        Shared sh = new Shared();
        sh.waiters.add(st);
        m.put(key, sh);
        ChunkPos pos = new ChunkPos(key);
        long t0 = System.nanoTime();
        CompletableFuture<Optional<CompoundTag>> read;
        try {
            read = StandIns.sharedRead(level, pos, () -> StandIns.feederRead(level, pos));
        } catch (Throwable t) {
            finish(sh, key, new Result(st, key, null, BuildReason.ERROR, 0, 0, 0, t));
            return;
        }
        read.whenComplete((opt, err) -> {
            long readNs = Math.max(1, System.nanoTime() - t0);
            if (err != null) {
                finish(sh, key, new Result(st, key, null, BuildReason.ERROR, 0, readNs, 0, err));
                return;
            }
            try {
                workers.execute(() -> finish(sh, key, build(st, key, pos, opt, ctx, includeBe, readNs)));
            } catch (Throwable t) {
                // rejected (server stopping) or similar: still hand back one result
                finish(sh, key, new Result(st, key, null, BuildReason.ERROR, 0, readNs, 0, t));
            }
        });
    }

    /** A shared read is built: one result for each player that asked for it (the timings are counted once). Any thread. */
    private void finish(Shared sh, long key, Result r) {
        java.util.List<PlayerState> to;
        synchronized (sh) {
            sh.done = true;
            sh.result = r;
            sh.doneAt = System.nanoTime();
            to = new java.util.ArrayList<>(sh.waiters);
            sh.waiters.clear();
        }
        for (int i = 0; i < to.size(); i++) {
            PlayerState w = to.get(i);
            results.add(i == 0 && w == r.state() ? r
                    : new Result(w, key, r.packet(), r.reason(), r.bytes(), 0, 0, r.error(), r.buildStart(), r.buildEnd(), r.done()));
        }
    }

    /** Worker thread: uses only the NBT and the context. */
    private Result build(PlayerState st, long key, ChunkPos pos, @Nullable Optional<CompoundTag> opt, BuildContext ctx,
                       boolean includeBe, long readNs) {
        long t0 = System.nanoTime();
        Result result;
        try {
            if (opt == null || opt.isEmpty()) {
                result = new Result(st, key, null, BuildReason.NO_DATA, 0, readNs, 0, null);
            } else {
                DiskChunkPacketBuilder.Result b = DiskChunkPacketBuilder.build(opt.get(), pos, ctx, includeBe);
                long buildNs = Math.max(1, System.nanoTime() - t0);
                if (b.packet() != null) {
                    prints.put(b.packet(), ChunkPrint.of(b.packet()));
                }
                result = new Result(st, key, b.packet(), b.reason(), b.bytes(), readNs, buildNs, null);
            }
        } catch (Throwable t) {
            result = new Result(st, key, null, BuildReason.ERROR, 0, readNs, Math.max(1, System.nanoTime() - t0), t);
        }
        return result;
    }

    // ---------------------------------------------------------------- disk test

    /**
     * Reads and builds every chunk in a square straight from disk through the same read / worker pipeline, without
     * sending anything. Reports how many could be built and how fast. Call on the server thread.
     */
    void diskTest(ServerLevel level, int centerX, int centerZ, int radius, java.util.function.Consumer<List<String>> done) {
        BuildContext ctx = context(level);
        int total = (2 * radius + 1) * (2 * radius + 1);
        AtomicInteger left = new AtomicInteger(total);
        ConcurrentHashMap<BuildReason, AtomicInteger> reasons = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong bytes = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong readNs = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong buildNs = new java.util.concurrent.atomic.AtomicLong();
        AtomicInteger built = new AtomicInteger();
        long start = System.nanoTime();
        Runnable finishOne = () -> {
            if (left.decrementAndGet() == 0) {
                double secs = (System.nanoTime() - start) / 1e9;
                List<String> lines = new java.util.ArrayList<>();
                int ok = built.get();
                lines.add(String.format("skimview disktest: %d chunks in %.2f s (%.0f chunks/s), built %d", total, secs,
                        total / Math.max(secs, 1e-9), ok));
                lines.add(String.format("avg read %.2f ms, avg build %.2f ms, avg packet %d bytes",
                        readNs.get() / 1e6 / total, ok == 0 ? 0.0 : buildNs.get() / 1e6 / ok, ok == 0 ? 0 : bytes.get() / ok));
                StringBuilder sb = new StringBuilder("not built:");
                reasons.forEach((k, v) -> sb.append(' ').append(k).append('=').append(v.get()));
                lines.add(reasons.isEmpty() ? "not built: none" : sb.toString());
                server.execute(() -> done.accept(lines));
            }
        };
        for (int x = centerX - radius; x <= centerX + radius; x++) {
            for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                ChunkPos pos = new ChunkPos(x, z);
                long t0 = System.nanoTime();
                StandIns.readSaved(level, pos).whenComplete((opt, err) -> {
                    readNs.addAndGet(System.nanoTime() - t0);
                    if (err != null || opt == null || opt.isEmpty()) {
                        reasons.computeIfAbsent(err != null ? BuildReason.ERROR : BuildReason.NO_DATA, k -> new AtomicInteger())
                                .incrementAndGet();
                        finishOne.run();
                        return;
                    }
                    try {
                        workers.execute(() -> {
                            long b0 = System.nanoTime();
                            try {
                                DiskChunkPacketBuilder.Result b = DiskChunkPacketBuilder.build(opt.get(), pos, ctx, true);
                                if (b.packet() != null) {
                                    built.incrementAndGet();
                                    bytes.addAndGet(b.bytes());
                                    buildNs.addAndGet(System.nanoTime() - b0);
                                } else {
                                    reasons.computeIfAbsent(b.reason(), k -> new AtomicInteger()).incrementAndGet();
                                }
                            } catch (Throwable t) {
                                logOnce("disktest build failed", t);
                                reasons.computeIfAbsent(BuildReason.ERROR, k -> new AtomicInteger()).incrementAndGet();
                            }
                            finishOne.run();
                        });
                    } catch (Throwable t) {
                        reasons.computeIfAbsent(BuildReason.ERROR, k -> new AtomicInteger()).incrementAndGet();
                        finishOne.run();
                    }
                });
            }
        }
    }

    // ---------------------------------------------------------------- status helpers

    /** Counts in view: [view, realSent, SENT, REQUESTED, neither real nor SENT, ready for vanilla but not sent yet]. */
    static int[] viewCounts(PlayerState st) {
        int[] c = new int[6];
        ChunkView view = ChunkView.of(st.player);
        ChunkMap chunkMap = st.player.serverLevel().getChunkSource().chunkMap;
        int cx = view.center().x;
        int cz = view.center().z;
        int r = view.viewDistance() + 1;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                if (!view.contains(x, z)) {
                    continue;
                }
                long key = ChunkPos.asLong(x, z);
                c[0]++;
                boolean real = st.realSent.contains(key);
                byte f = st.fake.get(key);
                if (real) {
                    c[1]++;
                }
                if (f == PlayerState.SENT) {
                    c[2]++;
                }
                if (f == PlayerState.REQUESTED) {
                    c[3]++;
                }
                if (!real && f != PlayerState.SENT) {
                    c[4]++;
                }
                if (!real && chunkToSend(chunkMap, key) != null) {
                    c[5]++;
                }
            }
        }
        return c;
    }

    static int countFake(PlayerState st, byte value) {
        int n = 0;
        for (Long2ByteMap.Entry e : st.fake.long2ByteEntrySet()) {
            if (e.getByteValue() == value) {
                n++;
            }
        }
        return n;
    }
}
