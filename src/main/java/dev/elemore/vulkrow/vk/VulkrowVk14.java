package dev.elemore.vulkrow.vk;

import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static org.lwjgl.system.MemoryUtil.*;
import static org.lwjgl.vulkan.VK10.vkGetDeviceProcAddr;

/**
 * the Vulkan 1.4-era structs and entry points the LWJGL 3.3.3 bindings lack (Minecraft 1.21.1 ships the 3.3.3 core,
 * and 3.4.x bindings cannot load on it). Structs are laid out by hand from vulkan_core.h
 * (header 1.4.363); commands are resolved per device with {@code vkGetDeviceProcAddr} (core 1.4 name first, the KHR alias
 * second) and called through the 3.3.3 core's JNI invokers. LWJGL's capability builder clamps a 1.4 apiVersion to 1.3
 * ({@code VK.getEnabledExtensionSet}), so every 1.0..1.3 binding keeps working on a 1.4 device; only what is listed here needs
 * the shim. Every entry is exercised with validation on by {@code vk14DeviceRepro}.
 */
public final class VulkrowVk14 {
    private VulkrowVk14() {}

    public static final int VK_API_VERSION_1_4 = (1 << 22) | (4 << 12);

    // ---- structure types (vulkan_core.h) ----
    public static final int STYPE_PHYSICAL_DEVICE_VULKAN_1_4_FEATURES = 55;
    public static final int STYPE_PHYSICAL_DEVICE_VULKAN_1_4_PROPERTIES = 56;
    public static final int STYPE_RENDERING_ATTACHMENT_LOCATION_INFO = 1000232001;
    public static final int STYPE_RENDERING_INPUT_ATTACHMENT_INDEX_INFO = 1000232002;
    public static final int STYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO = 1000470005;
    public static final int STYPE_PHYSICAL_DEVICE_PIPELINE_BINARY_FEATURES_KHR = 1000483000;
    public static final int STYPE_PIPELINE_BINARY_CREATE_INFO_KHR = 1000483001;
    public static final int STYPE_PIPELINE_BINARY_INFO_KHR = 1000483002;
    public static final int STYPE_PIPELINE_BINARY_KEY_KHR = 1000483003;
    public static final int STYPE_RELEASE_CAPTURED_PIPELINE_DATA_INFO_KHR = 1000483005;
    public static final int STYPE_PIPELINE_BINARY_DATA_INFO_KHR = 1000483006;
    public static final int STYPE_PIPELINE_CREATE_INFO_KHR = 1000483007;
    public static final int STYPE_PIPELINE_BINARY_HANDLES_INFO_KHR = 1000483009;

    public static final int VK_IMAGE_LAYOUT_RENDERING_LOCAL_READ = 1000232000;
    public static final long VK_PIPELINE_CREATE_2_CAPTURE_DATA_BIT_KHR = 0x80000000L;
    public static final int VK_MAX_PIPELINE_BINARY_KEY_SIZE_KHR = 32;
    public static final String VK_KHR_PIPELINE_BINARY = "VK_KHR_pipeline_binary";

    // ---- VkPhysicalDeviceVulkan14Features: sType, pNext, then 21 VkBool32 in header order ----
    public static final int F14_GLOBAL_PRIORITY_QUERY = 0, F14_SHADER_SUBGROUP_ROTATE = 1, F14_SHADER_SUBGROUP_ROTATE_CLUSTERED = 2,
            F14_SHADER_FLOAT_CONTROLS2 = 3, F14_SHADER_EXPECT_ASSUME = 4, F14_RECTANGULAR_LINES = 5, F14_BRESENHAM_LINES = 6,
            F14_SMOOTH_LINES = 7, F14_STIPPLED_RECTANGULAR_LINES = 8, F14_STIPPLED_BRESENHAM_LINES = 9, F14_STIPPLED_SMOOTH_LINES = 10,
            F14_VERTEX_ATTRIBUTE_INSTANCE_RATE_DIVISOR = 11, F14_VERTEX_ATTRIBUTE_INSTANCE_RATE_ZERO_DIVISOR = 12, F14_INDEX_TYPE_UINT8 = 13,
            F14_DYNAMIC_RENDERING_LOCAL_READ = 14, F14_MAINTENANCE5 = 15, F14_MAINTENANCE6 = 16, F14_PIPELINE_PROTECTED_ACCESS = 17,
            F14_PIPELINE_ROBUSTNESS = 18, F14_HOST_IMAGE_COPY = 19, F14_PUSH_DESCRIPTOR = 20;
    static final int F14_COUNT = 21;
    static final int FEATURES14_ALLOC = 104; // members end at 16 + 4 * 21 = 100, struct alignment 8

