package net.vulkanmod.vulkan.memory.buffer;

import net.vulkanmod.vulkan.memory.MemoryType;
import net.vulkanmod.vulkan.queue.TransferQueue;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;

public class IndirectBuffer extends Buffer {
    public IndirectBuffer(int size, MemoryType type) {
        super(VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, type);
        this.createBuffer(size);
    }

    public void recordCopyCmd(ByteBuffer byteBuffer) {
        int size = byteBuffer.remaining();

        if (size > this.bufferSize - this.usedBytes) {
            // at least the copy itself (the 1.5x rule alone overflowed a copy larger than half the buffer; the
            // per-area path never copied more than 512 sections x 7 commands, the world path copies a page's worth)
            resizeBuffer(Math.max((long) (this.bufferSize * 1.5f), (long) size * 2));
            this.usedBytes = 0;
        }

        if (this.type.mappable()) {
            this.type.copyToBuffer(this, byteBuffer, size, 0, this.usedBytes);
        } else {
            // Vulkrow: copy into staging first; an overflow there submits every pending batch, so the batch is
            // taken afterwards. The upload service's transfer batch (disjoint ranges: no WAW barrier).
            var alloc = StagingBuffer.stage(size, 4, org.lwjgl.system.MemoryUtil.memAddress(byteBuffer)); // perf/uploads
            TransferQueue.uploadBufferCmd(net.vulkanmod.vulkan.queue.UploadService.INSTANCE.transferBatch(), alloc.bufferId, alloc.offset, this.getId(), this.getUsedBytes(), size);
            StagingBuffer.ring().consumed(alloc);
        }

        offset = usedBytes;
        usedBytes += size;
    }

    /**
     * reserve {@code size} bytes of this frame's HOST_MEM indirect buffer and return their mapped address, so a
     * caller writes commands in place ({@link #getOffset()} is their offset, as after {@link #recordCopyCmd}); 0 when
     * the buffer is not host-mapped (then use recordCopyCmd).
     */
    public long reserveMapped(int size) {
        if (!this.type.mappable() || this.dataPtr == 0)
            return 0;
        if (size > this.bufferSize - this.usedBytes) {
            resizeBuffer(Math.max((long) (this.bufferSize * 1.5f), (long) size * 2));
            this.usedBytes = 0;
        }
        offset = usedBytes;
        usedBytes += size;
        return this.dataPtr + offset;
    }
}
