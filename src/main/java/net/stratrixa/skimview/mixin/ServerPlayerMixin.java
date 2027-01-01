package net.stratrixa.skimview.mixin;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.SkimView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.20.1: vanilla sends a real chunk here. It is not sent if the client already has exactly this chunk from us. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    @Inject(
            method = "trackChunk(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/network/protocol/Packet;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void skimview$sameChunk(ChunkPos pos, Packet<?> packet, CallbackInfo ci) {
        if (packet instanceof ClientboundLevelChunkWithLightPacket chunk && SkimView.clientHasSame((ServerPlayer) (Object) this, pos, chunk)) {
            ci.cancel();
        }
    }
}