    /** a zeroed VkPhysicalDeviceVulkan14Features on {@code s} with sType set and {@code pNext} = next */
    public static long features14(MemoryStack s, long next) {
        long p = s.ncalloc(8, FEATURES14_ALLOC, 1);
        memPutInt(p, STYPE_PHYSICAL_DEVICE_VULKAN_1_4_FEATURES);
        memPutAddress(p + 8, next);
        return p;
    }

    public static boolean f14(long struct, int field) {
        return memGetInt(struct + 16 + 4L * field) != 0;
    }

    public static void f14(long struct, int field, boolean v) {
        memPutInt(struct + 16 + 4L * field, v ? 1 : 0);
    }

    // ---- VkPhysicalDeviceVulkan14Properties (only the members Vulkrow reads; the rest stays zero) ----
    // offsets on LP64: lineSubPixelPrecisionBits 16, maxVertexAttribDivisor 20, supportsNonZeroFirstInstance 24, maxPushDescriptors 28,
    // localRead depth/stencil 32, multisampled 36, ..., pCopySrcLayouts 96, pCopyDstLayouts 112, optimalTilingLayoutUUID 120, sizeof 144
    static final int P14_MAX_PUSH_DESCRIPTORS = 28, P14_LOCAL_READ_DEPTH_STENCIL = 32;
    static final int PROPERTIES14_ALLOC = 160;

    public static long properties14(MemoryStack s, long next) {
        long p = s.ncalloc(8, PROPERTIES14_ALLOC, 1);
        memPutInt(p, STYPE_PHYSICAL_DEVICE_VULKAN_1_4_PROPERTIES);
        memPutAddress(p + 8, next);
        return p;
    }

    public static int maxPushDescriptors(long props14) {
        return memGetInt(props14 + P14_MAX_PUSH_DESCRIPTORS);
    }

    public static boolean localReadDepthStencil(long props14) {
        return memGetInt(props14 + P14_LOCAL_READ_DEPTH_STENCIL) != 0;
    }

    // ---- VkPhysicalDevicePipelineBinaryFeaturesKHR: sType, pNext, VkBool32 pipelineBinaries ----
    public static long pipelineBinaryFeatures(MemoryStack s, long next, boolean enable) {
        long p = s.ncalloc(8, 24, 1);
        memPutInt(p, STYPE_PHYSICAL_DEVICE_PIPELINE_BINARY_FEATURES_KHR);
        memPutAddress(p + 8, next);
        memPutInt(p + 16, enable ? 1 : 0);
        return p;
    }

    public static boolean pipelineBinaries(long struct) {
        return memGetInt(struct + 16) != 0;
    }

    /** generic pNext reader (every Vulkan input/output struct starts sType, pNext) */
    public static long pNext(long struct) {
        return memGetAddress(struct + 8);
    }

