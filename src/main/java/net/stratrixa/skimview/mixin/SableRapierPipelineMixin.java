package net.stratrixa.skimview.mixin;

import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the Sable physics calls that read the blocks around a changed block or an added section: while they run, a chunk
 * that is not loaded is read from a stand-in instead of being loaded (or generated) and waited for.
 */
@Pseudo
@Mixin(targets = "dev.ryanhcode.sable.physics.impl.rapier.RapierPhysicsPipeline", remap = false)
public abstract class SableRapierPipelineMixin {
    // handleBlockChange(SectionPos, LevelChunkSection, int, int, int, BlockState, BlockState)
    @Inject(method = "handleBlockChange", at = @At("HEAD"), require = 0)
    private void skimview$blockChangeStart(CallbackInfo ci) {
        StandIns.enterPhysicsRead();
    }

    @Inject(method = "handleBlockChange", at = @At("RETURN"), require = 0)
    private void skimview$blockChangeEnd(CallbackInfo ci) {
        StandIns.exitPhysicsRead();
    }

    // handleChunkSectionAddition(LevelChunkSection, int, int, int, boolean)
    @Inject(method = "handleChunkSectionAddition", at = @At("HEAD"), require = 0)
    private void skimview$sectionAdditionStart(CallbackInfo ci) {
        StandIns.enterPhysicsRead();
    }

    @Inject(method = "handleChunkSectionAddition", at = @At("RETURN"), require = 0)
    private void skimview$sectionAdditionEnd(CallbackInfo ci) {
        StandIns.exitPhysicsRead();
    }
}
