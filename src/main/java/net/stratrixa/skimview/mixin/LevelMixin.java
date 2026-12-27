package net.stratrixa.skimview.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Level.class)
public abstract class LevelMixin {
    /**
     * In a zone, collide with the stand-in when the real chunk cannot be had right away (vanilla would wait for a chunk
     * that is loading). Adds no ticket.
     */
    @Inject(method = "getChunkForCollisions(II)Lnet/minecraft/world/level/BlockGetter;", at = @At("HEAD"), cancellable = true)
    private void skimview$collisionStandIn(int x, int z, CallbackInfoReturnable<BlockGetter> cir) {
        if (StandIns.ACTIVE || StandIns.starting()) {
            BlockGetter c = StandIns.onCollision((Level) (Object) this, x, z);
            if (c != null) {
                cir.setReturnValue(c);
            }
        }
    }

    /** In a zone, load the real chunk before a block change so the change is not made to a stand-in. */
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"))
    private void skimview$realBeforeSetBlock(BlockPos pos, BlockState state, int flags, int recursionLeft, CallbackInfoReturnable<Boolean> cir) {
        if (StandIns.ACTIVE || StandIns.starting()) {
            StandIns.beforeSetBlock((Level) (Object) this, pos);
        }
    }
}
