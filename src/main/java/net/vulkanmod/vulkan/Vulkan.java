package net.vulkanmod.vulkan;

import net.vulkanmod.vulkan.device.Device;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.buffer.StagingBuffer;
import net.vulkanmod.vulkan.queue.Queue;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.texture.SamplerManager;
import net.vulkanmod.vulkan.util.VkResult;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.*;

import static java.util.stream.Collectors.toSet;
import static net.vulkanmod.vulkan.queue.Queue.getQueueFamilies;
import static net.vulkanmod.vulkan.util.VUtil.asPointerBuffer;
import static org.lwjgl.glfw.GLFWVulkan.glfwCreateWindowSurface;
import static org.lwjgl.glfw.GLFWVulkan.glfwGetRequiredInstanceExtensions;
import static org.lwjgl.system.MemoryStack.*;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.util.vma.Vma.vmaCreateAllocator;
import static org.lwjgl.util.vma.Vma.vmaDestroyAllocator;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static org.lwjgl.vulkan.KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME;
import static org.lwjgl.vulkan.VK10.*;

public class Vulkan {

    // Vulkrow: validation is a runtime switch, not a compile-time constant. On when -Dvulkrow.validation=true,
    // VULKROW_VALIDATION=1, or VK_INSTANCE_LAYERS names the Khronos layer.
    // Messages go to latest.log as "Validation Error: ..." / "Validation Warning: ..." so gates can see them.
    public static boolean ENABLE_VALIDATION_LAYERS = validationRequested();


    public static final Set<String> VALIDATION_LAYERS = new HashSet<>(List.of("VK_LAYER_KHRONOS_validation"));

    private static boolean validationRequested() {
        if (Boolean.getBoolean("vulkrow.validation") || "1".equals(dev.elemore.vulkrow.boot.LegacyNames.getenv("VULKROW_VALIDATION")))
            return true;
        String layers = System.getenv("VK_INSTANCE_LAYERS");
        return layers != null && layers.contains("VK_LAYER_KHRONOS_validation");
    }

    public static final Set<String> REQUIRED_EXTENSION = getRequiredExtensionSet();

    private static Set<String> getRequiredExtensionSet() {
        ArrayList<String> extensions = new ArrayList<>(List.of(VK_KHR_SWAPCHAIN_EXTENSION_NAME));

        return new HashSet<>(extensions);
    }

    private static final java.util.Map<Integer, Integer> VALIDATION_SEEN = new java.util.concurrent.ConcurrentHashMap<>();
    public static final java.util.concurrent.atomic.AtomicInteger VALIDATION_ERRORS = new java.util.concurrent.atomic.AtomicInteger();

    private static int debugCallback(int messageSeverity, int messageType, long pCallbackData, long pUserData) {
        VkDebugUtilsMessengerCallbackDataEXT callbackData = VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData);
        boolean error = (messageSeverity & VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0;
        if (error)
            VALIDATION_ERRORS.incrementAndGet();

        // Log the first 5 of each message id, then only a count every 1000.
        int n = VALIDATION_SEEN.merge(callbackData.messageIdNumber(), 1, Integer::sum);
        if (n > 5 && n % 1000 != 0)
            return VK_FALSE;

        String msg = callbackData.pMessageString() + (n > 5 ? " (seen " + n + " times)" : "");
        // GENERAL-only messages come from the loader and other layers (e.g. a broken implicit layer), not from
        // Vulkrow's API use: logged as warnings so the gate only fails on real validation findings.
        if ((messageType & (VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT)) == 0) {
            if (error) VALIDATION_ERRORS.decrementAndGet();
            net.vulkanmod.Initializer.LOGGER.warn("Vulkan loader/layer message: {}", msg);
            return VK_FALSE;
        }
        if (error)
            net.vulkanmod.Initializer.LOGGER.error("Validation Error: {}", msg);
        else
            net.vulkanmod.Initializer.LOGGER.warn("Validation Warning: {}", msg);

        return VK_FALSE;
    }

    private static int createDebugUtilsMessengerEXT(VkInstance instance, VkDebugUtilsMessengerCreateInfoEXT createInfo,
                                                    VkAllocationCallbacks allocationCallbacks, LongBuffer pDebugMessenger) {

        if (vkGetInstanceProcAddr(instance, "vkCreateDebugUtilsMessengerEXT") != NULL) {
            return vkCreateDebugUtilsMessengerEXT(instance, createInfo, allocationCallbacks, pDebugMessenger);
        }

        return VK_ERROR_EXTENSION_NOT_PRESENT;
    }

