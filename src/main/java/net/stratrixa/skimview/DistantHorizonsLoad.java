package net.stratrixa.skimview;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.stratrixa.skimview.standin.BuildPool;
import net.stratrixa.skimview.standin.StandIns;

/**
 * Next to Distant Horizons, and Turbo for Distant Horizons: they make their far terrain on most of the CPU, and the threads of
 * Distant Horizons have a higher priority than those that make preview terrain in singleplayer. While a player flies fast and
 * terrain next to that player is still to be made, their worker threads get the lowest priority (they go on with what is left of
 * the CPU; Linux ignores it), and Turbo makes one tile at a time. Afterwards every thread gets back the priority it had.
 */
public final class DistantHorizonsLoad {
    /** Ticks after the last waiting preview: the queue is empty for a moment again and again. */
    private static final int STAY = 10;
    /** Ticks between two looks for threads that have been started since. */
    private static final int LOOK = 10;

    private static volatile boolean busy;
    private static int ticksLeft;
    private static int lookIn;
    /** Ticks in which they were held back, for status. */
    private static long held;
    /** The threads that were lowered, and the priority they had. Server thread. */
    private static final Map<Thread, Integer> LOWERED = new WeakHashMap<>();

    private DistantHorizonsLoad() {}

    /** Called by Turbo's own threads for each tile (TurboLoadMixin). */
    public static int limit(int tiles) {
        return busy ? Math.min(tiles, 1) : tiles;
    }

    /** Server thread, at the end of each tick. Only called if Distant Horizons is installed. */
    static void tick() {
        BuildPool pool = StandIns.pool();
        if (StandIns.ACTIVE && pool != null && pool.queued() > 0 && Config.DH_WAITS.get()) {
            ticksLeft = STAY;
        } else if (ticksLeft > 0) {
            ticksLeft--;
        }
        if (ticksLeft == 0) {
            if (busy) {
                restore();
            }
            return;
        }
        busy = true;
        held++;
        if (--lookIn <= 0) {
            lookIn = LOOK;
            lower();
        }
    }

    private static void lower() {
        ThreadGroup group = Thread.currentThread().getThreadGroup();
        while (group.getParent() != null) {
            group = group.getParent();
        }
        Thread[] all = new Thread[group.activeCount() * 2 + 16];
        int n = group.enumerate(all, true);
        for (int i = 0; i < n; i++) {
            Thread t = all[i];
            int priority = t.getPriority();
            if (priority > Thread.MIN_PRIORITY && worker(t.getName())) {
                LOWERED.put(t, priority);
                t.setPriority(Thread.MIN_PRIORITY);
            }
        }
    }

    /** The names their thread pools give. */
    private static boolean worker(String name) {
        return name.startsWith("DH-") && name.contains(" Thread[") || name.startsWith("DH Turbo Worker-");
    }

    private static void restore() {
        busy = false;
        lookIn = 0;
        LOWERED.forEach((t, priority) -> {
            // another value: they have set it themselves since
            if (t.getPriority() == Thread.MIN_PRIORITY) {
                t.setPriority(priority);
            }
        });
        LOWERED.clear();
    }

    static void addStatus(List<String> lines) {
        if (held > 0) {
            lines.add("Distant Horizons: held back for " + held / 20 + " s so far" + (busy ? ", now too (" + LOWERED.size() + " threads)" : ""));
        }
    }

    static void reset() {
        ticksLeft = 0;
        held = 0;
        restore();
    }
}
