package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ColumnPos;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * A NoiseChunk that interpolates only a slice of the dimension's height (the part we fill) but answers
 * preliminarySurfaceLevel over the whole noise height, as the real generator's noise chunk does. The aquifer and the
 * surface rules read that value, so a slice that starts above the real surface would otherwise see "no surface".
 */
final class PreviewNoiseChunk extends NoiseChunk implements GroundProbe {
    private final NoiseSettings full;
    /** Shared with the probe of the same build (same column positions). Not thread-safe: one build only. */
    private final Long2IntOpenHashMap surface;
    private final RandomState random;
    /** finalDensity with this chunk's caches (2D parts come from the flat caches). Made on first use. */
    private DensityFunction finalDensity;

    PreviewNoiseChunk(int cellCountXZ, RandomState random, int minBlockX, int minBlockZ, NoiseSettings slice,
                      NoiseGeneratorSettings settings, Aquifer.FluidPicker fluids, NoiseSettings full, Long2IntOpenHashMap surface,
                      DensityFunctions.BeardifierOrMarker structures) {
        super(cellCountXZ, random, minBlockX, minBlockZ, slice, structures, settings, fluids, Blender.empty());
        this.full = full;
        this.surface = surface;
        this.random = random;
    }

    @Override
    public double density(int x, int y, int z) {
        if (finalDensity == null) {
            finalDensity = random.router().finalDensity().mapAll(this::wrap);
        }
        PreviewBuilder.PHASE[5].increment();
        return finalDensity.compute(new DensityFunction.SinglePointContext(x, y, z));
    }

    @Override
    public int preliminarySurfaceLevel(int x, int z) {
        return surfaceLevel(this.initialDensityNoJaggedness, full, surface, x, z);
    }

    @Override
    public int surfaceAt(int x, int z) {
        return preliminarySurfaceLevel(x, z);
    }

    /** NoiseChunk.computePreliminarySurfaceLevel with the full noise height. */
    static int surfaceLevel(DensityFunction initialDensity, NoiseSettings full, Long2IntOpenHashMap surface, int x, int z) {
        int bx = QuartPos.toBlock(QuartPos.fromBlock(x));
        int bz = QuartPos.toBlock(QuartPos.fromBlock(z));
        long key = ColumnPos.asLong(bx, bz);
        int v = surface.get(key);
        if (v != Integer.MIN_VALUE) {
            return v;
        }
        v = Integer.MAX_VALUE;
        int step = full.getCellHeight();
        for (int y = full.minY() + full.height(); y >= full.minY(); y -= step) {
            if (initialDensity.compute(new DensityFunction.SinglePointContext(bx, y, bz)) > 0.390625) {
                v = y;
                break;
            }
        }
        surface.put(key, v);
        return v;
    }

    static Long2IntOpenHashMap newSurfaceCache() {
        Long2IntOpenHashMap m = new Long2IntOpenHashMap();
        m.defaultReturnValue(Integer.MIN_VALUE);
        return m;
    }

    /** For the biomes of this chunk, as real generation has it. */
    net.minecraft.world.level.biome.Climate.Sampler climate(net.minecraft.world.level.levelgen.NoiseRouter router,
                                                            java.util.List<net.minecraft.world.level.biome.Climate.ParameterPoint> spawnTarget) {
        return cachedClimateSampler(router, spawnTarget);
    }
}
