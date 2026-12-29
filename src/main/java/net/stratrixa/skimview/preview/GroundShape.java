package net.stratrixa.skimview.preview;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.neoforged.neoforge.common.world.PieceBeardifierModifier;

/**
 * The ground under and around the houses of a structure that adapts the terrain (villages, outposts), roughly. Real
 * generation adds the pieces to the density of the noise (Beardifier), so a chunk would have to be computed again for it.
 * Here the finished columns are changed instead: raised to the floor of the nearest piece or dug down to it, with a slope
 * around it. As in the original only a few blocks above and below the floor are touched, so on a steep hill a house may
 * stand on a slab of ground or in a hollow.
 */
final class GroundShape {
    /** Blocks around a piece in which the ground changes. */
    static final int REACH = 5;
    /** Thickness of the ground put under a floor, and height of the room dug out above it. */
    private static final int DEPTH = 5;

    private GroundShape() {}

    static boolean applies(Structure structure) {
        return applies(structure.terrainAdaptation());
    }

    private static boolean applies(TerrainAdjustment a) {
        return a == TerrainAdjustment.BEARD_THIN || a == TerrainAdjustment.BEARD_BOX;
    }

    /** Changes the middle chunk of the region. @return false if there was nothing to do */
    static boolean apply(ChunkPos pos, List<PreviewStructures.Start> starts, FeatureRegion region) {
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();
        int[] distance = null; // to the nearest piece, by column
        int[] floor = null;
        for (PreviewStructures.Start s : starts) {
            TerrainAdjustment whole = s.info().structure().terrainAdaptation();
            for (StructurePiece p : s.start().getPieces()) {
                TerrainAdjustment kind = whole;
                BoundingBox b = p.getBoundingBox();
                int delta = 0;
                if (whole == TerrainAdjustment.NONE) {
                    continue;
                }
                if (p instanceof PieceBeardifierModifier m) {
                    kind = m.getTerrainAdjustment();
                    b = m.getBeardifierBox();
                    delta = m.getGroundLevelDelta();
                } else if (p instanceof PoolElementStructurePiece pe) {
                    if (pe.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) {
                        continue;
                    }
                    delta = pe.getGroundLevelDelta();
                }
                if (!applies(kind) || !b.intersects(x0 - REACH, z0 - REACH, x0 + 15 + REACH, z0 + 15 + REACH)) {
                    continue;
                }
                if (distance == null) {
                    distance = new int[256];
                    java.util.Arrays.fill(distance, REACH + 1);
                    floor = new int[256];
                }
                for (int x = Math.max(0, b.minX() - REACH - x0); x <= Math.min(15, b.maxX() + REACH - x0); x++) {
                    int dx = Math.max(0, Math.max(b.minX() - x0 - x, x0 + x - b.maxX()));
                    for (int z = Math.max(0, b.minZ() - REACH - z0); z <= Math.min(15, b.maxZ() + REACH - z0); z++) {
                        int dz = Math.max(0, Math.max(b.minZ() - z0 - z, z0 + z - b.maxZ()));
                        int d = (int) Math.round(Math.sqrt(dx * dx + dz * dz));
                        if (d < distance[x + z * 16]) {
                            distance[x + z * 16] = d;
                            floor[x + z * 16] = b.minY() + delta;
                        }
                    }
                }
            }
        }
        if (distance == null) {
            return false;
        }
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (distance[i] <= REACH) {
                column(region, at.set(x0 + (i & 15), 0, z0 + (i >> 4)), floor[i], Math.max(0, distance[i] - 1));
            }
        }
        return true;
    }

    /** The first free block of the column goes to the floor, or as near to it as the slope leaves it. */
    private static void column(FeatureRegion region, BlockPos.MutableBlockPos at, int floor, int slope) {
        int x = at.getX();
        int z = at.getZ();
        int ground = region.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, x, z);
        if (ground - 2 <= region.getMinBuildHeight()) {
            return;
        }
        BlockState top = region.getBlockState(at.setY(ground - 1));
        BlockState under = region.getBlockState(at.setY(ground - 2));
        if (!under.blocksMotion() || under.is(BlockTags.LEAVES)) {
            under = Blocks.DIRT.defaultBlockState();
        }
        if (ground < floor - slope) {
            int to = floor - slope;
            for (int y = Math.max(ground, to - DEPTH); y < to; y++) {
                region.setBlock(at.setY(y), y == to - 1 ? top : under, 2);
            }
            if (ground >= to - DEPTH && top.is(Blocks.GRASS_BLOCK)) {
                region.setBlock(at.setY(ground - 1), under, 2);
            }
        } else if (ground > floor + slope) {
            int to = floor + slope;
            BlockState free = region.getFluidState(at.setY(to)).isEmpty() && region.getFluidState(at.setY(ground)).isEmpty()
                    ? Blocks.AIR.defaultBlockState() : region.getBlockState(at.setY(ground));
            for (int y = to; y < Math.min(ground, floor + DEPTH + 1); y++) {
                region.setBlock(at.setY(y), free, 2);
            }
            region.setBlock(at.setY(to - 1), top, 2);
        }
    }
}
