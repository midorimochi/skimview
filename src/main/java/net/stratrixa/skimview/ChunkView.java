package net.stratrixa.skimview;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/**
 * The chunks a player sees, by the same rule and around the same centre as vanilla's chunk tracking (1.20.1 has no
 * ChunkTrackingView). The centre is the section ChunkMap tracked last, not the current position: vanilla forgets the chunks
 * that leave that view and sends those that come in when it moves on, and the feeder has to agree with it.
 */
record ChunkView(ChunkPos center, int viewDistance) {
    static ChunkView of(ServerPlayer player) {
        SectionPos last = player.getLastSectionPos();
        return new ChunkView(new ChunkPos(last.x(), last.z()), player.serverLevel().getChunkSource().chunkMap.viewDistance);
    }

    boolean contains(int x, int z) {
        return ChunkMap.isChunkInRange(x, z, center.x, center.z, viewDistance);
    }
}
