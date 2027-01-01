package net.stratrixa.skimview;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.stratrixa.skimview.preview.PreviewTicket;

/**
 * Per-player state. Main thread only. A new object is made whenever the player object or the dimension
 * changes, so results of requests made for an older object can be recognised and dropped.
 */
final class PlayerState {
    static final byte NONE = 0;
    static final byte REQUESTED = 1;
    static final byte SENT = 2;
    static final byte FAILED = 3;

    final UUID id;
    final ServerPlayer player;
    final ResourceKey<Level> dimension;

    /** View distance of the level when last looked at (ChunkFeeder.viewDistances). */
    int viewDistance;

    /** Chunks vanilla has sent. */
    final LongOpenHashSet realSent = new LongOpenHashSet();
    /** skimview state per chunk. */
    final Long2ByteOpenHashMap fake = new Long2ByteOpenHashMap();
    /** Prints of the SENT chunks (ChunkPrint): what the client shows there. */
    final Long2ObjectOpenHashMap<ChunkPrint> prints = new Long2ObjectOpenHashMap<>();
    /** For FAILED chunks: the tick at which they may be tried again. */
    final Long2IntOpenHashMap retryAt = new Long2IntOpenHashMap();
    /** Tick at which a not-yet-sent chunk in view was first seen. */
    final Long2IntOpenHashMap waiting = new Long2IntOpenHashMap();
    /** Chunks the last scan would have asked for but put off for the read limit, in its order (asked for between scans). */
    final it.unimi.dsi.fastutil.longs.LongArrayList capDeferred = new it.unimi.dsi.fastutil.longs.LongArrayList();
    int capDeferredAt;
    /** Results taken from the worker queue but not processed yet (send limit). */
    final ArrayDeque<ChunkFeeder.Result> ready = new ArrayDeque<>();
    /** Requests made minus results processed. */
    int inFlight;
    /** DIAG: why chunks within 4 of the player that the client lacks were not asked for, summed over the scans. */
    final int[] near = new int[7];
    int nearScans;
    final java.util.TreeMap<String, Integer> nearFail = new java.util.TreeMap<>();
    /** DIAG: System.nanoTime of the request of each REQUESTED chunk (only while debugNearLog is on). */
    final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap requestedAt = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    /**
     * DIAG: chunks of the ground next to the player sent this second: [count, sum of the time (ns) from the request to
     * the send, of the disk read and the way to the preview request, of the time to a disk-built result, of the wait for
     * a preview worker, of the build, of the encoding until the result was queued, of the wait in the send queue, the
     * longest total].
     */
    final long[] nearLatency = new long[9];
    /** Preview packet requests not answered yet (withdrawn when the chunk is forgotten). */
    final Long2ObjectOpenHashMap<PreviewTicket> previews = new Long2ObjectOpenHashMap<>();

    /** Previews sent (or asked for) that lack a structure found since: the time (System.nanoTime) it was found. */
    final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap outdated = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    /** Requests for the new previews of those. The client keeps the old one until then. */
    final Long2ObjectOpenHashMap<PreviewTicket> again = new Long2ObjectOpenHashMap<>();

    // smoothed speed in chunks per second
    boolean hasLastPos;
    double lastX;
    double lastZ;
    int lastTick;
    // position in the last movement packet, and packets since the last tick
    boolean hasPacketPos;
    double packetX;
    double packetZ;
    int movePackets;
    int noPacketTicks;
    double vx;
    double vz;

    // fast travel: "fast" and the consecutive ticks above fastSpeed / below slowSpeed
    boolean fast;
    /** Ticks in a row above fastSpeed (of the client, for players that move themselves). */
    int fastTicks;
    int slowTicks;
    /** Not fast yet, but far enough above fastSpeed that the feeder treats it as fast already (see fastTravelTick). */
    boolean early;
    /** Ticks since the player was last fast (0 while fast). */
    int notFastTicks;
    /** Ticket radius used while fast. Only shrinks during one fast period; -1 = not set. */
    int fastRadius = -1;

    // stand-ins
    /** Stand-ins may be used around this player: fast, or slowed down but real chunks around it still missing. */
    boolean active;
    /** Fast, and the player's chunk is known to have no full chunk on disk. */
    boolean ungenerated;
    /** No PLAYER tickets for the rest of this fast period (fast over ungenerated terrain with a fallback source). */
    boolean noTickets;
    /** Ticks left in which the tickets are tried again although the player's chunk is not generated; see tryTicketsAgain. */
    int ticketTrial;
    int trialWaited;
    int trialAfter = 200;
    /** DIAG: noTickets as last logged. */
    boolean loggedNoTickets;
    /** Ticket radius while it grows back after fast travel; -1 = not restoring. */
    int restoreRadius = -1;
    int restoreTicks;

    PlayerState(ServerPlayer player) {
        this.id = player.getUUID();
        this.player = player;
        this.dimension = player.serverLevel().dimension();
        this.viewDistance = ChunkView.of(player).viewDistance();
        this.fake.defaultReturnValue(NONE);
    }

    /** Smoothed speed in chunks per second. */
    double speed() {
        return Math.sqrt(vx * vx + vz * vz);
    }

    /** The feeder treats the player as fast: fast, or early. */
    boolean feedFast() {
        return fast || early;
    }

    /** Forget everything about a chunk (it left the view or vanilla sent it). */
    void forget(long key) {
        requestedAt.remove(key);
        fake.remove(key);
        prints.remove(key);
        retryAt.remove(key);
        waiting.remove(key);
        PreviewTicket t = previews.remove(key);
        if (t != null) {
            t.cancel();
        }
        outdated.remove(key);
        t = again.remove(key);
        if (t != null) {
            t.cancel();
        }
    }

    /** The state is dropped: withdraw every preview request. */
    void cancelPreviews() {
        net.stratrixa.skimview.preview.Previews.lookAway(id);
        cancelAll(previews);
        cancelAll(again);
        outdated.clear();
    }

    private static void cancelAll(Long2ObjectOpenHashMap<PreviewTicket> tickets) {
        if (tickets.isEmpty()) {
            return;
        }
        PreviewTicket[] all = tickets.values().toArray(new PreviewTicket[0]);
        tickets.clear();
        for (PreviewTicket t : all) {
            t.cancel();
        }
    }
}
