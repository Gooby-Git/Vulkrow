package net.vulkanmod.vulkan.memory.buffer;

import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.chunk.util.Util;
import net.vulkanmod.render.texture.ImageUploadHelper;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.system.libc.LibCString.nmemcpy;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Host-visible upload source.
 * <p>
 * Vulkrow invariant for the SHARED per-frame staging buffers ({@code Vulkan.getStagingBuffer()}): every
 * command that reads one is recorded into an UPLOAD command buffer (UploadManager, ImageUploadHelper, the transfer
 * queue, IndirectBuffer) that is registered with {@link Synchronization}, never into the frame command buffer
 * ({@code Renderer.getCommandBuffer()}). A shared staging buffer is reset only after every such command buffer has
 * been submitted and its fence waited ({@link #flushConsumersAndReset()} from Renderer.waitFences, or the overflow
 * path), so the reset can happen at any point of the frame, including before the frame command buffer is submitted.
 * Frame-buffer copies (uploadInFrame) must use a private {@code new StagingBuffer(size)} +
 * {@code scheduleFree()}. {@link #checkConsumer} enforces this at every recording site: an assert under -ea, a
 * once-only error log otherwise.
 */
public class StagingBuffer extends Buffer {
    private static final long DEFAULT_SIZE = 64 * 1024 * 1024;

    private static volatile boolean violationLogged;

    /** True for the per-frame buffers owned by {@code Vulkan}; private staging buffers may be read by any buffer. */
    boolean shared;

    public void markShared() {
        this.shared = true;
    }

    public boolean isShared() {
        return this.shared;
    }

    /**
     * Vulkrow: call wherever a copy that reads {@code srcBuffer} is recorded into {@code commandBuffer}.
     * Cheap: one array scan of the frame-count shared buffers, only when the target is the frame command buffer.
     */
    public static void checkConsumer(org.lwjgl.vulkan.VkCommandBuffer commandBuffer, long srcBuffer) {
        // perf/uploads: ring staging may be read by any command buffer of the current epoch (upload or frame: blocks are
        // released only after both finished), but never once its block went back to the pool.
        var ring = RING;
        if (ring == null || srcBuffer == 0L)
            return;
        if (ring.isRingBuffer(srcBuffer) && !ring.isLiveBlock(srcBuffer))
            reportViolation("a copy reads a staging block that was already released to the pool (use after release)");
    }

    static void reportViolation(String what) {
        if (!violationLogged) {
            violationLogged = true;
            net.vulkanmod.Initializer.LOGGER.error("Vulkrow staging invariant broken: {}", what, new Throwable("recorded here"));
        }
        assert false : "Vulkrow staging invariant broken: " + what;
    }

    // ---------------------------------------------------------------- perf/uploads: chained staging ring

    private static net.vulkanmod.vulkan.memory.staging.StagingRing RING;
    public static final long RING_BLOCK = Long.getLong("vulkrow.stagingBlockMB", 16L) << 20;
    public static final long RING_BUDGET = Long.getLong("vulkrow.stagingBudgetMB", 256L) << 20;

    private record RingBlock(StagingBuffer buffer) implements net.vulkanmod.vulkan.memory.staging.StagingRing.Block {
        @Override public long bufferId() { return buffer.getId(); }
        @Override public long address() { return buffer.dataPtr; }
        @Override public long size() { return buffer.getBufferSize(); }
    }

    public static net.vulkanmod.vulkan.memory.staging.StagingRing ring() {
        return RING;
    }

    /** offline tests run the epoch machinery (Synchronization + MemoryManager deferred frees) on a device-less ring. */
    public static void setRingForTest(net.vulkanmod.vulkan.memory.staging.StagingRing ring) {
        RING = ring;
    }

    /** Creates the ring (device up). Blocks are host-visible, persistently mapped StagingBuffers. */
    public static void initRing() {
        if (RING != null) return;
        RING = new net.vulkanmod.vulkan.memory.staging.StagingRing(new net.vulkanmod.vulkan.memory.staging.StagingRing.Factory() {
            @Override
            public net.vulkanmod.vulkan.memory.staging.StagingRing.Block create(long size) {
                StagingBuffer b = new StagingBuffer(size);
                b.markShared();
                return new RingBlock(b);
            }

            @Override
            public void destroy(net.vulkanmod.vulkan.memory.staging.StagingRing.Block block) {
                ((RingBlock) block).buffer.scheduleFree(); // its readers finished; deferred free is the safe default
            }
        }, RING_BLOCK, RING_BUDGET);
    }

    /**
     * Render thread: copies {@code size} bytes from {@code src} into ring staging and returns the reservation; the caller
     * records the copy from {@code (bufferId, offset)} and then calls {@code ring().consumed(alloc)}. Never waits unless
     * the staging budget is exhausted (then it submits the pending uploads and waits for the oldest epoch; counted).
     */
    public static net.vulkanmod.vulkan.memory.staging.StagingRing.Alloc stage(long size, int align, long src) {
        var ring = RING;
        var a = ring.reserve(size, align);
        // R3FIX: back-pressure, never a world close for staging. Each round submits the pending upload batches
        // and waits for the oldest submitted frame on the frame clock (Synchronization.waitOldest); once nothing is left
        // in flight the device is waited idle and the open epoch's upload-only blocks are reused. Workers hold at most
        // half the ring's blocks (StagingRing), so this normally finds room; if the open frame itself still holds the
        // rest, a spill block over the budget (released with its epoch) takes the upload. Only an upload larger than the
        // whole budget (or a spill past twice the budget) reaches the memory guard.
        if (a == null) a = backPressure(ring, size, align);
        nmemcpy(a.address, src, size);
        return a;
    }

    private static boolean spillLogged;
    /** R3FIX: the epoch in which the waits last found nothing and a spill was granted (-1 = none) */
    private static long spillEpoch = -1;

    /** R3FIX: {@link #stage}'s slow path when the ring refuses; returns a reservation or throws through the memory guard. */
    private static net.vulkanmod.vulkan.memory.staging.StagingRing.Alloc backPressure(net.vulkanmod.vulkan.memory.staging.StagingRing ring, long size, int align) {
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) { // perf/frame-attrib
            dev.elemore.vulkrow.diag.SlowFrames.count(dev.elemore.vulkrow.diag.SlowFrames.Counter.STAGING_WAITS, 1);
            dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.STAGING_WAIT);
        }
        try {
            // the waits already found nothing in this epoch (a spill is live): spill again instead of one device-wide
            // stall per upload (the waits run again only if that spill is refused)
            net.vulkanmod.vulkan.memory.staging.StagingRing.Alloc a = spillEpoch == ring.epoch() ? ring.reserveSpill(size, align) : null;
            if (a != null && dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.spillBlocks++;
            // an upload larger than the whole budget skips the waits: nothing can make it fit
            for (int round = 0; a == null && round < 8 && size <= RING_BUDGET; round++) {
                if (dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.stagingOverflows++;
                submitAllConsumers();
                boolean waited = Synchronization.INSTANCE.waitOldest();
                if (!waited) {
                    // never mark the open frame's epoch complete; with the device idle, only the upload
                    // copies of the open epoch are known finished: reuse the blocks no frame command buffer reads.
                    net.vulkanmod.vulkan.Vulkan.waitIdle();
                    Synchronization.INSTANCE.deviceIdle();
                    ring.uploadsCompleted(ring.epoch());
                }
                a = ring.reserve(size, align);
                if (!waited) break; // nothing was in flight: waiting again frees nothing more
            }
            if (a == null) {
                a = ring.reserveSpill(size, align);
                if (a != null) {
                    spillEpoch = ring.epoch();
                    if (dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.spillBlocks++;
                    if (!spillLogged) {
                        spillLogged = true;
                        net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: staging budget {} MB held by the open frame and deferred chunk meshes ({} reservations pending); "
                                + "spilling a {}-byte upload over the budget (logged once)", RING_BUDGET >> 20, ring.pendingReservations(), size);
                    }
                }
            }
            if (a == null) {
                dev.elemore.vulkrow.memory.MemoryGuard.outOfMemory("staging budget " + (RING_BUDGET >> 20) + " MB exhausted for a " + size
                        + "-byte upload (" + ring.pendingReservations() + " reservations pinned)");
                throw new dev.elemore.vulkrow.memory.MemoryGuard.VulkrowOutOfMemory("staging budget exhausted");
            }
            return a;
        } finally {
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.STAGING_WAIT);
        }
    }

    /**
     * UPLOAD-SYNC: the ONE staging path for copies recorded into the FRAME command buffer (in-frame image uploads,
     * VulkanImage.uploadInFrame / the flush; api-4 in-stream buffer uploads, VulkrowGpuDevice.uploadInFrame): ring
     * staging released only after the frame (consumedByFrame).
     */
    public static net.vulkanmod.vulkan.memory.staging.StagingRing.Alloc stageForFrame(long size, int align, long src) {
        var a = stage(size, align, src);
        RING.consumedByFrame(a);
        return a;
    }

    /**
     * End of frame (perf/uploads): submits every upload command buffer of this frame and closes the frame's epoch. No
     * wait: the ring releases the blocks once those command buffers and the frame have finished.
     */
    public static void flushConsumers() {
        if (dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.frame();
        submitAllConsumers();
        Synchronization.INSTANCE.endEpoch();
    }

    /** Blocking variant for real synchronous needs (readback, swapchain recreation): submit and wait for everything. */
    public static void flushConsumersAndReset() {
        submitAllConsumers();
        Synchronization.INSTANCE.waitFences();
    }

    /** every reader of ring staging recorded outside the frame is in the upload service's batches */
    public static void submitAllConsumers() {
        net.vulkanmod.vulkan.queue.UploadService.INSTANCE.submitAll();
    }

    public StagingBuffer() {
        this(DEFAULT_SIZE);
    }

    public StagingBuffer(long size) {
        super(VK_BUFFER_USAGE_TRANSFER_SRC_BIT, MemoryTypes.HOST_MEM);
        this.createBuffer(size);
    }

    public void copyBuffer(int size, ByteBuffer byteBuffer) {
        this.copyBuffer(size, MemoryUtil.memAddress(byteBuffer));
    }

    public void copyBuffer(int size, long scrPtr) {
        if (size > this.bufferSize) {
            throw new IllegalArgumentException("Upload size is greater than staging buffer size.");
        }

        if (size > this.bufferSize - this.usedBytes) {
            submitUploads();
        }

        nmemcpy(this.dataPtr + this.usedBytes, scrPtr, size);

        this.offset = this.usedBytes;
        this.usedBytes += size;
    }

    /** whether {@code size} bytes fit after aligning to {@code alignment}, without flushing. */
    public boolean fits(long size, int alignment) {
        long aligned = Util.align(this.usedBytes, Math.max(1, alignment));
        return aligned + size <= this.bufferSize;
    }

    public void align(int alignment) {
        long alignedOffset = Util.align(usedBytes, alignment);

        if (alignedOffset > this.bufferSize) {
            submitUploads();
            alignedOffset = 0;
        }

        this.usedBytes = alignedOffset;
    }

    private void submitUploads() {
        if (dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.stagingOverflows++;
        // Submit and wait all recorded uploads before resetting the buffer.
        // Vulkrow: includes IndirectBuffer's pending transfer buffer, which the base left unsubmitted here (its
        // copy would then read bytes the next writer had already overwritten).
        submitAllConsumers();
        Synchronization.INSTANCE.waitFences();

        this.reset();
    }
}
