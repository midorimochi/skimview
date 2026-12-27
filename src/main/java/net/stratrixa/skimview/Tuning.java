package net.stratrixa.skimview;

import net.minecraft.server.MinecraftServer;

/**
 * Values that follow the machine and the view distance where the config says 0 (automatic). Any other config value is
 * taken as it is.
 */
public final class Tuning {
    /** Set at server start: a singleplayer (or LAN) world, which shares the CPU and the heap with the client. */
    private static volatile boolean integrated;

    private Tuning() {}

    static void start(MinecraftServer server) {
        integrated = !server.isDedicatedServer();
    }

    public static boolean integrated() {
        return integrated;
    }

    private static int cores() {
        return Runtime.getRuntime().availableProcessors();
    }

    /**
     * Threads that make preview terrain and stand-in contents. The render thread, the server thread, chunk meshing and
     * vanilla's own generation run next to them in singleplayer, so small CPUs get fewer.
     */
    public static int previewThreads() {
        int c = Config.PREVIEW_THREADS.get();
        if (c > 0) {
            return c;
        }
        if (!integrated) {
            return 4;
        }
        int n = cores();
        return n <= 4 ? 2 : n <= 6 ? 3 : n <= 12 ? 4 : 6;
    }

    /**
     * Java priority of a preview worker for a job of this class. In singleplayer what is only looked at gets the priority
     * of Sodium's meshing threads (Windows: below normal). At normal priority it took the CPU from them on a busy PC: the
     * client had the chunks but drew none. What the server thread may wait for stays at normal.
     */
    public static int workerPriority(int cls) {
        return integrated && cls >= net.stratrixa.skimview.standin.BuildPool.CLASS_VISUAL ? 3 : Thread.NORM_PRIORITY;
    }

    /** Threads that turn saved chunks into packets. */
    public static int workerThreads() {
        int c = Config.WORKER_THREADS.get();
        return c > 0 ? c : integrated && cores() <= 4 ? 1 : 2;
    }

    /**
     * Packets one player gets per tick. A player crossing v chunks per second sees about v * (2 * view + 3) new chunks
     * per second; half as many again leaves room to catch up. 16 is enough for a view of 12 at 100 m/s, not for 32.
     */
    static int sendsPerTick(double chunksPerSecond, int viewDistance) {
        int c = Config.MAX_SENDS_PER_TICK.get();
        if (c > 0) {
            return c;
        }
        int need = (int) Math.ceil(chunksPerSecond * (2 * viewDistance + 3) / 20.0 * 1.5);
        return Math.max(16, Math.min(64, need));
    }

    /** Requests of one player under way: about 4 ticks' worth, so the pipeline stays full between two scans. */
    static int inFlight(double chunksPerSecond, int viewDistance) {
        int c = Config.MAX_IN_FLIGHT.get();
        return c > 0 ? c : Math.max(64, Math.min(256, 4 * sendsPerTick(chunksPerSecond, viewDistance)));
    }
}
