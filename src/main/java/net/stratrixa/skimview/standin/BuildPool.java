package net.stratrixa.skimview.standin;

import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.stratrixa.skimview.preview.Cost;

/**
 * Worker threads with one priority queue: lower class first (the ground around a fast player, then stand-in contents
 * ahead, then anything visual), then lower score (nearer), then older. Only {@link Job}s are queued.
 *
 * <p>A job's place in the queue is fixed when it is queued. When a waiting job becomes more urgent (the player came
 * closer), {@link #promote} queues a small stand-in for it at the new place; whichever of the two a worker takes first
 * runs the job, the other then does nothing.
 */
public final class BuildPool {
    /**
     * Stand-in contents the server thread is about to need: the chunks of an active player and its ship, and the ones
     * just next to them along the path (StandIns.isCritical). Always first.
     */
    public static final int CLASS_CRITICAL = 0;
    /**
     * The ground under a fast player: preview builds and stand-in contents of the chunks next to it and just ahead, and
     * the encoding of packets whose preview is already built.
     */
    public static final int CLASS_NEAR = 1;
    /** Contents prepared ahead of time for the stand-ins around active players. */
    public static final int CLASS_STAND_IN = 2;
    /** Preview terrain for chunk packets, nearest to the focus point first. */
    public static final int CLASS_VISUAL = 3;
    /** Commands that measure (previewtest). Behind everything else. */
    public static final int CLASS_TEST = 4;
    public static final int CLASSES = 5;

    private final ThreadPoolExecutor executor;
    private final java.util.List<Thread> made = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicLong seq = new AtomicLong();

    BuildPool(int threads, int nice) {
        AtomicInteger n = new AtomicInteger();
        // Normal priority: below it (where the OS honours Java priorities, e.g. Windows) the JIT compiler and vanilla's
        // worldgen threads starved the pool at the start of a flight, and the server thread waited for stand-ins.
        // On Linux Java priorities do nothing; there the nice value is raised by workerNice.
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>(), r -> {
            Thread t = new Thread(() -> {
                ThreadNice.lowerThisThread(nice);
                r.run();
            }, "skimview-standin-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            made.add(t);
            return t;
        }) {
            @Override
            protected void beforeExecute(Thread t, Runnable r) {
                Job j = r instanceof Promotion p ? p.target : (Job) r;
                j.runner = t;
                int prio = net.stratrixa.skimview.Tuning.workerPriority(j.wantCls);
                if (t.getPriority() != prio) {
                    t.setPriority(prio);
                }
            }
        };
    }

    /** Developer diagnostics (previewtest with -Dskimview.cost=true): another number of threads for the jobs that follow. */
    public void resize(int threads) {
        if (threads > executor.getMaximumPoolSize()) {
            executor.setMaximumPoolSize(threads);
            executor.setCorePoolSize(threads);
        } else {
            executor.setCorePoolSize(threads);
            executor.setMaximumPoolSize(threads);
        }
        executor.prestartAllCoreThreads();
    }

    public long nextSeq() {
        return seq.incrementAndGet();
    }

    /** Queues a job. If it was promoted before it got here (it waited for a disk read), it is queued at that place too. */
    public void submit(Job job) {
        job.submitted = true;
        executor.execute(job);
        int c = job.wantCls;
        double s = job.wantScore;
        if (job.better(c, s, job.cls, job.score) && job.isWaiting()) {
            executor.execute(new Promotion(job, c, s, nextSeq()));
        }
    }

    /**
     * Makes a job that is still waiting run at least as early as class {@code cls} with {@code score}. Does nothing if
     * it already has that place or a better one, or if it started, finished or was cancelled. Any thread.
     */
    public void promote(Job job, int cls, double score) {
        if (!job.isWaiting()) {
            return;
        }
        synchronized (job) {
            if (!job.better(cls, score, job.wantCls, job.wantScore)) {
                return;
            }
            job.wantCls = cls;
            job.wantScore = score;
        }
        if (job.submitted) {
            try {
                executor.execute(new Promotion(job, cls, score, nextSeq()));
                purge();
            } catch (Throwable t) {
                // stopping: the job itself is cancelled or refused through its own entry
            }
        }
    }

    /** Queue length at which dead entries are looked for next. */
    private final AtomicInteger purgeAt = new AtomicInteger(4096);

