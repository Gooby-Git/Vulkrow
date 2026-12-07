package net.vulkanmod.vulkan.shader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.elemore.vulkrow.cache.DiskCache;
import net.minecraft.util.GsonHelper;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.buffer.UniformBuffer;
import net.vulkanmod.vulkan.shader.SPIRVUtils.SPIRV;
import net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.shader.layout.AlignedStruct;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.shader.layout.Uniform;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.apache.commons.lang3.Validate;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public abstract class Pipeline {

    private static final VkDevice DEVICE = Vulkan.getVkDevice();
    protected static final long PIPELINE_CACHE = createPipelineCache();

    /** api 4: mod compute / indirect pipelines share Vulkrow's pipeline cache. */
    public static long pipelineCacheHandle() {
        return PIPELINE_CACHE;
    }
    protected static final List<Pipeline> PIPELINES = new LinkedList<>();

    private static final int PIPELINE_CACHE_HEADER_SIZE = 16 + VK_UUID_SIZE;

    private static String pipelineCacheFileName() {
        VkPhysicalDeviceProperties props = DeviceManager.deviceProperties;
        return "pipeline_cache_%08x_%08x_%08x.bin".formatted(props.vendorID(), props.deviceID(), props.driverVersion());
    }

    // VkPipelineCacheHeaderVersionOne: headerSize, headerVersion, vendorID, deviceID, pipelineCacheUUID
    private static boolean isValidPipelineCacheHeader(ByteBuffer data) {
        if (data.remaining() < PIPELINE_CACHE_HEADER_SIZE)
            return false;

        VkPhysicalDeviceProperties props = DeviceManager.deviceProperties;
        ByteBuffer d = data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN);

        if (d.getInt(0) < PIPELINE_CACHE_HEADER_SIZE || d.getInt(4) != VK_PIPELINE_CACHE_HEADER_VERSION_ONE
                || d.getInt(8) != props.vendorID() || d.getInt(12) != props.deviceID())
            return false;

        ByteBuffer uuid = props.pipelineCacheUUID();
        for (int i = 0; i < VK_UUID_SIZE; i++) {
            if (d.get(16 + i) != uuid.get(uuid.position() + i))
                return false;
        }
        return true;
    }

    private static long createPipelineCache() {
        ByteBuffer initialData = null;

        try {
            byte[] bytes = dev.elemore.vulkrow.perf.PerfOptions.pipelineDiskCache ? DiskCache.read(pipelineCacheFileName()) : null;
            if (bytes != null) {
                ByteBuffer buf = MemoryUtil.memAlloc(bytes.length);
                buf.put(bytes).flip();

                if (isValidPipelineCacheHeader(buf)) {
                    initialData = buf;
                    Initializer.LOGGER.info("Loaded pipeline cache from disk ({} KiB)", bytes.length / 1024);
                } else {
                    MemoryUtil.memFree(buf);
                    Initializer.LOGGER.info("Discarded pipeline cache: header does not match this device/driver");
                }
            }
        } catch (Throwable t) {
            initialData = null;
        }

        try (MemoryStack stack = stackPush()) {
            LongBuffer pPipelineCache = stack.mallocLong(1);

            if (initialData != null) {
                VkPipelineCacheCreateInfo cacheCreateInfo = VkPipelineCacheCreateInfo.calloc(stack);
                cacheCreateInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);
                cacheCreateInfo.pInitialData(initialData);

                int result = vkCreatePipelineCache(DEVICE, cacheCreateInfo, null, pPipelineCache);
                MemoryUtil.memFree(initialData);

                if (result == VK_SUCCESS)
                    return pPipelineCache.get(0);
                // fall through: recreate empty
            }

            VkPipelineCacheCreateInfo cacheCreateInfo = VkPipelineCacheCreateInfo.calloc(stack);
            cacheCreateInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO);

            if (vkCreatePipelineCache(DEVICE, cacheCreateInfo, null, pPipelineCache) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create graphics pipeline");
            }

            return pPipelineCache.get(0);
        }
    }

    private static void savePipelineCache() {
        if (!dev.elemore.vulkrow.perf.PerfOptions.pipelineDiskCache) return; // the player turned the on-disk cache off
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pSize = stack.mallocPointer(1);
            if (vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pSize, null) != VK_SUCCESS)
                return;

            int size = (int) pSize.get(0);
            if (size < PIPELINE_CACHE_HEADER_SIZE)
                return;

            ByteBuffer data = MemoryUtil.memAlloc(size);
            try {
                if (vkGetPipelineCacheData(DEVICE, PIPELINE_CACHE, pSize, data) != VK_SUCCESS)
                    return;

                byte[] bytes = new byte[(int) pSize.get(0)];
                data.get(bytes);
                DiskCache.write(pipelineCacheFileName(), bytes);
            } finally {
                MemoryUtil.memFree(data);
            }
        } catch (Throwable t) {
            // cache is optional
        }
    }

    public static void destroyPipelineCache() {
        PipelinePrewarm.shutdown(); // stop the worker (it uses the cache and the device), save the pre-warm list
        savePipelineCache();
        B3dPipelines.close(); // -Dvulkrow.rw.pipes=graph only (else never opened): counters line, the shared cache file
        Initializer.LOGGER.info("Vulkrow: {}", dev.elemore.vulkrow.perf.PipelineStats.line()); // gate metric at quit (both paths)
        Initializer.LOGGER.info("Vulkrow: {}", dev.elemore.vulkrow.perf.BindStats.line()); // gate metric at quit
        Initializer.LOGGER.info("SPIR-V cache: {} hits, {} misses", SPIRVUtils.getCacheHits(), SPIRVUtils.getCacheMisses());
        vkDestroyPipelineCache(DEVICE, PIPELINE_CACHE, null);
    }

    /**
     * at shutdown, destroys every pipeline still registered (mod / vanilla ShaderInstance and
     * EffectInstance pipelines, GL-shim programs: only Vulkrow's four core pipelines were destroyed before, so their
     * shader modules, VkPipelines, layouts and descriptor pools were reported as leaked by vkDestroyDevice).
     * Returns how many were destroyed. Device idle expected.
     */
    public static int destroyAll() {
        java.util.List<Pipeline> left = new java.util.ArrayList<>(PIPELINES);
        int n = 0;
        for (Pipeline p : left) {
            try {
                p.cleanUp();
                n++;
            } catch (Throwable t) {
                net.vulkanmod.Initializer.LOGGER.warn("Vulkrow: pipeline {} cleanup at shutdown failed: {}", p.name, t.toString());
            }
        }
        PIPELINES.clear();
        return n;
    }

    public final String name;
    /** 0 = an ordinary pipeline; else the No-RT G-buffer variant whose material samplers (slots 3..6) Vulkrow binds itself */
    public int materialSamplers;
    public static final int MATERIAL_OPAQUE = 1, MATERIAL_TRANSLUCENT = 2;

    protected long descriptorSetLayout;
    protected long pipelineLayout;

    protected DescriptorSets[] descriptorSets;
    protected List<UBO> buffers;
    protected ManualUBO manualUBO;
    protected List<ImageDescriptor> imageDescriptors;
    protected PushConstants pushConstants;

    public Pipeline(String name) {
        this.name = name;
    }

    /** this pipeline's descriptors as {@link B3dBinds} sees them (UBOs then image slots, Pipeline order) */
    protected B3dBinds.Shape bindShape;
    /** the set is this layout's push-descriptor set ({@code -Dvulkrow.rw.binds=graph}, device and limit permitting) */
    protected boolean pushBinds;
    private static boolean pushRefusedLogged;

    static B3dBinds.Shape bindShape(List<UBO> ubos, List<ImageDescriptor> images) {
        int nu = ubos.size(), ni = images.size();
        int[] ub = new int[nu], ur = new int[nu], us = new int[nu], ib = new int[ni], it = new int[ni], is = new int[ni];
        boolean[] smp = new boolean[ni];
        for (int i = 0; i < nu; i++) {
            UBO u = ubos.get(i);
            ub[i] = u.getBinding();
            ur[i] = u.getSize();
            us[i] = u.getStages();
        }
        for (int i = 0; i < ni; i++) {
            ImageDescriptor d = images.get(i);
            ib[i] = d.getBinding();
            it[i] = d.getType();
            is[i] = d.getStages();
            smp[i] = d.useSampler;
        }
        return new B3dBinds.Shape(ub, ur, us, ib, it, is, smp);
    }

    protected void createDescriptorSetLayout() {
        this.bindShape = bindShape(this.buffers, this.imageDescriptors);
        dev.elemore.vulkrow.vk.DeviceProfile prof = dev.elemore.vulkrow.vk.DeviceProfile.game();
        this.pushBinds = dev.elemore.vulkrow.frame.Rw.BINDS && prof.meetsBaseline() && prof.pushDescriptor()
                && B3dBinds.pushFits(bindShape, prof.maxPushDescriptors());
        if (dev.elemore.vulkrow.frame.Rw.BINDS && !pushBinds && !pushRefusedLogged) {
            pushRefusedLogged = true;
            Initializer.LOGGER.info("Vulkrow: rw.binds=graph: pipeline {} stays on pooled sets ({} descriptors, device pushDescriptor={} max {}); first such pipeline only",
                    name, bindShape.descriptors(), prof.pushDescriptor(), prof.maxPushDescriptors());
        }
        this.descriptorSetLayout = B3dBinds.createSetLayout(DeviceManager.vkDevice, bindShape, pushBinds);
    }


    protected void createPipelineLayout() {
        try (MemoryStack stack = stackPush()) {
            // ===> PIPELINE LAYOUT CREATION <===

            VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack);
            pipelineLayoutInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO);
            pipelineLayoutInfo.pSetLayouts(stack.longs(this.descriptorSetLayout));

            if (this.pushConstants != null) {
                VkPushConstantRange.Buffer pushConstantRange = VkPushConstantRange.calloc(1, stack);
                pushConstantRange.size(this.pushConstants.getSize());
                pushConstantRange.offset(0);
                pushConstantRange.stageFlags(VK_SHADER_STAGE_VERTEX_BIT);

                pipelineLayoutInfo.pPushConstantRanges(pushConstantRange);
            }

            LongBuffer pPipelineLayout = stack.longs(VK_NULL_HANDLE);

            if (vkCreatePipelineLayout(DEVICE, pipelineLayoutInfo, null, pPipelineLayout) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create pipeline layout");
            }

            pipelineLayout = pPipelineLayout.get(0);
        }
    }

    protected void createDescriptorSets(int frames) {
        descriptorSets = new DescriptorSets[frames];
        for (int i = 0; i < frames; ++i) {
            descriptorSets[i] = new DescriptorSets(this);
        }
    }

    public void scheduleCleanUp() {
        MemoryManager.getInstance().addFrameOp(this::cleanUp);
    }

    /** set by the first cleanUp; a second one (a scheduled frame op after destroyAll) does nothing. */
    protected boolean destroyed;

    public abstract void cleanUp();

    void destroyDescriptorSets() {
        for (DescriptorSets descriptorSets : this.descriptorSets) {
            descriptorSets.cleanUp();
        }

        this.descriptorSets = null;
    }

    public ManualUBO getManualUBO() {
        return this.manualUBO;
    }

    public void resetDescriptorPool(int i) {
        if (this.descriptorSets != null)
            this.descriptorSets[i].resetIdx();

    }

    public PushConstants getPushConstants() {
        return this.pushConstants;
    }

    public long getLayout() {
        return pipelineLayout;
    }

    public List<ImageDescriptor> getImageDescriptors() {
        return imageDescriptors;
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, int frame) {
        UniformBuffer uniformBuffer = Renderer.getDrawer().getUniformBuffer();
        this.descriptorSets[frame].bindSets(commandBuffer, uniformBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS);
    }

    public void bindDescriptorSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int frame) {
        this.descriptorSets[frame].bindSets(commandBuffer, uniformBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS);
    }

    static long createShaderModule(ByteBuffer spirvCode) {

        try (MemoryStack stack = stackPush()) {

            VkShaderModuleCreateInfo createInfo = VkShaderModuleCreateInfo.calloc(stack);

            createInfo.sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO);
            createInfo.pCode(spirvCode);

            LongBuffer pShaderModule = stack.mallocLong(1);

            if (vkCreateShaderModule(DEVICE, createInfo, null, pShaderModule) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create shader module");
            }

            return pShaderModule.get(0);
        }
    }

    /**
     * One frame slot's binding of this pipeline's set. The ring-buffer writes stay here (unchanged), the images are
     * resolved once per bind, and the binding itself is {@link B3dBinds.Legacy} (VulkanMod's per-pipeline pool, moved verbatim) or
     * {@link B3dBinds.Push} ({@code -Dvulkrow.rw.binds=graph}).
     */
    protected static class DescriptorSets {
        private final Pipeline pipeline;
        private final B3dBinds.Binder binder;
        private final B3dBinds.Draw draw;

        DescriptorSets(Pipeline pipeline) {
            this.pipeline = pipeline;
            this.draw = new B3dBinds.Draw(pipeline.bindShape);
            this.binder = pipeline.pushBinds ? new B3dBinds.Push(DEVICE, pipeline.bindShape)
                    : new B3dBinds.Legacy(DEVICE, pipeline.bindShape, pipeline.descriptorSetLayout, r -> MemoryManager.getInstance().addFrameOp(r));
        }

        protected void bindSets(VkCommandBuffer commandBuffer, UniformBuffer uniformBuffer, int bindPoint) {
            this.updateUniforms(uniformBuffer);
            this.resolveImages();
            binder.bind(commandBuffer, bindPoint, pipeline.pipelineLayout, draw);
        }

        private void updateUniforms(UniformBuffer globalUB) {
            int i = 0;
            for (UBO ubo : pipeline.buffers) {
                boolean useOwnUB = ubo.getUniformBuffer() != null;
                UniformBuffer ub = useOwnUB ? ubo.getUniformBuffer() : globalUB;

                int currentOffset = (int) ub.getUsedBytes();
                draw.ubOffset[i] = currentOffset;

                // TODO: non mappable memory

                int alignedSize = UniformBuffer.getAlignedSize(ubo.getSize());
                ub.checkCapacity(alignedSize);

                if (!useOwnUB) {
                    ubo.update(ub.getPointer());
                    ub.updateOffset(alignedSize);
                    dev.elemore.vulkrow.perf.BindStats.add(dev.elemore.vulkrow.perf.BindStats.B3D, dev.elemore.vulkrow.perf.BindStats.UBO_BYTES, alignedSize);
                }
                draw.ubBuffer[i] = ub.getId(); // read after checkCapacity (as the descriptor write always did)

                ++i;
            }
        }

        /** the view / sampler / layout each image slot binds now (the legacy needsUpdate and update computed the same values twice) */
        private void resolveImages() {
            for (int j = 0; j < pipeline.imageDescriptors.size(); ++j) {
                ImageDescriptor imageDescriptor = pipeline.imageDescriptors.get(j);
                VulkanImage image = imageDescriptor.getImage();
                long view = imageDescriptor.getImageView(image);
                long sampler = dev.elemore.vulkrow.temporal.TemporalFrame.MIP_ON && dev.elemore.vulkrow.temporal.TemporalFrame.IN_WORLD
                        ? net.vulkanmod.vulkan.texture.SamplerManager.biased(image.getSampler(), dev.elemore.vulkrow.temporal.TemporalFrame.samplerBias(pipeline)) : image.getSampler();
                if (imageDescriptor.isReadOnlyLayout)
                    image.readOnlyLayout();
                draw.layout[j] = imageDescriptor.isReadOnlyLayout && image.getCurrentLayout() == VK_IMAGE_LAYOUT_GENERAL
                        ? VK_IMAGE_LAYOUT_GENERAL : imageDescriptor.getLayout(); // feedback target
                draw.view[j] = view;
                draw.sampler[j] = sampler;
            }
        }

        public void resetIdx() {
            binder.resetFrame();
        }

        private void cleanUp() {
            binder.close();
        }

    }

    public static class Builder {
        final VertexFormat vertexFormat;
        final String shaderPath;
        List<UBO> UBOs;
        ManualUBO manualUBO;
        PushConstants pushConstants;
        List<ImageDescriptor> imageDescriptors;
        int nextBinding;

        SPIRV vertShaderSPIRV;
        SPIRV fragShaderSPIRV;

        /** Vulkrow: uvec4 attributes per INSTANCE at vertex binding 1 (locations after the vertex format's); 0 = none */
        int instanceUvec4;

        Function<Uniform.Info, Supplier<MappedBuffer>> uniformSupplierGetter;

        /** Vulkrow: a second vertex binding (1) with {@code uvec4Count} R32G32B32A32_UINT attributes per instance */
        public void setInstanceInput(int uvec4Count) {
            this.instanceUvec4 = uvec4Count;
        }

        public Builder(VertexFormat vertexFormat, String path) {
            this.vertexFormat = vertexFormat;
            this.shaderPath = path;
        }

        public Builder(VertexFormat vertexFormat) {
            this(vertexFormat, null);
        }

        public Builder() {
            this(null, null);
        }

        public GraphicsPipeline createGraphicsPipeline() {
            Validate.isTrue(this.imageDescriptors != null && this.UBOs != null
                            && this.vertShaderSPIRV != null && this.fragShaderSPIRV != null,
                    "Cannot create Pipeline: resources missing");

            if (this.manualUBO != null)
                this.UBOs.add(this.manualUBO);

            return new GraphicsPipeline(this);
        }

        public void setUniforms(List<UBO> UBOs, List<ImageDescriptor> imageDescriptors) {
            this.UBOs = UBOs;
            this.imageDescriptors = imageDescriptors;
        }

        public void setSPIRVs(SPIRV vertShaderSPIRV, SPIRV fragShaderSPIRV) {
            this.vertShaderSPIRV = vertShaderSPIRV;
            this.fragShaderSPIRV = fragShaderSPIRV;
        }

        public void compileShaders(String name, String vsh, String fsh) {
            this.vertShaderSPIRV = SPIRVUtils.compileShader(String.format("%s.vsh", name), vsh, ShaderKind.VERTEX_SHADER);
            this.fragShaderSPIRV = SPIRVUtils.compileShader(String.format("%s.fsh", name), fsh, ShaderKind.FRAGMENT_SHADER);
        }

        public void setVertShaderSPIRV(SPIRV vertShaderSPIRV) {
            this.vertShaderSPIRV = vertShaderSPIRV;
        }

        public void setFragShaderSPIRV(SPIRV fragShaderSPIRV) {
            this.fragShaderSPIRV = fragShaderSPIRV;
        }

        public void parseBindings(JsonObject jsonObject) {
            this.UBOs = new ArrayList<>();
            this.imageDescriptors = new ArrayList<>();

            JsonArray jsonUbos = GsonHelper.getAsJsonArray(jsonObject, "UBOs", null);
            JsonArray jsonManualUbos = GsonHelper.getAsJsonArray(jsonObject, "ManualUBOs", null);
            JsonArray jsonSamplers = GsonHelper.getAsJsonArray(jsonObject, "samplers", null);
            JsonArray jsonPushConstants = GsonHelper.getAsJsonArray(jsonObject, "PushConstants", null);

            if (jsonUbos != null) {
                for (JsonElement jsonelement : jsonUbos) {
                    this.parseUboNode(jsonelement);
                }
            }

            if (jsonManualUbos != null) {
                this.parseManualUboNode(jsonManualUbos.get(0));
            }

            if (jsonSamplers != null) {
                for (JsonElement jsonelement : jsonSamplers) {
                    this.parseSamplerNode(jsonelement);
                }
            }

            if (jsonPushConstants != null) {
                this.parsePushConstantNode(jsonPushConstants);
            }
        }

        public void setUniformSupplierGetter(Function<Uniform.Info, Supplier<MappedBuffer>> uniformSupplierGetter) {
            this.uniformSupplierGetter = uniformSupplierGetter;
        }

        private void parseUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "UBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int type = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            JsonArray fields = GsonHelper.getAsJsonArray(jsonobject, "fields");

            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement2 : fields) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement2, "uniform");
                //need to store some infos
                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int count = GsonHelper.getAsInt(jsonobject2, "count");

                Uniform.Info uniformInfo = Uniform.createUniformInfo(type2, name, count);
                uniformInfo.setupSupplier();

                if (!uniformInfo.hasSupplier()) {
                    if (this.uniformSupplierGetter != null) {
                        var uniformSupplier = this.uniformSupplierGetter.apply(uniformInfo);

                        if (uniformSupplier == null) {
                            throw new IllegalStateException("No uniform supplier found for uniform: (%s:%s)".formatted(type2, name));
                        }

                        uniformInfo.setBufferSupplier(uniformSupplier);
                    }
                    else {
                        throw new IllegalStateException("No uniform supplier found for uniform: (%s:%s)".formatted(type2, name));
                    }
                }

                builder.addUniformInfo(uniformInfo);
            }

            UBO ubo = builder.buildUBO(binding, type);

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.UBOs.add(ubo);
        }

        private void parseManualUboNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "ManualUBO");
            int binding = GsonHelper.getAsInt(jsonobject, "binding");
            int stage = getStageFromString(GsonHelper.getAsString(jsonobject, "type"));
            int size = GsonHelper.getAsInt(jsonobject, "size");

            if (binding >= this.nextBinding)
                this.nextBinding = binding + 1;

            this.manualUBO = new ManualUBO(binding, stage, size);
        }

        private void parseSamplerNode(JsonElement jsonelement) {
            JsonObject jsonobject = GsonHelper.convertToJsonObject(jsonelement, "Sampler");
            String name = GsonHelper.getAsString(jsonobject, "name");

            int imageIdx = VTextureSelector.getTextureIdx(name);
            this.imageDescriptors.add(new ImageDescriptor(this.nextBinding, "sampler2D", name, imageIdx));
            this.nextBinding++;
        }

        private void parsePushConstantNode(JsonArray jsonArray) {
            AlignedStruct.Builder builder = new AlignedStruct.Builder();

            for (JsonElement jsonelement : jsonArray) {
                JsonObject jsonobject2 = GsonHelper.convertToJsonObject(jsonelement, "PushConstants");

                String name = GsonHelper.getAsString(jsonobject2, "name");
                String type2 = GsonHelper.getAsString(jsonobject2, "type");
                int count = GsonHelper.getAsInt(jsonobject2, "count");

                Uniform.Info uniformInfo = Uniform.createUniformInfo(type2, name, count);
                uniformInfo.setupSupplier();

                builder.addUniformInfo(uniformInfo);
            }

            this.pushConstants = builder.buildPushConstant();
        }

        public static int getStageFromString(String s) {
            return switch (s) {
                case "vertex" -> VK_SHADER_STAGE_VERTEX_BIT;
                case "fragment" -> VK_SHADER_STAGE_FRAGMENT_BIT;
                case "all" -> VK_SHADER_STAGE_ALL_GRAPHICS;
                case "compute" -> VK_SHADER_STAGE_COMPUTE_BIT;

                default -> throw new RuntimeException("cannot identify type..");
            };
        }
    }
}
