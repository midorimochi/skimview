package net.stratrixa.skimview.mixin;

import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.stratrixa.skimview.preview.FeatureRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.levelgen.structure.structures.OceanMonumentPieces$OceanMonumentPiece")
public abstract class OceanMonumentPieceMixin {
    /** A monument makes its guardians between its parts; a preview has no mobs and goes on with the next part. */
    @Inject(method = "spawnElder", at = @At("HEAD"), cancellable = true)
    private void skimview$noMobs(WorldGenLevel level, BoundingBox box, int x, int y, int z, CallbackInfo ci) {
        if (level instanceof FeatureRegion) {
            ci.cancel();
        }
    }
}
