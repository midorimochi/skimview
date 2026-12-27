package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Reads of saved chunks that do not go through the game's own queue, for use next to a foreign chunk system. C2ME unpacks what
 * it reads on its few low priority threads, sorted by how near a ticket is: the chunks we ask for have none and wait behind all
 * its generation, a second and more, while the server thread may need them as stand-ins.
 *
 * <p>The region file is opened for reading only. Only a chunk that was not loaded since the world was opened is read this way:
 * nothing newer can be waiting to be written then. Everything else (nothing saved, a part of the format not handled here, a
 * chunk that is being written right now) goes the usual way.
 */
public final class RegionReads {
    private static final int THREADS = 2;
    private static final int SECTOR = 4096;

    /** Chunks that were FULL since the world was opened. Server thread. */
    private static final Reference2ObjectOpenHashMap<ServerLevel, LongOpenHashSet> LOADED = new Reference2ObjectOpenHashMap<>();
    @Nullable
    private static ThreadPoolExecutor pool;
    private static final AtomicLong SEQ = new AtomicLong();
    /** Statistics: read here / handed on to the game's queue. */
    static final AtomicInteger DIRECT = new AtomicInteger();
    static final AtomicInteger PASSED_ON = new AtomicInteger();

    private RegionReads() {}

    /** Stand-ins first, then in the order they were asked for. */
    private record Job(boolean first, long seq, Runnable work) implements Runnable, Comparable<Job> {
        @Override
        public void run() {
            work.run();
        }

        @Override
        public int compareTo(Job o) {
            return first != o.first ? (first ? -1 : 1) : Long.compare(seq, o.seq);
        }
    }

    /** ChunkEvent.Load, also before the server has started. */
    public static void onLoad(ServerLevel level, long key) {
        LOADED.computeIfAbsent(level, k -> new LongOpenHashSet()).add(key);
    }

    static void start() {
        AtomicInteger n = new AtomicInteger();
        pool = new ThreadPoolExecutor(THREADS, THREADS, 0L, TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "skimview-read-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        DIRECT.set(0);
        PASSED_ON.set(0);
    }

    /** Before the worlds are saved and closed. */
    static void stop() {
        if (pool != null) {
            BuildPool.shutdown(pool);
            pool = null;
        }
        LOADED.clear();
    }

    /** @param usual the game's own read, called from another thread */
    static CompletableFuture<Optional<CompoundTag>> read(ServerLevel level, ChunkPos pos, boolean standIn,
                                                         Supplier<CompletableFuture<Optional<CompoundTag>>> usual) {
        LongOpenHashSet loaded = LOADED.get(level);
        ThreadPoolExecutor p = pool;
        if (p == null || (loaded != null && loaded.contains(pos.toLong()))) {
            return usual.get();
        }
        Path file = DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT)).resolve("region")
                .resolve("r." + pos.getRegionX() + "." + pos.getRegionZ() + ".mca");
        CompletableFuture<Optional<CompoundTag>> out = new CompletableFuture<>();
        p.execute(new Job(standIn, SEQ.getAndIncrement(), () -> {
            CompoundTag tag = null;
            try {
                tag = readFile(file, pos);
            } catch (Throwable t) {
                // a chunk (saved part way) that is being written, or a damaged one: the game's own code decides
            }
            if (tag != null) {
                DIRECT.incrementAndGet();
                out.complete(Optional.of(tag));
                return;
            }
            PASSED_ON.incrementAndGet();
            try {
                usual.get().whenComplete((v, err) -> {
                    if (err != null) {
                        out.completeExceptionally(err);
                    } else {
                        out.complete(v);
                    }
                });
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        }));
        return out;
    }

    /** The saved chunk, or null if there is none or it is stored in a way not handled here. */
    @Nullable
    private static CompoundTag readFile(Path file, ChunkPos pos) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        ByteBuffer data;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            if (!fill(ch, entry, (pos.getRegionLocalX() + pos.getRegionLocalZ() * 32) * 4L)) {
                return null;
            }
            int e = entry.getInt(0);
            int sectors = e & 255;
            if ((e >>> 8) < 2 || sectors == 0) {
                return null;
            }
            data = ByteBuffer.allocate(sectors * SECTOR);
            fill(ch, data, (long) (e >>> 8) * SECTOR); // the last sector of a file may be short
        }
        data.flip();
        if (data.limit() < 5) {
            return null;
        }
        int length = data.getInt() - 1;
        RegionFileVersion version = RegionFileVersion.fromId(data.get()); // null also for a chunk kept in its own file
        if (version == null || length <= 0 || length > data.remaining()) {
            return null;
        }
        CompoundTag tag;
        try (DataInputStream in = new DataInputStream(version.wrap(new ByteArrayInputStream(data.array(), data.position(), length)))) {
            tag = NbtIo.read(in, NbtAccounter.unlimitedHeap());
        }
        return tag.getInt("xPos") == pos.x && tag.getInt("zPos") == pos.z ? tag : null;
    }

    private static boolean fill(FileChannel ch, ByteBuffer to, long at) throws IOException {
        while (to.hasRemaining()) {
            int n = ch.read(to, at + to.position());
            if (n < 0) {
                return false;
            }
        }
        return true;
    }
}
