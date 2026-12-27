package net.stratrixa.skimview.preview;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.minecraft.world.level.levelgen.feature.Feature;

/**
 * Keeps previews and real generation apart where it matters. Vanilla runs the features of a dimension one at a time, so
 * a mod's feature may keep state in fields; vanilla's own features do not. A preview therefore runs features that are
 * not vanilla's alone (write lock), and real generation takes the read lock for them (mixin ConfiguredFeatureMixin):
 * real generation never waits for itself, only for the one modded feature a preview is placing at that moment.
 */
public final class FeatureLock {
    static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();
    /** True once a dimension places features in previews; until then real generation does not lock. */
    private static volatile boolean used;
    /** Depth of features being placed for a preview on this thread. */
    private static final ThreadLocal<int[]> IN_PREVIEW = ThreadLocal.withInitial(() -> new int[1]);
    private static final ClassValue<Boolean> VANILLA = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getName().startsWith("net.minecraft.");
        }
    };

    private FeatureLock() {}

    static void use() {
        used = true;
    }

    static boolean isVanilla(Feature<?> feature) {
        return VANILLA.get(feature.getClass());
    }

    /** Real generation is about to place this feature: must it hold the read lock? */
    public static boolean needsReadLock(Feature<?> feature) {
        return used && !isVanilla(feature) && IN_PREVIEW.get()[0] == 0;
    }

    public static ReentrantReadWriteLock.ReadLock readLock() {
        return LOCK.readLock();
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
