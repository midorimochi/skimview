package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.ticks.TickPriority;

/**
 * Block updates that reached a chunk whose real chunk is not loaded (only its stand-in was read). Vanilla would have
 * loaded the chunk right there (waiting for it) and applied them; here they wait until the real chunk is FULL and are
 * then applied to it, against the blocks around them at that time. Server thread only. Kept in memory only; what is left
 * when the server stops is applied then.
 */
final class Deferred {
    /** Upper limit of kept updates per dimension; beyond it the oldest chunk's updates are dropped. */
    private static final int MAX_TOTAL = 200_000;
    /** Chunks asked to load per tick and dimension for their updates. */
    private static final int LOADS_PER_TICK = 8;
    private static final int TICKET_TICKS = 100;
    private static final TicketType<ChunkPos> TICKET = TicketType.create("skimview_deferred", Comparator.comparingLong(ChunkPos::toLong), TICKET_TICKS);

    private sealed interface Ev permits Neighbor, Shape, BlockTick, FluidTick, PostFluid, PostShape {
        void replay(ServerLevel level);

        BlockPos pos();
    }

    private record Neighbor(BlockPos pos, Block block, BlockPos from, boolean moved) implements Ev {
        public void replay(ServerLevel level) {
            BlockState st = level.getBlockState(pos);
            st.handleNeighborChanged(level, pos, block, from, moved);
        }
    }

    private record Shape(BlockPos pos, Direction dir, BlockPos neighbor) implements Ev {
        public void replay(ServerLevel level) {
            NeighborUpdater.executeShapeUpdate(level, dir, level.getBlockState(neighbor), pos, neighbor, Block.UPDATE_CLIENTS, 511);
        }
    }

    private record BlockTick(BlockPos pos, Block block, long trigger, TickPriority priority) implements Ev {
        public void replay(ServerLevel level) {
            if (level.getBlockState(pos).is(block)) {
                level.scheduleTick(pos, block, (int) Math.max(1, trigger - level.getGameTime()), priority);
            }
        }
    }

    private record FluidTick(BlockPos pos, Fluid fluid, long trigger, TickPriority priority) implements Ev {
        public void replay(ServerLevel level) {
            if (level.getFluidState(pos).is(fluid)) {
                level.scheduleTick(pos, fluid, (int) Math.max(1, trigger - level.getGameTime()), priority);
            }
        }
    }

    /** The fluid tick of a post-processed position (LevelChunk.postProcessGeneration), put off. */
    private record PostFluid(BlockPos pos) implements Ev {
        public void replay(ServerLevel level) {
            FluidState f = level.getFluidState(pos);
            if (!f.isEmpty()) {
                f.tick(level, pos);
            }
        }
    }

    /** The shape update of a post-processed position, put off. */
    private record PostShape(BlockPos pos) implements Ev {
        public void replay(ServerLevel level) {
            BlockState st = level.getBlockState(pos);
            if (!(st.getBlock() instanceof LiquidBlock)) {
                level.setBlock(pos, Block.updateFromNeighbourShapes(st, level, pos), 20);
            }
        }
    }

    final ServerLevel level;
    private final Long2ObjectOpenHashMap<LinkedHashSet<Ev>> byChunk = new Long2ObjectOpenHashMap<>();
    private final LongArrayList order = new LongArrayList();
    /** Chunks a load was asked for, with the game time of the request. */
    private final Long2LongOpenHashMap requested = new Long2LongOpenHashMap();
    private int total;
    long dropped;
    long replayed;

    Deferred(ServerLevel level) {
        this.level = level;
    }

    int size() {
        return total;
    }

    void neighbor(BlockPos pos, Block block, BlockPos from, boolean moved) {
        add(new Neighbor(pos.immutable(), block, from.immutable(), moved));
    }

    void shape(BlockPos pos, Direction dir, BlockPos neighbor) {
        add(new Shape(pos.immutable(), dir, neighbor.immutable()));
    }

    void blockTick(BlockPos pos, Block block, long trigger, TickPriority priority) {
        add(new BlockTick(pos.immutable(), block, trigger, priority));
    }

    void fluidTick(BlockPos pos, Fluid fluid, long trigger, TickPriority priority) {
        add(new FluidTick(pos.immutable(), fluid, trigger, priority));
    }

    /** A neighbour update to run when chunk {@code key} (which it reads or changes) is FULL. */
    void neighborUntil(long key, BlockPos pos, Block block, BlockPos from, boolean moved) {
        add(key, new Neighbor(pos.immutable(), block, from.immutable(), moved));
    }

    /** A shape update to run when chunk {@code key} is FULL. */
    void shapeUntil(long key, BlockPos pos, Direction dir, BlockPos neighbor) {
        add(key, new Shape(pos.immutable(), dir, neighbor.immutable()));
    }

