package net.stratrixa.skimview.mixin;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * getChunk off the server thread hands the work to the server thread and waits. A mod's feature that reaches the real
 * level while it runs for a preview would load chunks that way (and could deadlock): it gets an exception instead and is
 * dropped from previews. Only a question for biomes is let through: a chunk that is not there is a valid answer to it, and the
 * level then asks the biome source (Dynamic Trees does this for every tree).
 */
@Mixin(ServerChunkCache.class)
public abstract class PreviewChunkGuardMixin {
    @Inject(
            method = "getChunk(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At(value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"),
            cancellable = true)
    private void skimview$noRealChunks(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        skimview$refuse(x, z, status, load, cir);
    }

    /** The same place in the getChunk of Lithium (Canary, Radium), which overwrites vanilla's. */
    @Inject(
            method = "getChunk(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At(value = "INVOKE", remap = false,
                    target = "Lnet/minecraft/server/level/ServerChunkCache;getChunkOffThread(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"),
            cancellable = true)
    private void skimview$noRealChunksLithium(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        skimview$refuse(x, z, status, load, cir);
    }

    /** Only if another mod rewrote getChunk and neither place is there. */
    @Inject(
            method = "getChunk(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"),
            cancellable = true)
    private void skimview$noRealChunksHead(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        if (net.stratrixa.skimview.Features.guardAtHead) {
            skimview$refuse(x, z, status, load, cir);
        }
    }

    @Unique
    private static void skimview$refuse(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> cir) {
        if (!load && status == ChunkStatus.BIOMES && FeatureLock.inPreview()) {
            cir.setReturnValue(null);
        } else {
            FeatureLock.refuseRealChunks(x, z);
        }
    }
}
