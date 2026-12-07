package dev.elemore.vulkrow.frame.clock;

/**
 * the one frame clock.
 * <p>
 * One global submit serial; every submit on a queue takes the next serial ({@link #issue}) and signals that queue's
 * timeline semaphore with it, so each queue's timeline rises in submission order and "queue Q finished serial S" is one
 * counter read ({@link #isDone}). A FRAME is one graphics submit of the frame command buffer: frames are numbered from 1
 * in submission order ({@link #frameSubmitted}); the frame being recorded (or the next one, between frames) is
 * {@link #openFrame}. Everything a frame reads that was recorded elsewhere (upload batches on the transfer queue, the
 * graphics-queue batch before it) was submitted before it and is waited by it on the GPU, so "frame F finished" implies
 * every upload submitted before frame F finished. That is the default retirement tag of the {@link Graveyard}.
 * <p>
 * "Frames in flight" is a LATENCY limit ({@link #setLatency}, 1..{@link #RING}): before frame F records, frame
 * F - latency has finished ({@link #beginFrame}). Per-frame copies (command buffers, acquire semaphores, per-frame host
 * arenas, descriptor pools) exist {@link #RING} times for the whole session and are indexed by {@link #slot}; frame F's
 * slot was last used by frame F - RING, finished because latency <= RING. So the latency changes at any frame with no
 * device idle and no resize of any per-frame array.
 * <p>
 * Pure bookkeeping: the GPU side (timeline counters, waits) is a {@link Backend}; offline tests drive a fake one.
 * Render thread for the frame calls; {@link #issue} and the queries are thread safe.
 */
public final class FrameClock {
    public static final int GRAPHICS = 0, TRANSFER = 1, COMPUTE = 2, QUEUES = 3;
    /** per-frame copies held for the whole session = the largest latency the options allow (FrameSlots.MAX) */
    public static final int RING = 5;
    /** frames whose serial is remembered; older frames are finished by construction (each frame waited frame - latency) */
    private static final int HISTORY = 64;
    /** a wait never blocks forever; a GPU that does not finish in this time is hung or lost */
    public static final long TIMEOUT_NS = Long.getLong("vulkrow.fenceTimeoutS", 10L) * 1_000_000_000L;

    public interface Backend {
        /** the value queue {@code q}'s timeline has reached (vkGetSemaphoreCounterValue) */
        long completed(int q);

        /** blocks until queue {@code q}'s timeline reaches {@code value}; false on timeout (vkWaitSemaphores) */
        boolean await(int q, long value, long timeoutNs);
    }

    private final Backend backend;
    private long serial;
    private final long[] issued = new long[QUEUES];
    private final long[] known = new long[QUEUES];
    private long submittedFrames;
    private final long[] frameSerials = new long[HISTORY];
    private int latency = 2;

    /** stats: blocking waits outside frame pacing (readbacks, mid-frame flushes, staging exhaustion); goal 0 in play */
    public long statStallWaits, statStallNs;
    /** stats: frame-pacing waits that blocked (GPU-bound frames; expected) */
    public long statPacingWaits, statPacingNs;

    public FrameClock(Backend backend) {
        this.backend = backend;
    }

    /** the next serial, for one submit on queue {@code q} (signal q's timeline with it in that submit) */
    public synchronized long issue(int q) {
        long s = ++serial;
        issued[q] = s;
        return s;
    }

    /** highest serial issued on {@code q} (0 = none) */
    public synchronized long issued(int q) {
        return issued[q];
    }

    /** highest serial issued on any queue */
    public synchronized long lastSerial() {
        return serial;
    }

    /** the frame the render thread records now, or the next one between frames (frames count from 1) */
    public synchronized long openFrame() {
        return submittedFrames + 1;
    }

    public synchronized long submittedFrames() {
        return submittedFrames;
    }

