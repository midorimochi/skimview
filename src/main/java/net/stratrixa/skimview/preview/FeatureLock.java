package net.stratrixa.skimview.preview;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.annotation.Nullable;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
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
 * a lock of their own, as laying out a big one takes long: features never wait for that. Modded carvers have one as well
 * (mixin ConfiguredWorldCarverMixin).
 */
public final class FeatureLock {
    static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();
    /** For structures. Taken before {@link #LOCK} where both are needed. */
    static final ReentrantReadWriteLock STRUCTURE_LOCK = new ReentrantReadWriteLock();
    /** For carvers. */
    static final ReentrantReadWriteLock CARVER_LOCK = new ReentrantReadWriteLock();
    /** True once a dimension places features in previews; until then real generation does not lock. */
    private static volatile boolean used;
    /** The same for structures. */
    private static volatile boolean usedByStructures;
    /** The same for carvers. */
    private static volatile boolean usedByCarvers;
    /** Depth of features being placed for a preview on this thread. */
    private static final ThreadLocal<int[]> IN_PREVIEW = ThreadLocal.withInitial(() -> new int[1]);
    private static final String STRUCTURES = "net.minecraft.world.level.levelgen.structure.structures.";
    private static final ClassValue<Boolean> VANILLA = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            String n = type.getName();
            // Lithostitched's jigsaw structures (villages of many packs) keep everything they change in the layout itself
            if (n.startsWith("dev.worldgen.lithostitched.")) {
                return true;
            }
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

    static void useForCarvers() {
        usedByCarvers = true;
    }

    static boolean isVanilla(Feature<?> feature) {
        return isVanilla(feature.getClass());
    }

    /** Vanilla's (or known to be as careful), and safe to run in two places at once. */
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

    /** What real generation holds while this carver runs. A preview has the write lock already. */
    @Nullable
    public static Lock lockFor(WorldCarver<?> carver) {
        return !usedByCarvers || IN_PREVIEW.get()[0] != 0 || isVanilla(carver.getClass()) ? null : CARVER_LOCK.readLock();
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

    /** Threads of real generation that wait for a preview to finish with a structure. */
    private static final AtomicInteger REAL_WAITING = new AtomicInteger();

    /**
     * Takes the lock of real generation for a structure. A preview that is laying one out (a big one takes seconds on a
     * busy PC, and the server thread may wait for this chunk) gives up and starts again later, see {@link LayoutHeight}.
     */
    public static Lock lockStructures() {
        Lock lock = STRUCTURE_LOCK.readLock();
        if (!lock.tryLock()) {
            REAL_WAITING.incrementAndGet();
            try {
                lock.lock();
            } finally {
                REAL_WAITING.decrementAndGet();
            }
        }
        return lock;
    }

    /**
     * For a preview: no one else lays out or places a structure of this kind. At normal thread priority, as real generation
     * may come to wait for it: a worker of low priority hardly gets the CPU on a busy PC. It stays there for the rest of its
     * job (the pool sets the priority of each).
     */
    static void lockStructuresAlone() {
        Thread t = Thread.currentThread();
        if (t.getPriority() < Thread.NORM_PRIORITY) {
            t.setPriority(Thread.NORM_PRIORITY);
        }
        int c = Cost.start(Cost.Part.LAYOUT_LOCK);
        STRUCTURE_LOCK.writeLock().lock();
        Cost.end(c);
    }

    /** The same for a chunk that need not have its structures now: false if it would have to wait for more than a moment. */
    static boolean tryLockStructuresAlone() {
        int c = Cost.start(Cost.Part.LAYOUT_LOCK);
        try {
            return STRUCTURE_LOCK.writeLock().tryLock(2, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            Cost.end(c);
        }
    }

    static void unlockStructuresAlone() {
        STRUCTURE_LOCK.writeLock().unlock();
    }

    /** Thrown through the layout of a structure for a preview when real generation needs the lock. */
    static final class MakeWay extends RuntimeException {
        MakeWay() {
            super("real generation waits", null, false, false);
        }
    }

    /** The height of the level for laying out a structure: asked for again and again on the way. */
    static final class LayoutHeight implements LevelHeightAccessor {
        private final LevelHeightAccessor height;
        /** The layout was told to stop. A mod may have caught that or put it into an exception of its own. */
        boolean gaveUp;
        /** The world stops. */
        private final java.util.function.BooleanSupplier ending;

        LayoutHeight(LevelHeightAccessor height, java.util.function.BooleanSupplier ending) {
            this.height = height;
            this.ending = ending;
        }

        private void look() {
            if (REAL_WAITING.get() > 0 && STRUCTURE_LOCK.isWriteLockedByCurrentThread() || ending.getAsBoolean()) {
                gaveUp = true;
                throw new MakeWay();
            }
        }

        @Override
        public int getHeight() {
            look();
            return height.getHeight();
        }

        @Override
        public int getMinBuildHeight() {
            look();
            return height.getMinBuildHeight();
        }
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
