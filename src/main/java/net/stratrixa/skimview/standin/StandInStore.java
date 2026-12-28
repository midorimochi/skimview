package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import javax.annotation.Nullable;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.stratrixa.skimview.BuildContext;
import net.stratrixa.skimview.Features;

/**
 * Stand-in contents of one dimension: an LRU of finished and in-progress builds. Server thread only, except the jobs,
 * which only read their own inputs. A build that is dropped from the map (evicted, or the real chunk loaded / unloaded)
 * is orphaned: its result can never reach the map again, so a disk read that started before a save is never used.
 */
final class StandInStore {
    /**
     * @param ungenerated true if the saved data is missing or not full
     * @param protoOnDisk true if a chunk that is not full is saved (vanilla reads its structure data from there)
     */
    /** @param protoStatus with protoOnDisk: the status of the saved chunk, if its structure data is in the content */
    record Outcome(@Nullable StandInContent content, boolean ungenerated, boolean protoOnDisk, @Nullable Throwable error,
                   @Nullable ChunkStatus protoStatus) {
        Outcome(@Nullable StandInContent content, boolean ungenerated, boolean protoOnDisk, @Nullable Throwable error) {
            this(content, ungenerated, protoOnDisk, error, null);
        }
    }

    private static final class Entry {
        final Build build;
        /** Made for a disk read the feeder started (StandIns.sharedRead), not for the path ahead. */
        boolean shared;
        /** Asked for by an exact check or a physics read outside the zones: not withdrawn before it is made. */
        boolean keep;
        /** Made on first use, on the server thread. */
        @Nullable
        StandInChunk chunk;

        Entry(Build build) {
            this.build = build;
        }
    }

    /** Reads the saved chunk (IO thread), then makes the contents (worker or server thread). */
    private final class Build extends BuildPool.Job {
        final long key;
        /** Dropped once the contents are made, so the saved NBT is not kept with the cache entry. */
        @Nullable
        private volatile CompletableFuture<Optional<CompoundTag>> read;
        /** The same read, until the contents are made (see {@link #waitOrMake}). */
        @Nullable
        private volatile CompletableFuture<Optional<CompoundTag>> saved;
        final CompletableFuture<Outcome> result = new CompletableFuture<>();

        /** When the read was asked for (diagnostics). */
        final long createdAt = System.nanoTime();
        /** Diagnostics of the last compute(): time in the read, time making the contents. Read by the thread that ran it. */
        long readWaitNs, computeNs;

        Build(long key, int cls, double score, CompletableFuture<Optional<CompoundTag>> read) {
            super(cls, score, pool.nextSeq());
            this.key = key;
            this.read = read;
            this.saved = read;
        }


        @Override
        protected void compute() {
            Outcome o;
            long t0 = System.nanoTime();
            long t1 = t0;
            CompletableFuture<Optional<CompoundTag>> r = read;
            read = null;
            try {
                Optional<CompoundTag> tag = r.join();
                t1 = System.nanoTime();
                o = make(tag);
            } catch (Throwable t) {
                o = new Outcome(null, false, false, t);
            }
            long t2 = System.nanoTime();
            readWaitNs = t1 - t0;
            computeNs = t2 - t1;
            saved = null;
            result.complete(o);
        }

        private Outcome make(Optional<CompoundTag> tag) {
            Outcome o;
            {
                ChunkPos pos = new ChunkPos(key);
                DiskContent.Parsed p = DiskContent.parse(tag, pos, ctx);
                if (p.kind() == DiskContent.Kind.OK) {
                    o = new Outcome(p.content(), false, false, null);
                } else if (p.kind() == DiskContent.Kind.UNGENERATED || p.kind() == DiskContent.Kind.PARTIAL) {
                    FallbackSource fb = fallback;
                    StandInContent c = fb == null ? null : fb.build(level, pos);
                    ChunkStatus protoStatus = null;
                    if (c != null && p.protoStructures() != null && p.protoStatus() != null) {
                        // preview terrain, with the structure data of the chunk saved part way
                        c = new StandInContent(c.sections(), c.heightmaps(), c.origin(), p.protoStructures(), null, null);
                        protoStatus = p.protoStatus();
                    }
                    o = new Outcome(c, true, p.kind() == DiskContent.Kind.PARTIAL, null, protoStatus);
                } else {
                    o = new Outcome(null, false, false, null);
                }
            }
            return o;
        }

