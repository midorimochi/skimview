package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(TemplateStructurePiece.class)
public abstract class TemplateStructurePieceMixin {
    /** In a preview, a data marker that makes a mob or an item frame (they need the real level) is passed over. */
    @WrapOperation(method = "postProcess", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/structure/TemplateStructurePiece;handleDataMarker(Ljava/lang/String;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/ServerLevelAccessor;Lnet/minecraft/util/RandomSource;Lnet/minecraft/world/level/levelgen/structure/BoundingBox;)V"))
    private void skimview$markerWithoutLevel(TemplateStructurePiece piece, String name, BlockPos pos, ServerLevelAccessor level, RandomSource random,
                                             BoundingBox box, Operation<Void> original) {
        if (!FeatureLock.inPreview()) {
            original.call(piece, name, pos, level, random, box);
            return;
        }
        try {
            original.call(piece, name, pos, level, random, box);
        } catch (UnsupportedOperationException e) {
            // nothing to show
        }
    }
}
