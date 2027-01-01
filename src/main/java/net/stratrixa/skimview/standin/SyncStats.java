package net.stratrixa.skimview.standin;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.stratrixa.skimview.SkimView;

/**
 * Diagnostics of the stand-ins the server thread had to make (or wait for) itself: which path, where the time went (the
 * disk read, making the contents, a worker that had it), what was made, from where it was asked for and by whom.
 * Server thread, except the read counters.
 */
public final class SyncStats {
    private SyncStats() {}

    /** Where the server thread asked: in a zone (getChunk), collisions, outside the zones for a ship mod's physics or a replay, the check for exact contents (replay scopes), a structure lookup (lower status). */
    public static final int SITE_ZONE = 0, SITE_COLLISION = 1, SITE_OUTSIDE = 2, SITE_EXACT = 3, SITE_LOWER = 4;
    static final String[] SITE_NAMES = {"zone", "collision", "outsideZones", "exactCheck", "lowerStatus"};
    /** The state of the build when the server thread needed it: nothing known yet (read starts now), read still running, read done and the job not started, a worker making it. */
    public static final int PATH_NEW = 0, PATH_READ_PENDING = 1, PATH_QUEUED = 2, PATH_WORKER = 3;
    static final String[] PATH_NAMES = {"new", "readPending", "queued", "worker"};
    /** What came out: from the saved chunk, preview terrain, nothing (the caller waits for the real chunk). */
    public static final int OUT_DISK = 0, OUT_PREVIEW = 1, OUT_NONE = 2;
    static final String[] OUT_NAMES = {"disk", "preview", "none"};

    /** Set by the hook before it asks the store (server thread). */
    static int site = SITE_ZONE;

    static final long[] SITE_N = new long[5];
    static final long[] SITE_NS = new long[5];
    static final long[] PATH_N = new long[4];
    static final long[] PATH_NS = new long[4];
    static final long[] OUT_N = new long[3];
    static final long[] OUT_NS = new long[3];
    /** Time of the server thread in the disk read, in making the contents itself, in waiting for a worker. */
    static long readWaitNs, computeNs, workerWaitNs;
    /** Making the contents itself, by what came out. */
    static long computeDiskNs, computePreviewNs, computeDiskN, computePreviewN;
    /** In this tick's set of chunks built ahead / not in it. */
    static long inWanted, notWanted;
    /** In the physics read depth / a replay scope when asked. */
    static long inPhysics, inReplay;
    /** skimview's disk reads not finished when the server thread started to wait (sum, for the average) and the most. */
    static long readsOutSum, readsOutMax;
    /** How long the read had been running when the server thread needed it (sum over PATH_READ_PENDING). */
    static long readAgeNs;
    private static final Object2LongOpenHashMap<String> CALLER_N = new Object2LongOpenHashMap<>();
    private static final Object2LongOpenHashMap<String> CALLER_NS = new Object2LongOpenHashMap<>();

    /** skimview's disk reads that have not finished (feeder and stand-ins). Any thread. */
    public static final AtomicInteger READS_OUT = new AtomicInteger();
    /** Stand-in reads (issued by the store): count, total and max time from asking to the data. Any thread. */
    static final AtomicLong standInReads = new AtomicLong(), standInReadNs = new AtomicLong(), standInReadMax = new AtomicLong();

    public static void resetStats() {
        java.util.Arrays.fill(SITE_N, 0);
        java.util.Arrays.fill(SITE_NS, 0);
        java.util.Arrays.fill(PATH_N, 0);
        java.util.Arrays.fill(PATH_NS, 0);
        java.util.Arrays.fill(OUT_N, 0);
        java.util.Arrays.fill(OUT_NS, 0);
        readWaitNs = computeNs = workerWaitNs = 0;
        computeDiskNs = computePreviewNs = computeDiskN = computePreviewN = 0;
        inWanted = notWanted = inPhysics = inReplay = 0;
        readsOutSum = readsOutMax = 0;
        readAgeNs = 0;
        CALLER_N.clear();
        CALLER_NS.clear();
        standInReads.set(0);
        standInReadNs.set(0);
        standInReadMax.set(0);
    }

    static void readDone(long ns) {
        standInReads.incrementAndGet();
        standInReadNs.addAndGet(ns);
        standInReadMax.accumulateAndGet(ns, Math::max);
    }

    /** One stand-in the server thread made or waited for. */
    static void count(int path, int out, long ns, boolean wanted, int readsOut, long readAge, boolean physics, boolean replay) {
        int s = site;
        SITE_N[s]++;
        SITE_NS[s] += ns;
        PATH_N[path]++;
        PATH_NS[path] += ns;
        OUT_N[out]++;
        OUT_NS[out] += ns;
        if (wanted) {
            inWanted++;
        } else {
            notWanted++;
        }
        if (physics) {
            inPhysics++;
        }
        if (replay) {
            inReplay++;
        }
        readsOutSum += readsOut;
        readsOutMax = Math.max(readsOutMax, readsOut);
        if (path == PATH_READ_PENDING) {
            readAgeNs += readAge;
        }
        String caller = caller();
        CALLER_N.addTo(caller, 1);
        CALLER_NS.addTo(caller, ns);
        if (net.stratrixa.skimview.Config.DEBUG_SYNC_BUILD_LOG.get() && ns >= 20_000_000L) {
            SkimView.LOGGER.info(String.format(java.util.Locale.ROOT, "skimview sync build %.1f ms site=%s path=%s out=%s wanted=%s readsOut=%d by %s",
                    ns / 1e6, SITE_NAMES[s], PATH_NAMES[path], OUT_NAMES[out], wanted, readsOut, caller));
        }
    }

