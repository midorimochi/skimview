package net.stratrixa.skimview.preview;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import javax.annotation.Nullable;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.Config;
import net.stratrixa.skimview.standin.BuildPool;
import net.stratrixa.skimview.standin.StandIns;

/**
 * Preview chunks of one dimension: an LRU of finished and in-progress builds, shared by stand-ins and chunk
 * packets, so a chunk is built once however many players (or stand-ins) want it. Also remembers which chunks are known
 * to have no full chunk on disk. Thread-safe.
 *
 * <p>A build runs on the thread that claims it first: a pool worker, or a stand-in build that needs it now (that one
 * computes it inline instead of waiting behind it in the queue). A build only for packets that nobody wants any more
 * when a worker picks it up is dropped without building.
 */
final class PreviewStore {
    final ServerLevel level;
    final PreviewBuilder builder;
    /** Places trees and structures. Null if the features of the dimension could not be read. */
    @Nullable
    final PreviewVegetation vegetation;
    private final MinecraftServer server;
    private final RegistryAccess access;
    private final Long2ObjectLinkedOpenHashMap<Build> builds = new Long2ObjectLinkedOpenHashMap<>();
    private final LongOpenHashSet ungenerated = new LongOpenHashSet();

    PreviewStore(ServerLevel level, PreviewBuilder builder, @Nullable PreviewVegetation vegetation) {
        this.level = level;
        this.builder = builder;
        this.vegetation = vegetation;
        this.server = level.getServer();
        this.access = level.registryAccess();
    }

    /** Computes a preview chunk on this thread, with trees and structures if they are on. */
    PreviewChunk make(ChunkPos pos) {
        return decorated() ? vegetation.build(pos) : builder.build(pos);
    }

    private boolean decorated() {
        return vegetation != null && (builder.structures != null || Config.PREVIEW_VEGETATION.get());
    }

    boolean withVegetation() {
        return vegetation != null && Config.PREVIEW_VEGETATION.get();
    }

    final class Build extends BuildPool.Job {
        final long key;
        final CompletableFuture<PreviewChunk> result = new CompletableFuture<>();
        /** Guarded by this. */
        private final List<PreviewTicket> tickets = new ArrayList<>(2);
        /** Guarded by this: no more tickets may attach (the result is done or about to be). */
        private boolean closed;
        /** A stand-in needs it: build even if no ticket is live. */
        private volatile boolean forced;
        private volatile boolean queued;
        /** System.nanoTime when the build started and ended (diagnostics). */
        volatile long buildStart;
        volatile long buildEnd;
        /** The rest of the work while structure starts around the chunk are made (see {@link #park}). */
        @Nullable
        private volatile Rest parked;

        Build(long key, int cls, double score, BuildPool pool) {
            super(cls, score, pool.nextSeq());
            this.key = key;
        }

        synchronized boolean attach(PreviewTicket t) {
            if (closed) {
                return false;
            }
            tickets.add(t);
            return true;
        }

        @Override
        protected void compute() {
            if (queued) {
                queued = false;
                Previews.QUEUED.decrementAndGet();
            }
            if (!wanted()) {
                return;
            }
            BuildPool pool = StandIns.pool();
            if (!forced && builder.structures != null && pool != null) {
                CompletableFuture<Void> starts = builder.structures.pending(new ChunkPos(key), pool, wantedClass());
                if (starts != null) {
                    park(starts, pool);
                    return;
                }
            }
            buildNow();
        }

        /** What the ticket of this build must raise to be served sooner. */
        BuildPool.Job current() {
            Rest r = parked;
            return r != null ? r : this;
        }

        /** Structure starts are missing: this worker goes on with other chunks, and the build comes back to the pool after them. */
        private void park(CompletableFuture<Void> starts, BuildPool pool) {
            Rest r = new Rest(this, wantedClass(), Double.MAX_VALUE, pool); // the tickets give it its place
            synchronized (this) {
                parked = r;
                for (PreviewTicket t : tickets) {
                    t.job = r;
                    pool.promote(r, t.cls, t.score);
                }
            }
            if (forced && r.claim()) {
                buildNow(); // a stand-in asked for it just now and may not have seen the parked rest
                return;
            }
            starts.whenComplete((v, e) -> {
                try {
                    pool.submit(r);
                } catch (Throwable t) {
                    r.cancel();
                }
            });
        }

        /** False (and all told) if nobody wants this chunk any more. */
        private boolean wanted() {
            if (!forced) {
                boolean want = false;
                synchronized (this) {
                    for (PreviewTicket t : tickets) {
                        want |= t.live();
                    }
                    if (!want) {
                        closed = true;
                        tickets.clear();
                    }
                }
                if (!want) {
                    Previews.DROPPED.incrementAndGet();
                    forget(key, this);
                    result.cancel(false);
                    return false;
                }
            }
            return true;
        }

