package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Real generation does not place a mod's feature while a preview places one (see {@link FeatureLock}). */
@Mixin(ConfiguredFeature.class)
public abstract class ConfiguredFeatureMixin {
    @Shadow
    @Final
    private Feature<?> feature;

    @WrapMethod(method = "place")
    private boolean skimview$apart(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos pos, Operation<Boolean> original) {
        if (!FeatureLock.needsReadLock(feature)) {
            return original.call(level, generator, random, pos);
        }
        FeatureLock.readLock().lock();
        try {
            return original.call(level, generator, random, pos);
        } finally {
            FeatureLock.readLock().unlock();
        }
    }
}
