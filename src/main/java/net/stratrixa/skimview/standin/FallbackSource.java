package net.stratrixa.skimview.standin;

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
}