    /** The same names in the game (SRG): getChunk (4), getChunkAt, getChunkForCollisions, hasChunk, hasChunkAt. */
    private static final java.util.Set<String> CHUNK_GETTERS = java.util.Set.of("m_7587_", "m_6522_", "m_46819_", "m_6325_", "m_46865_", "m_46745_", "m_7925_", "m_7232_", "m_46805_");

    /** The server thread waited for a real chunk, to change a block in it or for a block entity. */
    static void waitedForReal(int x, int z, long ns) {
        if (net.stratrixa.skimview.Config.DEBUG_SYNC_BUILD_LOG.get() && ns >= 20_000_000L) {
            SkimView.LOGGER.info(String.format(java.util.Locale.ROOT, "skimview waited %.1f ms for the real chunk [%d, %d] by %s", ns / 1e6, x, z, caller()));
        }
    }

    private static final StackWalker WALKER = StackWalker.getInstance();

    /** The first three frames that are not skimview, the chunk cache or the level's chunk getters. */
    private static String caller() {
        return WALKER.walk(st -> {
            StringBuilder sb = new StringBuilder();
            int[] n = {0};
            st.filter(f -> {
                String c = f.getClassName();
                String m = f.getMethodName();
                if (c.startsWith("net.stratrixa.skimview") || c.startsWith("java.") || m.contains("$")) {
                    return false;
                }
                if (c.endsWith("ServerChunkCache") || c.endsWith(".ChunkSource")) {
                    return false;
                }
                return !(m.startsWith("getChunk") || m.equals("hasChunk") || m.equals("hasChunkAt") || CHUNK_GETTERS.contains(m));
            }).limit(3).forEach(f -> {
                if (n[0]++ > 0) {
                    sb.append('<');
                }
                String c = f.getClassName();
                sb.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(f.getMethodName());
            });
            return sb.toString();
        });
    }

    static List<String> lines() {
        List<String> out = new ArrayList<>();
        long n = 0;
        for (long v : PATH_N) {
            n += v;
        }
        StringBuilder sb = new StringBuilder("built on the server thread, by where:");
        for (int i = 0; i < SITE_N.length; i++) {
            sb.append(String.format(java.util.Locale.ROOT, " %s=%d/%.0fms", SITE_NAMES[i], SITE_N[i], SITE_NS[i] / 1e6));
        }
        sb.append(" | by state:");
        for (int i = 0; i < PATH_N.length; i++) {
            sb.append(String.format(java.util.Locale.ROOT, " %s=%d/%.0fms", PATH_NAMES[i], PATH_N[i], PATH_NS[i] / 1e6));
        }
        sb.append(" | made:");
        for (int i = 0; i < OUT_N.length; i++) {
            sb.append(String.format(java.util.Locale.ROOT, " %s=%d/%.0fms", OUT_NAMES[i], OUT_N[i], OUT_NS[i] / 1e6));
        }
        out.add(sb.toString());
        long sr = standInReads.get();
        out.add(String.format(java.util.Locale.ROOT,
                "built on the server thread, time: disk read %.0f ms, making it %.0f ms (disk %d/%.0fms preview %d/%.0fms), waiting for a worker %.0f ms | ahead-set in=%d out=%d | in physics=%d replay=%d | skimview reads unfinished avg=%.1f max=%d, age of the pending read avg %.1f ms | stand-in reads %d avg %.1f ms max %.1f ms",
                readWaitNs / 1e6, computeNs / 1e6, computeDiskN, computeDiskNs / 1e6, computePreviewN, computePreviewNs / 1e6, workerWaitNs / 1e6,
                inWanted, notWanted, inPhysics, inReplay, n == 0 ? 0.0 : (double) readsOutSum / n, readsOutMax,
                PATH_N[PATH_READ_PENDING] == 0 ? 0.0 : readAgeNs / 1e6 / PATH_N[PATH_READ_PENDING],
                sr, sr == 0 ? 0.0 : standInReadNs.get() / 1e6 / sr, standInReadMax.get() / 1e6));
        List<String> keys = new ArrayList<>(CALLER_NS.keySet());
        keys.sort((a, b) -> Long.compare(CALLER_NS.getLong(b), CALLER_NS.getLong(a)));
        StringBuilder cb = new StringBuilder("built on the server thread, by caller:");
        for (int i = 0; i < keys.size() && i < 8; i++) {
            String k = keys.get(i);
            cb.append(String.format(java.util.Locale.ROOT, " [%s %d/%.0fms]", k, CALLER_N.getLong(k), CALLER_NS.getLong(k) / 1e6));
        }
        out.add(cb.toString());
        return out;
    }
}
