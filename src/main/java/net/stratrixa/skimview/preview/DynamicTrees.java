package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.stratrixa.skimview.SkimView;

/**
 * Dynamic Trees lays out the trees of a chunk so that they keep their distance from those of the chunks that were there first,
 * and remembers the layout per chunk until the chunk is unloaded. A preview uses the same memory: real generation then finds the
 * layout of the preview and puts the trees where they were seen. But chunks that are only ever seen as previews are never
 * unloaded, so the oldest of these are forgotten here. If the mod is not as expected, they stay until the world is closed.
 */
public final class DynamicTrees {
    /** The random numbers of the feature, or null if it is not of this mod. */
    private static final ClassValue<Optional<RandomSource>> RANDOM = new ClassValue<>() {
        @Override
        protected Optional<RandomSource> computeValue(Class<?> type) {
            Class<?> c = treeFeature(type);
            if (c == null) {
                return Optional.empty();
            }
            try {
                Field f = c.getDeclaredField("RANDOM");
                f.setAccessible(true);
                return Optional.of((RandomSource) f.get(null));
            } catch (ReflectiveOperationException | RuntimeException e) {
                SkimView.LOGGER.info("skimview: trees of Dynamic Trees in previews may be of another kind than the real ones ({})", e.toString());
                return Optional.empty();
            }
        }
    };
    /** Some 130 bytes each. */
    private static final int KEPT = 32768;

    private final ServerLevel level;
    private final Object provider;
    private final Object context;
    private final Method unload;
    private final LongLinkedOpenHashSet seen = new LongLinkedOpenHashSet();
    private boolean failed;

    private DynamicTrees(ServerLevel level, Object provider, Object context, Method unload) {
        this.level = level;
        this.provider = provider;
        this.context = context;
        this.unload = unload;
    }

    @Nullable
    private static Class<?> treeFeature(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getSimpleName().equals("DynamicTreeFeature")) {
                return c;
            }
        }
        return null;
    }

    static boolean is(Feature<?> feature) {
        return treeFeature(feature.getClass()) != null;
    }

    /**
     * Dynamic Trees draws the kind of each tree from one stream of random numbers for the whole game, so that it depends on all
     * trees before it. Here the stream starts anew at each place, in real generation as in previews: the tree that was seen is
     * the one that comes. Under the lock of the feature.
     */
    public static void startAnew(Feature<?> feature, long seed, BlockPos pos) {
        RandomSource random = RANDOM.get(feature.getClass()).orElse(null);
        if (random != null) {
            random.setSeed(HashCommon.mix(seed ^ HashCommon.mix(pos.asLong())));
        }
    }

    /** null if the mod is not as expected. */
    @Nullable
    static DynamicTrees create(ServerLevel level, Feature<?> feature) {
        try {
            Class<?> c = treeFeature(feature.getClass());
            Object provider = c.getField("DISC_PROVIDER").get(null);
            for (Method m : provider.getClass().getMethods()) {
                if (m.getName().equals("unloadChunkPoissonData") && m.getParameterCount() == 2) {
                    Object context = m.getParameterTypes()[0].getConstructor(ResourceKey.class, Long.class, LevelAccessor.class, Level.class)
                            .newInstance(level.dimension(), level.getSeed(), level, level);
                    return new DynamicTrees(level, provider, context, m);
                }
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            SkimView.LOGGER.info("skimview: the layouts of Dynamic Trees for previews are kept until the world is closed ({})", e.toString());
        }
        return null;
    }

    /** A preview has used the layout of this chunk. Any thread. */
    void used(ChunkPos pos) {
        synchronized (seen) {
            seen.addAndMoveToLast(pos.toLong());
            while (seen.size() > KEPT && !failed) {
                long old = seen.removeFirstLong();
                // one that the game has is unloaded by the mod itself
                if (level.getChunkSource().chunkMap.visibleChunkMap.get(old) == null) {
                    forget(old);
                }
            }
        }
    }

    /**
     * A saved chunk comes from disk, and with it the layout of its trees. The previews next to it were laid out without it, so
     * real generation must not take theirs, or trees would stand too close on both sides of the border. Any thread.
     */
    void neighbourRead(ChunkPos pos) {
        synchronized (seen) {
            for (int n = 0; n < 9 && !failed; n++) {
                long key = ChunkPos.asLong(pos.x + n % 3 - 1, pos.z + n / 3 - 1);
                if (n != 4 && seen.contains(key) && !hasTrees(key)) {
                    seen.remove(key);
                    forget(key);
                }
            }
        }
    }

    /** Real generation has used the layout already. */
    private boolean hasTrees(long key) {
        ChunkHolder h = level.getChunkSource().chunkMap.visibleChunkMap.get(key);
        ChunkAccess c = h == null ? null : h.getLatestChunk();
        return c != null && c.getPersistedStatus().isOrAfter(ChunkStatus.FEATURES);
    }

    private void forget(long key) {
        try {
            unload.invoke(provider, context, new ChunkPos(key));
        } catch (ReflectiveOperationException e) {
            failed = true;
            SkimView.LOGGER.warn("skimview: forgetting layouts of Dynamic Trees failed", e);
        }
    }
}
