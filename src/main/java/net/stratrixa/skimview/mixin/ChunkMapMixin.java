package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    ServerLevel level;

    /** A chunk below FULL that is unloaded near an active player is kept as its stand-in. */
    @Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"))
    private void skimview$onSave(ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
        if (StandIns.ACTIVE) {
            StandIns.onSave(this.level, chunk);
        }
    }

    /** While a chunk is lifted, its listeners (entity manager, Sable) see ENTITY_TICKING instead of anything lower. */
    @ModifyVariable(method = "onFullChunkStatusChange", at = @At("HEAD"), argsOnly = true)
    private FullChunkStatus skimview$lifted(FullChunkStatus status, @Local(argsOnly = true) ChunkPos pos) {
        return StandIns.onStatusChange((ChunkMap) (Object) this, this.level, pos, status);
    }
}
