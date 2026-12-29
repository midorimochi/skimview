package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.Tuning;
import net.stratrixa.skimview.standin.BuildPool;
import net.stratrixa.skimview.standin.ThreadNice;

/**
 * One thread per dimension that lays out the structures of {@link PreviewStructures}, always the one nearest to where a
 * player will be next. No preview waits for it: the ground is shown first, and a chunk is shown again when a structure
 * turns out to stand there.
 *
 * <p>Around a flying player only the parts of the view are looked at whose chunks have been asked for (or lie next to such
 * a part); around the others the whole view, so that most of it is known before they take off.
 */
final class StructureFinder extends Thread {
    /** Chunks per side of a region: the start chunks are looked through region by region. */
    private static final int SHIFT = 3;
    /** Structures that start this many chunks outside the view are looked for. Those further out are found when they come nearer. */
    private static final int MARGIN = 5;
    /** Regions remembered, about 1000 chunks across; beyond it those far from every player are dropped. */
    private static final int REGIONS = 1 << 14;
    /** New regions looked through before the nearest start so far is made. */
    private static final int BITE = 24;
    private static final long IDLE_NANOS = 500_000_000L;
    /** A player that has come into the world this long ago may be looked around. In real time: a busy server ticks slowly. */
    private static final long SETTLED_NANOS = 15_000_000_000L;

    /** Where a player looks: the view around (x, z) in chunks, and the point (fx, fz) it is heading for. */
    private record Focus(int x, int z, double fx, double fz, int view, boolean flying) {}

    /** The start chunks of a region that are not made yet, and those that hold something. Only this thread. */
    private static final class Region {
        final List<PreviewStructures.Slot> open = new ArrayList<>();
        final List<PreviewStructures.Slot> found = new ArrayList<>();
    }

    private final PreviewStructures structures;
    private final Map<UUID, Focus> foci = new ConcurrentHashMap<>();
    /** When each player was seen first. */
    private final Map<UUID, Long> since = new ConcurrentHashMap<>();
    /** Regions in which a chunk was asked for. */
    private final Map<Long, Boolean> asked = new ConcurrentHashMap<>();
    /** Chunks whose structures could not be placed because real generation held the lock, and when to try again. */
    private final Map<Long, Long> again = new ConcurrentHashMap<>();
    private final Long2ObjectOpenHashMap<Region> regions = new Long2ObjectOpenHashMap<>();
    private volatile boolean stop;
    private volatile boolean news;

    StructureFinder(PreviewStructures structures, String dimension) {
        super("skimview-structures-" + dimension);
        this.structures = structures;
        setDaemon(true);
        setPriority(Tuning.workerPriority(BuildPool.CLASS_VISUAL));
    }

    // ---------------------------------------------------------------- server thread

    /** The view of a player, every few ticks. */
    void look(UUID player, int x, int z, double fx, double fz, int view, boolean flying) {
        if (System.nanoTime() - since.computeIfAbsent(player, k -> System.nanoTime()) < SETTLED_NANOS && !flying) {
            return;
        }
        Focus now = new Focus(x, z, fx, fz, view, flying);
        if (!now.equals(foci.put(player, now))) {
            wake();
        }
    }

    void forget(UUID player) {
        foci.remove(player);
        since.remove(player);
    }

    /** A chunk was asked for by a flying player. */
    void asked(int cx, int cz) {
        if (asked.putIfAbsent(region(cx, cz), Boolean.TRUE) == null) {
            wake();
        }
    }

    /** The chunk gets its structures later (any thread). */
    void later(long chunk) {
        again.put(chunk, System.nanoTime() + IDLE_NANOS);
    }

    private void wake() {
        news = true;
        LockSupport.unpark(this);
    }