        @Override
        protected void onCancelled() {
            saved = null;
            result.cancel(false);
        }
    }

    final ServerLevel level;
    private final BuildContext ctx;
    private final BuildPool pool;
    @Nullable
    private final FallbackSource fallback;
    private final Long2ObjectLinkedOpenHashMap<Entry> entries = new Long2ObjectLinkedOpenHashMap<>();
    /** Chunks a stand-in was handed out for since their real chunk last loaded (for the Sable section swap). */
    final LongOpenHashSet handedOut = new LongOpenHashSet();
    /** The part of handedOut whose stand-in was preview terrain (the swap redoes their neighbours' sections too). */
    final LongOpenHashSet handedOutPreview = new LongOpenHashSet();
    /** The chunks the last prefetch wanted built ahead (diagnostics). */
    LongOpenHashSet lastWanted = new LongOpenHashSet();
    /** Real chunks that loaded after a stand-in was handed out for them; handled in the next tick. */
    final LongArrayList pendingSwaps = new LongArrayList();
    /** The part of pendingSwaps that came from handedOutPreview. */
    final LongOpenHashSet pendingSwapsPreview = new LongOpenHashSet();

    StandInStore(ServerLevel level, BuildPool pool, @Nullable FallbackSource fallback) {
        this.level = level;
        this.ctx = BuildContext.of(level);
        this.pool = pool;
        this.fallback = fallback;
    }

    int size() {
        return entries.size();
    }

    /**
     * Starts building ahead of time if nothing is known about the chunk yet; keeps a known one in the cache. A build
     * that is still waiting is moved up to {@code cls} / {@code score} if that is earlier than its place.
     *
     * @param cls {@link BuildPool#CLASS_NEAR} next to the player, else {@link BuildPool#CLASS_STAND_IN}
     * @return true if a build was started
     */
    boolean prefetch(long key, int cls, double score, int capacity) {
        return prefetch(key, cls, score, capacity, null);
    }

    /** As {@link #prefetch(long, int, double, int)}, using a read of the saved chunk that was already started. */
    boolean prefetch(long key, int cls, double score, int capacity, @Nullable CompletableFuture<Optional<CompoundTag>> started) {
        Entry e = entries.getAndMoveToLast(key);
        if (e != null) {
            if (e.build.isWaiting()) {
                pool.promote(e.build, cls, score);
            }
            return false;
        }
        Build b = started != null ? new Build(key, cls, score, started)
                : newBuild(key, cls, score);
        if (b == null) {
            return false;
        }
        CompletableFuture<Optional<CompoundTag>> read = b.read;
        Entry entry = new Entry(b);
        entry.shared = started != null;
        put(key, entry, capacity);
        read.whenComplete((opt, err) -> {
            if (fallback != null && opt != null && opt.isEmpty() && fallback.mayWait(level)) {
                submit(new Prepare(b, cls)); // this may be the server thread: it only queues one job
            } else {
                submit(b);
            }
        });
        return true;
    }

    /** Orders what a build would wait for, and queues the build after it. */
    private final class Prepare extends BuildPool.Job {
        private final Build build;

        Prepare(Build build, int cls) {
            super(cls, Double.NEGATIVE_INFINITY, pool.nextSeq());
            this.build = build;
        }

