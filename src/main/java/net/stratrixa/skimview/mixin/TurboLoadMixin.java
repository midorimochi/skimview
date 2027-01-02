package net.stratrixa.skimview.mixin;

import net.stratrixa.skimview.DistantHorizonsLoad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** How many tiles Turbo for Distant Horizons makes at once (see {@link DistantHorizonsLoad}). Only applied if it is installed. */
@Pseudo
@Mixin(targets = "com.pockyl.dhturbo.dh.GameLoad", remap = false)
public abstract class TurboLoadMixin {
    @Inject(method = "tiles()I", at = @At("RETURN"), cancellable = true, remap = false)
    private static void skimview$nearFirst(CallbackInfoReturnable<Integer> cir) {
        int tiles = cir.getReturnValueI();
        int limit = DistantHorizonsLoad.limit(tiles);
        if (limit < tiles) {
            cir.setReturnValue(limit);
        }
    }
}
