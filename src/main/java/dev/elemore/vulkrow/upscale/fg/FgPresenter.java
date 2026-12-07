package dev.elemore.vulkrow.upscale.fg;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * the frame generation presenter. The render thread submits frame N (one command buffer that wrote BOTH swapchain images:
 * the generated picture between N-1 and N, and N itself, each with the GUI of N composited) and hands the two presents over
 * ({@link #submit}); a presenter thread shows the generated one, waits half a real-frame interval ({@link FgPacer}), then shows
 * the real one. The render thread goes on with N+1 at once. Order is fixed: every present of N comes before any present of N+1
 * (a job that arrives while the presenter still waits for N's real present cuts that wait short).
 * <p>
 * Swapchain rule: images acquired and not yet presented must stay {@code <= imageCount - minImageCount} (else an acquire with an
 * infinite timeout may never return). The render thread calls {@link #awaitAcquireRoom} before acquiring the two images of a
 * frame; it counts {@link #acquired} itself and the presenter counts presents back.
 * <p>
 * Allocation free after construction (a two-entry job ring, primitive fields, LockSupport park / unpark). One render thread,
 * one presenter thread. {@link #drain} before a swapchain recreate, a resize or shutdown: afterwards nothing is in flight.
 * With {@code threaded = false} (offline harness, -Dvulkrow.fg.presenterThread=false) {@link #submit} presents on the caller's thread.
 */
public final class FgPresenter implements AutoCloseable {
    /** one vkQueuePresentKHR (VkResult); the sink owns its queue lock */
    public interface Sink {
        int present(int imageIndex, long waitSemaphore, long presentFence);

        /** a present of a job was skipped (an earlier present of the job threw): its fence never reached the queue */
        default void skipped(long presentFence) {}
    }

    /** time source: the game uses System.nanoTime + park; the offline test a fake one */
    public interface Clock {
        long now();

        /** sleeps until {@code ns} or until {@code wake} returns true (checked at least every 200 us) */
        void sleepUntil(long ns, java.util.function.BooleanSupplier wake);
    }

    public static final Clock SYSTEM = new Clock() {
        @Override
        public long now() {
            return System.nanoTime();
        }

        @Override
        public void sleepUntil(long ns, java.util.function.BooleanSupplier wake) {
            long now;
            while ((now = System.nanoTime()) < ns - 300_000L) {
                if (wake.getAsBoolean()) return;
                LockSupport.parkNanos(Math.min(ns - 300_000L - now, 200_000L));
            }
            while (System.nanoTime() < ns) {
                if (wake.getAsBoolean()) return;
                Thread.onSpinWait();
            }
        }
    };

    private static final class Job {
        int genImage, realImage;
        long genSem, realSem, genFence, realFence;
        boolean generated, fifo;
    }

    private final Sink sink;
    private final Clock clock;
    public final FgPacer pacer = new FgPacer();
    private final Job[] ring = {new Job(), new Job()};
    private volatile long submitted, taken, done;
    private final AtomicInteger unpresented = new AtomicInteger();
    private final Thread thread;
    private volatile boolean running = true;
    private final java.util.function.BooleanSupplier newJob = () -> submitted != taken || !running;
    /** median real-frame interval as the presenter last saw it (published for the render thread: the pacer is the presenter's) */
    public volatile long interval;

    /** render thread: true while real frames come faster than the pacer's floor (a generated picture is worth showing) */
    public boolean interpolating() {
        long d = interval;
        return d > 0 && d <= pacer.floorNs;
    }

    /** last non-success VkResult of a present (0 = none since {@link #takeResult}) */
    private volatile int result;
    /** presents shown, generated pictures shown, real waits cut short by the next frame, submit waits for a free slot */
    public volatile long statPresents, statGenerated, statCatchUps, statSubmitWaits;
    /** offline check of the order: per present, the image index (ring of 64; test only) */
    public final int[] orderLog = new int[64];
    public final long[] timeLog = new long[64];
    public volatile int orderCount;

    public FgPresenter(Sink sink, Clock clock, boolean threaded) {
        this.sink = sink;
        this.clock = clock;
        if (threaded) {
            thread = new Thread(this::loop, "Vulkrow FG presenter");
            thread.setDaemon(true);
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        } else {
            thread = null;
        }
    }

    /** render thread: {@code n} images were just acquired (not yet presented) */
    public void acquired(int n) {
        unpresented.addAndGet(n);
    }

    /** render thread: an acquired image that will never reach {@link #submit} (the frame died) is given back by the caller */
    public void released(int n) {
        unpresented.addAndGet(-n);
    }

    public int unpresented() {
        return unpresented.get();
    }

    /**
     * Render thread, before acquiring {@code want} images: waits (bounded, 2 s) until {@code unpresented + want <= room}
     * ({@code room} = imageCount - minImageCount). Returns false when the room never came (the caller skips FG this frame).
     */
    public boolean awaitAcquireRoom(int want, int room) {
        if (want > room) return false;
        long limit = clock.now() + 2_000_000_000L;
        while (unpresented.get() + want > room) {
            if (thread == null || clock.now() > limit) return false;
            LockSupport.parkNanos(50_000L);
        }
        return true;
    }

    /**
     * Render thread, right after the frame's queue submit: present {@code genImage} then {@code realImage}. {@code generated}:
     * the first image holds an interpolated picture (false: a duplicate of the real frame, shown back to back with no wait).
     * The semaphores were signalled by the frame's submit; the fences are present fences or 0.
     */
    public void submit(int genImage, long genSem, long genFence, int realImage, long realSem, long realFence, boolean generated, boolean fifo) {
        long now = clock.now();
        if (thread == null) {
            Job j = ring[0];
            fill(j, genImage, genSem, genFence, realImage, realSem, realFence, generated, fifo);
            pacer.handoff(now);
            interval = pacer.interval();
            run(j, now);
            return;
        }
        if (submitted - done >= 2) { // both slots busy: the presenter is two frames behind (bounded wait, then go on waiting with a log)
            statSubmitWaits++;
            long limit = now + 2_000_000_000L;
            while (submitted - done >= 2 && running) {
                LockSupport.parkNanos(50_000L);
                if (clock.now() > limit) break;
            }
            while (submitted - done >= 2 && running) LockSupport.parkNanos(200_000L); // presents never stay blocked forever
        }
        Job j = ring[(int) (submitted & 1)];
        fill(j, genImage, genSem, genFence, realImage, realSem, realFence, generated, fifo);
        submitted++; // volatile write publishes the job
        LockSupport.unpark(thread);
    }

    private static void fill(Job j, int genImage, long genSem, long genFence, int realImage, long realSem, long realFence, boolean generated, boolean fifo) {
        j.genImage = genImage;
        j.genSem = genSem;
        j.genFence = genFence;
        j.realImage = realImage;
        j.realSem = realSem;
        j.realFence = realFence;
        j.generated = generated;
        j.fifo = fifo;
    }

    private void loop() {
        while (running) {
            if (taken == submitted) {
                LockSupport.parkNanos(1_000_000L);
                continue;
            }
            Job j = ring[(int) (taken & 1)];
            taken++;
            long now = clock.now();
            pacer.handoff(now);
            interval = pacer.interval();
            try {
                run(j, now);
            } catch (Throwable t) { // a present that throws must not kill the thread with frames queued behind it
                result = -1;
                dev.elemore.vulkrow.upscale.fg.FrameGenLog.once("presenter: present threw " + t);
            }
            done++;
        }
    }

    private void run(Job j, long now) {
        pacer.plan(now, j.fifo);
        if (j.generated && !j.fifo && pacer.genAt > now) clock.sleepUntil(pacer.genAt, newJob);
        try {
            one(j.genImage, j.genSem, j.genFence);
        } catch (Throwable t) { // the real present of this job will not happen: its fence goes back unpresented
            sink.skipped(j.realFence); // (both images stay acquired: unpresented keeps counting them until the recreate)
            throw t;
        }
        if (j.generated) statGenerated++;
        if (j.generated && !j.fifo) {
            if (submitted != taken) statCatchUps++;
            else clock.sleepUntil(pacer.realAt, newJob);
        }
        one(j.realImage, j.realSem, j.realFence);
        pacer.realPresented(clock.now());
    }

    private void one(int image, long sem, long fence) {
        int r = sink.present(image, sem, fence);
        unpresented.decrementAndGet();
        if (r != 0) result = r;
        int n = orderCount;
        orderLog[n & 63] = image;
        timeLog[n & 63] = clock.now();
        orderCount = n + 1;
        statPresents++;
    }

    /** the last non-success present result since the previous call (0 = none); render thread */
    public int takeResult() {
        int r = result;
        if (r != 0) result = 0;
        return r;
    }

    /** waits (bounded, 5 s) until every submitted job was presented; true when idle */
    public boolean drain() {
        if (thread == null) return true;
        long limit = System.nanoTime() + 5_000_000_000L;
        while (done != submitted) {
            LockSupport.unpark(thread);
            if (System.nanoTime() > limit) return false;
            LockSupport.parkNanos(100_000L);
        }
        return true;
    }

    public boolean idle() {
        return done == submitted;
    }

    @Override
    public void close() {
        drain();
        running = false;
        if (thread != null) {
            LockSupport.unpark(thread);
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