        @Override
        protected void compute() {
            CompletableFuture<?> first = null;
            if (build.isWaiting()) { // else the server thread has made it already
                try {
                    first = fallback.prepare(level, new ChunkPos(build.key), wantedClass());
                } catch (Throwable t) {
                    StandIns.logOnce("preparing a stand-in chunk failed", t);
                }
            }
            if (first == null) {
                submit(build);
            } else {
                first.whenComplete((v, e) -> submit(build));
            }
        }

        @Override
        protected void onCancelled() {
            build.cancel();
        }
    }

    private void submit(BuildPool.Job b) {
        try {
            pool.submit(b);
        } catch (Throwable t) {
            // rejected while stopping; nobody will wait for it
            b.cancel();
        }
    }

    /**
     * The stand-in for a chunk, building it on this (the server) thread if needed. null when there is none (not
     * generated and no fallback, unusable data, or an error), and the caller waits for the real chunk.
     */
    @Nullable
    StandInChunk get(long key, int capacity) {
        Entry e = entries.getAndMoveToLast(key);
        boolean fresh = false;
        if (e == null) {
            Build b = newBuild(key, BuildPool.CLASS_STAND_IN, 0.0);
            if (b == null) {
                return null;
            }
            e = new Entry(b);
            put(key, e, capacity);
            fresh = true;
        }
        if (e.chunk != null) {
            return e.chunk;
        }
        Build b = e.build;
        if (b.result.isCancelled()) {
            // only when the pool refused it (stopping)
            entries.remove(key);
            return null;
        }
        Outcome o;
        if (b.result.isDone()) {
            o = b.result.join();
        } else {
            long t0 = System.nanoTime();
            CompletableFuture<Optional<CompoundTag>> rd = b.read;
            int path = fresh ? SyncStats.PATH_NEW : rd != null && !rd.isDone() ? SyncStats.PATH_READ_PENDING
                    : b.isWaiting() ? SyncStats.PATH_QUEUED : SyncStats.PATH_WORKER;
            int readsOut = SyncStats.READS_OUT.get();
            boolean mine = b.claim();
            if (mine) {
                b.compute();
            }
            o = mine ? b.result.join() : waitOrMake(b);
            long ns = System.nanoTime() - t0;
            StandIns.countSyncBuild(ns);
            int out = o.content() == null ? SyncStats.OUT_NONE
                    : o.content().origin() == StandInContent.Origin.PREVIEW ? SyncStats.OUT_PREVIEW : SyncStats.OUT_DISK;
            if (mine) {
                SyncStats.readWaitNs += b.readWaitNs;
                SyncStats.computeNs += b.computeNs;
                if (out == SyncStats.OUT_PREVIEW) {
                    SyncStats.computePreviewN++;
                    SyncStats.computePreviewNs += b.computeNs;
                } else if (out == SyncStats.OUT_DISK) {
                    SyncStats.computeDiskN++;
                    SyncStats.computeDiskNs += b.computeNs;
                }
            } else {
                SyncStats.workerWaitNs += ns;
            }
            SyncStats.count(path, out, ns, lastWanted.contains(key), readsOut, t0 - b.createdAt, StandIns.physicsDepth() > 0,
                    StandIns.replayDepthNow() > 0);
        }
        if (o.error() != null) {
            StandIns.logOnce("building a stand-in chunk failed", o.error());
        }
        if (o.content() == null) {
            return null;
        }
        e.chunk = new StandInChunk(level, new ChunkPos(key), o.content(), o.protoOnDisk(), o.protoStatus());
        return e.chunk;
    }

