package dev.elemore.vulkrow.frame.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.function.Consumer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * what the No-RT graph executor needs from a Vulkan device, and which of the paths it may take. The flags
 * say what was ENABLED at device creation (the game: DeviceProfile; offline: the harness), never merely what the driver
 * offers. Synchronization2 is the baseline (Vulkan 1.3 core entry points; the Vulkan 1.0 barrier path is gone).
 * <ul>
 *   <li>{@link #dynamicRendering}: core dynamic rendering (required; there is no render-pass path);</li>
 *   <li>{@link #bindless}: the descriptor-indexing set (update-after-bind, partially bound, runtime arrays, dynamic
 *       indexing); else one small classic set per pass;</li>
 *   <li>{@link #gpl}: VK_EXT_graphics_pipeline_library (fast-linked graphics pipelines); else monolithic.</li>
 * </ul>
 * The device must have been created at API 1.3 or newer (the game: 1.4) so LWJGL loads the core 1.3 entry points.
 */
public final class NavDevice {
    public final VkDevice device;
    public final VkPhysicalDevice physical;
    public final boolean dynamicRendering, bindless, gpl;
    public final int vendorId, deviceId;
    public final byte[] pipelineCacheUuid = new byte[VK_UUID_SIZE], deviceUuid = new byte[VK_UUID_SIZE], driverUuid = new byte[VK_UUID_SIZE];
    public final float timestampPeriodNs;
    public final boolean timestamps;
    /** valid bits of a timestamp on the queue family (wrap mask for TimestampService) */
    public final int timestampValidBits;
    public final String deviceName;
    private final VkPhysicalDeviceMemoryProperties memory = VkPhysicalDeviceMemoryProperties.calloc();
    /** frees an object once no frame in flight can use it (game: the epoch rule; offline: after the next wait) */
    private final Consumer<Runnable> deferFree;

    public NavDevice(VkDevice device, boolean dynamicRendering, boolean bindless, boolean gpl, int queueFamily,
                     Consumer<Runnable> deferFree) {
        this.device = device;
        this.physical = device.getPhysicalDevice();
        this.dynamicRendering = dynamicRendering;
        this.bindless = bindless;
        this.gpl = gpl;
        this.deferFree = deferFree;
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPhysicalDeviceIDProperties id = VkPhysicalDeviceIDProperties.calloc(s).sType$Default();
            VkPhysicalDeviceProperties2 p2 = VkPhysicalDeviceProperties2.calloc(s).sType$Default().pNext(id.address());
            VK11.vkGetPhysicalDeviceProperties2(physical, p2);
            VkPhysicalDeviceProperties p = p2.properties();
            vendorId = p.vendorID();
            deviceId = p.deviceID();
            deviceName = p.deviceNameString();
            p.pipelineCacheUUID().get(pipelineCacheUuid);
            id.deviceUUID().get(deviceUuid);
            id.driverUUID().get(driverUuid);
            timestampPeriodNs = p.limits().timestampPeriod();
            VkQueueFamilyProperties.Buffer q = queues(s);
            timestampValidBits = q.get(queueFamily).timestampValidBits();
            timestamps = timestampValidBits > 0 && timestampPeriodNs > 0;
            vkGetPhysicalDeviceMemoryProperties(physical, memory);
        }
    }

    private VkQueueFamilyProperties.Buffer queues(MemoryStack s) {
        var n = s.mallocInt(1);
        vkGetPhysicalDeviceQueueFamilyProperties(physical, n, null);
        VkQueueFamilyProperties.Buffer q = VkQueueFamilyProperties.malloc(n.get(0), s);
        vkGetPhysicalDeviceQueueFamilyProperties(physical, n, q);
        return q;
    }

    /** a memory type in {@code typeBits} with {@code want} properties (device-local first), or -1 */
    public int memoryType(int typeBits, int want) {
        for (int i = 0; i < memory.memoryTypeCount(); i++)
            if ((typeBits & (1 << i)) != 0 && (memory.memoryTypes(i).propertyFlags() & want) == want) return i;
        return -1;
    }

    public void deferFree(Runnable r) {
        deferFree.accept(r);
    }

    public String paths() {
        return "sync2+" + (dynamicRendering ? "dynamic-rendering" : "render-pass") + "+"
                + (bindless ? "bindless" : "classic-sets") + "+" + (gpl ? "gpl" : "monolithic");
    }

    public void close() {
        memory.free();
    }

    public static void check(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException(what + " failed: " + r);
    }
}