    /** Ends the thread; a layout that is going on is given up at its next question for the height of the world. */
    void end() {
        stop = true;
        LockSupport.unpark(this);
        if (!isAlive()) {
            return;
        }
        try {
            join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (isAlive()) {
            net.stratrixa.skimview.SkimView.LOGGER.warn("skimview: the structure thread is still busy after the world stopped");
        }
    }

    PreviewStructures structures() {
        return structures;
    }

    boolean ending() {
        return stop;
    }

    // ---------------------------------------------------------------- this thread

    @Override
    public void run() {
        ThreadNice.lowerThisThread(Config.WORKER_NICE.get());
        while (!stop) {
            try {
                news = false;
                placeAgain();
                PreviewStructures.Slot next = next();
                if (next != null) {
                    structures.make(next);
                } else if (!news && !stop) {
                    LockSupport.parkNanos(this, IDLE_NANOS);
                }
            } catch (Throwable t) {
                Previews.logOnce("looking for structures failed", t);
                LockSupport.parkNanos(this, IDLE_NANOS);
            }
            // a layout under the lock runs at normal priority (FeatureLock.lockStructuresAlone)
            int prio = Tuning.workerPriority(BuildPool.CLASS_VISUAL);
            if (getPriority() != prio) {
                setPriority(prio);
            }
        }
    }

    private void placeAgain() {
        if (again.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        for (Iterator<Map.Entry<Long, Long>> it = again.entrySet().iterator(); it.hasNext();) {
            Map.Entry<Long, Long> e = it.next();
            if (now - e.getValue() >= 0) {
                it.remove();
                structures.showAgain(new long[] {e.getKey()});
            }
        }
    }

    private static long region(int cx, int cz) {
        return ChunkPos.asLong(cx >> SHIFT, cz >> SHIFT);
    }

    /** The start chunk to look at next: the one nearest to where a player is heading. Null if all that matter are done. */
    private PreviewStructures.Slot next() {
        PreviewStructures.Slot best = null;
        double nearest = Double.MAX_VALUE;
        int fresh = 0;
        for (Focus f : foci.values()) {
            int reach = f.view + MARGIN;
            for (int rx = f.x - reach >> SHIFT; rx <= f.x + reach >> SHIFT; rx++) {
                for (int rz = f.z - reach >> SHIFT; rz <= f.z + reach >> SHIFT; rz++) {
                    if (f.flying && !wanted(rx, rz)) {
                        continue;
                    }
                    long key = ChunkPos.asLong(rx, rz);
                    Region r = regions.get(key);
                    if (r == null) {
                        if (fresh >= BITE && best != null) {
                            continue;
                        }
                        fresh++;
                        r = scan(rx, rz);
                        regions.put(key, r);
                    }
                    for (int i = r.open.size() - 1; i >= 0; i--) {
                        PreviewStructures.Slot s = r.open.get(i);
                        if (s.isDone()) {
                            r.open.remove(i);
                            if (!s.join().isEmpty()) {
                                r.found.add(s);
                            }
                            continue;
                        }
                        double dx = s.pos.x - f.fx;
                        double dz = s.pos.z - f.fz;
                        double d = dx * dx + dz * dz;
                        if (d < nearest && Math.abs(s.pos.x - f.x) <= reach && Math.abs(s.pos.z - f.z) <= reach && !s.busy()) {
                            nearest = d;
                            best = s;
                        }
                    }
                }
            }
        }
        if (regions.size() > REGIONS || asked.size() > REGIONS) {
            dropFar();
        }
        return best;
    }

    /** A chunk of the region or of one next to it was asked for. */
    private boolean wanted(int rx, int rz) {
        for (int x = rx - 1; x <= rx + 1; x++) {
            for (int z = rz - 1; z <= rz + 1; z++) {
                if (asked.containsKey(ChunkPos.asLong(x, z))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Region scan(int rx, int rz) {
        Region r = new Region();
        for (int cx = rx << SHIFT; cx < rx + 1 << SHIFT; cx++) {
            for (int cz = rz << SHIFT; cz < rz + 1 << SHIFT; cz++) {
                PreviewStructures.Slot s = structures.slot(cx, cz);
                if (s != null) {
                    r.open.add(s);
                }
            }
        }
        return r;
    }

    /** Forgets what lies far from every player. */
    private void dropFar() {
        regions.long2ObjectEntrySet().removeIf(e -> {
            if (nearAnyone(e.getLongKey())) {
                return false;
            }
            e.getValue().open.forEach(structures::drop);
            e.getValue().found.forEach(structures::drop);
            return true;
        });
        asked.keySet().removeIf(k -> !nearAnyone(k));
    }

    private boolean nearAnyone(long region) {
        int x = ChunkPos.getX(region) << SHIFT;
        int z = ChunkPos.getZ(region) << SHIFT;
        for (Focus f : foci.values()) {
            if (Math.max(Math.abs(x - f.x), Math.abs(z - f.z)) <= f.view + 64) {
                return true;
            }
        }
        return false;
    }
}
