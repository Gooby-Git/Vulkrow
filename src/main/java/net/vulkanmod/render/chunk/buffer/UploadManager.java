package net.vulkanmod.render.chunk.buffer;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.buffer.StagingBuffer;
import net.vulkanmod.vulkan.queue.UploadService;
import net.vulkanmod.vulkan.queue.TransferQueue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.*;

public class UploadManager {
    public static UploadManager INSTANCE;

    public static void createInstance() {
        INSTANCE = new UploadManager();
    }

    // buffer uploads record into the upload service's transfer batch (one submit per flush for every buffer
    // writer, the frame waits it on the GPU); this class keeps the chunk-upload staging logic.
    private static final UploadService SERVICE = UploadService.INSTANCE;

    /** submits the pending upload batches (UploadService.submitAll) */
    public void submitUploads() {
        SERVICE.submitAll();
    }

    public void recordUpload(Buffer buffer, long dstOffset, long bufferSize, ByteBuffer src) {
        // perf/uploads: mesh data a worker already wrote into ring staging is copied from there (no render-thread memcpy);
        // anything else is staged now. Never a mid-frame fence wait (unless the staging budget is exhausted).
        long t0 = dev.elemore.vulkrow.diag.UploadStats.ON ? System.nanoTime() : 0;
        var ring = StagingBuffer.ring();
        long addr = org.lwjgl.system.MemoryUtil.memAddress(src);
        var staged = ring.tracked(addr);
        if (staged != null && staged.size < bufferSize)
            staged = null;
        var alloc = staged != null ? staged : StagingBuffer.stage(bufferSize, 4, addr);
        if (dev.elemore.vulkrow.diag.UploadStats.ON) {
            dev.elemore.vulkrow.diag.UploadStats.chunkBytes += bufferSize;
            if (staged != null) dev.elemore.vulkrow.diag.UploadStats.workerStagedBytes += bufferSize;
        }

        VkCommandBuffer commandBuffer = SERVICE.transferBatchWriting(buffer.getId());

        TransferQueue.uploadBufferCmd(commandBuffer, alloc.bufferId, alloc.offset, buffer.getId(), dstOffset, bufferSize);
        ring.consumed(alloc);
        if (t0 != 0) dev.elemore.vulkrow.diag.UploadStats.chunkUploadNs += System.nanoTime() - t0;
    }

    /**
     * vkCmdFillBuffer into this batch (submitted before the frame, which waits on it). Used to zero a fresh
     * buffer so no shader reads recycled device memory. {@code size} is a multiple of 4 (or VK_WHOLE_SIZE).
     */
    public void fillBuffer(Buffer buffer, long dstOffset, long size, int value) {
        VkCommandBuffer commandBuffer = SERVICE.transferBatchWriting(buffer.getId());
        vkCmdFillBuffer(commandBuffer, buffer.getId(), dstOffset, size, value);
    }

    public void copyBuffer(Buffer src, Buffer dst) {
        copyBuffer(src, 0, dst, 0, src.getBufferSize());
    }

    public void copyBuffer(Buffer src, long srcOffset, Buffer dst, long dstOffset, long size) {
        VkCommandBuffer commandBuffer = SERVICE.transferBatchWriting(dst.getId()); // WAW barrier if dst was written in this batch

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
            barrier.sType$Default();

            VkBufferMemoryBarrier.Buffer bufferMemoryBarriers = VkBufferMemoryBarrier.calloc(1, stack);
            VkBufferMemoryBarrier bufferMemoryBarrier = bufferMemoryBarriers.get(0);
            bufferMemoryBarrier.sType$Default();
            // calloc leaves both family indices at 0; the buffers are CONCURRENT (MemoryManager.createBuffer), where
            // barriers must name VK_QUEUE_FAMILY_IGNORED.
            bufferMemoryBarrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            bufferMemoryBarrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            bufferMemoryBarrier.buffer(src.getId());
            bufferMemoryBarrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            bufferMemoryBarrier.dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            bufferMemoryBarrier.size(VK_WHOLE_SIZE);

            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0,
                    barrier,
                    bufferMemoryBarriers,
                    null);
        }

        TransferQueue.uploadBufferCmd(commandBuffer, src.getId(), srcOffset, dst.getId(), dstOffset, size);
    }

    /**
     * one barrier on {@code src} and ONE vkCmdCopyBuffer with {@code n}
     * regions, each at the same offset in both buffers.
     */
    public void copyRegions(Buffer src, Buffer dst, long[] offsets, long[] sizes, int n) {
        if (n <= 0) return;
        VkCommandBuffer commandBuffer = SERVICE.transferBatchWriting(dst.getId()); // WAW barrier if dst was written in this batch

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
            barrier.get(0).sType$Default()
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED) // CONCURRENT buffers (see copyBuffer)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(src.getId())
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    .size(VK_WHOLE_SIZE);
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                    null, barrier, null);

            boolean heap = n > 256; // VkBufferCopy is 24 bytes: keep big lists off the 64 KiB MemoryStack
            org.lwjgl.vulkan.VkBufferCopy.Buffer regions = heap ? org.lwjgl.vulkan.VkBufferCopy.malloc(n) : org.lwjgl.vulkan.VkBufferCopy.malloc(n, stack);
            try {
                for (int i = 0; i < n; i++)
                    regions.get(i).srcOffset(offsets[i]).dstOffset(offsets[i]).size(sizes[i]);
                vkCmdCopyBuffer(commandBuffer, src.getId(), dst.getId(), regions);
            } finally {
                if (heap) regions.free();
            }
        }

    }

    public void syncUploads() {
        submitUploads();

        Synchronization.INSTANCE.waitFences();
    }

}