    /**
     * A worker is making the contents, and the server thread needs them. A full preview with trees may take the worker long
     * (it needs the terrain around it, and on a busy PC it hardly gets the CPU): then they are made here too, from the same
     * read, the quick way the server thread has for previews. Whichever is there is used.
     */
    private Outcome waitOrMake(Build b) {
        b.hurry();
        CompletableFuture<Optional<CompoundTag>> saved = b.saved;
        if (saved == null) {
            return b.result.join();
        }
        try {
            return b.result.get(3, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            Build own = new Build(b.key, BuildPool.CLASS_CRITICAL, 0.0, saved);
            own.claim();
            own.compute();
            Outcome o = own.result.join();
            return o.content() == null || b.result.isDone() ? b.result.join() : o;
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            return b.result.join();
        }
    }

    /** Puts finished contents in (a real chunk that is being unloaded). */
    void putReady(long key, StandInContent content, int capacity) {
        invalidate(key);
        Build b = new Build(key, BuildPool.CLASS_STAND_IN, 0.0, CompletableFuture.completedFuture(Optional.empty()));
        b.claim();
        b.read = null;
        b.saved = null;
        b.result.complete(new Outcome(content, false, false, null));
        put(key, new Entry(b), capacity);
    }

    /** The stand-in if its contents are already made, without building or waiting; else null. */
    @Nullable
    StandInChunk getIfReady(long key) {
        Entry e = entries.get(key);
        if (e == null) {
            return null;
        }
        if (e.chunk == null) {
            CompletableFuture<Outcome> r = e.build.result;
            if (!r.isDone() || r.isCancelled()) {
                return null;
            }
            Outcome o = r.join();
            if (o.content() == null) {
                return null;
            }
            e.chunk = new StandInChunk(level, new ChunkPos(key), o.content(), o.protoOnDisk(), o.protoStatus());
        }
        entries.getAndMoveToLast(key);
        return e.chunk;
    }

    /** True if the build of the chunk has finished without contents (nothing can be made there: vanilla's way). */
    boolean failed(long key) {
        Entry e = entries.get(key);
        if (e == null || e.chunk != null) {
            return false;
        }
        CompletableFuture<Outcome> r = e.build.result;
        return r.isDone() && !r.isCancelled() && !r.isCompletedExceptionally() && r.join().content() == null;
    }

    /** The read of the saved chunk a build has started and not used yet, or null. */
    @Nullable
    CompletableFuture<Optional<CompoundTag>> pendingRead(long key) {
        Entry e = entries.get(key);
        return e == null ? null : e.build.read;
    }

    boolean contains(long key) {
        return entries.containsKey(key);
    }

    /** The entry of the chunk is not withdrawn before it is made (see {@link #retain}). */
    void keep(long key) {
        Entry e = entries.get(key);
        if (e != null) {
            e.keep = true;
        }
    }

    @Nullable
    private StandInContent air;
    /**
     * Chunks answered with air for Sable (StandIns.airStandIn) whose physics sections next to them have not been redone
     * yet: once the stand-in is made (or the real chunk loads), they are swapped.
     */
    final LongOpenHashSet airPending = new LongOpenHashSet();
    /** Air chunks handed out this tick (StandIns.airStandIn), by chunk. Cleared every tick. */
    final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<StandInChunk> airChunks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

    /** Contents with no blocks (all air), counted as preview terrain. Shared, never changed. */
    StandInContent air() {
        if (air == null) {
            air = new StandInContent(new net.minecraft.world.level.chunk.LevelChunkSection[level.getSectionsCount()],
                    new java.util.EnumMap<>(net.minecraft.world.level.levelgen.Heightmap.Types.class), StandInContent.Origin.PREVIEW);
        }
        return air;
    }

    /** True if the saved data of the chunk is known to be missing or not full. */
    boolean knownUngenerated(long key) {
        Entry e = entries.get(key);
        if (e == null || !e.build.result.isDone() || e.build.result.isCancelled()) {
            return false;
        }
        return e.build.result.join().ungenerated();
    }

    /**
     * Withdraws the builds that have not started and whose chunk is in no {@code wanted} set any more (the player went
     * past it). They would otherwise keep the place they got when they were near and delay the ones that are near now.
     * A build made for a read of the feeder stays while {@code keepShared} says so (it is in a zone, where the server
     * thread may need the stand-in). A later request builds the chunk again.
     *
     * @return how many were withdrawn
     */
    int retain(it.unimi.dsi.fastutil.longs.LongSet wanted, java.util.function.LongPredicate keepShared) {
        int n = 0;
        var it = entries.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var en = it.next();
            Build b = en.getValue().build;
            long key = en.getLongKey();
            if (b.isWaiting() && !en.getValue().keep && !wanted.contains(key) && !(en.getValue().shared && keepShared.test(key))) {
                b.cancel();
                // a worker may have taken it just now: then it stays
                if (b.result.isCancelled()) {
                    it.remove();
                    n++;
                }
            }
        }
        return n;
    }

