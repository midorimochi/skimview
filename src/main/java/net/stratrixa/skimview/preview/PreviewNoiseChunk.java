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
final class PreviewNoiseChunk extends NoiseChunk {
    private final int fullMinY;
    private final int fullTop;
    private final int step;
    /** Shared with the probe chunk of the same build (same column positions). Not thread-safe: one build only. */
    private final Long2IntOpenHashMap surface;
    private final RandomState random;
    private final DensityFunctions.BeardifierOrMarker beard;
    /** finalDensity with this chunk's caches (2D parts come from the flat caches). Made on first use. */
    private DensityFunction finalDensity;

    PreviewNoiseChunk(int cellCountXZ, RandomState random, int minBlockX, int minBlockZ, NoiseSettings slice,
                      NoiseGeneratorSettings settings, Aquifer.FluidPicker fluids, NoiseSettings full, Long2IntOpenHashMap surface,
                      DensityFunctions.BeardifierOrMarker beard) {
        super(cellCountXZ, random, minBlockX, minBlockZ, slice, beard, settings, fluids, Blender.empty());
        this.fullMinY = full.minY();
        this.fullTop = full.minY() + full.height();
        this.step = full.getCellHeight();
        this.surface = surface;
        this.random = random;
        this.beard = beard;
    }

    /** The final density at a point (in this chunk: with its caches). */
    double density(int x, int y, int z) {
        if (finalDensity == null) {
            finalDensity = random.router().finalDensity().mapAll(this::wrap);
        }
        PreviewBuilder.PHASE[5].increment();
        DensityFunction.SinglePointContext at = new DensityFunction.SinglePointContext(x, y, z);
        double d = finalDensity.compute(at);
        return beard == DensityFunctions.BeardifierMarker.INSTANCE ? d : d + beard.compute(at);
    }

    @Override
    public int preliminarySurfaceLevel(int x, int z) {
        int bx = QuartPos.toBlock(QuartPos.fromBlock(x));
        int bz = QuartPos.toBlock(QuartPos.fromBlock(z));
        long key = ColumnPos.asLong(bx, bz);
        int v = surface.get(key);
        if (v != Integer.MIN_VALUE) {
            return v;
        }
        v = Integer.MAX_VALUE;
        // NoiseChunk.computePreliminarySurfaceLevel with the full noise height
        DensityFunction f = this.initialDensityNoJaggedness;
        for (int y = fullTop; y >= fullMinY; y -= step) {
            if (f.compute(new DensityFunction.SinglePointContext(bx, y, bz)) > 0.390625) {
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
}
