package net.stratrixa.skimview.mixin;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import net.stratrixa.skimview.FastTravel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {
    /** Mixin 2: playerTicketManager.update(i, 0, true) in addPlayer uses the chunk penalty instead of 0. */
    @ModifyArg(
            method = "addPlayer(Lnet/minecraft/core/SectionPos;Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/DistanceManager$PlayerTicketTracker;update(JIZ)V"),
            index = 1)
    private int skimview$addPlayerLevel(long pos, int level, boolean decreasing) {
        return FastTravel.addPlayerLevel((DistanceManager) (Object) this, pos, level);
    }

    /** Mixin 3: when other players stay in the chunk, recompute its source level from the remaining players. */
    @Inject(
            method = "removePlayer(Lnet/minecraft/core/SectionPos;Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At("RETURN"))
    private void skimview$afterRemovePlayer(SectionPos sectionPos, ServerPlayer player, CallbackInfo ci) {
        FastTravel.afterRemovePlayer((DistanceManager) (Object) this, sectionPos.chunk().toLong());
    }
}