    /** the per-frame copy index of the open frame (stable from beginFrame to its submit) */
    public synchronized int slot() {
        return (int) ((submittedFrames + 1) % RING);
    }

    public synchronized int latency() {
        return latency;
    }

    /** frames in flight, applied at the next {@link #beginFrame}; no device idle (clamped to 1..RING) */
    public synchronized void setLatency(int frames) {
        latency = Math.max(1, Math.min(RING, frames));
    }

    /** the open frame's graphics submit was made with {@code serial} (from {@link #issue}(GRAPHICS)) */
    public synchronized void frameSubmitted(long serial) {
        submittedFrames++;
        frameSerials[(int) (submittedFrames % HISTORY)] = serial;
    }

    /** the serial frame {@code f} was submitted with; 0 if not submitted or forgotten */
    public synchronized long frameSerial(long f) {
        if (f < 1 || f > submittedFrames || f <= submittedFrames - HISTORY) return 0;
        return frameSerials[(int) (f % HISTORY)];
    }

    /** queue {@code q}'s timeline value (cached; reads the GPU counter) */
    public long completed(int q) {
        long v = backend.completed(q);
        synchronized (this) {
            if (v > known[q]) known[q] = v;
            return known[q];
        }
    }

    public boolean isDone(int q, long serial) {
        synchronized (this) {
            if (serial <= known[q]) return true;
        }
        return serial <= completed(q);
    }

    /** frame {@code f} has finished on the GPU (false while it is open or not yet submitted) */
    public boolean frameDone(long f) {
        long s;
        synchronized (this) {
            if (f < 1) return true;
            if (f > submittedFrames) return false;
            if (f <= submittedFrames - HISTORY) return true;
            s = frameSerials[(int) (f % HISTORY)];
        }
        return isDone(GRAPHICS, s);
    }

    /**
     * Frame start, before anything is recorded: waits (frame pacing) until frame {@code openFrame - latency} finished.
     * That also frees the open frame's slot (last used by openFrame - RING).
     */
    public void beginFrame() {
        long f;
        synchronized (this) {
            f = submittedFrames + 1 - latency;
        }
        if (f < 1 || frameDone(f)) return;
        long t0 = System.nanoTime();
        await(GRAPHICS, frameSerial(f));
        statPacingWaits++;
        statPacingNs += System.nanoTime() - t0;
    }

    /** blocks until frame {@code f} finished (counted as a stall); the open frame cannot be awaited */
    public void awaitFrame(long f) {
        if (frameDone(f)) return;
        long s = frameSerial(f);
        if (s == 0) throw new IllegalStateException("frame " + f + " was not submitted (open frame " + openFrame() + ")");
        stall(GRAPHICS, s);
    }

    /** blocks until queue {@code q} finished {@code serial} (counted as a stall) */
    public void awaitSerial(int q, long serial) {
        if (isDone(q, serial)) return;
        stall(q, serial);
    }

    /** blocks until everything submitted on every queue finished (counted as a stall when it blocks) */
    public void awaitAll() {
        for (int q = 0; q < QUEUES; q++) awaitSerial(q, issued(q));
    }

    private void stall(int q, long s) {
        long t0 = System.nanoTime();
        await(q, s);
        statStallWaits++;
        statStallNs += System.nanoTime() - t0;
    }

    private void await(int q, long s) {
        if (!backend.await(q, s, TIMEOUT_NS))
            throw new IllegalStateException("Vulkrow: queue " + q + " did not reach serial " + s + " within " + TIMEOUT_NS / 1_000_000_000L
                    + " s (GPU hung or device lost); stopping instead of waiting forever");
        completed(q);
    }

    public String stats() {
        return "frames " + submittedFrames + " latency " + latency + " serial " + serial + " pacing waits " + statPacingWaits
                + " (" + statPacingNs / 1_000_000L + " ms) stalls " + statStallWaits + " (" + statStallNs / 1_000_000L + " ms)";
    }
}
