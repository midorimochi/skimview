package net.stratrixa.skimview.standin;

import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem;
import dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager;
import dev.ryanhcode.sable.util.LevelAccelerator;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import org.joml.Vector3dc;

/** Everything that touches Sable classes. Only loaded when Sable is installed (checked with ModList by the caller). */
final class SableBridge {
    private static boolean reflected;
    /** PhysicsChunkTicketManager.physicsChunks, or null if it could not be found (the section swap is then off). */
    private static Field physicsChunksField;
    /** The LevelAccelerator fields of the pipeline class seen last. */
    private static Class<?> acceleratorOwner;
    private static Field[] acceleratorFields = new Field[0];

    private SableBridge() {}

    static boolean inPlot(ServerLevel level, int x, int z) {
        ServerSubLevelContainer c = SubLevelContainer.getContainer(level);
        return c != null && c.inBounds(x, z);
    }

    /**
     * Adds the chunks under every ship that overlaps a zone of this level: its box joined with the box moved one second
     * ahead, grown by one chunk.
     */
    static void addShipChunks(ServerLevel level, LongSet out) {
        ServerSubLevelContainer c = SubLevelContainer.getContainer(level);
        if (c == null) {
            return;
        }
        List<ServerSubLevel> all = c.getAllSubLevels();
        for (int i = 0; i < all.size(); i++) {
            ServerSubLevel s = all.get(i);
            if (s.isRemoved()) {
                continue;
            }
            BoundingBox3dc b = s.boundingBox();
            double minX = b.minX();
            double minZ = b.minZ();
            double maxX = b.maxX();
            double maxZ = b.maxZ();
            if (!StandIns.zoneIntersects(level, Mth.floor(minX) >> 4, Mth.floor(minZ) >> 4, Mth.floor(maxX) >> 4, Mth.floor(maxZ) >> 4)) {
                continue;
            }
            // movement in the last tick, as blocks per second
            Vector3dc now = s.logicalPose().position();
            Vector3dc last = s.lastPose().position();
            double dx = (now.x() - last.x()) * 20.0;
            double dz = (now.z() - last.z()) * 20.0;
            minX = Math.min(minX, minX + dx) - 16.0;
            maxX = Math.max(maxX, maxX + dx) + 16.0;
            minZ = Math.min(minZ, minZ + dz) - 16.0;
            maxZ = Math.max(maxZ, maxZ + dz) + 16.0;
            int x0 = Mth.floor(minX) >> 4;
            int x1 = Mth.floor(maxX) >> 4;
            int z0 = Mth.floor(minZ) >> 4;
            int z1 = Mth.floor(maxZ) >> 4;
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    out.add(ChunkPos.asLong(x, z));
                }
            }
        }
    }

    /**
     * The real chunks of {@code keys} have loaded. Sections that went into the physics engine from their stand-ins are
     * taken out, so that the next PhysicsChunkTicketManager.update (at the start of the next level tick, before the next
     * physics step) puts the real contents in. Also forgets the chunk the pipeline's LevelAccelerator remembers.
     *
     * @param neighboursToo keys whose stand-in was preview terrain: the sections of their 4 neighbours are taken out as
     *                      well, because the faces at the border were worked out against the preview
     * @return the number of sections taken out
     */
    @SuppressWarnings("unchecked")
    static int swapSections(ServerLevel level, LongList keys, LongSet neighboursToo) {
        SubLevelPhysicsSystem system = SubLevelPhysicsSystem.get(level);
        if (system == null) {
            return 0;
        }
        reflect();
        int n = 0;
        if (physicsChunksField != null) {
            Map<SectionPos, ?> chunks;
            try {
                chunks = (Map<SectionPos, ?>) physicsChunksField.get(system.getTicketManager());
            } catch (ReflectiveOperationException e) {
                StandIns.logOnce("reading Sable's physics sections failed", e);
                return 0;
            }
            ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
            for (int i = 0; i < keys.size(); i++) {
                long key = keys.getLong(i);
                int x = ChunkPos.getX(key);
                int z = ChunkPos.getZ(key);
                n += removeColumn(level, system, chunks, x, z);
                if (neighboursToo.contains(key)) {
                    for (int d = 0; d < 4; d++) {
                        int nx = x + (d == 0 ? 1 : d == 1 ? -1 : 0);
                        int nz = z + (d == 2 ? 1 : d == 3 ? -1 : 0);
                        // ship plots are not put back by PhysicsChunkTicketManager.update
                        if (container == null || !container.inBounds(nx, nz)) {
                            n += removeColumn(level, system, chunks, nx, nz);
                        }
                    }
                }
            }
        }
        clearAccelerator(system);
        return n;
    }

    private static int removeColumn(ServerLevel level, SubLevelPhysicsSystem system, Map<SectionPos, ?> chunks, int x, int z) {
        int n = 0;
        for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
            if (chunks.remove(SectionPos.of(x, y, z)) != null) {
                system.getPipeline().handleChunkSectionRemoval(x, y, z);
                n++;
            }
        }
        return n;
    }

    /** The pipeline keeps the chunk it read last in a LevelAccelerator; it may be a stand-in. */
    private static void clearAccelerator(SubLevelPhysicsSystem system) {
        Object pipeline = system.getPipeline();
        if (pipeline.getClass() != acceleratorOwner) {
            acceleratorOwner = pipeline.getClass();
            List<Field> found = new java.util.ArrayList<>();
            for (Class<?> c = pipeline.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (LevelAccelerator.class.isAssignableFrom(f.getType())) {
                        try {
                            f.setAccessible(true);
                            found.add(f);
                        } catch (Throwable t) {
                            StandIns.logOnce("Sable's LevelAccelerator cannot be reached", t);
                        }
                    }
                }
            }
            acceleratorFields = found.toArray(new Field[0]);
        }
        for (Field f : acceleratorFields) {
            try {
                if (f.get(pipeline) instanceof LevelAccelerator a) {
                    a.clearCache();
                }
            } catch (Throwable t) {
                StandIns.logOnce("clearing Sable's LevelAccelerator failed", t);
            }
        }
    }

    /** Looks up the private field once (server start). */
    static void init() {
        reflect();
    }

    private static void reflect() {
        if (reflected) {
            return;
        }
        reflected = true;
        try {
            Field f = PhysicsChunkTicketManager.class.getDeclaredField("physicsChunks");
            f.setAccessible(true);
            if (!Map.class.isAssignableFrom(f.getType())) {
                throw new NoSuchFieldException("physicsChunks is not a Map");
            }
            physicsChunksField = f;
        } catch (Throwable t) {
            physicsChunksField = null;
            StandIns.logOnce("Sable's PhysicsChunkTicketManager.physicsChunks is not there; the physics section swap is off", t);
        }
    }
}
