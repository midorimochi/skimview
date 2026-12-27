package net.stratrixa.skimview.preview;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.stratrixa.skimview.standin.BuildPool;

/**
 * One request for a preview chunk packet. Its callback runs exactly once: with the packet, with an error, or (on
 * {@link #cancel()}) as cancelled. A preview that nobody waits for any more is not built.
 */
public final class PreviewTicket {
    /**
     * What the callback gets. {@code packet} is null when cancelled or failed. The times (System.nanoTime, 0 = did not
     * happen) are for diagnostics: when the build of the preview started and ended.
     */
    public record Outcome(@Nullable ClientboundLevelChunkWithLightPacket packet, int bytes, long buildNanos, boolean cancelled,
                          @Nullable Throwable error, long buildStart, long buildEnd) {
        Outcome(@Nullable ClientboundLevelChunkWithLightPacket packet, int bytes, long buildNanos, boolean cancelled, @Nullable Throwable error) {
            this(packet, bytes, buildNanos, cancelled, error, 0L, 0L);
        }
    }

    private static final Outcome CANCELLED = new Outcome(null, 0, 0, true, null);

    final long key;
    final boolean includeBlockEntities;
    final long created = System.nanoTime();
    /** Queue place of the work for this ticket (the preview build or the packet encoding); raised by {@link PreviewStore#promote}. */
    volatile int cls;
    volatile double score;
    /** The pool job this ticket currently waits for (a preview build or a packet encoding), or null. */
    @Nullable
    volatile BuildPool.Job job;
    private final Consumer<Outcome> callback;
    private final AtomicBoolean done = new AtomicBoolean();

    PreviewTicket(long key, int cls, double score, boolean includeBlockEntities, Consumer<Outcome> callback) {
        this.key = key;
        this.cls = cls;
        this.score = score;
        this.includeBlockEntities = includeBlockEntities;
        this.callback = callback;
    }

    /** The requester no longer wants it (the chunk left the view or the real one came). Calls back at once. */
    public void cancel() {
        deliver(CANCELLED);
    }

    boolean live() {
        return !done.get();
    }

    /** When the ticket was made (System.nanoTime; diagnostics). */
    public long created() {
        return created;
    }

    /** True if no worker has started on what this ticket waits for (diagnostics). */
    public boolean waiting() {
        BuildPool.Job j = job;
        return live() && j != null && j.isWaiting();
    }

    /** @return false if it had already been delivered or cancelled */
    boolean deliver(Outcome o) {
        if (!done.compareAndSet(false, true)) {
            return false;
        }
        job = null;
        callback.accept(o);
        return true;
    }
}
