package dev.elemore.vulkrow.vk;

import dev.elemore.vulkrow.rt.RtCapabilities;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

/**
 * the ONE capability profile of an Vulkrow device. Replaces the five separate probes
 * (SyncMemCaps' capability half, PackRobustness' probe, PackDeviceFeatures, NavDeviceFeatures, RtDeviceFeatures' chain) and
 * the FSR DeviceCaps. Three stages:
 * <ol>
 *   <li>{@link #query}: what the driver offers, read once into plain booleans ({@link Offered}; tests build one by hand);</li>
 *   <li>{@link #decide}: pure. The Vulkan 1.4 baseline (a hard requirement, no renderer for older drivers) and what is
 *       enabled. Every optional feature Vulkrow uses is enabled where offered (the "device unchanged unless requested" rule is
 *       gone); only ray tracing still waits for the launch request, because a driver may refuse a device with it;</li>
 *   <li>{@link #create}: one VkDeviceCreateInfo chain (Features2 -> 1.1 -> 1.2 -> 1.3 -> 1.4 -> extension structs), one
 *       vkCreateDevice, one retry without RT when the driver refuses the RT chain.</li>
 * </ol>
 * Frontends ask {@link #game()} and nothing else. Offline harnesses create their device through {@link #create} too, so the hardware
 * matrix exercises the production decision.
 */
public final class DeviceProfile {

    public static final String EXT_MEMORY_BUDGET = "VK_EXT_memory_budget";
    public static final String EXT_MEMORY_PRIORITY = "VK_EXT_memory_priority";
    public static final String EXT_ROBUSTNESS2 = "VK_EXT_robustness2";
    public static final String EXT_GPL = "VK_EXT_graphics_pipeline_library";
    public static final String EXT_PIPELINE_LIBRARY = "VK_KHR_pipeline_library";
    public static final String EXT_DEVICE_FAULT = "VK_EXT_device_fault";
    public static final String EXT_EDS3 = "VK_EXT_extended_dynamic_state3", EXT_EDS2 = "VK_EXT_extended_dynamic_state2";
    public static final String[] RT_EXTENSIONS = {"VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"};

    // ------------------------------------------------------------------------------------------------------------------------
    /** What one physical device offers (raw query results; no policy). Public fields so tests can describe a device by hand. */
    public static final class Offered {
        public String name = "?";
        public int apiVersion, vendorId;
        public Set<String> extensions = Set.of();
        // core 1.0
        public boolean samplerAnisotropy, logicOp, wideLines, multiDrawIndirect, drawIndirectFirstInstance, robustBufferAccess;
        public boolean vertexStores, fragmentStores, independentBlend, geometryShader, tessellationShader;
        public boolean storageExtendedFormats, storageReadWithoutFormat, storageWriteWithoutFormat, shaderInt16;
        public boolean sampledImageArrayDynamicIndexing, storageImageArrayDynamicIndexing;
        // 1.1
        public boolean shaderDrawParameters, storage16;
        // 1.2
        public boolean drawIndirectCount, samplerFilterMinmax, shaderFloat16, timelineSemaphore, bufferDeviceAddress;
        public boolean descriptorIndexing, runtimeDescriptorArray, partiallyBound, sampledImageUpdateAfterBind, storageImageUpdateAfterBind,
                updateUnusedWhilePending;
        // 1.3
        public boolean dynamicRendering, synchronization2, maintenance4;
        // 1.4
        public boolean dynamicRenderingLocalRead, pushDescriptor, maintenance5, maintenance6, hostImageCopy, pipelineRobustness;
        // extensions (feature bit AND extension)
        public boolean memoryBudget, memoryPriority, robustness2, robustBufferAccess2, robustImageAccess2, gpl, pipelineBinary, deviceFault;
        public boolean rtExtensions, accelerationStructure, rayQuery;
        /**
         * the VK_EXT_extended_dynamic_state3 bits Vulkrow's pipeline keys use (blend enable, blend equation, colour write
         * mask, polygon mode, logic-op enable) and VK_EXT_extended_dynamic_state2's logicOp (dynamic logic op); feature bit AND extension
         */
        public boolean eds3BlendEnable, eds3BlendEquation, eds3WriteMask, eds3PolygonMode, eds3LogicOpEnable, eds2LogicOp;
        // properties, formats, queues
        public int subgroupSize, subgroupOps, subgroupStages, maxPushDescriptors;
        public boolean localReadDepthStencil, rg16fStorage, snormAsVertex, r32fMinmax;
        /** a queue family with transfer but without graphics (a second queue for uploads) */
        public boolean asyncTransferQueue;
        /** VK_EXT_swapchain_maintenance1 (present fences: retired swapchains / present semaphores without a queue idle) */
        public boolean swapchainMaintenance1;
        public long deviceLocalBytes;

        public boolean bindless() {
            return descriptorIndexing && runtimeDescriptorArray && partiallyBound && sampledImageUpdateAfterBind && storageImageUpdateAfterBind
                    && updateUnusedWhilePending && sampledImageArrayDynamicIndexing && storageImageArrayDynamicIndexing;
        }
    }