    /** Post-processing of {@code pos}, to run when chunk {@code key} (which it reads or changes) is FULL. */
    void postProcess(long key, BlockPos pos, boolean fluid) {
        add(key, fluid ? new PostFluid(pos.immutable()) : new PostShape(pos.immutable()));
    }

    private void add(Ev ev) {
        add(ChunkPos.asLong(ev instanceof Neighbor n ? n.pos : ev instanceof Shape s ? s.pos
                : ev instanceof BlockTick b ? b.pos : ((FluidTick) ev).pos), ev);
    }

    /** @param key the chunk that must be FULL before the update runs */
    private void add(long key, Ev ev) {
        LinkedHashSet<Ev> set = byChunk.get(key);
        if (set == null) {
            set = new LinkedHashSet<>();
            byChunk.put(key, set);
            order.add(key);
        }
        if (set.add(ev)) {
            total++;
        }
        while (total > MAX_TOTAL && !order.isEmpty()) {
            long oldest = order.removeLong(0);
            requested.remove(oldest);
            LinkedHashSet<Ev> gone = byChunk.remove(oldest);
            if (gone != null) {
                total -= gone.size();
                dropped += gone.size();
                StandIns.logWarnOnce("too many deferred block updates; the oldest are dropped");
            }
        }
    }

    /**
     * End of the tick: apply the updates of chunks whose real chunk is loaded. Near a player (inner zone) that is enough;
     * the neighbours are stand-ins there. A chunk that left every zone (so nothing will load it) is loaded with its 8
     * neighbours by short tickets, as vanilla would have loaded it for the update, but without waiting for it; its updates
     * are applied when all 9 are loaded, so what they read or change next door needs no wait either.
     */
    void replay() {
        if (byChunk.isEmpty()) {
            return;
        }
        long now = level.getGameTime();
        int asked = 0;
        LongArrayList keys = new LongArrayList(order);
        for (int i = 0; i < keys.size(); i++) {
            long key = keys.getLong(i);
            int x = ChunkPos.getX(key);
            int z = ChunkPos.getZ(key);
            boolean near = StandIns.inZone(level, x, z);
            if (StandIns.realLoaded(level, key) && (near || neighboursLoaded(x, z))) {
                // also near a player: the updates of a chunk at the rim of a zone reach chunks outside it
                apply(key, true);
                continue;
            }
            if (!near && asked < LOADS_PER_TICK && now - requested.getOrDefault(key, Long.MIN_VALUE / 2) > TICKET_TICKS) {
                requested.put(key, now);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        ChunkPos p = new ChunkPos(x + dx, z + dz);
                        level.getChunkSource().addRegionTicket(TICKET, p, 0, p);
                    }
                }
                asked++;
            }
        }
    }

    private boolean neighboursLoaded(int x, int z) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if ((dx != 0 || dz != 0) && !StandIns.realLoaded(level, ChunkPos.asLong(x + dx, z + dz))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Server stopping: load what is left (vanilla would have) and apply it. */
    void applyAllNow() {
        LongArrayList keys = new LongArrayList(order);
        for (int i = 0; i < keys.size(); i++) {
            long key = keys.getLong(i);
            try {
                level.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key));
                apply(key, false);
            } catch (Throwable t) {
                // one chunk that fails to load must not lose the updates of the others
                StandIns.logOnce("applying deferred block updates at shutdown failed", t);
            }
        }
    }

    /** @param outside reads beyond the loaded chunks get stand-ins and updates there are deferred again (StandIns.enterReplay) */
    private void apply(long key, boolean outside) {
        LinkedHashSet<Ev> set = byChunk.remove(key);
        requested.remove(key);
        if (set == null) {
            return;
        }
        order.rem(key);
        total -= set.size();
        if (outside) {
            StandIns.enterReplay();
        }
        try {
            for (Ev ev : set) {
                long wait = StandIns.firstInexactNear(level, ev.pos());
                if (wait != StandIns.NO_CHUNK) {
                    // what it reads or changes next door has no exact contents yet: again when that chunk is FULL
                    add(wait, ev);
                    continue;
                }
                try {
                    ev.replay(level);
                    replayed++;
                } catch (Throwable t) {
                    StandIns.ReplayDefer d = StandIns.replayDeferIn(t);
                    if (d != null) {
                        // it reached further than the check above: again when that chunk is FULL
                        StandIns.countPartWay(3, ev.pos(), d, t);
                        add(d.key, ev);
                        continue;
                    }
                    StandIns.logOnce("applying a deferred block update failed", t);
                }
            }
        } finally {
            if (outside) {
                StandIns.exitReplay();
            }
        }
    }
}
