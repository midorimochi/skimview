package net.stratrixa.skimview;

import javax.annotation.Nullable;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Where another mod replaces the chunk system, the hooks being in place does not say that it still tells vanilla's side what
 * the stand-ins rely on. So they stay off until one chunk was seen to do all of it: ChunkEvent.Load came, the listeners of
 * ChunkMap.onFullChunkStatusChange were told it is FULL, and the visible holder hands out that very chunk. Server thread.
 */
public final class ChunkSystemCheck {
    /** Loaded chunks looked at before giving up with a log line (they are looked at until one passes all the same). */
    private static final int TRIES = 200;

    /** Once per game. Nothing to check with vanilla's chunk system. */
    private static volatile boolean passed = Features.chunkSystemMod() == null;
    private static int tries;
    @Nullable
    private static LevelChunk loaded;
    private static boolean told;

    private ChunkSystemCheck() {}

    static boolean passed() {
        return passed;
    }

    /** ChunkEvent.Load. */
    static void onLoad(LevelChunk chunk) {
        if (!passed && loaded == null) {
            loaded = chunk;
            told = false;
        }
    }

    /** ChunkMap.onFullChunkStatusChange, from the chunk system (not from our Lifter: nothing is lifted before this passed). */
    public static void onStatus(ServerLevel level, ChunkPos pos, FullChunkStatus status) {
        if (passed) {
            return;
        }
        LevelChunk c = loaded;
        if (c != null && c.getLevel() == level && c.getPos().equals(pos) && status.isOrAfter(FullChunkStatus.FULL)) {
            told = true;
        }
    }

    /** At the start of a server and once per tick. */
    static void tick() {
        LevelChunk c = loaded;
        if (passed || c == null || !Features.standInAvailable()) {
            return; // nothing to decide without stand-ins
        }
        ChunkHolder h = c.getLevel() instanceof ServerLevel level ? level.getChunkSource().chunkMap.visibleChunkMap.get(c.getPos().toLong()) : null;
        if (told && h != null && h.getFutureIfPresent(ChunkStatus.FULL).getNow(ChunkHolder.UNLOADED_CHUNK).left().orElse(null) == c
                && h.getLastAvailable() == c) {
            passed = true;
            loaded = null;
            SkimView.LOGGER.info("skimview: the chunk system works as expected; stand-in chunks are on.");
            return;
        }
        loaded = null; // the next chunk that loads
        if (++tries == TRIES) {
            SkimView.LOGGER.warn("skimview: the other chunk system does not report its chunks as expected; the stand-in chunks stay off.");
        }
    }

    /** The world closed. */
    static void stop() {
        loaded = null;
    }
}
