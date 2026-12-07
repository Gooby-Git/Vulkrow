package dev.elemore.vulkrow.frame.clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

/**
 * the one deferred-destroy list, replacing MemoryManager's per-slot
 * and epoch lists and Synchronization's epochs.
 * <ul>
 *   <li>{@link #retire(Runnable)}: tagged with the {@link FrameClock#openFrame open frame}; destroyed once that frame
 *       finished. Anything recorded before the retirement (the open frame's command buffer, upload batches submitted
 *       before that frame, which it waits on) has then finished.</li>
 *   <li>{@link #retireOn}: tagged with one queue serial (work on another queue that no frame waits on).</li>
 *   <li>{@link #retireAfterPresent}: a retired swapchain and its binary acquire / present semaphores. A present cannot
 *       signal a timeline, so these wait for a present fence (VK_EXT_swapchain_maintenance1) when there is one, and
 *       otherwise for {@link #queueIdle} (the queue-idle wait a swapchain recreate does). Never for a timeline value.</li>
 * </ul>
 * {@link #collect} (frame start) destroys what is finished, in retirement order per tag kind, outside the lock (a destroy
 * may retire more). {@link #drainAll} is for shutdown after vkDeviceWaitIdle.
 */
public final class Graveyard {
    private record Grave(long tag, int queue, Runnable destroy) {}

    private record PresentGrave(BooleanSupplier presentDone, Runnable destroy) {}

    private final FrameClock clock;
    /** frame-tagged, tags non-decreasing (openFrame only rises) */
    private final ArrayDeque<Grave> byFrame = new ArrayDeque<>();
    private final ArrayList<Grave> bySerial = new ArrayList<>();
    private final ArrayList<PresentGrave> byPresent = new ArrayList<>();
    private final ArrayList<Runnable> ready = new ArrayList<>();
    private boolean collecting;

    public long statDestroyed;

    public Graveyard(FrameClock clock) {
        this.clock = clock;
    }

    /** destroy once the open frame (and everything submitted before it) finished */
    public synchronized void retire(Runnable destroy) {
        byFrame.addLast(new Grave(clock.openFrame(), FrameClock.GRAPHICS, destroy));
    }

    /** destroy once queue {@code q} finished {@code serial} */
    public synchronized void retireOn(int q, long serial, Runnable destroy) {
        bySerial.add(new Grave(serial, q, destroy));
    }

    /**
     * a swapchain / its binary semaphores: destroyed when {@code presentDone} reports its last present finished (present
     * fence), or at the next {@link #queueIdle}; pass null when the device has no present fence.
     */
    public synchronized void retireAfterPresent(BooleanSupplier presentDone, Runnable destroy) {
        byPresent.add(new PresentGrave(presentDone, destroy));
    }

    /** frame start: destroys every finished grave */
    public void collect() {
        ArrayList<Runnable> run;
        synchronized (this) {
            if (collecting) return; // a destroy that collects again
            while (!byFrame.isEmpty() && clock.frameDone(byFrame.peekFirst().tag()))
                ready.add(byFrame.pollFirst().destroy());
            for (int i = 0; i < bySerial.size(); ) {
                Grave g = bySerial.get(i);
                if (clock.isDone(g.queue(), g.tag())) {
                    ready.add(g.destroy());
                    bySerial.set(i, bySerial.get(bySerial.size() - 1));
                    bySerial.remove(bySerial.size() - 1);
                } else i++;
            }
            for (int i = 0; i < byPresent.size(); ) {
                PresentGrave g = byPresent.get(i);
                if (g.presentDone() != null && g.presentDone().getAsBoolean()) {
                    ready.add(g.destroy());
                    byPresent.remove(i);
                } else i++;
            }
            if (ready.isEmpty()) return;
            run = new ArrayList<>(ready);
            ready.clear();
            collecting = true;
        }
        try {
            runAll(run);
        } finally {
            synchronized (this) {
                collecting = false;
            }
        }
    }

    /**
     * the device was waited idle (swapchain recreate): present-retired objects WITHOUT a present fence are free now (the
     * pre-maintenance1 rule); those with a fence keep waiting for it (the presentation engine is not covered by a device idle).
     */
    public void queueIdle() {
        ArrayList<Runnable> run = new ArrayList<>();
        synchronized (this) {
            for (var it = byPresent.iterator(); it.hasNext(); ) {
                PresentGrave g = it.next();
                if (g.presentDone() == null) {
                    run.add(g.destroy());
                    it.remove();
                }
            }
        }
        runAll(run);
        collect();
    }

    /** shutdown / tests: the device is idle and nothing records: destroys everything */
    public void drainAll() {
        while (true) {
            ArrayList<Runnable> run = new ArrayList<>();
            synchronized (this) {
                for (Grave g : byFrame) run.add(g.destroy());
                for (Grave g : bySerial) run.add(g.destroy());
                for (PresentGrave g : byPresent) run.add(g.destroy());
                byFrame.clear();
                bySerial.clear();
                byPresent.clear();
            }
            if (run.isEmpty()) return;
            runAll(run);
        }
    }

    private void runAll(ArrayList<Runnable> run) {
        RuntimeException first = null;
        for (Runnable r : run) {
            try {
                r.run();
                statDestroyed++;
            } catch (RuntimeException e) { // one failing destroy must not leak the rest
                if (first == null) first = e;
            }
        }
        if (first != null) throw first;
    }

    public synchronized int pending() {
        return byFrame.size() + bySerial.size() + byPresent.size();
    }

    public synchronized String summary() {
        return "graveyard frame " + byFrame.size() + " serial " + bySerial.size() + " present " + byPresent.size() + " destroyed " + statDestroyed;
    }
}
