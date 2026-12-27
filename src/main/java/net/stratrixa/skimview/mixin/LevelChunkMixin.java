package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.injection.At;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    /**
     * While a new chunk's pending fluids flow, what they read in a chunk that is not loaded comes from a stand-in and what
     * they change there is deferred, instead of loading (generating) that chunk and waiting for it.
     */
    @WrapMethod(method = "postProcessGeneration")
    private void skimview$postProcessScope(Operation<Void> original) {
        boolean entered = StandIns.enterPostProcess(((LevelChunk) (Object) this).getLevel());
        try {
            original.call();
        } catch (Throwable t) {
            // a part not caught at a single update (should not happen): logged, and the chunk still becomes ticking
            if (!entered || StandIns.replayDeferIn(t) == null) {
                throw t;
            }
            StandIns.countPartWay(0, null, StandIns.replayDeferIn(t), t);
        } finally {
            if (entered) {
                StandIns.exitReplay();
            }
        }
    }

    /** Upgrading old chunk data runs as in vanilla (it cannot be put off part by part). */
    @WrapOperation(method = "postProcessGeneration", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/UpgradeData;upgrade(Lnet/minecraft/world/level/chunk/LevelChunk;)V"))
    private void skimview$upgradeOutsideScope(UpgradeData data, LevelChunk chunk, Operation<Void> original) {
        int depth = StandIns.suspendReplay();
        try {
            original.call(data, chunk);
        } finally {
            StandIns.resumeReplay(depth);
        }
    }

    /**
     * In the post-processing scope, the fluid tick of one position that reads or changes a chunk without exact contents
     * (StandIns.ReplayDefer) runs again when that chunk is FULL, instead of deciding from preview terrain.
     */
    @WrapOperation(method = "postProcessGeneration", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/material/FluidState;tick(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V"))
    private void skimview$postFluid(FluidState fluid, Level level, BlockPos pos, Operation<Void> original) {
        long wait = StandIns.firstInexactNear(level, pos);
        if (wait != StandIns.NO_CHUNK) {
            StandIns.deferPostProcess(level, pos, wait, true);
            return;
        }
        try {
            original.call(fluid, level, pos);
        } catch (Throwable t) {
            StandIns.ReplayDefer d = StandIns.replayDeferIn(t);
            if (d == null) {
                throw t;
            }
            StandIns.countPartWay(1, pos, d, t);
            StandIns.deferPostProcess(level, pos, d.key, true);
        }
    }

    /** The same for the shape update of one position: it keeps its state until then. */
    @WrapOperation(method = "postProcessGeneration", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/Block;updateFromNeighbourShapes(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState skimview$postShape(BlockState state, LevelAccessor level, BlockPos pos, Operation<BlockState> original) {
        long wait = level instanceof Level l ? StandIns.firstInexactNear(l, pos) : StandIns.NO_CHUNK;
        if (wait != StandIns.NO_CHUNK) {
            StandIns.deferPostProcess((Level) level, pos, wait, false);
            return state;
        }
        try {
            return original.call(state, level, pos);
        } catch (Throwable t) {
            StandIns.ReplayDefer d = StandIns.replayDeferIn(t);
            if (d == null) {
                throw t;
            }
            StandIns.countPartWay(2, pos, d, t);
            StandIns.deferPostProcess((Level) level, pos, d.key, false);
            return state;
        }
    }
}