    /**
     * When the workers cannot keep up, the same waiting jobs are promoted again every few ticks and each time leave their
     * earlier entry behind. Those entries, and the ones of jobs that ended, are taken out now and then.
     */
    private void purge() {
        int at = purgeAt.get();
        if (executor.getQueue().size() < at || !purgeAt.compareAndSet(at, Integer.MAX_VALUE)) {
            return;
        }
        executor.getQueue().removeIf(q -> q instanceof Promotion p
                && (!p.target.isWaiting() || p.better(p.target.wantCls, p.target.wantScore, p.cls, p.score)));
        purgeAt.set(Math.max(4096, 2 * executor.getQueue().size()));
    }

    public int queued() {
        return executor.getQueue().size();
    }

    /** Waiting jobs per class (each job counted once, at the best place it has). A snapshot, for status and diagnostics. */
    public int[] queuedByClass() {
        int[] n = new int[CLASSES];
        java.util.IdentityHashMap<Job, Boolean> seen = new java.util.IdentityHashMap<>();
        for (Runnable r : executor.getQueue()) {
            Job j = r instanceof Promotion p ? p.target : r instanceof Job jj ? jj : null;
            if (j != null && j.isWaiting() && seen.put(j, Boolean.TRUE) == null) {
                n[Math.max(0, Math.min(CLASSES - 1, j.wantCls))]++;
            }
        }
        return n;
    }

    void shutdown() {
        // one may be at low priority in the middle of a build
        made.forEach(t -> t.setPriority(Thread.NORM_PRIORITY));
        shutdown(executor);
    }

    /**
     * Drops what is queued and waits for what is running. Never interrupts: a thread interrupted while it reads a
     * structure from a mod jar closes that jar's channel for the whole game, and in singleplayer the game goes on.
     */
    public static void shutdown(ThreadPoolExecutor executor) {
        executor.getQueue().clear();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                net.stratrixa.skimview.SkimView.LOGGER.warn("skimview: a worker thread is still busy after the world stopped");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs its target if no worker has taken the target yet. */
    private static final class Promotion extends Job {
        final Job target;

        Promotion(Job target, int cls, double score, long seq) {
            super(cls, score, seq);
            this.target = target;
        }

        @Override
        protected void compute() {
            if (target.claim()) {
                Cost.job(target);
                target.compute();
                Cost.jobEnd();
            }
        }

        @Override
        protected void onCancelled() {}
    }

    /** A unit of work that either a worker or the server thread runs, whichever claims it first. */
    public abstract static class Job implements Runnable, Comparable<Job> {
        final int cls;
        final double score;
        final long seq;
        private final AtomicInteger state = new AtomicInteger(); // 0 = waiting, 1 = claimed, 2 = cancelled
        /** The best place asked for so far (starts as the job's own). Written under the job's lock. */
        volatile int wantCls;
        volatile double wantScore;
        /** Handed to the executor (a job may first wait for its input, e.g. a disk read). */
        volatile boolean submitted;

        protected Job(int cls, double score, long seq) {
            this.cls = cls;
            this.score = score;
            this.seq = seq;
            this.wantCls = cls;
            this.wantScore = score;
        }

        /** The worker that took it last. */
        volatile Thread runner;

        /** Someone the server thread waits for (or itself) waits for this job: its worker goes at normal priority. */
        public final void hurry() {
            Thread t = runner;
            if (t != null && t.getPriority() < Thread.NORM_PRIORITY) {
                t.setPriority(Thread.NORM_PRIORITY);
            }
        }

        /** The best class asked for so far. */
        public final int wantedClass() {
            return wantCls;
        }

        /** @return true if the caller now owns the job and must run {@link #compute()} */
        public final boolean claim() {
            return state.compareAndSet(0, 1);
        }

        /** True if it has not been started or cancelled. */
        public final boolean isWaiting() {
            return state.get() == 0;
        }

        /** Stops a job that has not started; it then never runs. */
        public final void cancel() {
            if (state.compareAndSet(0, 2)) {
                onCancelled();
            }
        }

        @Override
        public final void run() {
            if (claim()) {
                Cost.job(this);
                compute();
                Cost.jobEnd();
            }
        }

        protected abstract void compute();

        protected abstract void onCancelled();

        final boolean better(int c, double s, int thanCls, double thanScore) {
            return c < thanCls || (c == thanCls && s < thanScore);
        }

        @Override
        public int compareTo(Job o) {
            if (cls != o.cls) {
                return Integer.compare(cls, o.cls);
            }
            int c = Double.compare(score, o.score);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }
}
