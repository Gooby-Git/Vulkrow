package dev.elemore.vulkrow.frame.clock;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;

import java.util.function.IntToLongFunction;

/**
 * the {@link FrameClock.Backend} over Vulkan timeline semaphores, one per clock queue (the game's queues in
 * net.vulkanmod.vulkan.queue.GpuClock; raw handles in the lavapipe harness frameClockRepro).
 */
public final class VkTimelines implements FrameClock.Backend {
    private final VkDevice device;
    private final IntToLongFunction semaphoreOf;

    /** {@code semaphoreOf}: clock queue -> its timeline semaphore (0 = the queue has none: never waited) */
    public VkTimelines(VkDevice device, IntToLongFunction semaphoreOf) {
        this.device = device;
        this.semaphoreOf = semaphoreOf;
    }

    @Override
    public long completed(int q) {
        long sem = semaphoreOf.applyAsLong(q);
        if (sem == 0L) return 0L;
        try (MemoryStack s = MemoryStack.stackPush()) {
            java.nio.LongBuffer v = s.mallocLong(1);
            int r = VK12.vkGetSemaphoreCounterValue(device, sem, v);
            if (r != VK12.VK_SUCCESS) throw new IllegalStateException("Vulkrow: vkGetSemaphoreCounterValue failed: " + r + " (device lost?)");
            return v.get(0);
        }
    }

    @Override
    public boolean await(int q, long value, long timeoutNs) {
        long sem = semaphoreOf.applyAsLong(q);
        if (sem == 0L) return true;
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkSemaphoreWaitInfo info = VkSemaphoreWaitInfo.calloc(s).sType$Default()
                    .semaphoreCount(1).pSemaphores(s.longs(sem)).pValues(s.longs(value));
            int r = VK12.vkWaitSemaphores(device, info, timeoutNs);
            if (r == VK12.VK_TIMEOUT) return false;
            if (r != VK12.VK_SUCCESS) throw new IllegalStateException("Vulkrow: vkWaitSemaphores failed: " + r + " (device lost?)");
            return true;
        }
    }

    /** a new timeline semaphore at 0 (the device has timelineSemaphore enabled) */
    public static long create(VkDevice device) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(s).sType$Default()
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0L);
            java.nio.LongBuffer p = s.mallocLong(1);
            int r = VK12.vkCreateSemaphore(device, VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(type.address()), null, p);
            if (r != VK12.VK_SUCCESS) throw new IllegalStateException("Vulkrow: timeline semaphore creation failed: " + r);
            return p.get(0);
        }
    }
}
