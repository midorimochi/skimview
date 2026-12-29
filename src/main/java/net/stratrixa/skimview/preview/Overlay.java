package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The blocks the features of one chunk place into itself and its 8 neighbours (index (dx + 1) + (dz + 1) * 3), as the
 * difference to the bare terrain. Never changed after it is made.
 *
 * @param parts what lies in each target chunk, null if nothing
 */
record Overlay(Part[] parts) {
    static final Overlay EMPTY = new Overlay(new Part[9]);

    /** The blocks in one chunk. */
    static final class Part {
        private static final int PLACE_BITS = 20;
        private static final int PLACE = (1 << PLACE_BITS) - 1;

        /** Position as {@link #pack}, above it the number of the block in the palette if there is room for it. */
        private final int[] at;
        /** The numbers in the palette if there are more than 4096 (never seen). */
        @Nullable
        private final int[] ids;
        private final BlockState[] palette;
        /** {@link LightCodes} of the palette. */
        private final char[] light;
        /** The highest y. */
        final int top;

        private Part(int[] at, @Nullable int[] ids, BlockState[] palette, char[] light, int top) {
            this.at = at;
            this.ids = ids;
            this.palette = palette;
            this.light = light;
            this.top = top;
        }

        int size() {
            return at.length;
        }

        private int id(int k) {
            return ids == null ? at[k] >>> PLACE_BITS : ids[k];
        }

        int pos(int k) {
            return at[k] & PLACE;
        }

        BlockState state(int k) {
            return palette[id(k)];
        }

        char light(int k) {
            return light[id(k)];
        }
    }

    /** Collects a {@link Part}. */
    static final class Collector {
        private final IntArrayList at = new IntArrayList();
        private final IntArrayList id = new IntArrayList();
        private final Reference2IntOpenHashMap<BlockState> known = new Reference2IntOpenHashMap<>();
        private final List<BlockState> palette = new ArrayList<>();
        private int top = -1;

        Collector() {
            known.defaultReturnValue(-1);
        }

        void add(int pos, BlockState state) {
            int n = known.getInt(state);
            if (n < 0) {
                n = palette.size();
                known.put(state, n);
                palette.add(state);
            }
            at.add(pos);
            id.add(n);
            top = Math.max(top, y(pos));
        }

        Part done() {
            char[] light = new char[palette.size()];
            for (int i = 0; i < light.length; i++) {
                light[i] = LightCodes.of(palette.get(i));
            }
            int[] places = at.toIntArray();
            boolean fits = light.length <= 1 << 32 - Part.PLACE_BITS;
            for (int k = 0; fits && k < places.length; k++) {
                places[k] |= id.getInt(k) << Part.PLACE_BITS;
            }
            return new Part(places, fits ? null : id.toIntArray(), palette.toArray(new BlockState[0]), light, top);
        }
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
