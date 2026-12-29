package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/**
 * The blocks of a structure template in 6 bytes each. The game keeps two objects (48 bytes) per block, and a flight over the
 * structures of a big pack meets millions of them. A block becomes an object when somebody asks for it, a new one each time.
 */
final class TemplateBlocks extends AbstractList<StructureTemplate.StructureBlockInfo> implements RandomAccess {
    private static final int BITS = 10;
    private static final int MASK = (1 << BITS) - 1;

    /** x, y and z in {@link #BITS} bits each. */
    private final int[] at;
    /** Number in the palette. */
    private final char[] state;
    private final BlockState[] palette;
    /** The blocks with data, in order, and their data. */
    private final int[] dataAt;
    private final CompoundTag[] data;

    private TemplateBlocks(int[] at, char[] state, BlockState[] palette, int[] dataAt, CompoundTag[] data) {
        this.at = at;
        this.state = state;
        this.palette = palette;
        this.dataAt = dataAt;
        this.data = data;
    }

    /** The same blocks in the same order; {@code blocks} itself if they do not fit. */
    static List<StructureTemplate.StructureBlockInfo> pack(List<StructureTemplate.StructureBlockInfo> blocks) {
        int n = blocks.size();
        int[] at = new int[n];
        char[] state = new char[n];
        List<BlockState> palette = new ArrayList<>();
        Reference2IntOpenHashMap<BlockState> known = new Reference2IntOpenHashMap<>();
        known.defaultReturnValue(-1);
        int with = 0;
        for (int i = 0; i < n; i++) {
            StructureTemplate.StructureBlockInfo b = blocks.get(i);
            BlockPos p = b.pos();
            if (((p.getX() | p.getY() | p.getZ()) & ~MASK) != 0 || b.getClass() != StructureTemplate.StructureBlockInfo.class) {
                return blocks;
            }
            at[i] = p.getY() << 2 * BITS | p.getZ() << BITS | p.getX();
            int id = known.getInt(b.state());
            if (id < 0) {
                id = palette.size();
                if (id > Character.MAX_VALUE) {
                    return blocks;
                }
                known.put(b.state(), id);
                palette.add(b.state());
            }
            state[i] = (char) id;
            with += b.nbt() != null ? 1 : 0;
        }
        int[] dataAt = new int[with];
        CompoundTag[] data = new CompoundTag[with];
        for (int i = 0, k = 0; k < with; i++) {
            CompoundTag tag = blocks.get(i).nbt();
            if (tag != null) {
                dataAt[k] = i;
                data[k++] = tag;
            }
        }
        return new TemplateBlocks(at, state, palette.toArray(new BlockState[0]), dataAt, data);
    }

    @Override
    public int size() {
        return at.length;
    }

    int x(int i) {
        return at[i] & MASK;
    }

    int z(int i) {
        return at[i] >> BITS & MASK;
    }

    @Nullable
    private CompoundTag data(int i) {
        int k = java.util.Arrays.binarySearch(dataAt, i);
        return k < 0 ? null : data[k];
    }

    @Override
    public StructureTemplate.StructureBlockInfo get(int i) {
        int p = at[i];
        return new StructureTemplate.StructureBlockInfo(new BlockPos(p & MASK, p >> 2 * BITS, p >> BITS & MASK), palette[state[i]], data(i));
    }
}
