package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3dc;

/**
 * Valkyrien Skies 2. At the end of ServerLevel.tick its mixin hands the sections of every chunk that is loaded and has a ticket
 * to the physics engine, once, and remembers the chunk in {@code vs$knownChunks}; 100 ticks after the ticket is gone it
 * takes them out. The engine holds a ship still where it has no terrain around it (the ship keeps its velocity, but not its
 * way): over chunks that only have stand-ins a fast ship gets stuck with its passengers until the real ones come.
 *
 * <p>So the chunks under the ships that it does not know are given here, from the same kind of update. An update of a section
 * replaces what the engine had there, and sections do not depend on their neighbours: when the real chunk comes, Valkyrien
 * Skies itself overwrites all of them, and nothing has to be swapped. What it knows is never touched from here.
 *
 * <p>Everything is looked up by name once per server start (no compile dependency); the constructor throws if something is
 * missing. Server thread.
 */
final class VsShips implements ShipSupport {
    /** The way of a ship in this many seconds (at most AHEAD_MAX chunks) gets its terrain ahead of time. */
    private static final double AHEAD_SECONDS = 1.0;
    private static final int AHEAD_MAX = 16;
    /** Given terrain stays this long after the ship has left it (the way ahead changes a little every tick). */
    private static final int KEEP_TICKS = 20;
    /** A box wider than this (blocks) is not one of blocks. */
    private static final double MAX_BOX = 4096;

    private final MethodHandle shipWorld;
    private final MethodHandle dimensionId;
    private final MethodHandle inShipyard;
    private final MethodHandle loadedShips;
    private final MethodHandle shipId;
    private final MethodHandle shipDimension;
    private final MethodHandle shipBox;
    private final MethodHandle toMinecraftBox;
    private final MethodHandle shipVelocity;
    private final MethodHandle shipBlocksLoaded;
    private final MethodHandle blockInfo;
    private final MethodHandle second;
    private final MethodHandle denseBuilder;
    private final MethodHandle addBlock;
    private final MethodHandle build;
    private final MethodHandle emptyUpdate;
    private final MethodHandle deleteUpdate;
    private final MethodHandle sendUpdates;
    private final Field knownChunks;
    /** The block type of air, and what each block state is for the engine (filled by {@link #findBlockTypes}). */
    private final Object air;
    private final Map<BlockState, Object> blockTypes = new ConcurrentHashMap<>();

    private final Reference2ObjectOpenHashMap<ServerLevel, Terrain> terrains = new Reference2ObjectOpenHashMap<>();
    /** Giving terrain failed once: off until the server starts again. */
    private boolean off;
    /** A chunk was converted on the server thread in this tick. */
    private boolean doneHere;

    // statistics
    private long chunksGiven;
    private long chunksRenewed;
    private long chunksReplaced;
    private long chunksTaken;
    /** Chunks and ticks a ship was over a chunk the engine had nothing of. */
    private long missing;
    private long nanos;
    private long maxNanos;

    /** What one level's physics has from here. */
    private static final class Terrain {
        final ServerLevel level;
        final Object ships;
        final String dimension;
        /** vs$knownChunks: the chunks Valkyrien Skies itself has handed to the engine. */
        final Map<?, ?> known;
        final Long2ObjectOpenHashMap<Given> given = new Long2ObjectOpenHashMap<>();
        /** The chunks under the ships in {@link #ids}, and on their way. */
        LongOpenHashSet wanted = new LongOpenHashSet();
        /** Ships that have been in a zone and whose blocks are loaded since. */
        LongOpenHashSet ids = new LongOpenHashSet();

        Terrain(ServerLevel level, Object ships, String dimension, Map<?, ?> known) {
            this.level = level;
            this.ships = ships;
            this.dimension = dimension;
            this.known = known;
        }
    }

    private static final class Given {
        /**
         * The chunk the sections in the engine are from: a stand-in, or a real one that Valkyrien Skies does not know (no ticket
         * of its own). null: nothing is there yet.
         */
        @Nullable
        LevelChunk from;
        /** The sections being made from a stand-in, or null. */
        @Nullable
        Sections next;
        int lastWanted;

        void dropNext() {
            if (next != null) {
                next.cancel();
                next = null;
            }
        }
    }

    /** Makes the updates of a stand-in's sections (a few ms) on a worker: its blocks do not change. */
    private final class Sections extends BuildPool.Job {
        final StandInChunk chunk;
        @Nullable
        private List<Object> updates;
        @Nullable
        private Throwable error;
        private volatile boolean done;