        private void buildNow() {
            PreviewChunk pc = null;
            Throwable err = null;
            buildStart = System.nanoTime();
            try {
                pc = make(new ChunkPos(key));
                Previews.countBuild(pc);
            } catch (Throwable t) {
                err = t;
                Previews.FAILED.incrementAndGet();
                Previews.logOnce("building a preview chunk failed", t);
            }
            buildEnd = System.nanoTime();
            if (pc != null) {
                result.complete(pc);
            } else {
                result.completeExceptionally(err);
            }
            List<PreviewTicket> list;
            synchronized (this) {
                closed = true;
                list = new ArrayList<>(tickets);
                tickets.clear();
            }
            for (PreviewTicket t : list) {
                deliver(t, pc, err, buildStart, buildEnd);
            }
        }

        @Override
        protected void onCancelled() {
            if (queued) {
                queued = false;
                Previews.QUEUED.decrementAndGet();
            }
            result.cancel(false);
            List<PreviewTicket> list;
            synchronized (this) {
                closed = true;
                list = new ArrayList<>(tickets);
                tickets.clear();
            }
            for (PreviewTicket t : list) {
                t.deliver(new PreviewTicket.Outcome(null, 0, 0, false, new IllegalStateException("preview build refused (stopping)")));
            }
        }
    }

    /** The second half of a build that waited for structure starts. */
    private static final class Rest extends BuildPool.Job {
        private final Build build;

        Rest(Build build, int cls, double score, BuildPool pool) {
            super(cls, score, pool.nextSeq());
            this.build = build;
        }

        @Override
        protected void compute() {
            if (build.wanted()) {
                build.buildNow();
            }
        }

        @Override
        protected void onCancelled() {
            build.onCancelled();
        }
    }

    /**
     * Encodes the packet for one ticket on a worker. The preview is built already, so this is short: it goes ahead of
     * every build of its class (a near ticket's encoding ahead of everything).
     */
    private static final class PacketJob extends BuildPool.Job {
        private final PreviewTicket ticket;
        private final PreviewChunk chunk;
        private final RegistryAccess access;
        private final long buildStart;
        private final long buildEnd;

        PacketJob(PreviewTicket ticket, PreviewChunk chunk, RegistryAccess access, BuildPool pool, long buildStart, long buildEnd) {
            super(ticket.cls == BuildPool.CLASS_NEAR ? BuildPool.CLASS_NEAR : BuildPool.CLASS_STAND_IN, Double.NEGATIVE_INFINITY, pool.nextSeq());
            this.ticket = ticket;
            this.chunk = chunk;
            this.access = access;
            this.buildStart = buildStart;
            this.buildEnd = buildEnd;
        }

        @Override
        protected void compute() {
            encode(ticket, chunk, access, buildStart, buildEnd);
        }

        @Override
        protected void onCancelled() {
            ticket.deliver(new PreviewTicket.Outcome(null, 0, 0, false, new IllegalStateException("preview packet refused (stopping)")));
        }
    }

    private static void encode(PreviewTicket t, PreviewChunk pc, RegistryAccess access, long buildStart, long buildEnd) {
        if (!t.live()) {
            return;
        }
        PreviewTicket.Outcome o;
        try {
            PreviewChunk.Packet p = pc.packet(access, t.includeBlockEntities);
            Previews.countPacket(p.bytes());
            o = new PreviewTicket.Outcome(p.packet(), p.bytes(), pc.buildNanos, false, null, buildStart, buildEnd);
        } catch (Throwable e) {
            Previews.logOnce("encoding a preview chunk packet failed", e);
            o = new PreviewTicket.Outcome(null, 0, 0, false, e);
        }
        t.deliver(o);
    }

    private void deliver(PreviewTicket t, @Nullable PreviewChunk pc, @Nullable Throwable err, long buildStart, long buildEnd) {
        if (!t.live()) {
            return;
        }
        if (pc == null) {
            t.deliver(new PreviewTicket.Outcome(null, 0, 0, false, err));
        } else if (server.isSameThread()) {
            // a stand-in built it on the server thread: encode on a worker
            submitPacket(t, pc, buildStart, buildEnd);
        } else {
            encode(t, pc, access, buildStart, buildEnd);
        }
    }

    private void submitPacket(PreviewTicket t, PreviewChunk pc, long buildStart, long buildEnd) {
        BuildPool pool = StandIns.pool();
        if (pool == null) {
            t.deliver(new PreviewTicket.Outcome(null, 0, 0, false, new IllegalStateException("no worker pool")));
            return;
        }
        PacketJob job = new PacketJob(t, pc, access, pool, buildStart, buildEnd);
        t.job = job;
        try {
            pool.submit(job);
        } catch (Throwable e) {
            job.cancel();
        }
    }

    // ---------------------------------------------------------------- stand-ins (any thread)

