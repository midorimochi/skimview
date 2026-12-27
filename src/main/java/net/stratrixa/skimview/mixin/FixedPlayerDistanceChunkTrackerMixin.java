package net.stratrixa.skimview.mixin;

import net.stratrixa.skimview.FastTravel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Mixin 1: a chunk with players is a source at level "chunk penalty" instead of 0, but only for the
 * PlayerTicketTracker of a DistanceManager (FastTravel ignores naturalSpawnChunkCounter, which shares this method).
 */
@Mixin(targets = "net.minecraft.server.level.DistanceManager$FixedPlayerDistanceChunkTracker")
public abstract class FixedPlayerDistanceChunkTrackerMixin {
    @Inject(method = "getLevelFromSource(J)I", at = @At("RETURN"), cancellable = true)
    private void skimview$sourceLevel(long pos, CallbackInfoReturnable<Integer> cir) {
        int level = cir.getReturnValue();
        if (level == 0) {
            int p = FastTravel.sourceLevel(this, pos, level);
            if (p != level) {
                cir.setReturnValue(p);
            }
        }
    }
}