        Sections(StandInChunk chunk, double score, long seq) {
            super(BuildPool.CLASS_CRITICAL, score, seq);
            this.chunk = chunk;
        }

        @Override
        protected void compute() {
            try {
                List<Object> out = new ArrayList<>();
                addSections(chunk, out);
                updates = out;
            } catch (Throwable t) {
                error = t;
            }
            done = true;
        }

        @Override
        protected void onCancelled() {}
    }

    VsShips() throws ReflectiveOperationException {
        Class<?> utils = Class.forName("org.valkyrienskies.mod.common.VSGameUtilsKt");
        Class<?> world = Class.forName("org.valkyrienskies.core.internal.world.VsiServerShipWorld");
        Class<?> ship = Class.forName("org.valkyrienskies.core.api.ships.Ship");
        Class<?> box = Class.forName("org.joml.primitives.AABBdc");
        Class<?> core = Class.forName("org.valkyrienskies.core.internal.VsiCore");
        // Classes of the mod (not of its core) are asked for one exact method: Class.getMethod looks at all of them, and some
        // take a ClientLevel or a PoseStack, for which a dedicated server throws.
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        shipWorld = asObjects(lookup.findStatic(utils, "getShipObjectWorld", MethodType.methodType(world, ServerLevel.class)), Object.class);
        dimensionId = lookup.findStatic(utils, "getDimensionId", MethodType.methodType(String.class, Level.class));
        inShipyard = handle(world, "isChunkInShipyard", boolean.class, int.class, int.class, String.class);
        loadedShips = handle(world, "getLoadedShips", Iterable.class);
        shipId = handle(ship, "getId", long.class);
        shipDimension = handle(ship, "getChunkClaimDimension", String.class);
        shipBox = handle(ship, "getWorldAABB", Object.class);
        toMinecraftBox = asObjects(lookup.findStatic(Class.forName("org.valkyrienskies.mod.common.util.VectorConversionsMCKt"), "toMinecraft",
                MethodType.methodType(AABB.class, box)), AABB.class);
        shipVelocity = handle(ship, "getVelocity", Vector3dc.class);
        shipBlocksLoaded = handle(Class.forName("org.valkyrienskies.core.impl.api.ServerShipInternal"), "areVoxelsFullyLoaded", boolean.class);
        Class<?> info = Class.forName("org.valkyrienskies.mod.common.BlockStateInfo");
        Class<?> pair = Class.forName("kotlin.Pair");
        blockInfo = asObjects(lookup.findVirtual(info, "get", MethodType.methodType(pair, BlockState.class)), Object.class).bindTo(info.getField("INSTANCE").get(null));
        second = handle(pair, "getSecond", Object.class);
        Class<?> builder = Class.forName("org.valkyrienskies.core.internal.world.chunks.VsiTerrainUpdate$Builder");
        addBlock = handle(builder, "addBlock", void.class, int.class, int.class, int.class,
                Class.forName("org.valkyrienskies.core.internal.world.chunks.VsiBlockType"));
        build = handle(builder, "build", Object.class);
        Object vsCore;
        try {
            vsCore = lookup.findStatic(Class.forName("org.valkyrienskies.mod.common.ValkyrienSkiesMod"), "getVsCore", MethodType.methodType(core)).invoke();
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw failed(e);
        }
        Object types = core.getMethod("getBlockTypes").invoke(vsCore);
        air = Class.forName("org.valkyrienskies.core.internal.world.chunks.VsiBlockTypes").getMethod("getAir").invoke(types);
        denseBuilder = handle(core, "newDenseTerrainUpdateBuilder", Object.class, int.class, int.class, int.class).bindTo(vsCore);
        emptyUpdate = handle(core, "newEmptyVoxelShapeUpdate", Object.class, int.class, int.class, int.class, boolean.class).bindTo(vsCore);
        deleteUpdate = handle(core, "newDeleteTerrainUpdate", Object.class, int.class, int.class, int.class).bindTo(vsCore);
        sendUpdates = handle(world, "addTerrainUpdates", void.class, String.class, List.class);
        knownChunks = ServerLevel.class.getDeclaredField("vs$knownChunks");
        knownChunks.setAccessible(true);
        if (!Map.class.isAssignableFrom(knownChunks.getType())) {
            throw new NoSuchFieldException("vs$knownChunks is not a Map");
        }
    }

