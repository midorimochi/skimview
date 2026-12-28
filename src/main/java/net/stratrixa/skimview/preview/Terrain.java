package net.stratrixa.skimview.preview;

import java.util.List;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * The bare terrain of a preview chunk: biomes, noise and surface, before any structure or feature (no snow layer yet).
 * Never changed after it is made (unless one build owns it alone).
 */
final class Terrain {
    /** The four block tests behind the six heightmap types. */
    static final int KINDS = 4;

    final LevelChunkSection[] sections;
    /** The structure starts that reach into the chunk, in the order they are placed. */
    final List<PreviewStructures.Start> structures;
    final int computedMinY;
    final int computedTop;
    final int retries;
    final boolean ocean;
    /** First free Y above the highest counted block, by kind and column (x + z * 16). Null if no feature will ask. */
    final int[][] heights;
    /** Biomes of the computed sections. Null like heights. */
    final Set<Holder<Biome>> biomes;

    Terrain(LevelChunkSection[] sections, List<PreviewStructures.Start> structures, int computedMinY, int computedTop, int retries,
            boolean ocean, int[][] heights, Set<Holder<Biome>> biomes) {
        this.sections = sections;
        this.structures = structures;
        this.computedMinY = computedMinY;
        this.computedTop = computedTop;
        this.retries = retries;
        this.ocean = ocean;
        this.heights = heights;
        this.biomes = biomes;
    }

    static int kind(Heightmap.Types type) {
        return switch (type) {
            case WORLD_SURFACE_WG, WORLD_SURFACE -> 0;
            case OCEAN_FLOOR_WG, OCEAN_FLOOR -> 1;
            case MOTION_BLOCKING -> 2;
            case MOTION_BLOCKING_NO_LEAVES -> 3;
        };
    }

    static boolean counts(int kind, BlockState s) {
        return switch (kind) {
            case 0 -> !s.isAir();
            case 1 -> s.blocksMotion();
            case 2 -> s.blocksMotion() || !s.getFluidState().isEmpty();
            default -> (s.blocksMotion() || !s.getFluidState().isEmpty()) && !(s.getBlock() instanceof LeavesBlock);
        };
    }

    /** Computes {@link #heights}. */
    static int[][] heights(LevelChunkSection[] sections, int minY) {
        int[][] h = new int[KINDS][256];
        int top = sections.length - 1;
        while (top >= 0 && sections[top].hasOnlyAir()) {
            top--;
        }
        for (int col = 0; col < 256; col++) {
            int found = 0;
            for (int k = 0; k < KINDS; k++) {
                h[k][col] = minY;
            }
            for (int y = top * 16 + 15; y >= 0 && found != (1 << KINDS) - 1; y--) {
                LevelChunkSection s = sections[y >> 4];
                if (s.hasOnlyAir()) {
                    y &= ~15;
                    continue;
                }
                BlockState state = s.getBlockState(col & 15, y & 15, col >> 4);
                if (state.isAir()) {
                    continue;
                }
                for (int k = 0; k < KINDS; k++) {
                    if ((found & (1 << k)) == 0 && counts(k, state)) {
                        h[k][col] = minY + y + 1;
                        found |= 1 << k;
                    }
                }
            }
        }
        return h;
    }
}
