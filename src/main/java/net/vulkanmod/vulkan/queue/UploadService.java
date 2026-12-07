package net.vulkanmod.vulkan.queue;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the one upload service.
 * <ul>
 *   <li>BEFORE THE FRAME: every copy that may land before the frame is recorded into ONE batch per queue: the transfer batch
 *       (buffers: chunk meshes, indirect commands, api-4 pre-frame uploads, device-local buffer writes and grows) and the
 *       graphics batch (images: texture uploads with their layout changes; images are EXCLUSIVE to the graphics family).
 *       {@link #submitAll} submits both (graphics first, then transfer) and the next frame submit waits the transfer batch on
 *       the GPU at the upload stages; the graphics batch precedes the frame in submission order with its own barriers.
 *       Called at preInitFrame, at endFrame before the frame submit, and by blocking syncs. Was four private submit paths
 *       (UploadManager, ImageUploadHelper, IndirectBuffer, one submit per TransferQueue.copyBufferCmd).</li>
 *   <li>INSIDE THE FRAME: copies that must land between two passes are recorded into the frame command buffer behind a
 *       barrier (VulkanImage.flushInFrame, api-4 in-stream / queued uploads through StagingBuffer.stageForFrame). Not here.</li>
 * </ul>
 * Render thread for recording; synchronized so a stray worker cannot interleave a submit.
 */
public final class UploadService {
    public static final UploadService INSTANCE = new UploadService();

    private CommandPool.CommandBuffer transfer, graphics;
    /** buffers written by the transfer batch since its last WAW barrier */
    private final LongOpenHashSet written = new LongOpenHashSet();
    /** runs right before the graphics batch is submitted (ImageUploadHelper: pending copies, read-only transitions) */
    private Runnable graphicsEpilogue = () -> {};

    /** stats: batch submits (one per queue per flush, was one per copy for device-local buffer writes) */
    public long statSubmits;

    private UploadService() {}

    public synchronized void setGraphicsEpilogue(Runnable r) {
        graphicsEpilogue = r;
    }

    /** the open transfer batch (begun on first use) */
    public synchronized VkCommandBuffer transferBatch() {
        if (transfer == null) transfer = DeviceManager.getTransferQueue().beginCommands();
        return transfer.getHandle();
    }

    /**
     * the open transfer batch for a copy / fill that writes {@code dstBuffer}: a second write into the same buffer in this
     * batch gets one TRANSFER -> TRANSFER barrier first (write-after-write), and the set restarts.
     */
    public synchronized VkCommandBuffer transferBatchWriting(long dstBuffer) {
        VkCommandBuffer cb = transferBatch();
        if (!written.add(dstBuffer)) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, barrier, null, null);
            }
            written.clear();
            written.add(dstBuffer);
        }
        return cb;
    }

    /** the open graphics batch (begun on first use) */
    public synchronized CommandPool.CommandBuffer graphicsBatch() {
        if (graphics == null) graphics = DeviceManager.getGraphicsQueue().beginCommands();
        return graphics;
    }

    public synchronized boolean graphicsOpen() {
        return graphics != null;
    }

    public synchronized boolean pending() {
        return transfer != null || graphics != null;
    }

    /** submits both batches: graphics first (it runs before the frame in submission order), then transfer (the frame waits it) */
    public synchronized void submitAll() {
        if (graphics != null) {
            CommandPool.CommandBuffer cb = graphics;
            try {
                graphicsEpilogue.run();
            } finally {
                // even if the epilogue throws, submit what is recorded now; a buffer left unsubmitted was
                // submitted frames later, after textures it references had been destroyed
                graphics = null;
                DeviceManager.getGraphicsQueue().submit(cb);
                Synchronization.INSTANCE.addCommandBuffer(cb);
                statSubmits++;
            }
        }
        if (transfer != null) {
            CommandPool.CommandBuffer cb = transfer;
            transfer = null;
            written.clear();
            DeviceManager.getTransferQueue().submitForFrame(cb);
            statSubmits++;
        }
    }
}
