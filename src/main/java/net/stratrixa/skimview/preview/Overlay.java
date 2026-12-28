package net.stratrixa.skimview.preview;

import javax.annotation.Nullable;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The blocks the features of one chunk place into itself and its 8 neighbours (index (dx + 1) + (dz + 1) * 3), as the
 * difference to the bare terrain. Never changed after it is made.
 *
 * @param pos    packed positions per target chunk, null if none
 * @param states the block at each of them
 * @param light  their {@link LightCodes}
 * @param top    the highest y per target chunk, -1 if none
 */
record Overlay(@Nullable int[][] pos, @Nullable BlockState[][] states, @Nullable char[][] light, int[] top) {
    static final Overlay EMPTY = of(new int[9][], new BlockState[9][]);

    static Overlay of(int[][] pos, BlockState[][] states) {
        char[][] light = new char[9][];
        int[] top = new int[9];
        for (int i = 0; i < 9; i++) {
            top[i] = -1;
            if (pos[i] == null) {
                continue;
            }
            light[i] = new char[pos[i].length];
            for (int k = 0; k < pos[i].length; k++) {
                light[i][k] = LightCodes.of(states[i][k]);
                top[i] = Math.max(top[i], y(pos[i][k]));
            }
        }
        return new Overlay(pos, states, light, top);
    }

    /** x and z in the chunk, y above the bottom of the dimension (at most 4064 blocks): 20 bits. */
    static int pack(int x, int y, int z) {
        return y << 8 | z << 4 | x;
    }

    static int x(int p) {
        return p & 15;
    }

    static int y(int p) {
        return (p >> 8) & 0xFFFF;
    }

    static int z(int p) {
        return (p >> 4) & 15;
    }

    /**
     * Which block stays where two chunks' features meet: real generation runs one after the other, and trees do not
     * replace each other's trunks, while trunks replace leaves and leaves replace plants.
     */
    static int rank(BlockState s) {
        if (s.isAir()) {
            return 0;
        }
        if (s.getBlock() instanceof LeavesBlock) {
            return 2;
        }
        return s.is(BlockTags.LOGS) || s.blocksMotion() ? 3 : 1;
    }
}
