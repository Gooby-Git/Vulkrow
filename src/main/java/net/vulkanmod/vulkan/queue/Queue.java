package net.vulkanmod.vulkan.queue;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.nio.IntBuffer;
import java.util.stream.IntStream;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR;
import static org.lwjgl.vulkan.VK10.*;

public abstract class Queue {
    private static VkDevice device;
    private static QueueFamilyIndices queueFamilyIndices;

    private final VkQueue queue;
    /** the host lock of this VkQueue, shared by every Queue object that aliases it (QueueLocks) */
    private final Object lock;

    protected CommandPool commandPool;

    public synchronized CommandPool.CommandBuffer beginCommands() {
        try (MemoryStack stack = stackPush()) {
            CommandPool.CommandBuffer commandBuffer = this.commandPool.getCommandBuffer(stack);
            commandBuffer.begin(stack);

            return commandBuffer;
        }
    }

    Queue(MemoryStack stack, int familyIndex) {
        this(stack, familyIndex, true);
    }

    Queue(MemoryStack stack, int familyIndex, boolean initCommandPool) {
        PointerBuffer pQueue = stack.mallocPointer(1);
        vkGetDeviceQueue(DeviceManager.vkDevice, familyIndex, 0, pQueue);
        this.queue = new VkQueue(pQueue.get(0), DeviceManager.vkDevice);
        this.lock = QueueLocks.of(this.queue);

        if (initCommandPool) {
            this.commandPool = new CommandPool(familyIndex);
            this.timeline = createTimeline(stack);
        }
    }

    /**
     * which frame-clock queue this is (dev.elemore.vulkrow.frame.clock.FrameClock.GRAPHICS / TRANSFER / COMPUTE);
     * -1 for a queue nothing submits to (present).
     */
    protected abstract int clockQueue();

    /**
     * ends and submits {@code commandBuffer}, signalling this queue's timeline with the next clock serial
     * (returned). The caller hands the buffer to {@code Synchronization.addCommandBuffer} (recycled when the serial
     * finished), or uses {@link #submitAndWait}. Serial and submit are taken under this queue's lock, so the timeline rises
     * in submission order (the frame submit takes the graphics queue's lock too: Renderer.submitFrame).
     * the vkQueueSubmit holds the VkQueue's lock ({@link #lock()}, shared by aliasing Queue objects); this
     * object's monitor stays around it for the command pool (vkEndCommandBuffer; beginCommands). Order: this, then lock.
     */
    public synchronized long submit(CommandPool.CommandBuffer commandBuffer) {
        try (MemoryStack stack = stackPush()) {
            synchronized (lock) {
                long serial = GpuClock.clock().issue(clockQueue());
                commandBuffer.submit(stack, queue, clockQueue(), timeline, serial);
                return serial;
            }
        }
    }

    /**
     * the host lock of this VkQueue. Every vkQueueSubmit / vkQueuePresentKHR / vkQueueWaitIdle on it, on any
     * thread, holds it (vkDeviceWaitIdle holds all of them: {@link QueueLocks#deviceWaitIdle}).
     */
    public Object lock() {
        return lock;
    }

    /** perf/uploads: a submit the next frame submit waits for on the GPU (upload batches); recycled when finished */
    public long submitForFrame(CommandPool.CommandBuffer commandBuffer) {
        long serial = submit(commandBuffer);
        net.vulkanmod.vulkan.Synchronization.INSTANCE.addFrameWait(clockQueue(), serial);
        net.vulkanmod.vulkan.Synchronization.INSTANCE.addCommandBuffer(commandBuffer);
        return serial;
    }

    /** a blocking one-shot submit (readbacks, immediate copies): waits for its serial (a counted stall), then recycles the buffer */
    public void submitAndWait(CommandPool.CommandBuffer commandBuffer) {
        long serial = submit(commandBuffer);
        GpuClock.clock().awaitSerial(clockQueue(), serial);
        commandBuffer.reset();
    }

    private long timeline;

    /** this queue's timeline semaphore (0 for the present queue) */
    public long timeline() {
        return this.timeline;
    }

    private static long createTimeline(MemoryStack stack) {
        // timeline semaphores are required (Vulkan 1.2 core; the 1.4 baseline makes them mandatory)
        if (!dev.elemore.vulkrow.vk.DeviceProfile.game().timeline())
            throw new IllegalStateException("Vulkrow needs timeline semaphores (Vulkan 1.2 timelineSemaphore); this device or -Dvulkrow.sync.timeline=off has none");
        return dev.elemore.vulkrow.frame.clock.VkTimelines.create(DeviceManager.vkDevice);
    }

    public VkQueue queue() {
        return this.queue;
    }

    public void cleanUp() {
        if (this.timeline != 0L)
            vkDestroySemaphore(DeviceManager.vkDevice, this.timeline, null);
        if (commandPool != null)
            commandPool.cleanUp();
    }

    public void waitIdle() {
        synchronized (lock) {
            vkQueueWaitIdle(queue);
        }
    }

    public CommandPool getCommandPool() {
        return commandPool;
    }