    /** The preview of a chunk, building it on this thread if no other thread is building it already. */
    PreviewChunk getOrBuild(long key) {
        BuildPool pool = StandIns.pool();
        Build b;
        if (decorated() && server.isSameThread()) {
            // The server thread waits for this one: with trees a chunk can need the terrain of 25 chunks. Take the
            // finished preview, else the terrain with the trees that are ready. Packets still get the full preview.
            synchronized (this) {
                b = builds.getAndMoveToLast(key);
            }
            return b != null && b.result.isDone() && !b.result.isCompletedExceptionally() ? b.result.join()
                    : vegetation.buildQuick(new ChunkPos(key));
        }
        synchronized (this) {
            b = builds.getAndMoveToLast(key);
            if ((b == null || b.result.isCompletedExceptionally()) && pool != null) {
                b = new Build(key, BuildPool.CLASS_STAND_IN, 0.0, pool);
                put(key, b);
            }
        }
        if (b == null) {
            return make(new ChunkPos(key));
        }
        b.forced = true;
        if (b.claim()) {
            b.compute();
        } else {
            Rest rest = b.parked;
            if (rest != null && rest.claim()) {
                b.buildNow();
            } else {
                b.current().hurry();
            }
        }
        try {
            return b.result.join();
        } catch (CancellationException | CompletionException e) {
            // dropped as unwanted just before we marked it, or failed: build it here without the cache
            return make(new ChunkPos(key));
        }
    }

    // ---------------------------------------------------------------- packets (server thread)

    /**
     * @param cls {@link BuildPool#CLASS_NEAR} for the ground next to a fast player, else {@link BuildPool#CLASS_VISUAL}
     * @return the ticket, or null if no worker pool runs
     */
    @Nullable
    PreviewTicket requestPacket(long key, int cls, double score, boolean includeBlockEntities, java.util.function.Consumer<PreviewTicket.Outcome> done) {
        BuildPool pool = StandIns.pool();
        if (pool == null) {
            return null;
        }
        PreviewTicket t = new PreviewTicket(key, cls, score, includeBlockEntities, done);
        Build b;
        synchronized (this) {
            b = builds.getAndMoveToLast(key);
        }
        if (b != null) {
            if (b.attach(t)) {
                // a build queued earlier (maybe with a place that is out of date now): at least as early as this ticket
                BuildPool.Job j = b.current();
                t.job = j;
                pool.promote(j, cls, score);
                return t;
            }
            if (b.result.isDone() && !b.result.isCompletedExceptionally()) {
                submitPacket(t, b.result.join(), b.buildStart, b.buildEnd);
                return t;
            }
        }
        b = new Build(key, cls, score, pool);
        b.attach(t);
        t.job = b;
        // Counted before the build can be seen by other threads: one that claims it first counts it down.
        b.queued = true;
        Previews.QUEUED.incrementAndGet();
        synchronized (this) {
            put(key, b);
        }
        try {
            pool.submit(b);
        } catch (Throwable e) {
            b.cancel();
        }
        return t;
    }

    /**
     * The ticket's chunk became more urgent: what it waits for (the build or the encoding) runs at least as early as
     * class {@code cls} with {@code score}. Any thread.
     */
    static void promote(PreviewTicket t, int cls, double score) {
        BuildPool pool = StandIns.pool();
        if (pool == null || !t.live()) {
            return;
        }
        if (cls < t.cls || (cls == t.cls && score < t.score)) {
            t.cls = cls;
            t.score = score;
        }
        BuildPool.Job j = t.job;
        if (j != null) {
            pool.promote(j, cls, score);
        }
    }

    // ---------------------------------------------------------------- bookkeeping

    synchronized boolean knownUngenerated(long key) {
        return ungenerated.contains(key);
    }

    synchronized void markUngenerated(long key) {
        if (ungenerated.size() > 200_000) {
            ungenerated.clear();
        }
        ungenerated.add(key);
    }

    /** The real chunk loaded: its preview and the "not generated" note are out of date. */
    synchronized void onRealLoad(long key) {
        builds.remove(key);
        ungenerated.remove(key);
    }

    synchronized int size() {
        return builds.size();
    }

    synchronized int ungeneratedCount() {
        return ungenerated.size();
    }

    synchronized void clear() {
        builds.clear();
        ungenerated.clear();
        if (vegetation != null) {
            vegetation.clear();
        }
        if (builder.structures != null) {
            builder.structures.clear();
        }
    }

    private synchronized void forget(long key, Build b) {
        if (builds.get(key) == b) {
            builds.remove(key);
        }
    }

    /** Guarded by this. */
    private void put(long key, Build b) {
        builds.putAndMoveToLast(key, b);
        int cap = Config.PREVIEW_CACHE_CHUNKS.get();
        while (builds.size() > cap) {
            builds.removeFirst();
        }
    }
}
