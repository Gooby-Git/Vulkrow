package net.vulkanmod.vulkan;

import dev.elemore.vulkrow.frame.clock.FrameClock;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.queue.GpuClock;

import java.util.ArrayDeque;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Upload command buffers and their completion, on the frame clock (was fence-polled epochs).
 * <p>
 * Every upload submit signals its queue's timeline with a clock serial (Queue.submit). A submitted upload command buffer is
 * recycled once its serial finished ({@link #poll}, frame start, no wait). Upload batches the frame must see register a
 * frame wait ({@link #addFrameWait}); the next frame submit waits the highest serial per queue on the GPU
 * ({@link #takeUploadWaits}). Staging ring epochs close with the frame that consumes them ({@link #endEpoch}: epoch -> the
 * open frame) and complete when that frame finished: the frame was submitted after every upload of the epoch and waits
 * them, so its completion covers them. Blocking waits ({@link #waitFences}, {@link #waitOldest}) remain for real
 * synchronous needs (readbacks, swapchain recreation, staging budget exhausted) and count as clock stalls.
 */
public class Synchronization {
    public static final Synchronization INSTANCE = new Synchronization();

    /** submitted upload command buffers in submission order, recycled when their serial finished */
    private final ArrayDeque<CommandPool.CommandBuffer> inFlight = new ArrayDeque<>();
    /** per clock queue: the highest upload serial the next frame submit must wait (0 = none) */
    private final long[] frameWaits = new long[FrameClock.QUEUES];
    /** closed staging-ring epochs: {epoch id, the frame that consumed it} */
    private final ArrayDeque<long[]> epochs = new ArrayDeque<>();

    Synchronization() {}

    private static FrameClock clock() {
        return GpuClock.clock();
    }

    /** a submitted upload command buffer (Queue.submit set its serial): recycled once that serial finished */
    public synchronized void addCommandBuffer(CommandPool.CommandBuffer commandBuffer) {
        this.inFlight.addLast(commandBuffer);
    }

    /** an upload submit on clock queue {@code q} with {@code serial}: the next frame submit waits for it */
    public synchronized void addFrameWait(int q, long serial) {
        if (serial > frameWaits[q]) frameWaits[q] = serial;
    }

    /**
     * the stages of the frame submit that wait for uploads: every stage that can read what the transfer queue wrote (buffers
     * for vertex/index fetch, indirect commands, uniform/storage reads in any shader stage incl. compute, transfer copies from them).
     * Attachment stages are excluded on purpose: nothing uploaded through the transfer queue is read there.
     */
    public static final int UPLOAD_WAIT_STAGES = VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
            | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
            | VK_PIPELINE_STAGE_TRANSFER_BIT;

    /**
     * Frame submit: {clock queues, serials} to wait on, one entry per queue with pending uploads (consumed). The graphics
     * queue is left out: its upload batches run before the frame in submission order and carry their own barriers.
     */
    public synchronized long[][] takeUploadWaits() {
        int n = 0;
        for (int q = 0; q < FrameClock.QUEUES; q++) if (q != FrameClock.GRAPHICS && frameWaits[q] > 0) n++;
        long[] queues = new long[n], vals = new long[n];
        int i = 0;
        for (int q = 0; q < FrameClock.QUEUES; q++) {
            if (q != FrameClock.GRAPHICS && frameWaits[q] > 0) {
                queues[i] = q;
                vals[i++] = frameWaits[q];
            }
            frameWaits[q] = 0;
        }
        return new long[][]{queues, vals};
    }

    /** End of frame: the upload command buffers of this frame are submitted; the staging epoch closes with the open frame. */
    public synchronized void endEpoch() {
        var ring = net.vulkanmod.vulkan.memory.buffer.StagingBuffer.ring();
        if (ring != null) epochs.addLast(new long[]{ring.endEpoch(), clock().openFrame()});
    }

    /** Frame start (after the clock's frame-pacing wait): recycles finished upload buffers and completes finished epochs. No wait. */
    public synchronized void poll() {
        FrameClock c = clock();
        while (!inFlight.isEmpty()) {
            CommandPool.CommandBuffer cb = inFlight.peekFirst();
            if (!c.isDone(cb.clockQueue(), cb.serial())) {
                // later buffers of another queue may be done: recycle them too (order matters only per queue)
                recycleDoneOutOfOrder(c);
                break;
            }
            inFlight.pollFirst().reset();
        }
        var ring = net.vulkanmod.vulkan.memory.buffer.StagingBuffer.ring();
        while (!epochs.isEmpty() && c.frameDone(epochs.peekFirst()[1])) {
            long e = epochs.pollFirst()[0];
            if (ring != null) ring.completed(e);
        }
    }

    private void recycleDoneOutOfOrder(FrameClock c) {
        if (inFlight.size() < 2) return;
        for (var it = inFlight.iterator(); it.hasNext(); ) {
            CommandPool.CommandBuffer cb = it.next();
            if (c.isDone(cb.clockQueue(), cb.serial())) {
                it.remove();
                cb.reset();
            }
        }
    }

    /**
     * Blocks until the oldest closed epoch's frame finished (staging budget exhausted) and completes it. With no closed epoch,
     * waits for every submitted upload buffer: the open epoch's upload copies are then done (its frame still records), so the
     * ring may reuse its blocks that no frame command buffer reads. Returns false if nothing could be waited.
     */
    public synchronized boolean waitOldest() {
        var ring = net.vulkanmod.vulkan.memory.buffer.StagingBuffer.ring();
        FrameClock c = clock();
        long[] e = epochs.peekFirst();
        if (e != null && e[1] <= c.submittedFrames()) {
            c.awaitFrame(e[1]);
            poll();
            return true;
        }
        if (inFlight.isEmpty()) return false;
        waitFences();
        if (ring != null) ring.uploadsCompleted(ring.epoch());
        return true;
    }

    /**
     * Blocking: waits for every upload command buffer submitted so far, and recycles them. Does NOT
     * complete epochs whose frame may still run (their staging is still read by that frame); those complete in {@link #poll}.
     */
    public synchronized void waitFences() {
        FrameClock c = clock();
        long[] last = new long[FrameClock.QUEUES];
        for (CommandPool.CommandBuffer cb : inFlight) last[cb.clockQueue()] = Math.max(last[cb.clockQueue()], cb.serial());
        for (int q = 0; q < FrameClock.QUEUES; q++) if (last[q] > 0) c.awaitSerial(q, last[q]);
        poll();
    }

    /** the device was waited idle (vkDeviceWaitIdle): every submitted buffer and frame finished */
    public synchronized void deviceIdle() {
        poll();
    }

    /** submitted upload buffers not yet recycled (tests, memStats) */
    public synchronized int inFlightBuffers() {
        return inFlight.size();
    }
}
