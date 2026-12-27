package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    @Final
    private Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads;

    /** How many more unload tasks this processUnloads call may run (-1: not counted yet). Server thread only. */
    @Unique
    private int skimview$unloadBudget = -1;

    @Inject(method = "processUnloads", at = @At("HEAD"))
    private void skimview$countUnloads(BooleanSupplier hasMoreTime, CallbackInfo ci) {
        this.skimview$unloadBudget = -1;
    }

    /**
     * Vanilla: the unload task of a holder that is not ready for saving queues itself again at once (seen with Sable's
     * plot holders, which never are; a holder that generation still uses does the same until it is let go). With the
     * endless budget of a full save (server stop: chunkSource.tick(() -> true)) one call of processUnloads then never
     * returns. So one call runs each task that was queued when its loop started at most once; tasks queued
     * during the loop wait for the next call.
     */
    @WrapOperation(method = "processUnloads", at = @At(value = "INVOKE", target = "Ljava/util/Queue;poll()Ljava/lang/Object;"))
    private Object skimview$eachUnloadOnce(Queue<?> queue, Operation<Object> original) {
        if (this.skimview$unloadBudget < 0) {
            this.skimview$unloadBudget = queue.size();
        }
        if (this.skimview$unloadBudget == 0) {
            return null;
        }
        this.skimview$unloadBudget--;
        return original.call(queue);
    }

    /**
     * Vanilla bug: the unload task of a chunk that was loaded again before it ran (it is no longer in pendingUnloads)
     * would do nothing when it runs, but while that chunk is in use by generation it queues itself again at once. With
     * the endless budget of a full save (server stop, save-all flush) that never ends, as the generation it waits for
     * needs this thread. Such a task is dropped instead of queued again. The faster chunks come and go, the likelier.
     */
    @Inject(method = "scheduleUnload", at = @At("HEAD"), cancellable = true)
    private void skimview$noStaleUnload(long pos, ChunkHolder holder, CallbackInfo ci) {
        if (this.pendingUnloads.get(pos) != holder) {
            StandIns.staleUnloads++;
            ci.cancel();
            return;
        }
        // Not ready for saving although generation does not hold it and its saves are done: the holder says so itself and
        // never changes its mind (Sable's PlotChunkHolder answers false always; only subclasses of ChunkHolder are looked at, so a
        // vanilla holder whose generation count changes on another thread meanwhile is never taken for one). Its task would run and queue itself again
        // for ever, so ChunkMap.hasWork() (unloadQueue not empty) stays true and the server never finishes stopping.
        // Such a task is not queued. If the holder never had a chunk of vanilla's (Sable keeps the plot chunk itself), it also
        // leaves pendingUnloads, as vanilla's task would have done for a ready holder without a chunk: left there it alone
        // keeps hasWork() true (measured with Sable 2.0.6).
        if (holder.getClass() != ChunkHolder.class && holder.getGenerationRefCount() == 0 && holder.getSaveSyncFuture().isDone()
                && !holder.isReadyForSaving()) {
            if (holder.getLatestChunk() == null) {
                this.pendingUnloads.remove(pos, holder);
            }
            StandIns.neverReadyUnloads++;
            StandIns.logInfoOnce("the unload task of a chunk holder that is never ready for saving (" + holder.getClass().getName()
                    + ") is not queued; first at " + holder.getPos());
            ci.cancel();
        }
    }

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
