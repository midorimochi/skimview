package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** As NeighborUpdatesMixin, for a queued shape update: put off until the chunk it reads is FULL, the queue goes on. */
@Mixin(targets = "net.minecraft.world.level.redstone.CollectingNeighborUpdater$ShapeUpdate")
public abstract class ShapeUpdateMixin {
    @WrapOperation(method = "runNext", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/redstone/NeighborUpdater;executeShapeUpdate(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;II)V"))
    private void skimview$shapeOrLater(LevelAccessor level, Direction dir, BlockState state, BlockPos pos, BlockPos neighbor, int flags, int limit,
                                      Operation<Void> original) {
        try {
            original.call(level, dir, state, pos, neighbor, flags, limit);
        } catch (Throwable t) {
            StandIns.ReplayDefer d = StandIns.replayDeferIn(t);
            if (d == null) {
                throw t;
            }
            StandIns.deferQueuedShape(level, d.key, pos, dir, neighbor);
        }
    }
}
