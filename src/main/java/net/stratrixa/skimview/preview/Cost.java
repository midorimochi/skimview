package net.stratrixa.skimview.preview;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.atomic.LongAdder;
import net.stratrixa.skimview.SkimView;
import net.stratrixa.skimview.standin.BuildPool;

/**
 * Developer diagnostics, off unless the game runs with {@code -Dskimview.cost=true}: where the time of the preview workers
 * goes. Each part counts the time it runs itself, without the parts inside it. Logs the totals every 5 s.
 */
public final class Cost {
    public static final boolean ON = Boolean.getBoolean("skimview.cost");

    public enum Part {
        LOOKUP, LAYOUT, HEIGHT, LAYOUT_LOCK, PLACE, PLACE_LOCK, ESTIMATE, ESTIMATE_GROUND, FILL, FILL_GROUND, TERRAIN_REST, CARVE, FEATURES, FEATURE_LOCK, MERGE, LIGHT,
        PACKET, WAIT, OTHER
    }

    /** Who: the workers for a flight, the structure thread, the workers for the warm-up. */
    private static final String[] WHO = {"flight", "finder", "warmup"};
    private static final int N = Part.values().length;
    private static final LongAdder[] WALL = new LongAdder[N * 3];
    private static final LongAdder[] CPU = new LongAdder[N * 3];
    private static final LongAdder[] COUNT = new LongAdder[N * 3];
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    static {
        for (int i = 0; i < N * 3; i++) {
            WALL[i] = new LongAdder();
            CPU[i] = new LongAdder();
            COUNT[i] = new LongAdder();
        }
        if (ON) {
            Thread t = new Thread(Cost::report, "skimview-cost");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY + 1);
            t.start();
        }
    }

    private static final class Now {
        volatile int part = Part.OTHER.ordinal();
        int who = Thread.currentThread() instanceof StructureFinder ? 1 : 0;
        long wall = System.nanoTime();
        long cpu = THREADS.getCurrentThreadCpuTime();
        boolean worker = Thread.currentThread().getName().startsWith("skimview-st");
    }

    private static final java.util.Map<Thread, Now> WORKERS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final ThreadLocal<Now> NOW = ThreadLocal.withInitial(() -> {
        Now n = new Now();
        if (n.worker) {
            WORKERS.put(Thread.currentThread(), n);
        }
        return n;
    });
    /** What a layout does, by the frames of a thread that was running in one (looked at every 5 ms). */
    private static final java.util.Map<String, Integer> STACKS = new java.util.HashMap<>();

    private static void sample() {
        WORKERS.forEach((t, n) -> {
            if (n.part != Part.LAYOUT.ordinal() || t.getState() != Thread.State.RUNNABLE) {
                return;
            }
            StackTraceElement[] st = t.getStackTrace();
            StringBuilder b = new StringBuilder();
            int k = 0;
            for (StackTraceElement e : st) {
                String c = e.getClassName();
                if (c.startsWith("java.") || c.startsWith("jdk.") || c.contains("$$Lambda") || c.startsWith("it.unimi") || c.startsWith("com.google")) {
                    continue;
                }
                if (k++ < 40) {
                    b.append(k == 1 ? "" : "<").append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(e.getMethodName());
                }
            }
            STACKS.merge(b.toString(), 1, Integer::sum);
        });
    }

    private Cost() {}

    private static void switchTo(Now n, int part) {
        long w = System.nanoTime();
        long c = THREADS.getCurrentThreadCpuTime();
        if (n.worker) {
            int i = n.who * N + n.part;
            WALL[i].add(w - n.wall);
            CPU[i].add(c - n.cpu);
        }
        n.wall = w;
        n.cpu = c;
        n.part = part;
    }

    private static final long[] FEEDER = new long[4];

    /** Server thread: one run of the feeder, and in it the time for the packets it sent. */
    public static void feeder(long all, long sending, long sends) {
        if (ON) {
            FEEDER[0]++;
            FEEDER[1] += all;
            FEEDER[2] += sending;
            FEEDER[3] += sends;
        }
    }

    /** @return what to give to {@link #end} */
    public static int start(Part part) {
        if (!ON) {
            return 0;
        }
        Now n = NOW.get();
        int before = n.part;
        switchTo(n, part.ordinal());
        if (n.worker) {
            COUNT[n.who * N + n.part].increment();
        }
        return before;
    }

    public static void end(int before) {
        if (ON) {
            switchTo(NOW.get(), before);
        }
    }

    /** A pool job begins on this thread. */
    public static void job(BuildPool.Job j) {
        if (!ON) {
            return;
        }
        Now n = NOW.get();
        n.wall = System.nanoTime();
        n.cpu = THREADS.getCurrentThreadCpuTime();
        n.part = Part.OTHER.ordinal();
        String c = j.getClass().getName();
        n.who = c.contains("Previews$") ? 2 : 0;
    }

    public static void jobEnd() {
        if (ON) {
            switchTo(NOW.get(), Part.OTHER.ordinal());
        }
    }

    private static void report() {
        while (true) {
            try {
                for (long end = System.nanoTime() + 2_000_000_000L; System.nanoTime() < end;) {
                    Thread.sleep(5);
                    sample();
                }
            } catch (InterruptedException e) {
                return;
            }
            STACKS.forEach((k, v) -> SkimView.LOGGER.info("COSTSTACK {} {}", v, k));
            STACKS.clear();
            StringBuilder b = new StringBuilder("COST built=").append(Previews.BUILT.get());
            for (int i = 0; i < N * 3; i++) {
                if (COUNT[i].sum() > 0 || WALL[i].sum() > 1_000_000) {
                    b.append(' ').append(WHO[i / N]).append('.').append(Part.values()[i % N]).append('=').append(COUNT[i].sum()).append('/')
                            .append(WALL[i].sum() / 1_000_000).append('/').append(CPU[i].sum() / 1_000_000);
                }
            }
            SkimView.LOGGER.info(b.toString());
            SkimView.LOGGER.info("COSTFEEDER runs {} ms {} of it sending {} ms for {} packets", FEEDER[0], FEEDER[1] / 1_000_000, FEEDER[2] / 1_000_000,
                    FEEDER[3]);
        }
    }
}