    // ---- VkRenderingAttachmentLocationInfo / VkRenderingInputAttachmentIndexInfo ----
    /** {@code locations[i]} = the shader output location of colour attachment i ({@code VK_ATTACHMENT_UNUSED} = not written) */
    public static long attachmentLocationInfo(MemoryStack s, int... locations) {
        long arr = s.nmalloc(4, 4 * Math.max(1, locations.length));
        for (int i = 0; i < locations.length; i++) memPutInt(arr + 4L * i, locations[i]);
        long p = s.ncalloc(8, 32, 1); // sType 0, pNext 8, colorAttachmentCount 16, pColorAttachmentLocations 24
        memPutInt(p, STYPE_RENDERING_ATTACHMENT_LOCATION_INFO);
        memPutInt(p + 16, locations.length);
        memPutAddress(p + 24, arr);
        return p;
    }

    /**
     * {@code colorInputIndices[i]} = the input_attachment_index colour attachment i is read as ({@code VK_ATTACHMENT_UNUSED} = not
     * read); {@code depthIndex} / {@code stencilIndex} < 0 = NULL pointer (depth / stencil read without an index, i.e. not mapped)
     */
    public static long inputAttachmentIndexInfo(MemoryStack s, int depthIndex, int stencilIndex, int... colorInputIndices) {
        long p = s.ncalloc(8, 48, 1);
        memPutInt(p, STYPE_RENDERING_INPUT_ATTACHMENT_INDEX_INFO);
        memPutInt(p + 16, colorInputIndices.length);
        long arr = colorInputIndices.length == 0 ? 0 : s.nmalloc(4, 4 * colorInputIndices.length);
        for (int i = 0; i < colorInputIndices.length; i++) memPutInt(arr + 4L * i, colorInputIndices[i]);
        memPutAddress(p + 24, arr);
        memPutAddress(p + 32, depthIndex < 0 ? 0 : s.nint(depthIndex));
        memPutAddress(p + 40, stencilIndex < 0 ? 0 : s.nint(stencilIndex));
        return p;
    }

    // ---- per-device function table ----
    /** The 1.4-era entry points of one device; 0 = not offered (pipeline binary without VK_KHR_pipeline_binary enabled). */
    public static final class Functions {
        public final long cmdSetRenderingAttachmentLocations, cmdSetRenderingInputAttachmentIndices, cmdPushDescriptorSet;
        public final long createPipelineBinaries, destroyPipelineBinary, getPipelineKey, getPipelineBinaryData, releaseCapturedPipelineData;

        Functions(VkDevice d) {
            cmdSetRenderingAttachmentLocations = proc(d, "vkCmdSetRenderingAttachmentLocations", "vkCmdSetRenderingAttachmentLocationsKHR");
            cmdSetRenderingInputAttachmentIndices = proc(d, "vkCmdSetRenderingInputAttachmentIndices", "vkCmdSetRenderingInputAttachmentIndicesKHR");
            cmdPushDescriptorSet = proc(d, "vkCmdPushDescriptorSet", "vkCmdPushDescriptorSetKHR");
            createPipelineBinaries = proc(d, "vkCreatePipelineBinariesKHR", null);
            destroyPipelineBinary = proc(d, "vkDestroyPipelineBinaryKHR", null);
            getPipelineKey = proc(d, "vkGetPipelineKeyKHR", null);
            getPipelineBinaryData = proc(d, "vkGetPipelineBinaryDataKHR", null);
            releaseCapturedPipelineData = proc(d, "vkReleaseCapturedPipelineDataKHR", null);
        }

        public boolean localRead() {
            return cmdSetRenderingAttachmentLocations != 0 && cmdSetRenderingInputAttachmentIndices != 0;
        }

        public boolean pipelineBinary() {
            return createPipelineBinaries != 0 && destroyPipelineBinary != 0 && getPipelineKey != 0 && getPipelineBinaryData != 0
                    && releaseCapturedPipelineData != 0;
        }

        private static long proc(VkDevice d, String core, String alias) {
            try (MemoryStack s = MemoryStack.stackPush()) {
                long p = vkGetDeviceProcAddr(d, s.UTF8(core));
                if (p == 0 && alias != null) p = vkGetDeviceProcAddr(d, s.UTF8(alias));
                return p;
            }
        }
    }

    private static volatile Functions game;
    private static volatile VkDevice gameDevice;

