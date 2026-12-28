package net.stratrixa.skimview.standin;

import java.util.concurrent.CompletableFuture;
import javax.annotation.Nullable;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * Supplies stand-in contents for chunks that have no full chunk on disk (the preview terrain, later). Called on a
 * worker thread; must not load chunks or write to the level.
 */
public interface FallbackSource {
    /** @return the contents, or null if this source cannot make them (the caller then waits for the real chunk) */
    @Nullable
    StandInContent build(ServerLevel level, ChunkPos pos);

    /** False if this source can never make contents in the level (then PLAYER tickets must stay). Server thread. */
    default boolean canBuild(ServerLevel level) {
        return true;
    }

    /** True if a build in this level can depend on work of other threads ({@link #prepare}). Any thread. */
    default boolean mayWait(ServerLevel level) {
        return false;
    }

    /**
     * What {@link #build} would have to wait for in this place. A build that is prepared ahead of time goes to the pool
     * after it, so that no worker waits. Called on a worker, if {@link #mayWait}.
     *
     * @param cls the class of the build (see {@link BuildPool})
     * @return null if there is nothing to wait for
     */
    @Nullable
    default CompletableFuture<?> prepare(ServerLevel level, ChunkPos pos, int cls) {
        return null;
    }
}
