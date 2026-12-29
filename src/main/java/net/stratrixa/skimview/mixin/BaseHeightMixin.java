package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.stratrixa.skimview.preview.Cost;
import net.stratrixa.skimview.preview.PreviewStructures;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Heights for a structure that is laid out for a preview come from the preview's ground where that is known. Only on
 * SkimView's structure thread: real generation always computes them.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class BaseHeightMixin {
    @WrapMethod(method = "getBaseHeight")
    private int skimview$knownHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor height, RandomState random, Operation<Integer> original) {
        int known = PreviewStructures.knownHeight(x, z, type);
        if (known != Integer.MIN_VALUE) {
            return known;
        }
        int c = Cost.start(Cost.Part.HEIGHT);
        try {
            return original.call(x, z, type, height, random);
        } finally {
            Cost.end(c);
        }
    }
}
