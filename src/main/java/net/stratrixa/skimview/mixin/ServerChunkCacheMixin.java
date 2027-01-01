package net.stratrixa.skimview.mixin;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.stratrixa.skimview.Features;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {
    @Unique
    private static final String GET_CHUNK = "getChunk(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;";

    /**
     * Server-thread path of getChunk after the lastChunk cache missed, just before it adds a ticket and waits: in a zone,
     * or anywhere while the physics of a ship mod reads blocks, hand out a stand-in instead (not stored in the lastChunk cache).
     */
    @Inject(
            method = GET_CHUNK,
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;getChunkFutureMainThread(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Ljava/util/concurrent/CompletableFuture;"),
            cancellable = true)
    private void skimview$standInVanilla(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        skimview$look(x, z, status, load, cir);
    }

    /** The same place in Lithium's getChunk (Canary, Radium: it overwrites vanilla's): its cache missed. */
    @Inject(
            method = GET_CHUNK,
            at = @At(value = "INVOKE", remap = false,
                    target = "Lnet/minecraft/server/level/ServerChunkCache;getChunkBlocking(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"),
            cancellable = true)
    private void skimview$standInLithium(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        skimview$look(x, z, status, load, cir);
    }

    /** Only if neither place above is there (another mod rewrote getChunk): before its cache is looked at. */
    @Inject(method = GET_CHUNK, at = @At("HEAD"), cancellable = true)
    private void skimview$standInHead(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        if (Features.chunkHookAtHead && StandIns.onServerThread()) {
            skimview$look(x, z, status, load, cir);
        }
    }

    @Unique
    private void skimview$look(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        if (StandIns.hookNeeded()) {
            LevelChunk c = StandIns.onChunkMiss((ServerChunkCache) (Object) this, x, z, status, load);
            if (c != null) {
                cir.setReturnValue(c);
            }
        }
    }
}