    private static void destroyDebugUtilsMessengerEXT(VkInstance instance, long debugMessenger, VkAllocationCallbacks allocationCallbacks) {

        if (vkGetInstanceProcAddr(instance, "vkDestroyDebugUtilsMessengerEXT") != NULL) {
            vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, allocationCallbacks);
        }

    }

    public static VkDevice getVkDevice() {
        return DeviceManager.vkDevice;
    }

    public static long getAllocator() {
        return allocator;
    }

    public static long window;

    private static VkInstance instance;
    private static long debugMessenger;
    private static long surface;

    private static long commandPool;
    private static VkCommandBuffer immediateCmdBuffer;
    private static long immediateFence;

    private static long allocator;


    public static boolean use24BitsDepthFormat = dev.elemore.vulkrow.gpu.depth.DepthContract.use24Bits(); // D32F on every vendor (-Dvulkrow.rw.depthfmt=legacy: D24S8 first)
    private static int DEFAULT_DEPTH_FORMAT = 0;

    public static void initVulkan(long window) {
        createInstance();
        setupDebugMessenger();
        createSurface(window);

        DeviceManager.init(instance);

        createVma();
        MemoryTypes.createMemoryTypes();

        createCommandPool();

        setupDepthFormat();
        Renderer.initRenderer();
    }

    /** perf/uploads: the per-frame 64 MB staging buffers are replaced by the chained StagingRing (idempotent). */
    static void createStagingBuffers() {
        StagingBuffer.initRing();
    }

    static void setupDepthFormat() {
        DEFAULT_DEPTH_FORMAT = DeviceManager.findDepthFormat(use24BitsDepthFormat);
    }

    public static void waitIdle() {
        net.vulkanmod.vulkan.queue.QueueLocks.deviceWaitIdle(DeviceManager.vkDevice); // all queues are externsync
    }

    public static void cleanUp() {
        net.vulkanmod.vulkan.queue.QueueLocks.deviceWaitIdle(DeviceManager.vkDevice);
        dev.elemore.vulkrow.temporal.TemporalRuntime.cleanUp(); // no-op unless the upscale path ran
        vkDestroyCommandPool(DeviceManager.vkDevice, commandPool, null);
        vkDestroyFence(DeviceManager.vkDevice, immediateFence, null);

        Pipeline.destroyPipelineCache();

        // the No-RT tier's objects (G-buffer render passes / framebuffers, shadow raster passes, look passes, render
        // graph) while api 4 and the renderer still exist; their deferred frees run in freeAllBuffers below. They were never
        // destroyed (VUID-vkDestroyDevice-device-05137: 7..25 VkRenderPass / VkFramebuffer / pipeline objects per run).
        try {
            dev.elemore.vulkrow.deferred.DeferredRuntime.shutdown();
        } catch (RuntimeException | LinkageError e) {
            net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: No-RT shutdown failed ({})", e.toString());
        }
        // RT's acceleration structures and buffers through the api-4 device, before it goes
        if (dev.elemore.vulkrow.vk.DeviceProfile.game().rt()) dev.elemore.vulkrow.rt.game.RtFrameHooks.shutdown();
        dev.elemore.vulkrow.gpu.game.GpuLifecycle.shutdown(); // api 4: mods' GPU objects before Vulkrow's teardown
        // the pack path's objects (released into the frame ops / deferred frees that run below) and the
        // -Dvulkrow.profile timestamp pool: both were never destroyed (vkDestroyDevice leak report in pack full mode)
        dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.shutdown();
        dev.elemore.vulkrow.apiimpl.FrameProfiler.shutdown();
        dev.elemore.vulkrow.telemetry.TelemetryGpu.shutdown();
        Renderer.getInstance().cleanUpResources();

        // objects the owners never closed, before the frame ops and leftovers below run
        try {
            int fbs = net.vulkanmod.gl.VkGlFramebuffer.destroyAll();
            int pipelines = net.vulkanmod.vulkan.shader.Pipeline.destroyAll();
            net.vulkanmod.Initializer.LOGGER.info("Vulkrow: shutdown destroyed {} pipelines and {} GL framebuffers left by their owners", pipelines, fbs);
        } catch (Throwable t) {
            net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: shutdown cleanup failed: {}", t.toString());
        }

        freeStagingBuffers();
        dev.elemore.vulkrow.perf.AreaArena.worldUnloaded(); // prefetch thread stopped, pool freed before the device goes

        try {
            MemoryManager.getInstance().freeAllBuffers();
            MemoryManager.getInstance().freeLeftovers();
        } catch (Exception e) {
            e.printStackTrace();
        }

        vmaDestroyAllocator(allocator);

        SamplerManager.cleanUp();
        DeviceManager.destroy();
        destroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
        KHRSurface.vkDestroySurfaceKHR(instance, surface, null);
        vkDestroyInstance(instance, null);
    }

    private static void freeStagingBuffers() {
        if (StagingBuffer.ring() != null)
            StagingBuffer.ring().destroyAll();
    }

    private static void createInstance() {
        PointerBuffer glfw = glfwGetRequiredInstanceExtensions();
        List<String> base = new ArrayList<>();
        for (int i = 0; i < glfw.capacity(); i++) base.add(org.lwjgl.system.MemoryUtil.memUTF8(glfw.get(i)));
        instance = createInstance(base);
    }

    /** Creates the instance for the given base extension names (GLFW's, or none headless). Public for the offline instance test. */
    public static VkInstance createInstance(List<String> baseExtensions) {

        if (ENABLE_VALIDATION_LAYERS && !checkValidationLayerSupport()) {
            // Fails the the test harness gate on purpose: a gate that asked for validation must not pass without it.
            net.vulkanmod.Initializer.LOGGER.error("Validation Error: VK_LAYER_KHRONOS_validation was requested but is not installed; running without validation");
            ENABLE_VALIDATION_LAYERS = false;
        }
        if (ENABLE_VALIDATION_LAYERS)
            net.vulkanmod.Initializer.LOGGER.info("Vulkrow: Vulkan validation layer enabled");

        // No MemoryStack frame is open while LWJGL's VkInstance constructor runs: it enumerates every device extension on the
        // thread's 64 KB stack and needs nearly all of it on machines with many layers (int-2b-v1 "Out of stack space").
        // Everything the create info points at lives on the heap and is freed after the constructor has read it.
        List<java.nio.ByteBuffer> strings = new ArrayList<>();
        List<PointerBuffer> pointerBuffers = new ArrayList<>();
        VkApplicationInfo appInfo = VkApplicationInfo.calloc();
        VkInstanceCreateInfo createInfo = VkInstanceCreateInfo.calloc();
        VkDebugUtilsMessengerCreateInfoEXT debugCreateInfo = null;
        PointerBuffer instancePtr = org.lwjgl.system.MemoryUtil.memAllocPointer(1);
        try {
            java.nio.ByteBuffer appName = org.lwjgl.system.MemoryUtil.memUTF8("VulkanMod");
            java.nio.ByteBuffer engineName = org.lwjgl.system.MemoryUtil.memUTF8("VulkanMod Engine");
            strings.add(appName);
            strings.add(engineName);
            appInfo.sType(VK_STRUCTURE_TYPE_APPLICATION_INFO);
            appInfo.pApplicationName(appName);
            appInfo.applicationVersion(VK_MAKE_VERSION(1, 0, 0));
            appInfo.pEngineName(engineName);
            appInfo.engineVersion(VK_MAKE_VERSION(1, 0, 0));
            appInfo.apiVersion(dev.elemore.vulkrow.vk.VulkrowVk14.VK_API_VERSION_1_4); // Vulkan 1.4 baseline (LWJGL caps clamp to 1.3)

            createInfo.sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO);
            createInfo.pApplicationInfo(appInfo);
            createInfo.ppEnabledExtensionNames(heapNames(getRequiredInstanceExtensions(baseExtensions), strings, pointerBuffers));

            if (ENABLE_VALIDATION_LAYERS) {
                createInfo.ppEnabledLayerNames(heapNames(new ArrayList<>(VALIDATION_LAYERS), strings, pointerBuffers));

                debugCreateInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc();
                populateDebugMessengerCreateInfo(debugCreateInfo);
                createInfo.pNext(debugCreateInfo.address());
            }

            int result = vkCreateInstance(createInfo, null, instancePtr);
            checkResult(result, "Failed to create instance");

            final long handle = instancePtr.get(0);
            final VkInstanceCreateInfo ci = createInfo;
            // H1A: LWJGL reads every device extension (260 B each) onto the thread's MemoryStack inside this constructor; run it on a wide one.
            return net.vulkanmod.vulkan.util.WideStack.call(() -> new VkInstance(handle, ci));
        } finally {
            if (debugCreateInfo != null) debugCreateInfo.free();
            createInfo.free();
            appInfo.free();
            org.lwjgl.system.MemoryUtil.memFree(instancePtr);
            pointerBuffers.forEach(org.lwjgl.system.MemoryUtil::memFree);
            strings.forEach(org.lwjgl.system.MemoryUtil::memFree);
        }
    }

    private static PointerBuffer heapNames(List<String> names, List<java.nio.ByteBuffer> strings, List<PointerBuffer> pointerBuffers) {
        PointerBuffer pb = org.lwjgl.system.MemoryUtil.memAllocPointer(names.size());
        pointerBuffers.add(pb);
        for (String n : names) {
            java.nio.ByteBuffer b = org.lwjgl.system.MemoryUtil.memUTF8(n);
            strings.add(b);
            pb.put(b);
        }
        return pb.rewind();
    }

    static boolean checkValidationLayerSupport() {

        return net.vulkanmod.vulkan.util.VkEnum.instanceLayers().containsAll(Vulkan.VALIDATION_LAYERS);
    }

    private static void populateDebugMessengerCreateInfo(VkDebugUtilsMessengerCreateInfoEXT debugCreateInfo) {
        debugCreateInfo.sType(VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT);
//        debugCreateInfo.messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_SEVERITY_INFO_BIT_EXT);
        debugCreateInfo.messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT);
        debugCreateInfo.messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT);
