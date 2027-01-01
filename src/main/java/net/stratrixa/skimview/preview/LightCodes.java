package net.stratrixa.skimview.preview;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * What a block does to light, in 16 bits: bits 0-3 the light it takes away ({@code getLightBlock}), bits 4-7 the light it
 * gives, bits 8-15 the shape of its faces for blocks like slabs and stairs that stop light on some sides only (0 = none).
 * Air is 0. Worked out once per state and game; any thread.
 */
final class LightCodes {
    static final int OPAQUE = 15;
    private static final char UNKNOWN = 0xFFFF;
    private static final char[] BY_ID = new char[Block.BLOCK_STATE_REGISTRY.size()];

    private static final Direction[] DIRECTIONS = Direction.values();
    /** Each face as 16 x 16 points: 4 longs per face, 6 faces per shape. Shape 0 has empty faces. */
    private static final long[] FACES = new long[256 * 6 * 4];
    /** Shapes from here on know only which whole faces are closed: for the case that the ids run out. */
    private static final int COARSE = 191;
    private static final Map<Faces, Integer> SHAPES = new HashMap<>();

    static {
        Arrays.fill(BY_ID, UNKNOWN);
        for (int m = 0; m < 64; m++) {
            for (int d = 0; d < 6; d++) {
                if ((m & 1 << d) != 0) {
                    Arrays.fill(FACES, index(COARSE + m, d), index(COARSE + m, d) + 4, -1L);
                }
            }
        }
    }

    private LightCodes() {}

    private record Faces(long[] points) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Faces f && Arrays.equals(points, f.points);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(points);
        }
    }

    private static int index(int shape, int direction) {
        return (shape * 6 + direction) * 4;
    }

    static char of(BlockState state) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        return id < 0 ? work(state) : ofId(id, state);
    }

    static char ofId(int id) {
        char c = BY_ID[id];
        return c != UNKNOWN ? c : ofId(id, Block.BLOCK_STATE_REGISTRY.byId(id));
    }

    private static char ofId(int id, BlockState state) {
        char c = BY_ID[id];
        if (c == UNKNOWN) {
            c = work(state);
            BY_ID[id] = c;
        }
        return c;
    }

    private static char work(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        try {
            int opacity = Mth.clamp(state.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), 0, 15);
            int light = Mth.clamp(state.getLightEmission(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), 0, 15);
            int shape = opacity < 15 && state.canOcclude() && state.useShapeForLightOcclusion() ? shape(state) : 0;
            return (char) (shape << 8 | light << 4 | opacity);
        } catch (RuntimeException | LinkageError e) {
            // a mod's block that needs a real level
            Previews.logOnce("reading the light of " + state.getBlock() + " failed", e);
            return (char) (state.canOcclude() ? OPAQUE : 0);
        }
    }

    private static int shape(BlockState state) {
        long[] points = new long[24];
        boolean any = false;
        int whole = 0;
        for (Direction d : DIRECTIONS) {
            int at = index(0, d.ordinal());
            any |= points(state.getFaceOcclusionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d), d.getAxis(), points, at);
            if ((points[at] & points[at + 1] & points[at + 2] & points[at + 3]) == -1L) {
                whole |= 1 << d.ordinal();
            }
        }
        if (!any) {
            return 0;
        }
        synchronized (SHAPES) {
            Integer id = SHAPES.get(new Faces(points));
            if (id == null) {
                if (SHAPES.size() + 1 >= COARSE) {
                    return COARSE + whole;
                }
                id = SHAPES.size() + 1;
                System.arraycopy(points, 0, FACES, index(id, 0), 24);
                SHAPES.put(new Faces(points), id);
            }
            return id;
        }
    }

    /** Marks the points of the face that the shape covers. @return whether there are any */
    private static boolean points(VoxelShape face, Direction.Axis axis, long[] out, int at) {
        boolean any = false;
        for (AABB box : face.toAabbs()) {
            double u0 = axis == Direction.Axis.X ? box.minY : box.minX;
            double u1 = axis == Direction.Axis.X ? box.maxY : box.maxX;
            double v0 = axis == Direction.Axis.Z ? box.minY : box.minZ;
            double v1 = axis == Direction.Axis.Z ? box.maxY : box.maxZ;
            for (int u = 0; u < 16; u++) {
                for (int v = 0; v < 16; v++) {
                    double pu = (u + 0.5) / 16;
                    double pv = (v + 0.5) / 16;
                    if (pu > u0 && pu < u1 && pv > v0 && pv < v1) {
                        out[at + (u >> 2)] |= 1L << ((u & 3) << 4 | v);
                        any = true;
                    }
                }
            }
        }
        return any;
    }

    /** As LightEngine.shapeOccludes: no light goes from a block to its neighbour in this direction, as their faces close the gap. */
    static boolean closed(char from, char to, int direction) {
        // opposite faces have ordinals that differ in the last bit
        int a = index(from >> 8, direction);
        int b = index(to >> 8, direction ^ 1);
        return ((FACES[a] | FACES[b]) & (FACES[a + 1] | FACES[b + 1]) & (FACES[a + 2] | FACES[b + 2]) & (FACES[a + 3] | FACES[b + 3])) == -1L;
    }
}
