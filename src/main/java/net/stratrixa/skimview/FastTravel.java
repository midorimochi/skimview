package net.stratrixa.skimview;

import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Per-player "penalty" on the source level of DistanceManager.PlayerTicketTracker. A chunk holding players is a
 * source at level min(penalty of its players) instead of 0, so the PLAYER tickets reach viewDistance - penalty
 * chunks instead of viewDistance. Server thread only; the mixins read it from inside DistanceManager.
 */
public final class FastTravel {
    /** Player -> penalty. Only positive penalties are stored, so an empty map means vanilla behaviour. */
    private static final Reference2IntOpenHashMap<ServerPlayer> PENALTY = new Reference2IntOpenHashMap<>();
    /** PlayerTicketTracker -> the DistanceManager it belongs to. */
    private static final Reference2ObjectOpenHashMap<Object, DistanceManager> TRACKERS = new Reference2ObjectOpenHashMap<>();

    private FastTravel() {}

    // ---------------------------------------------------------------- called by the mixins

    /** Mixin 1: FixedPlayerDistanceChunkTracker#getLevelFromSource returned {@code level}. */
    public static int sourceLevel(Object tracker, long pos, int level) {
        if (level != 0 || PENALTY.isEmpty()) {
            return level;
        }
        DistanceManager dm = TRACKERS.get(tracker);
        // null: naturalSpawnChunkCounter (never registered) or a tracker of a level not seen yet
        return dm == null ? level : chunkPenalty(dm, pos);
    }

    /** Mixin 2: the level DistanceManager#addPlayer passes to playerTicketManager.update (vanilla: 0). */
    public static int addPlayerLevel(DistanceManager dm, long pos, int level) {
        if (PENALTY.isEmpty()) {
            return level;
        }
        return chunkPenalty(dm, pos);
    }

    /** Mixin 3: end of DistanceManager#removePlayer. */
    public static void afterRemovePlayer(DistanceManager dm, long pos) {
        // With no penalties every chunk penalty was and stays 0, so there is nothing to change.
        if (PENALTY.isEmpty()) {
            return;
        }
        ObjectSet<ServerPlayer> set = dm.playersPerChunk.get(pos);
        if (set != null && !set.isEmpty()) {
            dm.playerTicketManager.update(pos, chunkPenalty(dm, pos), false);
        }
    }

    // ---------------------------------------------------------------- server thread

    /** Smallest penalty of the players registered at {@code pos} (0 if any has none). */
    static int chunkPenalty(DistanceManager dm, long pos) {
        ObjectSet<ServerPlayer> set = dm.playersPerChunk.get(pos);
        if (set == null || set.isEmpty()) {
            return 0;
        }
        int min = Integer.MAX_VALUE;
        for (ServerPlayer p : set) {
            int v = PENALTY.getInt(p);
            if (v <= 0) {
                return 0;
            }
            if (v < min) {
                min = v;
            }
        }
        return min;
    }

    static DistanceManager distanceManager(ServerLevel level) {
        return level.getChunkSource().chunkMap.getDistanceManager();
    }

    /** The view distance the PLAYER tickets use in this level (ChunkMap.serverViewDistance). */
    static int viewDistance(ServerLevel level) {
        return distanceManager(level).playerTicketManager.viewDistance;
    }

    /**
     * The view distance vanilla really loads. The same number, unless another mod holds the PLAYER tickets at a small
     * radius and loads the rest itself.
     */
    static int serverViewDistance(ServerLevel level) {
        return level.getChunkSource().chunkMap.serverViewDistance;
    }

    static int penalty(ServerPlayer player) {
        return PENALTY.getInt(player);
    }

    /** Radius the PLAYER tickets currently reach around this player. */
    static int loadRadius(ServerPlayer player) {
        ServerLevel level = player.serverLevel();
        DistanceManager dm = distanceManager(level);
        long pos = player.getLastSectionPos().chunk().toLong();
        ObjectSet<ServerPlayer> set = dm.playersPerChunk.get(pos);
        int p = set != null && set.contains(player) ? chunkPenalty(dm, pos) : PENALTY.getInt(player);
        return dm.playerTicketManager.viewDistance - p;
    }

    /** Makes the trackers of every level known to mixin 1. */
    static void registerLevels(MinecraftServer server) {
        for (ServerLevel level : server.getAllLevels()) {
            DistanceManager dm = distanceManager(level);
            TRACKERS.putIfAbsent(dm.playerTicketManager, dm);
        }
    }

    /**
     * Changes a player's penalty. If the player is registered at its chunk, the tracker is told about the change of
     * that chunk's penalty: update(pos, new, new < old). Otherwise only the table changes (addPlayer will use it).
     */
    static void setPenalty(ServerPlayer player, int penalty) {
        int current = PENALTY.getInt(player);
        if (current == penalty) {
            return;
        }
        DistanceManager dm = distanceManager(player.serverLevel());
        long pos = player.getLastSectionPos().chunk().toLong();
        ObjectSet<ServerPlayer> set = dm.playersPerChunk.get(pos);
        boolean registered = set != null && set.contains(player);
        int old = registered ? chunkPenalty(dm, pos) : 0;
        if (penalty > 0) {
            PENALTY.put(player, penalty);
        } else {
            PENALTY.removeInt(player);
        }
        if (registered) {
            int nw = chunkPenalty(dm, pos);
            if (nw != old) {
                dm.playerTicketManager.update(pos, nw, nw < old);
            }
        }
    }

    /** Gives players that are no longer online penalty 0 (removes them from the table). */
    static void sweep(List<ServerPlayer> online) {
        if (PENALTY.isEmpty()) {
            return;
        }
        // By identity: Entity.equals compares entity ids, and a respawned player object keeps the old id.
        ReferenceOpenHashSet<ServerPlayer> live = new ReferenceOpenHashSet<>(online);
        ReferenceArrayList<ServerPlayer> gone = new ReferenceArrayList<>();
        for (ServerPlayer p : PENALTY.keySet()) {
            if (!live.contains(p)) {
                gone.add(p);
            }
        }
        for (ServerPlayer p : gone) {
            setPenalty(p, 0);
        }
    }

    /** Server stopping: every penalty back to 0, then forget everything. */
    static void reset() {
        for (ServerPlayer p : new ReferenceArrayList<>(PENALTY.keySet())) {
            try {
                setPenalty(p, 0);
            } catch (Throwable t) {
                SkimView.LOGGER.error("skimview: resetting the load radius of {} failed", p.getGameProfile().getName(), t);
            }
        }
        PENALTY.clear();
        TRACKERS.clear();
    }
}
