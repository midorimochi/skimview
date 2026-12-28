package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.CappedProcessor;
import net.stratrixa.skimview.preview.FeatureRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(CappedProcessor.class)
public abstract class CappedProcessorMixin {
    /** It asks the ServerLevel for nothing but the world seed (ocean ruins). */
    @WrapOperation(method = "finalizeProcessing", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/ServerLevelAccessor;getLevel()Lnet/minecraft/server/level/ServerLevel;"))
    private ServerLevel skimview$seedOnly(ServerLevelAccessor level, Operation<ServerLevel> original) {
        return level instanceof FeatureRegion r ? r.levelForSeed() : original.call(level);
    }
}
