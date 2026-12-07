package net.vulkanmod.render.texture;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.queue.UploadService;
import net.vulkanmod.vulkan.texture.VulkanImage;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Texture uploads: copy regions batched per (image, staging buffer) and the layout changes around them, recorded into the
 * upload service's graphics batch (no private command buffer or submit path any more; UploadService.submitAll
 * submits, running {@link #beforeSubmit} first).
 */
public class ImageUploadHelper {

    public static final ImageUploadHelper INSTANCE = new ImageUploadHelper();

    /** Vulkrow: images whose latest layout change is recorded in the open graphics batch. */
    private final ReferenceArrayList<VulkanImage> touched = new ReferenceArrayList<>();
    /** Vulkrow: membership for {@link #touched} (was a linear contains: O(n^2) for a join's thousands of images). */
    private final it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<VulkanImage> touchedSet = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
    /** Vulkrow: all read-only transitions of one submit as one barrier call, heap array reused. */
    private final net.vulkanmod.vulkan.texture.ImageBarrierBatch barriers = new net.vulkanmod.vulkan.texture.ImageBarrierBatch();

    // ---- copy regions batched per (image, staging buffer); spill staging instead of a mid-frame stall

    private VulkanImage pendingImage;
    private long pendingBuffer;
    private int pendingCount;
    private org.lwjgl.vulkan.VkBufferImageCopy.Buffer regions = org.lwjgl.vulkan.VkBufferImageCopy.calloc(64);
    /** Upload copies recorded as vkCmdCopyBufferToImage calls (for -Dvulkrow.uploadStats). */
    public long copyCommands;

    /** region array capacity, touched images and the staging ring (for -Dvulkrow.memStats). */
    public String memSummary() {
        var r = net.vulkanmod.vulkan.memory.buffer.StagingBuffer.ring();
        return "regions cap " + regions.capacity() + ", touched " + touched.size()
                + (r == null ? "" : ", staging ring " + (r.totalBytes() >> 20) + " MB (" + r.liveBlocks() + " live, " + r.pooledBlocks() + " pooled, " + r.pendingReservations() + " pending)");
    }

    /**
     * queue one buffer-to-image copy. Consecutive copies into the same image from the same staging buffer (an animated
     * sprite's mip chain, an atlas's sprites in one tick, a burst of DynamicTexture uploads) become ONE
     * vkCmdCopyBufferToImage with many regions. Pending regions are recorded before anything else is recorded into the
     * upload buffer ({@link #getOrStartCommandBuffer}) and at submit, so command order is unchanged.
     */
    public void queueCopy(VulkanImage image, long buffer, long bufferOffset, int mipLevel, int width, int height, int x, int y, int rowLength) {
        if (image == this.pendingImage && buffer == this.pendingBuffer && overlapsPending(mipLevel, width, height, x, y)) {
            // two regions of ONE vkCmdCopyBufferToImage must not overlap (VUID-vkCmdCopyBufferToImage-pRegions-00173):
            // record what is pending, then the second copy follows behind a TRANSFER -> TRANSFER barrier (below)
            flushPendingCopies();
        }
        if (image != this.pendingImage || buffer != this.pendingBuffer) {
            flushPendingCopies();
            this.pendingImage = image;
            this.pendingBuffer = buffer;
            // the image is already TRANSFER_DST = an earlier copy into it is in this command
            // buffer (before another image's copy, from another staging buffer, or an overlapping region): WAW without a barrier
            boolean copiedBefore = image.getCurrentLayout() == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            // layout change recorded now, before this image's first pending region
            try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                var cbh = startCommandBuffer().getHandle();
                image.transitionImageLayout(stack, cbh, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                if (copiedBefore) dev.elemore.vulkrow.glshim.ImageSync.transferWriteToTransferWrite(cbh);
            }
        }
        if (this.pendingCount == this.regions.capacity()) {
            var bigger = org.lwjgl.vulkan.VkBufferImageCopy.calloc(this.regions.capacity() * 2);
            org.lwjgl.system.MemoryUtil.memCopy(this.regions.address(), bigger.address(), (long) this.pendingCount * org.lwjgl.vulkan.VkBufferImageCopy.SIZEOF);
            this.regions.free();
            this.regions = bigger;
        }
        if ((this.pendingCount + 1) * 5 > this.pendingRects.length) this.pendingRects = java.util.Arrays.copyOf(this.pendingRects, this.pendingRects.length * 2);
        int ro = this.pendingCount * 5;
        this.pendingRects[ro] = mipLevel; this.pendingRects[ro + 1] = x; this.pendingRects[ro + 2] = y; this.pendingRects[ro + 3] = width; this.pendingRects[ro + 4] = height;
        var r = this.regions.get(this.pendingCount++);
        r.bufferOffset(bufferOffset).bufferRowLength(rowLength).bufferImageHeight(height);
        r.imageSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, mipLevel, 0, 1);
        r.imageOffset().set(x, y, 0);
        r.imageExtent().set(width, height, 1);
    }

    /** pending regions as {mip, x, y, w, h} (no allocation: LWJGL's Buffer.get(i) creates a wrapper per call) */
    private int[] pendingRects = new int[64 * 5];

    /** does a new region overlap a pending region of the same mip level (same image, same command)? */
    private boolean overlapsPending(int mipLevel, int width, int height, int x, int y) {
        int[] r = this.pendingRects;
        for (int i = 0, n = this.pendingCount * 5; i < n; i += 5) {
            if (r[i] != mipLevel) continue;
            if (x < r[i + 1] + r[i + 3] && r[i + 1] < x + width && y < r[i + 2] + r[i + 4] && r[i + 2] < y + height) return true;
        }
        return false;
    }

    /** Records the pending regions (one copy command). */
    public void flushPendingCopies() {
        if (this.pendingCount == 0) {
            this.pendingImage = null;
            return;
        }
        if (this.pendingImage.getId() == 0L) { // destroyed while its copies were pending: drop them, never copy into a null handle
            this.pendingCount = 0;
            this.pendingImage = null;
            return;
        }
        var cb = startCommandBuffer().getHandle();
        net.vulkanmod.vulkan.memory.buffer.StagingBuffer.checkConsumer(cb, this.pendingBuffer); // Vulkrow
        vkCmdCopyBufferToImage(cb, this.pendingBuffer, this.pendingImage.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                org.lwjgl.vulkan.VkBufferImageCopy.create(this.regions.address(), this.pendingCount));
        this.copyCommands++;
        this.pendingCount = 0;
        this.pendingImage = null;
        this.pendingBuffer = 0;
    }

    private CommandPool.CommandBuffer startCommandBuffer() {
        return UploadService.INSTANCE.graphicsBatch();
    }

    public ImageUploadHelper() {
        UploadService.INSTANCE.setGraphicsEpilogue(this::beforeSubmit);
    }

    /** Called by VulkanImage when a barrier is recorded into the current upload buffer. */
    public void track(VulkanImage image) {
        if (this.touchedSet.add(image))
            this.touched.add(image);
    }

    /** submits the upload batches now (texture uploads a later read in this frame or a host read needs): UploadService.submitAll */
    public void submitCommands() {
        UploadService.INSTANCE.submitAll();
    }

    /**
     * UploadService, right before the graphics batch is submitted: pending copies recorded, then every image the
     * batch left in TRANSFER_DST goes back to SHADER_READ_ONLY: the frame's draws (recorded earlier or later this frame)
     * sample it in that layout. Without this, a texture uploaded after its last draw of the frame (WaterMedia's video frame
     * arriving mid-frame) stayed in TRANSFER_DST at submit ("expects SHADER_READ_ONLY_OPTIMAL, current TRANSFER_DST_OPTIMAL").
     */
    private void beforeSubmit() {
        try {
            flushPendingCopies();
            if (!this.touched.isEmpty()) {
                var handle = UploadService.INSTANCE.graphicsBatch().getHandle();
                for (int i = 0, n = this.touched.size(); i < n; i++) {
                    VulkanImage image = this.touched.get(i);
                    if (image.isUploadOwned() && image.getId() != 0L
                            && image.getCurrentLayout() == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
                            && (image.usage & VK_IMAGE_USAGE_SAMPLED_BIT) != 0)
                        image.readOnlyLayoutBatched(this.barriers, handle);
                    image.clearUploadOwned();
                }
                int queued = this.barriers.size();
                this.barriers.flush(handle, net.vulkanmod.vulkan.texture.ImageBarrierBatch.VULKAN);
                if (dev.elemore.vulkrow.diag.UploadStats.ON) { dev.elemore.vulkrow.diag.UploadStats.submitBarrierCalls += this.barriers.lastCalls(); dev.elemore.vulkrow.diag.UploadStats.submitBarrierImages += queued; }
            }
            if (dev.elemore.vulkrow.diag.UploadStats.ON) dev.elemore.vulkrow.diag.UploadStats.submits++;
        } finally {
            // even if recording the transitions throws, the batch is submitted and the list dropped
            this.touched.clear();
            this.touchedSet.clear();
        }
    }

    /** Anything recording into the upload buffer goes through here: pending copies are recorded first. */
    public CommandPool.CommandBuffer getOrStartCommandBuffer() {
        flushPendingCopies();
        return startCommandBuffer();
    }

    /** the open graphics batch, or null */
    public CommandPool.CommandBuffer getCommandBuffer() {
        return UploadService.INSTANCE.graphicsOpen() ? UploadService.INSTANCE.graphicsBatch() : null;
    }
}