    /** the function table of {@code d} (cached for the game device; harness devices resolve each time) */
    public static Functions functions(VkDevice d) {
        if (d == gameDevice && game != null) return game;
        return new Functions(d);
    }

    /** DeviceManager, right after vkCreateDevice */
    public static Functions bindGame(VkDevice d) {
        Functions f = new Functions(d);
        gameDevice = d;
        game = f;
        return f;
    }

    private static long need(long fn, String name) {
        if (fn == 0) throw new IllegalStateException(name + " is not available on this device");
        return fn;
    }

    // ---- commands ----
    public static void vkCmdSetRenderingAttachmentLocations(VkCommandBuffer cb, long locationInfo) {
        JNI.callPPV(cb.address(), locationInfo, need(functions(cb.getDevice()).cmdSetRenderingAttachmentLocations, "vkCmdSetRenderingAttachmentLocations"));
    }

    public static void vkCmdSetRenderingInputAttachmentIndices(VkCommandBuffer cb, long indexInfo) {
        JNI.callPPV(cb.address(), indexInfo, need(functions(cb.getDevice()).cmdSetRenderingInputAttachmentIndices, "vkCmdSetRenderingInputAttachmentIndices"));
    }

    public static void vkCmdPushDescriptorSet(VkCommandBuffer cb, int bindPoint, long layout, int set, VkWriteDescriptorSet.Buffer writes) {
        JNI.callPJPV(cb.address(), bindPoint, layout, set, writes.remaining(), writes.address(),
                need(functions(cb.getDevice()).cmdPushDescriptorSet, "vkCmdPushDescriptorSet"));
    }

    /** VkResult vkCreatePipelineBinariesKHR(device, pCreateInfo, NULL, pBinaries) */
    public static int vkCreatePipelineBinariesKHR(VkDevice d, long createInfo, long handlesInfo) {
        return JNI.callPPPPI(d.address(), createInfo, NULL, handlesInfo, need(functions(d).createPipelineBinaries, "vkCreatePipelineBinariesKHR"));
    }

    public static void vkDestroyPipelineBinaryKHR(VkDevice d, long binary) {
        JNI.callPJPV(d.address(), binary, NULL, need(functions(d).destroyPipelineBinary, "vkDestroyPipelineBinaryKHR"));
    }

    /** VkResult vkGetPipelineKeyKHR(device, pPipelineCreateInfo (NULL = the global key), pPipelineKey) */
    public static int vkGetPipelineKeyKHR(VkDevice d, long pipelineCreateInfo, long key) {
        return JNI.callPPPI(d.address(), pipelineCreateInfo, key, need(functions(d).getPipelineKey, "vkGetPipelineKeyKHR"));
    }

    public static int vkGetPipelineBinaryDataKHR(VkDevice d, long info, long key, long pSize, long pData) {
        return JNI.callPPPPPI(d.address(), info, key, pSize, pData, need(functions(d).getPipelineBinaryData, "vkGetPipelineBinaryDataKHR"));
    }

    public static int vkReleaseCapturedPipelineDataKHR(VkDevice d, long info) {
        return JNI.callPPPI(d.address(), info, NULL, need(functions(d).releaseCapturedPipelineData, "vkReleaseCapturedPipelineDataKHR"));
    }

    // ---- pipeline-binary structs ----
    /** VkPipelineBinaryKeyKHR: sType 0, pNext 8, keySize 16, key[32] 20..51; sizeof 56 */
    public static long binaryKey(MemoryStack s) {
        long p = s.ncalloc(8, 56, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_KEY_KHR);
        return p;
    }

    public static int binaryKeySize(long key) {
        return memGetInt(key + 16);
    }

    public static byte[] binaryKeyBytes(long key) {
        byte[] b = new byte[Math.min(VK_MAX_PIPELINE_BINARY_KEY_SIZE_KHR, binaryKeySize(key))];
        for (int i = 0; i < b.length; i++) b[i] = memGetByte(key + 20 + i);
        return b;
    }

