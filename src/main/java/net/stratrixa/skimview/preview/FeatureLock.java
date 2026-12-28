package net.stratrixa.skimview.preview;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.annotation.Nullable;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * Keeps previews and real generation apart where it matters. Vanilla runs the features of a dimension one at a time, so
 * a mod's feature may keep state in fields; vanilla's own features do not. A preview therefore runs features that are
 * not vanilla's alone (write lock), and real generation takes the read lock for them (mixin ConfiguredFeatureMixin):
 * real generation never waits for itself, only for the one modded feature a preview is placing at that moment. The same
 * goes for modded structures (mixins StructureMixin and StructureStartMixin), and for the few vanilla ones that do keep
 * state in static fields: strongholds and fortresses (piece weights) and jungle temples (the choice of stones). They have
 * a lock of their own, as laying out a big one takes long: features never wait for that.
 */
public final class FeatureLock {
    static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();
    /** For structures. Taken before {@link #LOCK} where both are needed. */
    static final ReentrantReadWriteLock STRUCTURE_LOCK = new ReentrantReadWriteLock();
    /** True once a dimension places features in previews; until then real generation does not lock. */
    private static volatile boolean used;
    /** The same for structures. */
    private static volatile boolean usedByStructures;
    /** Depth of features being placed for a preview on this thread. */
    private static final ThreadLocal<int[]> IN_PREVIEW = ThreadLocal.withInitial(() -> new int[1]);
    private static final String STRUCTURES = "net.minecraft.world.level.levelgen.structure.structures.";
    private static final ClassValue<Boolean> VANILLA = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            String n = type.getName();
            return n.startsWith("net.minecraft.") && !n.startsWith(STRUCTURES + "Stronghold") && !n.startsWith(STRUCTURES + "NetherFortress")
                    && !n.startsWith(STRUCTURES + "JungleTemplePiece");
        }
    };

    private FeatureLock() {}

    static void use() {
        used = true;
    }

    static void useForStructures() {
        usedByStructures = true;
    }

    static boolean isVanilla(Feature<?> feature) {
        return isVanilla(feature.getClass());
    }

    /** Vanilla's, and safe to run in two places at once. */
    static boolean isVanilla(Class<?> type) {
        return VANILLA.get(type);
    }

    /** What to hold while this feature is placed: the read lock for real generation, else (part of a structure) the write lock. */
    @Nullable
    public static Lock lockFor(Feature<?> feature) {
        if (!used || isVanilla(feature)) {
            return null;
        }
        return IN_PREVIEW.get()[0] == 0 ? LOCK.readLock() : LOCK.writeLock();
    }

    /** Real generation is about to lay out this structure. */
    public static boolean needsReadLock(Structure structure) {
        return usedByStructures && !isVanilla(structure.getClass()) && IN_PREVIEW.get()[0] == 0;
    }

    /** Real generation is about to place this structure: also locks for a mod's pieces in a vanilla structure type. */
    public static boolean needsReadLock(StructureStart start) {
        if (!usedByStructures || IN_PREVIEW.get()[0] != 0) {
            return false;
        }
        return !isVanilla(start.getStructure().getClass()) || moddedPieces(start);
    }

    static boolean moddedPieces(StructureStart start) {
        for (StructurePiece p : start.getPieces()) {
            if (!isVanilla(p.getClass()) || p instanceof PoolElementStructurePiece pe && !isVanilla(pe.getElement().getClass())) {
                return true;
            }
        }
        return false;
    }

    /** True on a thread that is placing something into a preview. */
    public static boolean inPreview() {
        return IN_PREVIEW.get()[0] != 0;
    }

    public static Lock structureReadLock() {
        return STRUCTURE_LOCK.readLock();
    }

    static void enter() {
        IN_PREVIEW.get()[0]++;
    }

    static void exit() {
        IN_PREVIEW.get()[0]--;
    }

    /** A feature running for a preview asked the server for a real chunk: refuse, or it would load or generate it. */
    public static void refuseRealChunks(int x, int z) {
        if (IN_PREVIEW.get()[0] != 0) {
            throw new UnsupportedOperationException("a preview may not load chunk " + x + ", " + z);
        }
    }
}
