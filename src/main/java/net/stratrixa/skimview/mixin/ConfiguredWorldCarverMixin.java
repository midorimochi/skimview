package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import net.stratrixa.skimview.preview.FeatureLock;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Real generation does not run a mod's carver while a preview runs one (see {@link FeatureLock}). */
@Mixin(ConfiguredWorldCarver.class)
public abstract class ConfiguredWorldCarverMixin {
    @Shadow
    @Final
    private WorldCarver<?> worldCarver;

    @WrapMethod(method = "carve")
    private boolean skimview$apart(CarvingContext context, ChunkAccess chunk, Function<BlockPos, Holder<Biome>> biomeAt, RandomSource random,
                                   Aquifer aquifer, ChunkPos start, CarvingMask mask, Operation<Boolean> original) {
        Lock lock = FeatureLock.lockFor(worldCarver);
        if (lock == null) {
            return original.call(context, chunk, biomeAt, random, aquifer, start, mask);
        }
        lock.lock();
        try {
            return original.call(context, chunk, biomeAt, random, aquifer, start, mask);
        } finally {
            lock.unlock();
        }
    }
}