    /** Launch-time policy inputs (system properties; tests pass their own). */
    public record Switches(boolean timelinePath, boolean memoryExt, boolean packRobustness, boolean rtRequested, boolean upscaleRequested,
                           boolean optionalFeatures) {
        public Switches(boolean timelinePath, boolean memoryExt, boolean packRobustness, boolean rtRequested, boolean upscaleRequested) {
            this(timelinePath, memoryExt, packRobustness, rtRequested, upscaleRequested, true);
        }

        /**
         * {@code -Dvulkrow.nav.deviceFeatures=off} (kept as the A/B and bisect switch): the OPTIONAL extensions beyond the
         * baseline (graphics pipeline library, pipeline binary, device fault) are not enabled; the baseline itself never changes.
         */
        public static Switches fromSystem() {
            return new Switches(!"off".equalsIgnoreCase(System.getProperty("vulkrow.sync.timeline", "on")),
                    !"off".equalsIgnoreCase(System.getProperty("vulkrow.memory.ext", "on")),
                    !"off".equalsIgnoreCase(System.getProperty("vulkrow.pack.robustness", "on")),
                    rtRequestedAtLaunch(), upscaleRequestedAtLaunch(),
                    !"off".equalsIgnoreCase(System.getProperty("vulkrow.nav.deviceFeatures", "on")));
        }

        /**
         * the upscaler (velocity pass, FSR) is wanted this session: {@code vulkrow.upscale.features=on}, or {@code auto} (default)
         * with the saved upscaler not Off ({@link #upscaleConfigRequested}, set from vulkrow.json before the device exists) or
         * {@code -Dvulkrow.upscale.mode} set to a non-off value. The device features are enabled regardless; this decides whether
         * the scene colour gets STORAGE usage and FSR may start, as before.
         */
        public static boolean upscaleRequestedAtLaunch() {
            String f = dev.elemore.vulkrow.debug.DebugSwitches.getOr(dev.elemore.vulkrow.temporal.UpscaleSwitches.FEATURES, "auto");
            if (f.equals("on")) return true;
            if (f.equals("off")) return false;
            if (upscaleConfigRequested) return true;
            dev.elemore.vulkrow.temporal.ScaleMode m = dev.elemore.vulkrow.temporal.ScaleMode.parse(System.getProperty(dev.elemore.vulkrow.temporal.UpscaleSwitches.MODE));
            return m != null && m.on();
        }

        static boolean rtRequestedAtLaunch() {
            try {
                return dev.elemore.vulkrow.rt.game.RtSwitch.requestedAtLaunch();
            } catch (Throwable t) {
                return false;
            }
        }
    }

    /** set from vulkrow.json before the device is created (the upscaler setting is not Off) */
    public static volatile boolean upscaleConfigRequested;

    /** pack-pipeline robustness, as decided for this device (PackRobustness.pipelineInfo reads it) */
    public record PackRobust(boolean pipelineRobustness, boolean buffer1, boolean buffer2, boolean image2, boolean ext2) {
        public static final PackRobust NONE = new PackRobust(false, false, false, false, false);