//        debugCreateInfo.messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT);
        debugCreateInfo.pfnUserCallback(Vulkan::debugCallback);
    }

    private static void setupDebugMessenger() {

        if (!ENABLE_VALIDATION_LAYERS) {
            return;
        }

        try (MemoryStack stack = stackPush()) {

            VkDebugUtilsMessengerCreateInfoEXT createInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack);

            populateDebugMessengerCreateInfo(createInfo);

            LongBuffer pDebugMessenger = stack.longs(VK_NULL_HANDLE);

            checkResult(createDebugUtilsMessengerEXT(instance, createInfo, null, pDebugMessenger),
                    "Failed to set up debug messenger");

            debugMessenger = pDebugMessenger.get(0);
        }
    }

    public static void setDebugLabel(MemoryStack stack, int objectType, long handle, String label) {
        if (ENABLE_VALIDATION_LAYERS) {
            VkDebugUtilsObjectNameInfoEXT nameInfo = VkDebugUtilsObjectNameInfoEXT.calloc(stack);
            nameInfo.sType$Default();
            nameInfo.objectType(objectType);
            nameInfo.objectHandle(handle);
            nameInfo.pObjectName(stackUTF8(label));
            EXTDebugUtils.vkSetDebugUtilsObjectNameEXT(Vulkan.getVkDevice(), nameInfo);
        }
    }

    private static void createSurface(long handle) {
        window = handle;

        try (MemoryStack stack = stackPush()) {

            LongBuffer pSurface = stack.longs(VK_NULL_HANDLE);

            checkResult(glfwCreateWindowSurface(instance, window, null, pSurface),
                    "Failed to create window surface");

            surface = pSurface.get(0);
        }
    }

    private static void createVma() {
        try (MemoryStack stack = stackPush()) {

            VmaVulkanFunctions vulkanFunctions = VmaVulkanFunctions.calloc(stack);
            vulkanFunctions.set(instance, DeviceManager.vkDevice);

            VmaAllocatorCreateInfo allocatorCreateInfo = VmaAllocatorCreateInfo.calloc(stack);
            allocatorCreateInfo.physicalDevice(DeviceManager.physicalDevice);
            allocatorCreateInfo.device(DeviceManager.vkDevice);
            allocatorCreateInfo.pVulkanFunctions(vulkanFunctions);
            allocatorCreateInfo.instance(instance);
            // the highest API level the bundled VMA (LWJGL 3.3.3) knows; the device itself is 1.4
            allocatorCreateInfo.vulkanApiVersion(org.lwjgl.vulkan.VK13.VK_API_VERSION_1_3);
            // only when the device extension is ENABLED (DeviceProfile), else VMA would query structs the device lacks
            int vmaFlags = 0;
            dev.elemore.vulkrow.vk.DeviceProfile prof = dev.elemore.vulkrow.vk.DeviceProfile.game();
            if (prof.memoryBudget()) vmaFlags |= org.lwjgl.util.vma.Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT;
            if (prof.memoryPriority()) vmaFlags |= org.lwjgl.util.vma.Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_PRIORITY_BIT;
            vmaFlags |= dev.elemore.vulkrow.rt.game.RtVma.allocatorFlags(); // BDA only with the RT features
            allocatorCreateInfo.flags(vmaFlags);

            PointerBuffer pAllocator = stack.pointers(VK_NULL_HANDLE);

            checkResult(vmaCreateAllocator(allocatorCreateInfo, pAllocator),
                    "Failed to create Allocator");

            allocator = pAllocator.get(0);
        }
    }

    private static void createCommandPool() {

        try (MemoryStack stack = stackPush()) {

            Queue.QueueFamilyIndices queueFamilyIndices = getQueueFamilies();

            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack);
            poolInfo.sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO);
            poolInfo.queueFamilyIndex(queueFamilyIndices.graphicsFamily);
            poolInfo.flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);

            LongBuffer pCommandPool = stack.mallocLong(1);

            checkResult(vkCreateCommandPool(DeviceManager.vkDevice, poolInfo, null, pCommandPool),
                    "Failed to create command pool");

            commandPool = pCommandPool.get(0);
        }
    }

    /**
     * layers such as the Gamescope WSI layer force VK_EXT_swapchain_maintenance1 on at vkCreateDevice
     * ("[Gamescope WSI] Forcing on VK_EXT_swapchain_maintenance1"); the spec then needs VK_EXT_surface_maintenance1
     * (and VK_KHR_get_surface_capabilities2) at instance level, or validation reports VUID-vkCreateDevice-ppEnabledExtensionNames-01387.
     * Enable both whenever the loader advertises them; they change nothing for Vulkrow itself.
     */
    private static List<String> getRequiredInstanceExtensions(List<String> baseExtensions) {
        List<String> names = new ArrayList<>(baseExtensions);
        if (ENABLE_VALIDATION_LAYERS) names.add(VK_EXT_DEBUG_UTILS_EXTENSION_NAME);

        Set<String> available = net.vulkanmod.vulkan.util.VkEnum.instanceExtensions(null);
        // both depend on VK_KHR_surface (VUID-vkCreateInstance-ppEnabledExtensionNames-01388): only with a surface instance
        if (names.contains("VK_KHR_surface"))
            for (String n : List.of("VK_KHR_get_surface_capabilities2", "VK_EXT_surface_maintenance1"))
                if (available.contains(n) && !names.contains(n) && (n.startsWith("VK_KHR") || names.contains("VK_KHR_get_surface_capabilities2")))
                    names.add(n); // surface_maintenance1 needs get_surface_capabilities2
        dev.elemore.vulkrow.vk.DeviceProfile.SURFACE_MAINTENANCE1 = names.contains("VK_EXT_surface_maintenance1"); // present fences
        return names;
    }

    public static void checkResult(int result, String errorMessage) {
        dev.elemore.vulkrow.memory.MemoryGuard.check(result, errorMessage); // out-of-memory -> guard (log, trim, leave the world), never a retry
        if (result != VK_SUCCESS) {
            throw new RuntimeException(String.format("%s: %s", errorMessage, VkResult.decode(result)));
        }
    }

    public static void setVsync(boolean b) {
        SwapChain swapChain = Renderer.getInstance().getSwapChain();
        if (swapChain.isVsync() != b) {
            Renderer.scheduleSwapChainUpdate();
            swapChain.setVsync(b);
        }
    }

    public static int getDefaultDepthFormat() {
        return DEFAULT_DEPTH_FORMAT;
    }

    public static long getSurface() {
        return surface;
    }

    public static long getCommandPool() {
        return commandPool;
    }

    /** Vulkrow (perf/uploads): true when {@code bufferId} is a ring staging block. */
    public static boolean isSharedStagingBuffer(long bufferId) {
        var ring = StagingBuffer.ring();
        return ring != null && bufferId != 0L && ring.isRingBuffer(bufferId);
    }

    public static Device getDevice() {
        return DeviceManager.device;
    }
}

