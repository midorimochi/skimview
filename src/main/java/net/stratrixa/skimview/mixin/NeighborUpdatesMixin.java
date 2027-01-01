package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * In a replay scope, a queued neighbour update whose target is in a chunk without exact contents (its read throws
 * StandIns.ReplayDefer) is put off until that chunk is FULL, instead of ending the whole run of queued updates (vanilla's
 * CollectingNeighborUpdater drops the rest when one throws). The placeholder read is never used: the update is skipped.
 */
@Mixin(targets = {"net.minecraft.world.level.redstone.CollectingNeighborUpdater$MultiNeighborUpdate",
        "net.minecraft.world.level.redstone.CollectingNeighborUpdater$SimpleNeighborUpdate"})
public abstract class NeighborUpdatesMixin {
    @WrapOperation(method = "runNext", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState skimview$readOrLater(Level level, BlockPos pos, Operation<BlockState> original) {
        try {
            return original.call(level, pos);
        } catch (Throwable t) {
            StandIns.ReplayDefer d = StandIns.replayDeferIn(t);
            if (d == null) {
                throw t;
            }
            // only thrown on the server thread
            StandIns.markNeighborDefer(d.key);
            return Blocks.AIR.defaultBlockState();
        }
    }

    /** SimpleNeighborUpdate. */
    @WrapOperation(method = "runNext", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/redstone/NeighborUpdater;executeUpdate(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/BlockPos;Z)V"))
    private void skimview$updateOrLater(Level level, BlockState state, BlockPos pos, Block block, BlockPos from, boolean moved, Operation<Void> original) {
        // The client level runs the same class on the render thread; the mark belongs to the server thread.
        long key = level.isClientSide ? StandIns.NO_CHUNK : StandIns.takeNeighborDefer();
        if (key != StandIns.NO_CHUNK) {
            StandIns.deferQueuedNeighbor(level, key, pos, block, from, moved);
            return;
        }
        original.call(level, state, pos, block, from, moved);
    }

    /** MultiNeighborUpdate: 1.20.1 calls the block state itself there, without executeUpdate. */
    @WrapOperation(method = "runNext", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;neighborChanged(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/BlockPos;Z)V"))
    private void skimview$changedOrLater(BlockState state, Level level, BlockPos pos, Block block, BlockPos from, boolean moved, Operation<Void> original) {
        long key = level.isClientSide ? StandIns.NO_CHUNK : StandIns.takeNeighborDefer();
        if (key != StandIns.NO_CHUNK) {
            StandIns.deferQueuedNeighbor(level, key, pos, block, from, moved);
            return;
        }
        original.call(state, level, pos, block, from, moved);
    }
}
