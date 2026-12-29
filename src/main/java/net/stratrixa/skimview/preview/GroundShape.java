package net.stratrixa.skimview.preview;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;

/**
 * The ground under and around the houses of a structure that adapts the terrain (villages, outposts), without computing
 * the noise again. Real generation adds the density of the pieces (Beardifier) to that of the noise and has ground where the
 * sum is positive. Here the finished columns are changed instead: the same Beardifier, but the density of the noise is taken
 * to rise and fall evenly with the distance from the surface.
 */
final class GroundShape {
    /** Blocks around a piece in which the ground can change (the Beardifier itself looks 12 far, but there it is next to nothing). */
    static final int REACH = 8;
    /** How far above and below the floor of a piece it reaches. */
    private static final int HEIGHT = 11;
    /** Density per block below and above the surface of common overworld terrain. */
    private static final double BELOW = 0.05;
    private static final double ABOVE = 0.0125;

    private GroundShape() {}

    static boolean applies(PreviewStructures.Start s) {
        return s.info().structure().terrainAdaptation() != TerrainAdjustment.NONE;
    }

    /** Changes the middle chunk of the region. @return false if there was nothing to do */
    static boolean apply(ChunkPos pos, List<PreviewStructures.Start> starts, StructureManager manager, FeatureRegion region) {
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();
        // per column the heights to look at
        int[] low = null;
        int[] high = null;
        for (PreviewStructures.Start s : starts) {
            if (!applies(s)) {
                continue;
            }
            for (StructurePiece p : s.start().getPieces()) {
                BoundingBox b = p.getBoundingBox();
                if (!b.intersects(x0 - REACH, z0 - REACH, x0 + 15 + REACH, z0 + 15 + REACH)) {
                    continue;
                }
                if (low == null) {
                    low = new int[256];
                    high = new int[256];
                    java.util.Arrays.fill(low, Integer.MAX_VALUE);
                    java.util.Arrays.fill(high, Integer.MIN_VALUE);
                }
                int floor = b.minY() + (p instanceof PoolElementStructurePiece pe ? pe.getGroundLevelDelta() : 0);
                for (int x = Math.max(0, b.minX() - REACH - x0); x <= Math.min(15, b.maxX() + REACH - x0); x++) {
                    for (int z = Math.max(0, b.minZ() - REACH - z0); z <= Math.min(15, b.maxZ() + REACH - z0); z++) {
                        int i = x + z * 16;
                        low[i] = Math.min(low[i], floor - HEIGHT);
                        high[i] = Math.max(high[i], floor + HEIGHT);
                    }
                }
            }
        }
        if (low == null) {
            return false;
        }
        Column c = new Column(region, Beardifier.forStructuresInChunk(manager, pos));
        for (int i = 0; i < 256; i++) {
            if (low[i] <= high[i]) {
                c.shape(x0 + (i & 15), z0 + (i >> 4), low[i], high[i]);
            }
        }
        return true;
    }

    private static final class Column implements DensityFunction.FunctionContext {
        private final FeatureRegion region;
        private final Beardifier beard;
        private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        private int x;
        private int y;
        private int z;

        Column(FeatureRegion region, Beardifier beard) {
            this.region = region;
            this.beard = beard;
        }

        void shape(int x, int z, int low, int high) {
            this.x = x;
            this.z = z;
            int ground = region.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
            int bottom = Math.max(low, region.getMinBuildHeight() + 3);
            if (ground - 3 <= region.getMinBuildHeight()) {
                return;
            }
            BlockState top = state(ground - 1);
            BlockState under = state(ground - 2);
            if (!under.blocksMotion()) {
                under = Blocks.DIRT.defaultBlockState();
            }
            // a sea or a river stays one
            BlockState free = state(ground).getFluidState().isEmpty() ? Blocks.AIR.defaultBlockState() : state(ground);
            int highest = Integer.MIN_VALUE;
            boolean changed = false;
            for (y = high; y >= bottom; y--) {
                boolean solid = y < ground && state(y).blocksMotion();
                double noise = y < ground ? solid ? BELOW * (ground - y - 0.5) : -ABOVE : -ABOVE * (y - ground + 0.5);
                boolean now = noise + beard.compute(this) > 0.0;
                if (now && highest == Integer.MIN_VALUE) {
                    highest = y;
                }
                if (now != solid) {
                    changed = true;
                    set(y, now ? under : y >= ground || !free.isAir() && y >= region.getSeaLevel() ? Blocks.AIR.defaultBlockState() : free);
                }
            }
            if (!changed) {
                return;
            }
            if (highest == Integer.MIN_VALUE) { // dug down to below what was looked at
                highest = bottom - 1;
                while (highest > region.getMinBuildHeight() && !state(highest).blocksMotion()) {
                    highest--;
                }
            }
            if (highest < ground - 1 || highest >= ground) {
                set(highest, top);
                for (int k = 1; k <= 3; k++) {
                    if (state(highest - k).blocksMotion()) {
                        set(highest - k, under);
                    }
                }
            }
        }

        private BlockState state(int y) {
            return region.getBlockState(at.set(x, y, z));
        }

        private void set(int y, BlockState state) {
            region.setBlock(at.set(x, y, z), state, Block.UPDATE_CLIENTS);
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
}
