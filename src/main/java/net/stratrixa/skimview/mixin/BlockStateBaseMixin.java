package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A block update that reaches a chunk which is only a stand-in (vanilla would load the chunk there and wait for it) is
 * kept and applied when the real chunk loads.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseMixin {
    @Inject(method = "handleNeighborChanged", at = @At("HEAD"), cancellable = true)
    private void skimview$deferNeighbor(Level level, BlockPos pos, Block block, BlockPos from, boolean moved, CallbackInfo ci) {
        if (StandIns.hookNeeded() && StandIns.deferNeighbor(level, pos, block, from, moved)) {
            ci.cancel();
        }
    }

    @Inject(method = "updateShape", at = @At("HEAD"), cancellable = true)
    private void skimview$deferShape(Direction dir, BlockState neighborState, LevelAccessor level, BlockPos pos, BlockPos neighborPos,
                                    CallbackInfoReturnable<BlockState> cir) {
        if (StandIns.hookNeeded() && StandIns.deferShape(level, pos, dir, neighborPos)) {
            cir.setReturnValue((BlockState) (Object) this);
        }
    }

    /**
     * In a replay scope, one neighbour update that reads or changes a chunk without exact contents
     * (StandIns.ReplayDefer) runs again when that chunk is FULL. Caught here, at the single update, so that the updates
     * around it (and the change that set it off) are not lost.
     */
    @WrapMethod(method = "handleNeighborChanged")
    private void skimview$neighborOrLater(Level level, BlockPos pos, Block block, BlockPos from, boolean moved, Operation<Void> original) {
        try {
            original.call(level, pos, block, from, moved);
        } catch (StandIns.ReplayDefer d) {
            StandIns.deferNeighborUntil(level, d.key, pos, block, from, moved);
        }
    }

    /** The same for one shape update: the block keeps its state until then. */
    @WrapMethod(method = "updateShape")
    private BlockState skimview$shapeOrLater(Direction dir, BlockState neighborState, LevelAccessor level, BlockPos pos, BlockPos neighborPos,
                                            Operation<BlockState> original) {
        try {
            return original.call(dir, neighborState, level, pos, neighborPos);
        } catch (StandIns.ReplayDefer d) {
            StandIns.deferShapeUntil(level, d.key, pos, dir, neighborPos);
            return (BlockState) (Object) this;
        }
    }
}