        public String report() {
            if (!pipelineRobustness) return "pack robustness: off";
            return "pack robustness: per pipeline, buffers " + (buffer2 ? "robustBufferAccess2" : buffer1 ? "robustBufferAccess" : "device default")
                    + ", images " + (image2 ? "robustImageAccess2" : "device default");
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------
    public final Offered offered;
    public final Switches switches;
    /** baseline items this device lacks (empty = usable) */
    public final List<String> missing;
    private final boolean rt;
    private final String rtUnavailable;
    private final PackRobust packRobust;
    private final boolean recorded;

    private DeviceProfile(Offered o, Switches sw, List<String> missing, boolean rt, String rtUnavailable, PackRobust pr, boolean recorded) {
        this.offered = o;
        this.switches = sw;
        this.missing = List.copyOf(missing);
        this.rt = rt;
        this.rtUnavailable = rtUnavailable;
        this.packRobust = pr;
        this.recorded = recorded;
    }

    /** before any device exists: nothing offered, nothing enabled (offline code paths read this) */
    public static final DeviceProfile NONE = new DeviceProfile(new Offered(), new Switches(true, true, true, false, false), List.of("no device"), false,
            null, PackRobust.NONE, false);

    private static volatile DeviceProfile game = NONE;

    /** the profile of the game's device (NONE before DeviceManager created it) */
    public static DeviceProfile game() {
        return game;
    }

    public static void setGame(DeviceProfile p) {
        game = p == null ? NONE : p;
    }

    // ---- the decision ----
    /** The baseline. Pure; each entry is one named feature, in the order the message lists them. */
    public static List<String> baselineMissing(Offered o) {
        List<String> m = new ArrayList<>();
        if (o.apiVersion < VulkrowVk14.VK_API_VERSION_1_4)
            m.add("Vulkan 1.4 (driver reports " + VK_API_VERSION_MAJOR(o.apiVersion) + "." + VK_API_VERSION_MINOR(o.apiVersion) + ")");
        if (!o.dynamicRendering) m.add("dynamicRendering");
        if (!o.dynamicRenderingLocalRead) m.add("dynamicRenderingLocalRead");
        if (!o.synchronization2) m.add("synchronization2");
        if (!o.timelineSemaphore) m.add("timelineSemaphore");
        if (!o.bufferDeviceAddress) m.add("bufferDeviceAddress");
        if (!o.bindless()) m.add("descriptorIndexing (bindless set)");
        if (!o.pushDescriptor) m.add("pushDescriptor");
        if (!o.maintenance5) m.add("maintenance5");
        if (!o.drawIndirectCount) m.add("drawIndirectCount");
        if (!o.hostImageCopy && !o.asyncTransferQueue) m.add("hostImageCopy or a separate transfer queue");
        return m;
    }

    /** pure: the profile for {@code o} under {@code sw} */
    public static DeviceProfile decide(Offered o, Switches sw) {
        List<String> missing = baselineMissing(o);
        String why = null;
        boolean rtOn = false;
        if (sw.rtRequested()) {
            why = dev.elemore.vulkrow.rt.game.RtDeviceFeatures.unavailableReason(o.rtExtensions,
                    new RtCapabilities(o.accelerationStructure, o.rayQuery, o.bufferDeviceAddress, false, false, o.deviceLocalBytes), o.snormAsVertex);
            rtOn = why == null;
        }
        PackRobust pr = sw.packRobustness() && o.pipelineRobustness
                ? new PackRobust(true, o.robustBufferAccess, o.robustness2 && o.robustBufferAccess2, o.robustness2 && o.robustImageAccess2, o.robustness2)
                : PackRobust.NONE;
        return new DeviceProfile(o, sw, missing, rtOn, why, pr, true);
    }

    /** the same decision with RT turned off (driver refused the RT chain, or the RT step failed) */
    public DeviceProfile withoutRt(String reason) {
        return new DeviceProfile(offered, switches, missing, false, reason, packRobust, recorded);
    }

    public boolean meetsBaseline() {
        return missing.isEmpty();
    }

    // ---- what frontends ask ----
    /** DeviceManager has created the game device with this profile */
    public boolean recorded() { return recorded; }
    public boolean timeline() { return recorded && switches.timelinePath(); }
    public boolean memoryBudget() { return offered.memoryBudget && switches.memoryExt(); }
    public boolean memoryPriority() { return offered.memoryPriority && switches.memoryExt(); }
    public PackRobust packRobustness() { return packRobust; }
    public boolean vertexStores() { return offered.vertexStores; }
    public boolean fragmentStores() { return offered.fragmentStores; }
    public boolean independentBlend() { return offered.independentBlend; }
    public boolean geometryShader() { return offered.geometryShader; }
    public boolean tessellationShader() { return offered.tessellationShader; }
    public boolean gpl() { return offered.gpl && switches.optionalFeatures(); }
    public boolean bindless() { return offered.bindless(); }
    public boolean localRead() { return offered.dynamicRenderingLocalRead; }
    public boolean pushDescriptor() { return offered.pushDescriptor; }
    /** VkPhysicalDeviceVulkan14Properties.maxPushDescriptors (32 on every measured device; 0 = not queried) */
    public int maxPushDescriptors() { return offered.maxPushDescriptors; }
    public boolean hostImageCopy() { return offered.hostImageCopy; }
    public boolean pipelineBinary() { return offered.pipelineBinary && switches.optionalFeatures(); }
    public boolean deviceFault() { return offered.deviceFault && switches.optionalFeatures(); }
    /**
     * extended dynamic state 3 / 2-logicOp bits as ENABLED on this device (optional: offered, optional features on,
     * {@code -Dvulkrow.device.eds3=off} not set; the logic-op groups also need the core logicOp feature). {@code DynamicCaps.of} reads these.
     */
    public boolean eds3BlendEnable() { return eds3On() && offered.eds3BlendEnable; }
    public boolean eds3BlendEquation() { return eds3On() && offered.eds3BlendEquation; }
    public boolean eds3WriteMask() { return eds3On() && offered.eds3WriteMask; }
    public boolean eds3PolygonMode() { return eds3On() && offered.eds3PolygonMode; }
    public boolean eds3LogicOpEnable() { return eds3On() && offered.eds3LogicOpEnable && offered.logicOp; }
    public boolean eds2LogicOp() { return eds3On() && offered.eds2LogicOp && offered.logicOp; }
    /** any EDS3 bit enabled (VK_EXT_extended_dynamic_state3 is then enabled on the device) */
    public boolean eds3() { return eds3BlendEnable() || eds3BlendEquation() || eds3WriteMask() || eds3PolygonMode() || eds3LogicOpEnable(); }

    private boolean eds3On() {
        return switches.optionalFeatures() && !"off".equalsIgnoreCase(System.getProperty("vulkrow.device.eds3", "on"));
    }

    String eds3Report() {
        return eds3() || eds2LogicOp() ? "[" + (eds3BlendEnable() ? "blendEnable " : "") + (eds3BlendEquation() ? "blendEquation " : "")
                + (eds3WriteMask() ? "writeMask " : "") + (eds3PolygonMode() ? "polygonMode " : "") + (eds3LogicOpEnable() ? "logicOpEnable " : "")
                + (eds2LogicOp() ? "logicOp(eds2) " : "") + "]" : "none";
    }
    /**
     * present fences for swapchain retirement. Needs the instance's VK_EXT_surface_maintenance1 (Vulkan.java enables it
     * when the loader has it) and a presentable device; -Dvulkrow.swapchainMaintenance1=off for bisecting.
     */
    public boolean swapchainMaintenance1() {
        return offered.swapchainMaintenance1 && SURFACE_MAINTENANCE1 && !"off".equals(System.getProperty("vulkrow.swapchainMaintenance1"));
    }

    public static final String EXT_SWAPCHAIN_MAINTENANCE1 = "VK_EXT_swapchain_maintenance1";
    /** set by Vulkan.createInstance when VK_EXT_surface_maintenance1 is enabled on the instance */
    public static volatile boolean SURFACE_MAINTENANCE1;
    public boolean asyncTransferQueue() { return offered.asyncTransferQueue; }
    public boolean rt() { return rt; }
    public String rtUnavailable() { return rtUnavailable; }
    public RtCapabilities rtCaps() {
        return new RtCapabilities(offered.rtExtensions && offered.accelerationStructure, offered.rtExtensions && offered.rayQuery,
                offered.bufferDeviceAddress, false, false, offered.deviceLocalBytes);
    }
    public boolean snormAsVertex() { return offered.snormAsVertex; }
    // FSR / velocity (former temporal.DeviceCaps): every bit below is enabled whenever offered
    public boolean int16() { return offered.shaderInt16; }
    public boolean float16() { return offered.shaderFloat16; }
    public boolean storage16() { return offered.storage16; }
    public int subgroupSize() { return offered.subgroupSize; }
    public boolean subgroupBasic() { return (offered.subgroupOps & VK_SUBGROUP_FEATURE_BASIC_BIT) != 0; }
    public boolean subgroupQuad() { return (offered.subgroupOps & VK_SUBGROUP_FEATURE_QUAD_BIT) != 0; }
    public boolean subgroupInCompute() { return (offered.subgroupStages & VK_SHADER_STAGE_COMPUTE_BIT) != 0; }
    public boolean rg16fStorage() { return offered.rg16fStorage; }

    /** the upscaler was wanted at launch (see {@link Switches#upscaleRequestedAtLaunch}) */
    public boolean upscaleRequested() { return recorded && switches.upscaleRequested(); }

    /** the camera velocity compute pass can run */
    public boolean velocityCapable() { return upscaleRequested() && offered.storageExtendedFormats && offered.rg16fStorage; }

    /** what FSR 3.1's VK backend needs (non-16-bit permutations; quad subgroup ops in compute) */
    public boolean fsrCapable() {
        return upscaleRequested() && offered.storageExtendedFormats && offered.storageWriteWithoutFormat && subgroupBasic() && subgroupQuad() && subgroupInCompute();
    }

    /** 16-bit shader permutations only with Float16 + Int16 + 16-bit storage enabled on the device */
    public boolean fp16ShadersAllowed() { return upscaleRequested() && offered.shaderFloat16 && offered.shaderInt16 && offered.storage16; }

    /**
     * TESS: whether Vulkrow serves the Iris flag TESSELLATION_SHADERS. {@code -Dvulkrow.pack.tess=auto} (default) follows the device and
     * assumes yes before a device exists (offline harnesses); {@code off} never; {@code on} always (offline tests only).
     */
    public static boolean tessellationServed() {
        return switch (System.getProperty("vulkrow.pack.tess", "auto")) {
            case "off" -> false;
            case "on" -> true;
            default -> !game.recorded || game.offered.tessellationShader;
        };
    }

    public String upscaleReport() {
        return "upscale " + (upscaleRequested() ? "requested" : "not requested") + ", device features: storageExtendedFormats=" + offered.storageExtendedFormats + " writeWithoutFormat=" + offered.storageWriteWithoutFormat
                + " readWithoutFormat=" + offered.storageReadWithoutFormat + " rg16fStorage=" + offered.rg16fStorage
                + " int16=" + offered.shaderInt16 + " float16=" + offered.shaderFloat16 + " storage16=" + offered.storage16
                + " subgroup(size " + offered.subgroupSize + " basic=" + subgroupBasic() + " quad=" + subgroupQuad()
                + " compute=" + subgroupInCompute() + ") -> velocity " + velocityCapable() + ", fsr " + fsrCapable() + ", fp16 " + fp16ShadersAllowed();
    }

    public String report() {
        Offered o = offered;
        return "device profile: " + o.name + " Vulkan " + VK_API_VERSION_MAJOR(o.apiVersion) + "." + VK_API_VERSION_MINOR(o.apiVersion) + "."
                + VK_API_VERSION_PATCH(o.apiVersion) + (missing.isEmpty() ? " baseline OK" : " BELOW BASELINE missing=" + missing)
                + " localRead=" + o.dynamicRenderingLocalRead + (o.localReadDepthStencil ? "(+depth/stencil)" : "")
                + " pushDescriptor=" + o.pushDescriptor + "(max " + o.maxPushDescriptors + ") hostImageCopy=" + o.hostImageCopy
                + " asyncTransfer=" + o.asyncTransferQueue + " gpl=" + gpl() + " pipelineBinary=" + pipelineBinary()
                + " deviceFault=" + deviceFault() + " eds3=" + eds3Report() + " swapchainMaintenance1=" + swapchainMaintenance1() + " budget=" + memoryBudget() + " priority=" + memoryPriority()
                + " sync=" + (timeline() || !recorded ? "timeline" : "binary") + " " + packRobust.report()
                + " rt=" + (rt ? "on" : switches.rtRequested() ? "unavailable(" + rtUnavailable + ")" : "not-requested");
    }

    /** One clear message for a machine whose devices are all below the baseline. */
    public static String baselineMessage(List<DeviceProfile> candidates) {
        StringBuilder b = new StringBuilder("Vulkrow needs a graphics driver with Vulkan 1.4. ");
        if (candidates.isEmpty()) b.append("No Vulkan device was found. ");
        for (DeviceProfile p : candidates)
            b.append(p.offered.name).append(": missing ").append(String.join(", ", p.missing)).append(". ");
        b.append("Update the graphics driver (AMD/Intel on Linux: Mesa 25.0 or newer; NVIDIA: driver 570 or newer).");
        return b.toString();
    }

    // ------------------------------------------------------------------------------------------------------------------------
    /** Reads what {@code pd} offers. Heap-light: structs on {@code outer}'s stack; extensions enumerated on the heap (H1A). */
    public static Offered query(MemoryStack outer, VkPhysicalDevice pd) {
        Offered o = new Offered();
        try (MemoryStack s = outer.push()) {
            VkPhysicalDeviceProperties pr = VkPhysicalDeviceProperties.calloc(s);
            vkGetPhysicalDeviceProperties(pd, pr);
            o.name = pr.deviceNameString();
            o.apiVersion = pr.apiVersion();
            o.vendorId = pr.vendorID();
            Set<String> ex = net.vulkanmod.vulkan.util.VkEnum.deviceExtensions(pd);
            o.extensions = ex;
            boolean v14 = o.apiVersion >= VulkrowVk14.VK_API_VERSION_1_4;

            long chain = 0;
            VkPhysicalDeviceMemoryPriorityFeaturesEXT prio = null;
            VkPhysicalDeviceRobustness2FeaturesEXT rob2 = null;
            VkPhysicalDevicePipelineRobustnessFeaturesEXT pRob = null;
            VkPhysicalDeviceGraphicsPipelineLibraryFeaturesEXT gplF = null;
            VkPhysicalDeviceFaultFeaturesEXT fault = null;
            VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT scm1 = null;
            VkPhysicalDeviceExtendedDynamicState3FeaturesEXT eds3 = null;
            VkPhysicalDeviceExtendedDynamicState2FeaturesEXT eds2 = null;
            VkPhysicalDeviceAccelerationStructureFeaturesKHR as = null;
            VkPhysicalDeviceRayQueryFeaturesKHR rq = null;
            long binF = 0, f14 = 0;
            if (ex.contains(EXT_MEMORY_PRIORITY)) chain = (prio = VkPhysicalDeviceMemoryPriorityFeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_ROBUSTNESS2)) chain = (rob2 = VkPhysicalDeviceRobustness2FeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (!v14 && ex.contains("VK_EXT_pipeline_robustness"))
                chain = (pRob = VkPhysicalDevicePipelineRobustnessFeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_GPL) && ex.contains(EXT_PIPELINE_LIBRARY))
                chain = (gplF = VkPhysicalDeviceGraphicsPipelineLibraryFeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_DEVICE_FAULT)) chain = (fault = VkPhysicalDeviceFaultFeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_SWAPCHAIN_MAINTENANCE1))
                chain = (scm1 = VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_EDS3)) chain = (eds3 = VkPhysicalDeviceExtendedDynamicState3FeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            if (ex.contains(EXT_EDS2)) chain = (eds2 = VkPhysicalDeviceExtendedDynamicState2FeaturesEXT.calloc(s).sType$Default().pNext(chain)).address();
            o.rtExtensions = ex.containsAll(List.of(RT_EXTENSIONS));
            if (o.rtExtensions) {
                chain = (as = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(s).sType$Default().pNext(chain)).address();
                chain = (rq = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(s).sType$Default().pNext(chain)).address();
            }
            if (ex.contains(VulkrowVk14.VK_KHR_PIPELINE_BINARY)) chain = binF = VulkrowVk14.pipelineBinaryFeatures(s, chain, false);
            if (v14) chain = f14 = VulkrowVk14.features14(s, chain);
            boolean v13 = o.apiVersion >= VK13.VK_API_VERSION_1_3;
            VkPhysicalDeviceVulkan13Features f13 = VkPhysicalDeviceVulkan13Features.calloc(s).sType$Default();
            if (v13) {
                f13.pNext(chain);
                chain = f13.address();
            }
            VkPhysicalDeviceVulkan12Features f12 = VkPhysicalDeviceVulkan12Features.calloc(s).sType$Default().pNext(chain);
            VkPhysicalDeviceVulkan11Features f11 = VkPhysicalDeviceVulkan11Features.calloc(s).sType$Default().pNext(f12.address());
            VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(f11.address());
            vkGetPhysicalDeviceFeatures2(pd, f2);

            VkPhysicalDeviceFeatures c = f2.features();
            o.samplerAnisotropy = c.samplerAnisotropy();
            o.logicOp = c.logicOp();
            o.wideLines = c.wideLines();
            o.multiDrawIndirect = c.multiDrawIndirect();
            o.drawIndirectFirstInstance = c.drawIndirectFirstInstance();
            o.robustBufferAccess = c.robustBufferAccess();
            o.vertexStores = c.vertexPipelineStoresAndAtomics();
            o.fragmentStores = c.fragmentStoresAndAtomics();
            o.independentBlend = c.independentBlend();
            o.geometryShader = c.geometryShader();
            o.tessellationShader = c.tessellationShader();
            o.storageExtendedFormats = c.shaderStorageImageExtendedFormats();
            o.storageReadWithoutFormat = c.shaderStorageImageReadWithoutFormat();
            o.storageWriteWithoutFormat = c.shaderStorageImageWriteWithoutFormat();
            o.shaderInt16 = c.shaderInt16();
            o.sampledImageArrayDynamicIndexing = c.shaderSampledImageArrayDynamicIndexing();
            o.storageImageArrayDynamicIndexing = c.shaderStorageImageArrayDynamicIndexing();
            o.shaderDrawParameters = f11.shaderDrawParameters();
            o.storage16 = f11.storageBuffer16BitAccess();
            o.drawIndirectCount = f12.drawIndirectCount();
            o.samplerFilterMinmax = f12.samplerFilterMinmax();
            o.shaderFloat16 = f12.shaderFloat16();
            o.timelineSemaphore = f12.timelineSemaphore();
            o.bufferDeviceAddress = f12.bufferDeviceAddress();
            o.descriptorIndexing = f12.descriptorIndexing();
            o.runtimeDescriptorArray = f12.runtimeDescriptorArray();
            o.partiallyBound = f12.descriptorBindingPartiallyBound();
            o.sampledImageUpdateAfterBind = f12.descriptorBindingSampledImageUpdateAfterBind();
            o.storageImageUpdateAfterBind = f12.descriptorBindingStorageImageUpdateAfterBind();
            o.updateUnusedWhilePending = f12.descriptorBindingUpdateUnusedWhilePending();
            if (v13) {
                o.dynamicRendering = f13.dynamicRendering();
                o.synchronization2 = f13.synchronization2();
                o.maintenance4 = f13.maintenance4();
            }
            if (v14) {
                o.dynamicRenderingLocalRead = VulkrowVk14.f14(f14, VulkrowVk14.F14_DYNAMIC_RENDERING_LOCAL_READ);
                o.pushDescriptor = VulkrowVk14.f14(f14, VulkrowVk14.F14_PUSH_DESCRIPTOR);
                o.maintenance5 = VulkrowVk14.f14(f14, VulkrowVk14.F14_MAINTENANCE5);
                o.maintenance6 = VulkrowVk14.f14(f14, VulkrowVk14.F14_MAINTENANCE6);
                o.hostImageCopy = VulkrowVk14.f14(f14, VulkrowVk14.F14_HOST_IMAGE_COPY);
                o.pipelineRobustness = VulkrowVk14.f14(f14, VulkrowVk14.F14_PIPELINE_ROBUSTNESS);
            } else if (pRob != null) {
                o.pipelineRobustness = pRob.pipelineRobustness();
            }
            o.memoryBudget = ex.contains(EXT_MEMORY_BUDGET);
            o.memoryPriority = prio != null && prio.memoryPriority();
            o.robustness2 = rob2 != null;
            o.robustBufferAccess2 = rob2 != null && rob2.robustBufferAccess2();
            o.robustImageAccess2 = rob2 != null && rob2.robustImageAccess2();
            o.gpl = gplF != null && gplF.graphicsPipelineLibrary();
            o.deviceFault = fault != null && fault.deviceFault();
            o.swapchainMaintenance1 = scm1 != null && scm1.swapchainMaintenance1();
            if (eds3 != null) {
                o.eds3BlendEnable = eds3.extendedDynamicState3ColorBlendEnable();
                o.eds3BlendEquation = eds3.extendedDynamicState3ColorBlendEquation();
                o.eds3WriteMask = eds3.extendedDynamicState3ColorWriteMask();
                o.eds3PolygonMode = eds3.extendedDynamicState3PolygonMode();
                o.eds3LogicOpEnable = eds3.extendedDynamicState3LogicOpEnable();
            }
            o.eds2LogicOp = eds2 != null && eds2.extendedDynamicState2LogicOp();
            o.accelerationStructure = as != null && as.accelerationStructure();
            o.rayQuery = rq != null && rq.rayQuery();
            o.pipelineBinary = binF != 0 && VulkrowVk14.pipelineBinaries(binF);

            // properties: subgroup (1.1) + push descriptors / local read (1.4)
            VkPhysicalDeviceSubgroupProperties sg = VkPhysicalDeviceSubgroupProperties.calloc(s).sType$Default();
            long p14 = v14 ? VulkrowVk14.properties14(s, 0) : 0;
            if (p14 != 0) sg.pNext(p14);
            vkGetPhysicalDeviceProperties2(pd, VkPhysicalDeviceProperties2.calloc(s).sType$Default().pNext(sg.address()));
            o.subgroupSize = sg.subgroupSize();
            o.subgroupOps = sg.supportedOperations();
            o.subgroupStages = sg.supportedStages();
            if (p14 != 0) {
                o.maxPushDescriptors = VulkrowVk14.maxPushDescriptors(p14);
                o.localReadDepthStencil = VulkrowVk14.localReadDepthStencil(p14);
            }

            VkFormatProperties fp = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(pd, VK_FORMAT_R16G16_SFLOAT, fp);
            o.rg16fStorage = (fp.optimalTilingFeatures() & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
            vkGetPhysicalDeviceFormatProperties(pd, VK_FORMAT_R16G16B16A16_SNORM, fp);
            o.snormAsVertex = (fp.bufferFeatures() & KHRAccelerationStructure.VK_FORMAT_FEATURE_ACCELERATION_STRUCTURE_VERTEX_BUFFER_BIT_KHR) != 0;
            vkGetPhysicalDeviceFormatProperties(pd, VK_FORMAT_R32_SFLOAT, fp);
            o.r32fMinmax = (fp.optimalTilingFeatures() & VK12.VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_MINMAX_BIT) != 0;

            var n = s.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, n, null);
            VkQueueFamilyProperties.Buffer qf = VkQueueFamilyProperties.malloc(n.get(0), s);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, n, qf);
            for (int i = 0; i < n.get(0); i++) {
                int fl = qf.get(i).queueFlags();
                if ((fl & VK_QUEUE_GRAPHICS_BIT) == 0 && (fl & (VK_QUEUE_TRANSFER_BIT | VK_QUEUE_COMPUTE_BIT)) != 0) o.asyncTransferQueue = true;
            }
            // hardware matrix only: the Profiles layer cannot simulate queue families on lavapipe (one family), so the hardware matrix
            // passes the simulated GPU's answer from its profile JSON. Ignored unless a profile is being simulated.
            String simQ = dev.elemore.vulkrow.boot.LegacyNames.getenv("VULKROW_HW_ASYNC_TRANSFER");
            if (simQ != null && System.getenv("VK_KHRONOS_PROFILES_PROFILE_FILE") != null) o.asyncTransferQueue = Boolean.parseBoolean(simQ);
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
            vkGetPhysicalDeviceMemoryProperties(pd, mp);
            for (int i = 0; i < mp.memoryHeapCount(); i++)
                if ((mp.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) o.deviceLocalBytes = Math.max(o.deviceLocalBytes, mp.memoryHeaps(i).size());
        }
        return o;
    }

    // ------------------------------------------------------------------------------------------------------------------------
    /** Extra device-creation step owned elsewhere (PresentPacer's present_id/present_wait): may add structs behind {@code e12} and extensions. */
    @FunctionalInterface
    public interface ChainHook {
        void extend(MemoryStack s, VkPhysicalDevice pd, List<String> extensions, VkPhysicalDeviceVulkan12Features e12);
    }

    /** a created device: the handle (LWJGL capabilities at 1.4, clamped to 1.3 by LWJGL), its profile, and the self-check line */
    public record Created(VkDevice device, DeviceProfile profile, String enabledFeatures) {}

    /**
     * Creates the device for {@code pd} with the production chain. {@code queues} as the caller wants them; {@code hook} may be null;
     * {@code presentable} enables VK_KHR_swapchain (the game; headless harnesses have no surface extension on their instance).
     * Throws {@link BelowBaselineException} when the device does not meet the baseline. RT: a failure while preparing the RT
     * part or a refused vkCreateDevice with it turns RT off (one rt failure record) and retries once without it.
     */
    public static Created create(MemoryStack outer, VkPhysicalDevice pd, VkDeviceQueueCreateInfo.Buffer queues, Switches sw, ChainHook hook,
                                 boolean presentable) {
        return create(outer, pd, query(outer, pd), queues, sw, hook, presentable);
    }

    /** {@link #create} from an {@link Offered} the caller already has (hwCapsRepro masks a feature to test a fallback; only ever a SUBSET of the real one) */
    public static Created create(MemoryStack outer, VkPhysicalDevice pd, Offered o, VkDeviceQueueCreateInfo.Buffer queues, Switches sw, ChainHook hook,
                                 boolean presentable) {
        DeviceProfile p = decide(o, sw);
        if (!p.meetsBaseline()) throw new BelowBaselineException(baselineMessage(List.of(p)));
        p = rtPrepared(p);
        try (MemoryStack s = outer.push()) {
            int res;
            List<Runnable> frees = new ArrayList<>();
            try {
                Attempt a = attempt(s, pd, queues, p, hook, presentable, frees);
                res = a.result;
                if (res != VK_SUCCESS && p.rt) {
                    p = rtRefused(p, res);
                    a = attempt(s, pd, queues, p, hook, presentable, frees);
                    res = a.result;
                }
                net.vulkanmod.vulkan.Vulkan.checkResult(res, "Failed to create logical device");
                VkDevice d = new VkDevice(a.handle, pd, a.info, VulkrowVk14.VK_API_VERSION_1_4);
                return new Created(d, p, a.selfCheck);
            } finally {
                frees.forEach(Runnable::run);
            }
        }
    }

    /** the RT step before vkCreateDevice (seam {@code rt}); never throws: a failure records ONE rt failure and turns RT off */
    public static DeviceProfile rtPrepared(DeviceProfile p) {
        if (!p.rt) return p;
        try {
            dev.elemore.vulkrow.rt.game.RtFailures.inject("deviceFeatures");
            return p;
        } catch (Throwable t) {
            dev.elemore.vulkrow.rt.game.RtSwitch.fallBack("deviceFeatures", t);
            return p.withoutRt("failed");
        }
    }

    /** the driver refused vkCreateDevice WITH the RT chain: ONE rt failure, RT off; the caller retries once without it */
    public static DeviceProfile rtRefused(DeviceProfile p, int vkResult) {
        dev.elemore.vulkrow.rt.game.RtSwitch.fallBack("deviceCreate", new IllegalStateException("vkCreateDevice with the RT features returned "
                + vkResult + "; retried without them"));
        return p.withoutRt("refused(" + vkResult + ")");
    }

    public static final class BelowBaselineException extends RuntimeException {
        public BelowBaselineException(String msg) {
            super(msg);
        }
    }

    private record Attempt(int result, long handle, VkDeviceCreateInfo info, String selfCheck) {}

    private static Attempt attempt(MemoryStack s, VkPhysicalDevice pd, VkDeviceQueueCreateInfo.Buffer queues, DeviceProfile p, ChainHook hook,
                                   boolean presentable, List<Runnable> frees) {
        Offered o = p.offered;
        VkPhysicalDeviceFeatures2 e2 = VkPhysicalDeviceFeatures2.calloc(s).sType$Default();
        VkPhysicalDeviceVulkan11Features e11 = VkPhysicalDeviceVulkan11Features.calloc(s).sType$Default();
        VkPhysicalDeviceVulkan12Features e12 = VkPhysicalDeviceVulkan12Features.calloc(s).sType$Default();
        VkPhysicalDeviceVulkan13Features e13 = VkPhysicalDeviceVulkan13Features.calloc(s).sType$Default();
        long e14 = VulkrowVk14.features14(s, 0);
        e2.pNext(e11.address());
        e11.pNext(e12.address());
        e12.pNext(e13.address());
        e13.pNext(e14);
        VkPhysicalDeviceFeatures c = e2.features();

        // terrain / api-4 indirect tiers (IndirectDrawCaps keeps the decision tables; it reads the offered bits)
        VkPhysicalDeviceFeatures2 a2 = VkPhysicalDeviceFeatures2.calloc(s).sType$Default();
        VkPhysicalDeviceVulkan11Features a11 = VkPhysicalDeviceVulkan11Features.calloc(s).sType$Default().shaderDrawParameters(o.shaderDrawParameters);
        VkPhysicalDeviceVulkan12Features a12 = VkPhysicalDeviceVulkan12Features.calloc(s).sType$Default().drawIndirectCount(o.drawIndirectCount)
                .samplerFilterMinmax(o.samplerFilterMinmax);
        a2.features().multiDrawIndirect(o.multiDrawIndirect).drawIndirectFirstInstance(o.drawIndirectFirstInstance);
        net.vulkanmod.vulkan.device.IndirectDrawCaps.applyDrawCount(a12, e12);
        net.vulkanmod.vulkan.device.IndirectDrawCaps.applyMinmax(a12, e12);
        net.vulkanmod.vulkan.device.IndirectDrawCaps.noteMinmaxFormat(o.r32fMinmax);
        net.vulkanmod.vulkan.device.IndirectDrawCaps.apply(a2.features(), a11, c, e11);

        // core 1.0: everything Vulkrow uses, where offered
        c.samplerAnisotropy(o.samplerAnisotropy).logicOp(o.logicOp).wideLines(o.wideLines)
                .vertexPipelineStoresAndAtomics(o.vertexStores).fragmentStoresAndAtomics(o.fragmentStores).independentBlend(o.independentBlend)
                .geometryShader(o.geometryShader).tessellationShader(o.tessellationShader)
                .shaderStorageImageExtendedFormats(o.storageExtendedFormats).shaderStorageImageReadWithoutFormat(o.storageReadWithoutFormat)
                .shaderStorageImageWriteWithoutFormat(o.storageWriteWithoutFormat).shaderInt16(o.shaderInt16)
                .shaderSampledImageArrayDynamicIndexing(true).shaderStorageImageArrayDynamicIndexing(true);
        // 1.1 / 1.2 / 1.3 / 1.4: the baseline set + optional bits where offered
        e11.storageBuffer16BitAccess(o.storage16);
        e12.timelineSemaphore(true).bufferDeviceAddress(true).shaderFloat16(o.shaderFloat16)
                .descriptorIndexing(true).runtimeDescriptorArray(true).descriptorBindingPartiallyBound(true)
                .descriptorBindingSampledImageUpdateAfterBind(true).descriptorBindingStorageImageUpdateAfterBind(true)
                .descriptorBindingUpdateUnusedWhilePending(true);
        e13.dynamicRendering(true).synchronization2(true).maintenance4(o.maintenance4);
        VulkrowVk14.f14(e14, VulkrowVk14.F14_DYNAMIC_RENDERING_LOCAL_READ, true);
        VulkrowVk14.f14(e14, VulkrowVk14.F14_PUSH_DESCRIPTOR, true);
        VulkrowVk14.f14(e14, VulkrowVk14.F14_MAINTENANCE5, true);
        VulkrowVk14.f14(e14, VulkrowVk14.F14_MAINTENANCE6, o.maintenance6);
        VulkrowVk14.f14(e14, VulkrowVk14.F14_HOST_IMAGE_COPY, o.hostImageCopy);
        // only the pipelineRobustness feature device-wide; pack pipelines opt in per pipeline
        VulkrowVk14.f14(e14, VulkrowVk14.F14_PIPELINE_ROBUSTNESS, p.packRobust.pipelineRobustness());

        List<String> exts = new ArrayList<>();
        if (presentable) exts.add("VK_KHR_swapchain");
        long tail = 0;
        if (p.memoryBudget()) exts.add(EXT_MEMORY_BUDGET);
        if (p.memoryPriority()) {
            exts.add(EXT_MEMORY_PRIORITY);
            tail = VkPhysicalDeviceMemoryPriorityFeaturesEXT.calloc(s).sType$Default().memoryPriority(true).pNext(tail).address();
        }
        if (p.packRobust.ext2()) exts.add(EXT_ROBUSTNESS2);
        if (p.gpl()) {
            exts.add(EXT_PIPELINE_LIBRARY);
            exts.add(EXT_GPL);
            tail = VkPhysicalDeviceGraphicsPipelineLibraryFeaturesEXT.calloc(s).sType$Default().graphicsPipelineLibrary(true).pNext(tail).address();
        }
        if (p.pipelineBinary()) {
            exts.add(VulkrowVk14.VK_KHR_PIPELINE_BINARY);
            tail = VulkrowVk14.pipelineBinaryFeatures(s, tail, true);
        }
        if (presentable && p.swapchainMaintenance1()) {
            exts.add(EXT_SWAPCHAIN_MAINTENANCE1);
            tail = VkPhysicalDeviceSwapchainMaintenance1FeaturesEXT.calloc(s).sType$Default().swapchainMaintenance1(true).pNext(tail).address();
        }
        if (p.deviceFault()) {
            exts.add(EXT_DEVICE_FAULT);
            tail = VkPhysicalDeviceFaultFeaturesEXT.calloc(s).sType$Default().deviceFault(true).pNext(tail).address();
        }
        if (p.eds3()) { // optional and additive; only the bits the pipeline keys use
            exts.add(EXT_EDS3);
            tail = VkPhysicalDeviceExtendedDynamicState3FeaturesEXT.calloc(s).sType$Default().extendedDynamicState3ColorBlendEnable(p.eds3BlendEnable())
                    .extendedDynamicState3ColorBlendEquation(p.eds3BlendEquation()).extendedDynamicState3ColorWriteMask(p.eds3WriteMask())
                    .extendedDynamicState3PolygonMode(p.eds3PolygonMode()).extendedDynamicState3LogicOpEnable(p.eds3LogicOpEnable()).pNext(tail).address();
        }
        if (p.eds2LogicOp()) {
            exts.add(EXT_EDS2);
            tail = VkPhysicalDeviceExtendedDynamicState2FeaturesEXT.calloc(s).sType$Default().extendedDynamicState2LogicOp(true).pNext(tail).address();
        }
        if (p.rt) {
            java.util.Collections.addAll(exts, RT_EXTENSIONS);
            tail = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(s).sType$Default().accelerationStructure(true).pNext(tail).address();
            tail = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(s).sType$Default().rayQuery(true).pNext(tail).address();
        }
        MemoryUtil.memPutAddress(e14 + 8, tail);
        if (hook != null) hook.extend(s, pd, exts, e12); // chains in front of e12's pNext (e13 stays behind it)

        String self = "samplerAnisotropy=" + c.samplerAnisotropy() + " logicOp=" + c.logicOp() + " multiDrawIndirect=" + c.multiDrawIndirect()
                + " drawIndirectFirstInstance=" + c.drawIndirectFirstInstance() + " wideLines=" + c.wideLines()
                + " shaderDrawParameters=" + e11.shaderDrawParameters() + " drawIndirectCount=" + e12.drawIndirectCount()
                + " vertexPipelineStoresAndAtomics=" + o.vertexStores + " fragmentStoresAndAtomics=" + o.fragmentStores
                + " independentBlend=" + o.independentBlend + " geometryShader=" + o.geometryShader + " tessellationShader=" + o.tessellationShader
                + " storageWithoutFormat=" + o.storageWriteWithoutFormat + "/" + o.storageReadWithoutFormat
                + " int16=" + o.shaderInt16 + " float16=" + o.shaderFloat16 + " storage16=" + o.storage16
                + " api=1.4 localRead=true pushDescriptor=true maintenance5=true hostImageCopy=" + o.hostImageCopy
                + " timelineSemaphore=true memoryBudget=" + p.memoryBudget() + " memoryPriority=" + p.memoryPriority()
                + " gpl=" + p.gpl() + " pipelineBinary=" + p.pipelineBinary() + " deviceFault=" + p.deviceFault() + " eds3=" + p.eds3Report()
                + " packRobustness=" + p.packRobust.pipelineRobustness() + (p.packRobust.buffer2() ? "/rba2" : "") + (p.packRobust.image2() ? "/ria2" : "")
                + (p.switches.rtRequested() ? (p.rt ? " rt=[accelerationStructure rayQuery bufferDeviceAddress snormAsVertex=" + o.snormAsVertex + "]"
                        : " rt=unavailable(" + p.rtUnavailable + ")") : "");

        VkDeviceCreateInfo ci = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
        ci.pNext(e2.address()); // .address(): the typed pNext(struct) overload OVERWRITES the struct's own pNext (trap)
        PointerBuffer names = MemoryUtil.memAllocPointer(exts.size()); // H1A: names on the heap
        frees.add(() -> MemoryUtil.memFree(names));
        for (String n : new LinkedHashSet<>(exts)) {
            java.nio.ByteBuffer b = MemoryUtil.memUTF8(n);
            frees.add(() -> MemoryUtil.memFree(b));
            names.put(b);
        }
        names.flip();
        ci.ppEnabledExtensionNames(names);
        PointerBuffer out = s.mallocPointer(1);
        int r = vkCreateDevice(pd, ci, null, out);
        return new Attempt(r, out.get(0), ci, self);
    }
}
