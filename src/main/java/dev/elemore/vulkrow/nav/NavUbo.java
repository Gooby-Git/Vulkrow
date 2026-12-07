package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.frame.vk.NavDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;

/**
 * one std140 parameter block per frame slot for a WIDE pass (binding 4 binds a whole buffer):
 * host-visible + coherent, mapped once, written while recording (the slot's previous frame has finished, as for every
 * per-slot resource of the executor). No allocation per frame.
 */
public final class NavUbo implements AutoCloseable {
    private final NavDevice dev;
    private final long[] buffers, memories;
    private final ByteBuffer[] mapped;
    public final int bytes;

    public NavUbo(NavDevice dev, int framesInFlight, int bytes, String name) {
        this.dev = dev;
        this.bytes = bytes;
        int n = Math.max(1, framesInFlight);
        buffers = new long[n];
        memories = new long[n];
        mapped = new ByteBuffer[n];
        try (MemoryStack s = MemoryStack.stackPush()) {
            var p = s.mallocLong(1);
            for (int i = 0; i < n; i++) {
                check(vkCreateBuffer(dev.device, VkBufferCreateInfo.calloc(s).sType$Default().size(bytes).usage(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, p), name);
                buffers[i] = p.get(0);
                VkMemoryRequirements r = VkMemoryRequirements.malloc(s);
                vkGetBufferMemoryRequirements(dev.device, buffers[i], r);
                check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size())
                        .memoryTypeIndex(dev.memoryType(r.memoryTypeBits(), VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)), null, p),
                        name + " memory");
                memories[i] = p.get(0);
                check(vkBindBufferMemory(dev.device, buffers[i], memories[i], 0), name + " bind");
                var pp = s.mallocPointer(1);
                check(vkMapMemory(dev.device, memories[i], 0, bytes, 0, pp), name + " map");
                mapped[i] = MemoryUtil.memByteBuffer(pp.get(0), bytes).order(ByteOrder.LITTLE_ENDIAN);
                MemoryUtil.memSet(mapped[i], 0);
            }
        }
    }

    /** the mapped block of {@code slot} (little endian, absolute puts) */
    public ByteBuffer block(int slot) {
        return mapped[Math.floorMod(slot, buffers.length)];
    }

    public long buffer(int slot) {
        return buffers[Math.floorMod(slot, buffers.length)];
    }

    @Override
    public void close() {
        for (int i = 0; i < buffers.length; i++) {
            vkUnmapMemory(dev.device, memories[i]);
            vkDestroyBuffer(dev.device, buffers[i], null);
            vkFreeMemory(dev.device, memories[i], null);
        }
    }
}
