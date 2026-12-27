package net.stratrixa.skimview.standin;

import java.lang.reflect.Method;
import java.util.Locale;
import net.stratrixa.skimview.SkimView;

/**
 * Linux only: the nice value of skimview's own worker threads, so that the work nobody waits for (preview and disk packets
 * for the view, stand-ins built well ahead) yields the CPU to the server thread. Linux ignores Java thread priorities;
 * this calls setpriority(PRIO_PROCESS, tid, nice) of the C library through JNA (shipped with Minecraft), found by
 * reflection. If anything is missing it logs once and does nothing. Other systems: nothing (Java priorities as before).
 */
public final class ThreadNice {
    private ThreadNice() {}

    private static volatile boolean tried;
    private static volatile boolean ok;
    private static Object fnSet, fnGet, fnTid;
    private static Method invokeInt;
    private static long tidSyscall = -1;

    /** Successful changes and failures (status). */
    public static volatile long changes, failures;

    private static synchronized void init() {
        if (tried) {
            return;
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("linux")) {
                return;
            }
            Class<?> fn = Class.forName("com.sun.jna.Function");
            Method get = fn.getMethod("getFunction", String.class, String.class);
            invokeInt = fn.getMethod("invokeInt", Object[].class);
            fnSet = get.invoke(null, "c", "setpriority");
            fnGet = get.invoke(null, "c", "getpriority");
            try {
                fnTid = get.invoke(null, "c", "gettid");
            } catch (Throwable t) {
                // glibc before 2.30: the system call
                String arch = System.getProperty("os.arch", "");
                tidSyscall = arch.equals("amd64") || arch.equals("x86_64") ? 186 : arch.equals("aarch64") ? 178 : -1;
                if (tidSyscall < 0) {
                    throw new IllegalStateException("no gettid on " + arch);
                }
                fnTid = get.invoke(null, "c", "syscall");
            }
            ok = true;
            SkimView.LOGGER.info("skimview: worker thread nice values can be set (JNA setpriority)");
        } catch (Throwable t) {
            SkimView.LOGGER.warn("skimview: cannot set the nice value of worker threads ({}); they keep the nice of the server", t.toString());
        } finally {
            tried = true;
        }
    }

    private static int tid() throws Exception {
        return tidSyscall < 0 ? (int) invokeInt.invoke(fnTid, (Object) new Object[0])
                : (int) invokeInt.invoke(fnTid, (Object) new Object[] {tidSyscall});
    }

    /**
     * Adds {@code add} to the nice value of the calling thread, once (an unprivileged process cannot lower it again).
     *
     * @return true if it was set
     */
    public static boolean lowerThisThread(int add) {
        if (add <= 0) {
            return false;
        }
        if (!tried) {
            init();
        }
        if (!ok) {
            return false;
        }
        try {
            int tid = tid();
            // getpriority returns the nice value itself on Linux (-1 is a valid value; errors are not told apart here)
            int cur = (int) invokeInt.invoke(fnGet, (Object) new Object[] {0, tid});
            int target = Math.max(-20, Math.min(19, cur + add));
            int rc = (int) invokeInt.invoke(fnSet, (Object) new Object[] {0, tid, target});
            if (rc == 0) {
                changes++;
                return true;
            }
            failures++;
        } catch (Throwable t) {
            failures++;
            StandIns.logOnce("setting the nice value of a worker thread failed", t);
        }
        return false;
    }

    /** True once a nice value could be set (Linux with JNA). */
    public static boolean available() {
        if (!tried) {
            init();
        }
        return ok;
    }

}