    /** A public method, called with {@code Object} wherever its own types are not Minecraft's or Java's. */
    private static MethodHandle handle(Class<?> owner, String name, Class<?> result, Class<?>... parameters) throws ReflectiveOperationException {
        return asObjects(MethodHandles.publicLookup().unreflect(owner.getMethod(name, parameters)), result);
    }

    private static MethodHandle asObjects(MethodHandle h, Class<?> result) {
        MethodType t = h.type().changeReturnType(result);
        for (int i = 0; i < t.parameterCount(); i++) {
            if (t.parameterType(i).getName().startsWith("org.valkyrienskies.") || t.parameterType(i).getName().startsWith("org.joml.primitives.")
                    || t.parameterType(i).getName().startsWith("kotlin.")) {
                t = t.changeParameterType(i, Object.class);
            }
        }
        return h.asType(t);
    }

    private static RuntimeException failed(Throwable t) {
        return new IllegalStateException("a call into Valkyrien Skies failed", t);
    }

    @Override
    public String shipMod() {
        return "Valkyrien Skies 2";
    }

    private Terrain terrain(ServerLevel level) {
        Terrain t = terrains.get(level);
        if (t == null) {
            try {
                t = new Terrain(level, (Object) shipWorld.invokeExact(level), (String) dimensionId.invokeExact((Level) level),
                        (Map<?, ?>) knownChunks.get(level));
            } catch (Throwable e) {
                throw failed(e);
            }
            terrains.put(level, t);
        }
        return t;
    }

    @Override
    public boolean inPlot(ServerLevel level, int x, int z) {
        Terrain t = terrain(level);
        try {
            return (boolean) inShipyard.invokeExact(t.ships, x, z, t.dimension);
        } catch (Throwable e) {
            throw failed(e);
        }
    }

    @Override
    public void addShipChunks(ServerLevel level, LongSet out) {
        Terrain t = terrain(level);
        for (Object ship : ships(t)) {
            AABB box = box(t, ship);
            if (box != null && touchesZone(level, box)) {
                addWay(ship, box, out);
            }
        }
    }

    private Iterable<?> ships(Terrain t) {
        try {
            return (Iterable<?>) loadedShips.invokeExact(t.ships);
        } catch (Throwable e) {
            throw failed(e);
        }
    }

    /**
     * Where the ship is, or null if it is not in this level or does not move: one whose own chunks are not (all) loaded is
     * held in place by Valkyrien Skies, and for 5 s after they have loaded.
     */
    @Nullable
    private AABB box(Terrain t, Object ship) {
        try {
            if (!t.dimension.equals((String) shipDimension.invokeExact(ship)) || !(boolean) shipBlocksLoaded.invokeExact(ship)) {
                return null;
            }
            AABB b = (AABB) toMinecraftBox.invokeExact((Object) shipBox.invokeExact(ship));
            return b.getXsize() < MAX_BOX && b.getZsize() < MAX_BOX ? b : null; // also false for NaN
        } catch (Throwable e) {
            throw failed(e);
        }
    }

    private static boolean touchesZone(ServerLevel level, AABB b) {
        return StandIns.zoneIntersects(level, Mth.floor(b.minX) >> 4, Mth.floor(b.minZ) >> 4, Mth.floor(b.maxX) >> 4, Mth.floor(b.maxZ) >> 4);
    }