    /** VkPipelineBinaryCreateInfoKHR from a pipeline (created with CAPTURE_DATA): sType, pNext, pKeysAndDataInfo 16, pipeline 24, pPipelineCreateInfo 32 */
    public static long binaryCreateFromPipeline(MemoryStack s, long pipeline) {
        long p = s.ncalloc(8, 40, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_CREATE_INFO_KHR);
        memPutLong(p + 24, pipeline);
        return p;
    }

    /** VkPipelineBinaryCreateInfoKHR from stored keys + data (one binary): VkPipelineBinaryKeysAndDataKHR {count, pKeys, pData} */
    public static long binaryCreateFromData(MemoryStack s, long key, long data, long dataSize) {
        long bd = s.ncalloc(8, 16, 1); // VkPipelineBinaryDataKHR {size_t dataSize; void* pData}
        memPutAddress(bd, dataSize);
        memPutAddress(bd + 8, data);
        long kd = s.ncalloc(8, 24, 1);
        memPutInt(kd, 1);
        memPutAddress(kd + 8, key);
        memPutAddress(kd + 16, bd);
        long p = s.ncalloc(8, 40, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_CREATE_INFO_KHR);
        memPutAddress(p + 16, kd);
        return p;
    }

    /** VkPipelineBinaryHandlesInfoKHR: sType, pNext, count 16, pPipelineBinaries 24 */
    public static long binaryHandles(MemoryStack s, int count, long handles) {
        long p = s.ncalloc(8, 32, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_HANDLES_INFO_KHR);
        memPutInt(p + 16, count);
        memPutAddress(p + 24, handles);
        return p;
    }

    public static int binaryHandleCount(long handlesInfo) {
        return memGetInt(handlesInfo + 16);
    }

    /** VkPipelineBinaryDataInfoKHR: sType, pNext, pipelineBinary 16 */
    public static long binaryDataInfo(MemoryStack s, long binary) {
        long p = s.ncalloc(8, 24, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_DATA_INFO_KHR);
        memPutLong(p + 16, binary);
        return p;
    }

    /** VkReleaseCapturedPipelineDataInfoKHR: sType, pNext, pipeline 16 */
    public static long releaseCapturedInfo(MemoryStack s, long pipeline) {
        long p = s.ncalloc(8, 24, 1);
        memPutInt(p, STYPE_RELEASE_CAPTURED_PIPELINE_DATA_INFO_KHR);
        memPutLong(p + 16, pipeline);
        return p;
    }

    /** VkPipelineBinaryInfoKHR (chained into a pipeline create info): sType, pNext, binaryCount 16, pPipelineBinaries 24 */
    public static long binaryInfo(MemoryStack s, long next, int count, long handles) {
        long p = s.ncalloc(8, 32, 1);
        memPutInt(p, STYPE_PIPELINE_BINARY_INFO_KHR);
        memPutAddress(p + 8, next);
        memPutInt(p + 16, count);
        memPutAddress(p + 24, handles);
        return p;
    }

    /** VkPipelineCreateFlags2CreateInfo (maintenance5, core 1.4): sType, pNext, VkPipelineCreateFlags2 flags (64-bit) at 16 */
    public static long createFlags2(MemoryStack s, long next, long flags) {
        long p = s.ncalloc(8, 24, 1);
        memPutInt(p, STYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO);
        memPutAddress(p + 8, next);
        memPutLong(p + 16, flags);
        return p;
    }

    /** VkPipelineCreateInfoKHR wrapping a pipeline create info (for vkGetPipelineKeyKHR): sType, pNext = the create info */
    public static long pipelineCreateInfoKHR(MemoryStack s, long createInfo) {
        long p = s.ncalloc(8, 16, 1);
        memPutInt(p, STYPE_PIPELINE_CREATE_INFO_KHR);
        memPutAddress(p + 8, createInfo);
        return p;
    }
}