    /** The real chunk loaded or unloaded: what was read before may be out of date. */
    void invalidate(long key) {
        Entry e = entries.remove(key);
        if (e != null) {
            e.build.cancel();
        }
    }

    void clear() {
        for (Entry e : entries.values()) {
            e.build.cancel();
        }
        entries.clear();
        handedOut.clear();
        handedOutPreview.clear();
        pendingSwaps.clear();
        pendingSwapsPreview.clear();
        airChunks.clear();
        airPending.clear();
    }

    @Nullable
    private Build newBuild(long key, int cls, double score) {
        CompletableFuture<Optional<CompoundTag>> read;
        try {
            read = countedRead(level, new ChunkPos(key), true);
        } catch (Throwable t) {
            StandIns.logOnce("reading a saved chunk failed", t);
            return null;
        }
        return new Build(key, cls, score, read);
    }

    /** skimview's disk reads of each level that have not finished (any thread). */
    static final java.util.concurrent.ConcurrentHashMap<ServerLevel, java.util.concurrent.atomic.AtomicInteger> READS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * What vanilla's ChunkStorage.read gives for a chunk. With ChunkOpt it is taken from the same region file worker directly:
     * ChunkOpt notes every position read and found empty, for all dimensions together, and vanilla then takes a saved chunk
     * at that position in another dimension for missing and generates it anew. We read a lot of empty positions.
     */
    public static CompletableFuture<Optional<CompoundTag>> readSaved(ServerLevel level, ChunkPos pos, boolean standIn) {
        ChunkMap map = level.getChunkSource().chunkMap;
        if (Features.foreignChunkSystem()) {
            return RegionReads.read(level, pos, standIn, () -> Features.readAroundChunkStorage() ? map.worker.loadAsync(pos) : map.read(pos));
        }
        return Features.readAroundChunkStorage() ? map.worker.loadAsync(pos) : map.read(pos);
    }

    /** chunkMap.read, counted per level (and in SyncStats.READS_OUT) until it finishes. */
    static CompletableFuture<Optional<CompoundTag>> countedRead(ServerLevel level, ChunkPos pos, boolean standIn) {
        long t0 = System.nanoTime();
        java.util.concurrent.atomic.AtomicInteger perLevel = READS.computeIfAbsent(level, k -> new java.util.concurrent.atomic.AtomicInteger());
        perLevel.incrementAndGet();
        SyncStats.READS_OUT.incrementAndGet();
        CompletableFuture<Optional<CompoundTag>> r;
        try {
            r = readSaved(level, pos, standIn);
        } catch (Throwable t) {
            perLevel.decrementAndGet();
            SyncStats.READS_OUT.decrementAndGet();
            throw t;
        }
        r.whenComplete((v, err) -> {
            perLevel.decrementAndGet();
            SyncStats.READS_OUT.decrementAndGet();
            if (standIn) {
                SyncStats.readDone(System.nanoTime() - t0);
            }
        });
        return r;
    }

    private void put(long key, Entry e, int capacity) {
        entries.putAndMoveToLast(key, e);
        while (entries.size() > capacity) {
            Entry old = entries.removeFirst();
            old.build.cancel();
        }
    }
}