    /** The chunks under the ship and on its way in the next second, and one chunk around them. */
    private void addWay(Object ship, AABB b, LongSet out) {
        double dx;
        double dz;
        try {
            Vector3dc v = (Vector3dc) shipVelocity.invokeExact(ship);
            dx = v.x() * AHEAD_SECONDS;
            dz = v.z() * AHEAD_SECONDS;
        } catch (Throwable e) {
            throw failed(e);
        }
        double way = Math.sqrt(dx * dx + dz * dz);
        if (!(way < 1e6)) {
            dx = dz = way = 0;
        } else if (way > AHEAD_MAX * 16) {
            dx *= AHEAD_MAX * 16 / way;
            dz *= AHEAD_MAX * 16 / way;
            way = AHEAD_MAX * 16;
        }
        int steps = Mth.ceil(way / 16);
        for (int s = 0; s <= steps; s++) {
            double f = steps == 0 ? 0 : (double) s / steps;
            int x0 = (Mth.floor(b.minX + dx * f) >> 4) - 1;
            int x1 = (Mth.floor(b.maxX + dx * f) >> 4) + 1;
            int z0 = (Mth.floor(b.minZ + dz * f) >> 4) - 1;
            int z1 = (Mth.floor(b.maxZ + dz * f) >> 4) + 1;
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    out.add(ChunkPos.asLong(x, z));
                }
            }
        }
    }

    @Override
    public void giveTerrain(Set<ServerLevel> zoneLevels) {
        if (off) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            for (ServerLevel level : zoneLevels) {
                terrain(level);
            }
            for (Terrain t : terrains.values()) {
                boolean zone = zoneLevels.contains(t.level);
                if (zone || !t.given.isEmpty()) {
                    giveTerrain(t, zone);
                } else if (!t.ids.isEmpty()) {
                    t.ids = new LongOpenHashSet();
                    t.wanted = new LongOpenHashSet();
                }
            }
        } catch (Throwable e) {
            off = true;
            StandIns.logOnce("giving Valkyrien Skies the terrain of stand-ins failed; its ships do not collide with it any more", e);
        }
        long ns = System.nanoTime() - t0;
        nanos += ns;
        maxNanos = Math.max(maxNanos, ns);
    }

    /**
     * A ship that has been in a zone keeps its terrain until Valkyrien Skies has put the real one there, or holds the ship in
     * place: the player who made the zone may fly off, and the ship still moves until its own chunks are unloaded.
     *
     * @param zone false: no zone in the level any more, only what was given before is looked after
     */
    private void giveTerrain(Terrain t, boolean zone) throws Throwable {
        LongOpenHashSet ids = new LongOpenHashSet();
        LongOpenHashSet wanted = new LongOpenHashSet();
        LongOpenHashSet now = new LongOpenHashSet();
        for (Object ship : ships(t)) {
            long id = (long) shipId.invokeExact(ship);
            AABB box = box(t, ship);
            if (box != null && (t.ids.contains(id) || (zone && touchesZone(t.level, box)))) {
                ids.add(id);
                addWay(ship, box, wanted);
                for (int x = Mth.floor(box.minX) >> 4; x <= Mth.floor(box.maxX) >> 4; x++) {
                    for (int z = Mth.floor(box.minZ) >> 4; z <= Mth.floor(box.maxZ) >> 4; z++) {
                        now.add(ChunkPos.asLong(x, z));
                    }
                }
            }
        }
        t.ids = ids;
        t.wanted = wanted;
        doneHere = false;
        int tick = t.level.getServer().getTickCount();
        List<Object> updates = new ArrayList<>();
        ObjectIterator<Long2ObjectMap.Entry<Given>> it = t.given.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<Given> e = it.next();
            long key = e.getLongKey();
            if (t.known.containsKey(new ChunkPos(key))) {
                // overwritten with the real chunk just now
                e.getValue().dropNext();
                chunksReplaced += e.getValue().from != null ? 1 : 0;
                it.remove();
            } else if (wanted.contains(key)) {
                e.getValue().lastWanted = tick;
            } else if (tick - e.getValue().lastWanted > KEEP_TICKS) {
                e.getValue().dropNext();
                if (e.getValue().from != null) {
                    for (int y = t.level.getMinSection(); y < t.level.getMaxSection(); y++) {
                        updates.add((Object) deleteUpdate.invokeExact(ChunkPos.getX(key), y, ChunkPos.getZ(key)));
                    }
                    chunksTaken++;
                }
                it.remove();
            }
        }
        LongIterator w = wanted.iterator();
        while (w.hasNext()) {
            long key = w.nextLong();
            Given g = t.given.get(key);
            if (g == null && !zone) {
                continue;
            }
            LevelChunk c = StandIns.shipTerrain(t.level, key);
            if (t.known.containsKey(new ChunkPos(key))) {
                continue; // its ticket may be gone: then the stand-in is made by the time it is taken out
            }
            boolean under = now.contains(key);
            if (c != null && (g == null || g.from != c)) {
                if (g == null) {
                    g = new Given();
                    g.lastWanted = tick;
                    t.given.put(key, g);
                }
                give(g, c, under, updates);
            }
            if (under && (g == null || g.from == null)) {
                missing++;
            }
        }
        if (!updates.isEmpty()) {
            sendUpdates.invokeExact(t.ships, t.dimension, updates);
        }
    }

    /** Puts the blocks of {@code c} into the engine in place of what it has of that chunk. {@code atOnce}: a ship is there now. */
    private void give(Given g, LevelChunk c, boolean atOnce, List<Object> updates) throws Throwable {
        if (g.from != null && exact(g.from) && exact(c)) {
            // the same blocks: what changed in the real chunk since has gone to the engine block by block
            g.dropNext();
            g.from = c;
            return;
        }
        if (g.next != null && g.next.chunk != c) {
            g.dropNext();
        }
        if (g.next == null) {
            BuildPool pool = StandIns.pool();
            if (c instanceof StandInChunk s && !atOnce && pool != null) {
                findBlockTypes(c);
                g.next = new Sections(s, 0.0, pool.nextSeq());
                pool.submit(g.next);
                return;
            }
            // a real chunk can change, so it is done here, one in a tick where no ship is yet
            if (!atOnce && doneHere) {
                return;
            }
            doneHere = true;
            findBlockTypes(c);
            addSections(c, updates);
        } else if (g.next.done) {
            if (g.next.error != null) {
                throw g.next.error;
            }
            updates.addAll(g.next.updates);
            g.next = null;
        } else if (atOnce) {
            g.dropNext();
            addSections(c, updates);
        } else {
            return;
        }
        if (g.from == null) {
            chunksGiven++;
        } else {
            chunksRenewed++; // the real chunk instead of its preview, or a better preview
        }
        g.from = c;
    }

    /** A real chunk, or a stand-in made from the saved or unloaded one. */
    private static boolean exact(LevelChunk c) {
        return !(c instanceof StandInChunk s) || s.origin() == StandInContent.Origin.DISK;
    }

    /** Any thread; after {@link #findBlockTypes}. Every section of the chunk, also those without blocks, as Valkyrien Skies does it for a loaded one. */
    private void addSections(LevelChunk c, List<Object> updates) throws Throwable {
        int x = c.getPos().x;
        int z = c.getPos().z;
        LevelChunkSection[] sections = c.getSections();
        for (int i = 0; i < sections.length; i++) {
            int y = c.getSectionYFromSectionIndex(i);
            LevelChunkSection s = sections[i];
            if (s == null || s.hasOnlyAir()) {
                updates.add((Object) emptyUpdate.invokeExact(x, y, z, true));
                continue;
            }
            Object b = (Object) denseBuilder.invokeExact(x, y, z);
            BlockState last = null;
            Object type = null;
            for (int by = 0; by < 16; by++) {
                for (int bz = 0; bz < 16; bz++) {
                    for (int bx = 0; bx < 16; bx++) {
                        BlockState state = s.getBlockState(bx, by, bz);
                        if (state != last) {
                            last = state;
                            type = blockTypes.get(state);
                        }
                        addBlock.invokeExact(b, bx, by, bz, type);
                    }
                }
            }
            updates.add((Object) build.invokeExact(b));
        }
    }

    /** Looks up what the chunk's blocks are for the engine, here: Valkyrien Skies keeps them in a map for the server thread only. */
    private void findBlockTypes(LevelChunk c) {
        for (LevelChunkSection s : c.getSections()) {
            if (s != null && !s.hasOnlyAir()) {
                // goes through the palette; true only for the one that has every block state of the game
                if (s.getStates().maybeHas(state -> {
                    findBlockType(state);
                    return false;
                })) {
                    s.getStates().getAll(this::findBlockType);
                }
            }
        }
    }

    private void findBlockType(BlockState state) {
        if (!blockTypes.containsKey(state)) {
            try {
                Object pair = (Object) blockInfo.invokeExact(state);
                Object type = pair == null ? null : (Object) second.invokeExact(pair);
                blockTypes.put(state, type == null ? air : type);
            } catch (Throwable e) {
                throw failed(e);
            }
        }
    }

    @Override
    public boolean wantsTerrain(ServerLevel level, long key) {
        Terrain t = terrains.get(level);
        return t != null && t.wanted.contains(key);
    }

    @Override
    public void forgetLevel(ServerLevel level) {
        terrains.remove(level);
    }

    @Override
    public String statusLine() {
        int held = 0;
        int ships = 0;
        for (Terrain t : terrains.values()) {
            held += t.given.size();
            ships += t.ids.size();
        }
        return String.format("ships over stand-ins %d, chunks the ship physics has from here %d (given %d, given again with other contents %d, replaced by the real chunk %d, taken back %d; not there yet under a ship %d), took %.1f ms in all, at most %.1f ms in a tick%s",
                ships, held, chunksGiven, chunksRenewed, chunksReplaced, chunksTaken, missing, nanos / 1e6, maxNanos / 1e6, off ? ", OFF after an error" : "");
    }
}
