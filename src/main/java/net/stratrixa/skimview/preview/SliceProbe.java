package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.QuartPos;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

/**
 * The density at single points, to find the slice of a chunk. Gives the same values as a NoiseChunk there, without one: a
 * NoiseChunk wraps all branches of the noise router for each chunk and fills whole 2D grids, of which the search needs two
 * branches and a few points. Here the two branches are wrapped once, with caches that only compute what is asked for, and
 * the probe is used again for the next chunk (by one thread at a time).
 */
final class SliceProbe implements GroundProbe {
    private final NoiseSettings full;
    private final DensityFunction initialDensity;
    private final DensityFunction finalDensity;
    /** Equal markers share one cache, as in NoiseChunk. */
    private final Map<DensityFunction, DensityFunction> caches = new HashMap<>();
    private final List<Flat> flats = new ArrayList<>();
    private final Point at = new Point();
    /** The chunk, in quarts. */
    private int firstX;
    private int firstZ;
    private Long2IntOpenHashMap surface;

    /** Throws whatever the density functions of another mod throw if they only go with a real NoiseChunk. */
    SliceProbe(RandomState random, NoiseSettings full) {
        this.full = full;
        this.initialDensity = random.router().initialDensityWithoutJaggedness().mapAll(this::wrap);
        this.finalDensity = random.router().finalDensity().mapAll(this::wrap);
        caches.clear();
    }

    /** @param surface the preliminary surface levels of this build, as for {@link PreviewNoiseChunk} */
    void moveTo(int minBlockX, int minBlockZ, Long2IntOpenHashMap surface) {
        this.firstX = QuartPos.fromBlock(minBlockX);
        this.firstZ = QuartPos.fromBlock(minBlockZ);
        this.surface = surface;
        for (Flat f : flats) {
            Arrays.fill(f.values, Double.NaN);
        }
    }

    @Override
    public double density(int x, int y, int z) {
        PreviewBuilder.PHASE[5].increment();
        return finalDensity.compute(at.set(x, y, z));
    }

    @Override
    public int preliminarySurfaceLevel(int x, int z) {
        return PreviewNoiseChunk.surfaceLevel(initialDensity, full, surface, x, z);
    }

    /** As NoiseChunk.wrapNew without blending. What is only cached while a NoiseChunk interpolates is computed directly. */
    private DensityFunction wrap(DensityFunction f) {
        if (f instanceof DensityFunctions.Marker m) {
            DensityFunction known = caches.get(m);
            if (known == null) {
                known = switch (m.type()) {
                    case Interpolated, CacheAllInCell -> m.wrapped();
                    case FlatCache -> new Flat(m.wrapped());
                    case Cache2D -> new Last(m.wrapped(), false);
                    case CacheOnce -> new Last(m.wrapped(), true);
                };
                caches.put(m, known);
            }
            return known;
        }
        return f instanceof DensityFunctions.HolderHolder h ? h.function().value() : f;
    }

    private static final class Point implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        Point set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }

        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return y;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }

    private abstract static class Cache implements DensityFunction.SimpleFunction {
        final DensityFunction function;

        Cache(DensityFunction function) {
            this.function = function;
        }

        @Override
        public double minValue() {
            return function.minValue();
        }

        @Override
        public double maxValue() {
            return function.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return function.codec();
        }
    }

    /** NoiseChunk.FlatCache: in the chunk one value per quart, taken at Y 0. Computed when it is first asked for. */
    private final class Flat extends Cache {
        private static final int SIDE = 5;
        final double[] values = new double[SIDE * SIDE];
        /** Its own: the point that is being looked at must stay as it is for the functions around this one. */
        private final Point corner = new Point();

        Flat(DensityFunction function) {
            super(function);
            flats.add(this);
        }

        @Override
        public double compute(FunctionContext c) {
            int qx = QuartPos.fromBlock(c.blockX());
            int qz = QuartPos.fromBlock(c.blockZ());
            int dx = qx - firstX;
            int dz = qz - firstZ;
            if (dx < 0 || dz < 0 || dx >= SIDE || dz >= SIDE) {
                return function.compute(c);
            }
            double v = values[dx * SIDE + dz];
            if (Double.isNaN(v)) {
                v = function.compute(corner.set(QuartPos.toBlock(qx), 0, QuartPos.toBlock(qz)));
                values[dx * SIDE + dz] = v;
            }
            return v;
        }
    }

    /** The value at the last point (or column): a density depends on nothing but its place. */
    private static final class Last extends Cache {
        private final boolean withY;
        private boolean known;
        private int x;
        private int y;
        private int z;
        private double value;

        Last(DensityFunction function, boolean withY) {
            super(function);
            this.withY = withY;
        }

        @Override
        public double compute(FunctionContext c) {
            int cx = c.blockX();
            int cy = withY ? c.blockY() : 0;
            int cz = c.blockZ();
            if (!known || cx != x || cz != z || cy != y) {
                value = function.compute(c);
                x = cx;
                y = cy;
                z = cz;
                known = true;
            }
            return value;
        }
    }
}
