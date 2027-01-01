package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * "Lifted" chunks of one dimension: while a chunk is in the set, the entity manager (which listens to
 * ChunkMap.onFullChunkStatusChange) sees it as ENTITY_TICKING whatever its real state is, so entities there keep
 * ticking (on stand-in terrain). Server thread only.
 */
final class Lifter {
    final ServerLevel level;
    private final ChunkMap chunkMap;
    /** The current set. */
    private final LongOpenHashSet lifted = new LongOpenHashSet();
    /**
     * Chunks in the set whose listeners were told something other than what vanilla told them, with the last status
     * vanilla gave (or had, when the chunk was lifted). Replayed when the chunk leaves the set.
     */
    private final Long2ObjectOpenHashMap<FullChunkStatus> vanilla = new Long2ObjectOpenHashMap<>();

    Lifter(ServerLevel level) {
        this.level = level;
        this.chunkMap = level.getChunkSource().chunkMap;
    }

    int size() {
        return lifted.size();
    }

    boolean isEmpty() {
        return lifted.isEmpty();
    }

    /** ChunkMap.onFullChunkStatusChange is about to tell its listeners {@code status}. */
    FullChunkStatus onStatusChange(long key, FullChunkStatus status) {
        if (!lifted.contains(key)) {
            return status;
        }
        vanilla.put(key, status);
        // Any value below ENTITY_TICKING, also the FULL / BLOCK_TICKING steps of a chunk that is loading.
        return status.isOrAfter(FullChunkStatus.ENTITY_TICKING) ? status : FullChunkStatus.ENTITY_TICKING;
    }

    /** Makes {@code target} the set. */
    void update(LongSet target) {
        if (!lifted.isEmpty()) {
            LongArrayList leave = new LongArrayList();
            LongIterator it = lifted.iterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                if (!target.contains(key)) {
                    leave.add(key);
                }
            }
            for (int i = 0; i < leave.size(); i++) {
                leave(leave.getLong(i));
            }
        }
        LongIterator it = target.iterator();
        while (it.hasNext()) {
            add(it.nextLong());
        }
    }

    boolean contains(long key) {
        return lifted.contains(key);
    }

    /** One more, until the next {@link #update}. */
    void add(long key) {
        if (lifted.contains(key)) {
            return;
        }
        FullChunkStatus real = realStatus(key);
        if (!real.isOrAfter(FullChunkStatus.ENTITY_TICKING)) {
            // Called before the chunk joins the set, so this call is not rewritten or recorded.
            chunkMap.onFullChunkStatusChange(new ChunkPos(key), FullChunkStatus.ENTITY_TICKING);
            vanilla.put(key, real);
        }
        lifted.add(key);
    }

    /** Every chunk back to its real state (stopping, or the feature turned off). */
    void releaseAll() {
        LongArrayList all = new LongArrayList(lifted);
        for (int i = 0; i < all.size(); i++) {
            try {
                leave(all.getLong(i));
            } catch (Throwable t) {
                StandIns.logOnce("releasing a lifted chunk failed", t);
            }
        }
        lifted.clear();
        vanilla.clear();
    }

    private void leave(long key) {
        // Out of the set first, so this call is not rewritten.
        lifted.remove(key);
        FullChunkStatus st = vanilla.remove(key);
        if (st != null && st != FullChunkStatus.ENTITY_TICKING) {
            chunkMap.onFullChunkStatusChange(new ChunkPos(key), st);
        }
    }

    /** The state vanilla's last notification gave the chunk, read from the holder's futures. */
    private FullChunkStatus realStatus(long key) {
        ChunkHolder h = chunkMap.visibleChunkMap.get(key);
        if (h == null) {
            return FullChunkStatus.INACCESSIBLE;
        }
        if (h.getEntityTickingChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().isPresent()) {
            return FullChunkStatus.ENTITY_TICKING;
        }
        if (h.getTickingChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().isPresent()) {
            return FullChunkStatus.BLOCK_TICKING;
        }
        if (h.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).left().isPresent()) {
            return FullChunkStatus.FULL;
        }
        return FullChunkStatus.INACCESSIBLE;
    }
}
