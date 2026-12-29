package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.stratrixa.skimview.preview.FeatureRegion;
import net.stratrixa.skimview.preview.TemplatePlacer;
import org.spongepowered.asm.mixin.Mixin;

/** Templates in previews are placed the short way. Everywhere else nothing changes. */
@Mixin(StructureTemplate.class)
public abstract class StructureTemplateMixin {
    @WrapMethod(method = "placeInWorld")
    private boolean skimview$placeInPreview(ServerLevelAccessor level, BlockPos offset, BlockPos pivot, StructurePlaceSettings settings, RandomSource random,
                                            int flags, Operation<Boolean> original) {
        if (TemplatePlacer.handles(level, settings)) {
            return TemplatePlacer.place((FeatureRegion) level, (StructureTemplate) (Object) this, offset, pivot, settings, random);
        }
        return original.call(level, offset, pivot, settings, random, flags);
    }
}
