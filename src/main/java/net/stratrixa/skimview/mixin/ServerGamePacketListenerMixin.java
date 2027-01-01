package net.stratrixa.skimview.mixin;

import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The speed of players that move themselves is taken from their packets, before the server moves them (ChunkFeeder.onClientMove). */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerMixin {
    @Shadow
    public ServerPlayer player;

    @Inject(method = "handleMovePlayer", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V"))
    private void skimview$move(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        if (packet.hasPosition() && !this.player.isPassenger()) {
            SkimView.onClientMove(this.player, packet.getX(0.0), packet.getZ(0.0));
        }
    }

    @Inject(method = "handleMoveVehicle", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/server/level/ServerLevel;)V"))
    private void skimview$moveVehicle(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
        if (this.player.isPassenger()) {
            SkimView.onClientMove(this.player, packet.getX(), packet.getZ());
            StandIns.beforeVehicleMove(this.player, packet.getX(), packet.getZ());
        }
    }

    @Inject(method = "handleMoveVehicle", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;move(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void skimview$vehicleMoved(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
        StandIns.afterVehicleMove(this.player);
    }
}
