package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.concurrent.locks.Lock;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Mixin;

/** Real generation does not place a mod's structure while a preview places one (see {@link FeatureLock}). */
@Mixin(StructureStart.class)
public abstract class StructureStartMixin {
    @WrapMethod(method = "placeInChunk")
    private void skimview$placeApart(WorldGenLevel level, StructureManager structures, ChunkGenerator generator, RandomSource random,
                                     BoundingBox box, ChunkPos pos, Operation<Void> original) {
        if (!FeatureLock.needsReadLock((StructureStart) (Object) this)) {
            original.call(level, structures, generator, random, box, pos);
            return;
        }
        Lock lock = FeatureLock.lockStructures();
        try {
            original.call(level, structures, generator, random, box, pos);
        } finally {
            lock.unlock();
        }
    }
}