    public enum Family {
        Graphics,
        Transfer,
        Compute
    }

    public static QueueFamilyIndices getQueueFamilies() {
        if (device == null)
            device = Vulkan.getVkDevice();

        if (queueFamilyIndices == null) {
            queueFamilyIndices = findQueueFamilies(device.getPhysicalDevice());
        }
        return queueFamilyIndices;
    }

    public static QueueFamilyIndices findQueueFamilies(VkPhysicalDevice device) {
        QueueFamilyIndices indices = new QueueFamilyIndices();

        try (MemoryStack stack = stackPush()) {

            IntBuffer queueFamilyCount = stack.ints(0);

            vkGetPhysicalDeviceQueueFamilyProperties(device, queueFamilyCount, null);

            VkQueueFamilyProperties.Buffer queueFamilies = VkQueueFamilyProperties.mallocStack(queueFamilyCount.get(0), stack);

            vkGetPhysicalDeviceQueueFamilyProperties(device, queueFamilyCount, queueFamilies);

            IntBuffer presentSupport = stack.ints(VK_FALSE);

            for (int i = 0; i < queueFamilies.capacity(); i++) {
                int queueFlags = queueFamilies.get(i).queueFlags();

                if ((queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0) {
                    indices.graphicsFamily = i;

                    vkGetPhysicalDeviceSurfaceSupportKHR(device, i, Vulkan.getSurface(), presentSupport);

                    if (presentSupport.get(0) == VK_TRUE) {
                        indices.presentFamily = i;
                    }
                } else if ((queueFlags & (VK_QUEUE_GRAPHICS_BIT)) == 0
                        && (queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
                    indices.computeFamily = i;
                } else if ((queueFlags & (VK_QUEUE_COMPUTE_BIT | VK_QUEUE_GRAPHICS_BIT)) == 0
                        && (queueFlags & VK_QUEUE_TRANSFER_BIT) != 0) {
                    indices.transferFamily = i;
                }

                if (indices.presentFamily == -1) {
                    vkGetPhysicalDeviceSurfaceSupportKHR(device, i, Vulkan.getSurface(), presentSupport);

                    if (presentSupport.get(0) == VK_TRUE) {
                        indices.presentFamily = i;
                    }
                }

                if (indices.isComplete())
                    break;
            }

            if (indices.presentFamily == -1) {
                // Some drivers will not show present support even if some queue supports it
                // Use compute queue as fallback

                indices.presentFamily = indices.computeFamily;
                Initializer.LOGGER.warn("Using compute queue as present fallback");
            }

            // In case there's no dedicated transfer queue, we need choose another one
            // preferably a different one from the already selected queues
            if (indices.transferFamily == -1) {

                int transferIndex = -1;
                for (int i = 0; i < queueFamilies.capacity(); i++) {
                    int queueFlags = queueFamilies.get(i).queueFlags();

                    if ((queueFlags & VK_QUEUE_TRANSFER_BIT) != 0) {
                        if (transferIndex == -1)
                            transferIndex = i;

                        if ((queueFlags & (VK_QUEUE_GRAPHICS_BIT)) == 0) {
                            indices.transferFamily = i;

                            if (i != indices.computeFamily)
                                break;

                            transferIndex = i;
                        }
                    }
                }

                if (transferIndex == -1)
                    throw new RuntimeException("Failed to find queue family with transfer support");

                indices.transferFamily = transferIndex;
            }

            if (indices.computeFamily == -1) {
                for (int i = 0; i < queueFamilies.capacity(); i++) {
                    int queueFlags = queueFamilies.get(i).queueFlags();

                    if ((queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
                        indices.computeFamily = i;
                        break;
                    }
                }
            }

            if (indices.graphicsFamily == VK_QUEUE_FAMILY_IGNORED)
                throw new RuntimeException("Unable to find queue family with graphics support.");
            if (indices.presentFamily == VK_QUEUE_FAMILY_IGNORED)
                throw new RuntimeException("Unable to find queue family with present support.");
            if (indices.computeFamily == VK_QUEUE_FAMILY_IGNORED)
                throw new RuntimeException("Unable to find queue family with compute support.");

            return indices;
        }
    }

    public static class QueueFamilyIndices {
        public int graphicsFamily = VK_QUEUE_FAMILY_IGNORED;
        public int presentFamily = VK_QUEUE_FAMILY_IGNORED;
        public int transferFamily = VK_QUEUE_FAMILY_IGNORED;
        public int computeFamily = VK_QUEUE_FAMILY_IGNORED;

        public boolean isComplete() {
            return graphicsFamily != -1 && presentFamily != -1 && transferFamily != -1 && computeFamily != -1;
        }

        public boolean isSuitable() {
            return graphicsFamily != -1 && presentFamily != -1;
        }

        public int[] unique() {
            return IntStream.of(graphicsFamily, presentFamily, transferFamily, computeFamily).distinct().toArray();
        }

        public int[] array() {
            return new int[]{graphicsFamily, presentFamily};
        }
    }
}
