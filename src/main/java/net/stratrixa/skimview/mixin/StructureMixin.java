package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.concurrent.locks.Lock;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Mixin;

/** Real generation does not lay out a mod's structure while a preview does (see {@link FeatureLock}). */
@Mixin(Structure.class)
public abstract class StructureMixin {
    @WrapMethod(method = "generate")
    private StructureStart skimview$layoutApart(RegistryAccess access, ChunkGenerator generator, BiomeSource biomes, RandomState random,
                                                StructureTemplateManager templates, long seed, ChunkPos pos, int references,
                                                LevelHeightAccessor height, Predicate<Holder<Biome>> biome, Operation<StructureStart> original) {
        if (!FeatureLock.needsReadLock((Structure) (Object) this)) {
            return original.call(access, generator, biomes, random, templates, seed, pos, references, height, biome);
        }
        Lock lock = FeatureLock.lockStructures();
        try {
            return original.call(access, generator, biomes, random, templates, seed, pos, references, height, biome);
        } finally {
            lock.unlock();
        }
    }
}
