package net.vulkanmod.vulkan.shader;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.vulkanmod.interfaces.VertexFormatMixed;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.AttachmentFormats;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackGet;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public class GraphicsPipeline extends Pipeline {
    private final Object2LongMap<PipelineState> graphicsPipelines = new Object2LongOpenHashMap<>();

    private final VertexFormat vertexFormat;

    /** Vulkrow: the vertex format this pipeline was built for (program substitution picks the pack layout from it) */
    public VertexFormat getVertexFormat() {
        return vertexFormat;
    }
    private final VertexInputDescription vertexInputDescription;

    /** pre-warmed pipelines not yet bound (key = state + attachment formats); guarded by {@link #prewarmLock}, which is also held while the worker creates one and by cleanUp */
    private final Object prewarmLock = new Object();
    private final java.util.HashMap<dev.elemore.vulkrow.perf.PrewarmList.Entry, Long> prewarmed = new java.util.HashMap<>();
    private volatile int prewarmedCount;

    private long vertShaderModule = 0;
    /** fragment output locations (bit i = writes location i): extra attachments of a deferred pass are write-masked off unless written */
    private final long fragOutputs;
    private long fragShaderModule = 0;

    /**
     * {@code -Dvulkrow.rw.pipes=graph} when this pipeline was built (read once, like NavPipelines): creation goes
     * through the device's {@link dev.elemore.vulkrow.gpu.pipe.PipelineService} ({@link B3dPipelines#key}); else VulkanMod's creator
     * ({@link B3dPipelines#createLegacy}), unchanged. {@code shape}: this pipeline's inputs; {@code held}: one service reference per
     * acquire (guarded by prewarmLock), all given back at cleanUp.
     */
    private final boolean graph = dev.elemore.vulkrow.frame.Rw.PIPES;
    private final B3dPipelines.Shape shape;

    boolean graph() {
        return graph;
    }

    /** b: the per-draw dynamic groups this pipeline's keys leave dynamic (0 on the legacy path) */
    private final int drawGroups = graph ? B3dPipelines.gameDrawGroups() : 0;

    public int drawGroups() {
        return drawGroups;
    }
    private final java.util.ArrayList<dev.elemore.vulkrow.gpu.pipe.PipelineKey> held = new java.util.ArrayList<>();

    GraphicsPipeline(Builder builder) {
        super(builder.shaderPath);
        this.buffers = builder.UBOs;
        this.manualUBO = builder.manualUBO;
        this.imageDescriptors = builder.imageDescriptors;
        this.pushConstants = builder.pushConstants;
        this.vertexFormat = builder.vertexFormat;

        this.vertexInputDescription = new VertexInputDescription(this.vertexFormat, inputLocations(builder.vertShaderSPIRV), builder.instanceUvec4);
        this.fragOutputs = outputLocations(builder.fragShaderSPIRV);

        createDescriptorSetLayout();
        createPipelineLayout();
        createShaderModules(builder.vertShaderSPIRV, builder.fragShaderSPIRV);
        this.shape = new B3dPipelines.Shape(this.name, graph ? B3dPipelines.contentId(this.name, "vsh", builder.vertShaderSPIRV.bytecode()) : "vsh",
                graph ? B3dPipelines.contentId(this.name, "fsh", builder.fragShaderSPIRV.bytecode()) : "fsh", vertShaderModule, fragShaderModule,
                pipelineLayout, fragOutputs, vertexInputDescription.bindingDescriptions, vertexInputDescription.attributeDescriptions);

        createDescriptorSets(Renderer.getFramesNum());

        PIPELINES.add(this);
    }

    /**
     * int-2b: the depth bias / line width bits (CmdState) the pipeline created for {@code state} declares dynamic.
     * Viewport and scissor are dynamic in every pipeline. Used at creation and at every bind (Renderer).
     */
    public static int dynamicStates(PipelineState state) {
        return B3dPipelines.lineWidthDynamic(state.assemblyRasterState) ? dev.elemore.vulkrow.render.CmdState.ALL : dev.elemore.vulkrow.render.CmdState.DEPTH_BIAS;
    }

    /** as {@link #dynamicStates(PipelineState)} for THIS pipeline: with per-draw groups the line-width rule follows them (B3dPipelines.key) */
    public int dynamicStatesOf(PipelineState state) {
        return B3dPipelines.lineWidthDynamic(state.assemblyRasterState, drawGroups) ? dev.elemore.vulkrow.render.CmdState.ALL : dev.elemore.vulkrow.render.CmdState.DEPTH_BIAS;
    }

    /** b: hand {@code state}'s per-draw values to the command state (before its bind / applyDraw) */
    public void wantDrawState(dev.elemore.vulkrow.render.CmdState cmd, PipelineState state) {
        B3dPipelines.want(cmd, state.assemblyRasterState, state.blendState_i, state.depthState_i, state.logicOp_i, state.colorMask_i,
                state.formats == null ? 1 : state.formats.colorCount(), fragOutputs);
    }

    public long getHandle(PipelineState state) {
        return graphicsPipelines.computeIfAbsent(state, this::createGraphicsPipeline0);
    }

    /** the miss path only (a hit is the map lookup above): a pre-warmed pipeline if the worker made one, else create, timed and counted. */
    private long createGraphicsPipeline0(PipelineState state) {
        final AttachmentFormats f = state.formats;
        if (f != null && prewarmedCount != 0 && f.colorCount() == 1) { // never a single-colour pipeline in a deferred scope // f == null (PipelineState.DEFAULT): NPE below as before; the constructor path is dead in practice
            long ready = takePrewarmed(state, f);
            if (ready != 0L) {
                dev.elemore.vulkrow.perf.PipelineStats.prewarmHit();
                return ready;
            }
        }
        long handle;
        if (graph) { // the service counts (PipelineStats, in-frame) itself; a key another state already made is a memory hit
            handle = acquire(state, f, 0L);
        } else {
            long t0 = System.nanoTime();
            handle = createGraphicsPipeline(state, f);
            dev.elemore.vulkrow.perf.PipelineStats.created(dev.elemore.vulkrow.perf.PipelineStats.Kind.GRAPHICS, System.nanoTime() - t0);
        }
        if (f.colorCount() == 1) // the pre-warm list knows single-colour scopes only (its key has no attachment count)
            PipelinePrewarm.record(this.name, state, f);
        return handle;
    }

    private long takePrewarmed(PipelineState state, AttachmentFormats f) {
        var key = PipelinePrewarm.entry(this.name, state, f);
        synchronized (prewarmLock) {
            Long h = prewarmed.remove(key);
            prewarmedCount = prewarmed.size();
            return h == null ? 0L : h;
        }
    }

    /**
     * graph path: one service reference for (state, formats), created into {@code workerCache} when new (0 = the main
     * cache); remembered for cleanUp
     */
    private long acquire(PipelineState state, AttachmentFormats f, long workerCache) {
        dev.elemore.vulkrow.gpu.pipe.PipelineService svc = B3dPipelines.service();
        dev.elemore.vulkrow.gpu.pipe.PipelineKey k = B3dPipelines.key(shape, state.assemblyRasterState, state.blendState_i, state.depthState_i,
                state.logicOp_i, state.colorMask_i, f, dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED, drawGroups);
        long h = svc.acquire(k, workerCache == 0L ? svc.cache() : workerCache, false); // monolithic, as legacy (no optimised re-link yet)
        synchronized (prewarmLock) {
            held.add(k);
        }
        return h;
    }

    /** worker thread: create the pipeline for {@code e} (its formats: needs no render pass); false = skipped or failed */
    boolean prewarm(dev.elemore.vulkrow.perf.PrewarmList.Entry e, long workerCache) {
        synchronized (prewarmLock) {
            if (this.destroyed || prewarmed.containsKey(e))
                return false;
            long t0 = System.nanoTime();
            long handle;
            try {
                AttachmentFormats f = AttachmentFormats.of(new int[]{e.colorFormat()}, e.depthFormat());
                handle = graph ? acquire(PipelinePrewarm.state(e), f, workerCache) : createGraphicsPipeline(PipelinePrewarm.state(e), f);
            } catch (Throwable t) {
                dev.elemore.vulkrow.perf.PipelineStats.prewarmFailed();
                return false;
            }
            if (!graph) dev.elemore.vulkrow.perf.PipelineStats.createdPrewarm(System.nanoTime() - t0); // graph: the service counts it
            prewarmed.put(e, handle);
            prewarmedCount = prewarmed.size();
            return true;
        }
    }

    /** live graphics pipelines (render thread: Pipeline.PIPELINES is not synchronized) */
    static java.util.List<GraphicsPipeline> snapshot() {
        java.util.List<GraphicsPipeline> out = new java.util.ArrayList<>();
        for (Pipeline p : PIPELINES)
            if (p instanceof GraphicsPipeline g && !g.destroyed) out.add(g);
        return out;
    }

    /** {@code f}: the scope's attachment formats (deferred scopes have more than one colour; extras never blend). The body moved to B3dPipelines.createLegacy unchanged. */
    private long createGraphicsPipeline(PipelineState state, AttachmentFormats f) {
        return B3dPipelines.createLegacy(DeviceManager.vkDevice, PIPELINE_CACHE, shape, state.assemblyRasterState, state.blendState_i, state.depthState_i,
                state.logicOp_i, state.colorMask_i, f, dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED);
    }

    /** Bit mask of the vertex input locations (below 64) the SPIR-V declares; 0 when it cannot be read. */
    static long inputLocations(SPIRVUtils.SPIRV vert) {
        return interfaceLocations(vert, 1);
    }

    /** bit mask of the fragment output locations (below 64) the SPIR-V declares; 1 (location 0) when it cannot be read. */
    static long outputLocations(SPIRVUtils.SPIRV frag) {
        long m = interfaceLocations(frag, 3);
        return m == 0L ? 1L : m;
    }

    /** Locations of the OpVariables of {@code storageClass} (1 Input, 3 Output). */
    private static long interfaceLocations(SPIRVUtils.SPIRV spirv, int storageClass) {
        try {
            ByteBuffer code = spirv.bytecode().duplicate().order(java.nio.ByteOrder.nativeOrder());
            java.util.Map<Integer, Integer> locationOf = new java.util.HashMap<>();
            java.util.List<Integer> inputs = new java.util.ArrayList<>();
            int words = code.remaining() / 4;
            int pos = 5; // after the header
            while (pos < words) {
                int w = code.getInt(code.position() + pos * 4);
                int count = w >>> 16;
                int op = w & 0xFFFF;
                if (count == 0)
                    return 0L;
                if (op == 71 && count >= 4 && code.getInt(code.position() + (pos + 2) * 4) == 30) { // OpDecorate Location
                    locationOf.put(code.getInt(code.position() + (pos + 1) * 4), code.getInt(code.position() + (pos + 3) * 4));
                } else if (op == 59 && count >= 4 && code.getInt(code.position() + (pos + 3) * 4) == storageClass) { // OpVariable of the class
                    inputs.add(code.getInt(code.position() + (pos + 2) * 4));
                }
                pos += count;
            }
            long mask = 0L;
            for (int id : inputs) {
                Integer loc = locationOf.get(id);
                if (loc != null && loc < 64)
                    mask |= 1L << loc;
            }
            return mask;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private void createShaderModules(SPIRVUtils.SPIRV vertSpirv, SPIRVUtils.SPIRV fragSpirv) {
        this.vertShaderModule = createShaderModule(vertSpirv.bytecode());
        this.fragShaderModule = createShaderModule(fragSpirv.bytecode());
    }

    public void cleanUp() {
        synchronized (prewarmLock) { // the pre-warm worker holds this lock while it uses the shader modules
            if (this.destroyed) return; // idempotent (shutdown destroyAll + a pending scheduled cleanUp)
            this.destroyed = true;
            if (graph) { // every reference back to the service (it destroys a pipeline when its last holder goes)
                // of(): never reopens one at shutdown; null = closed, it already destroyed everything
                dev.elemore.vulkrow.gpu.pipe.PipelineService svc = dev.elemore.vulkrow.gpu.pipe.PipelineService.of(DeviceManager.vkDevice);
                if (svc != null) for (dev.elemore.vulkrow.gpu.pipe.PipelineKey k : held) svc.release(k);
                held.clear();
            } else {
                prewarmed.values().forEach(h -> vkDestroyPipeline(DeviceManager.vkDevice, h, null));
            }
            prewarmed.clear();
            prewarmedCount = 0;
        }
        vkDestroyShaderModule(DeviceManager.vkDevice, vertShaderModule, null);
        vkDestroyShaderModule(DeviceManager.vkDevice, fragShaderModule, null);

        vertexInputDescription.cleanUp();

        destroyDescriptorSets();

        if (!graph) // graph: the service owns the handles (released above)
            graphicsPipelines.forEach((state, pipeline) -> {
                vkDestroyPipeline(DeviceManager.vkDevice, pipeline, null);
            });
        graphicsPipelines.clear();

        vkDestroyDescriptorSetLayout(DeviceManager.vkDevice, descriptorSetLayout, null);
        vkDestroyPipelineLayout(DeviceManager.vkDevice, pipelineLayout, null);

        PIPELINES.remove(this);
        Renderer.getInstance().removeUsedPipeline(this);
    }

    static class VertexInputDescription {
        final VkVertexInputAttributeDescription.Buffer attributeDescriptions;
        final VkVertexInputBindingDescription.Buffer bindingDescriptions;

        VertexInputDescription(VertexFormat vertexFormat, long consumedLocations, int instanceUvec4) {
            this.bindingDescriptions = getBindingDescription(vertexFormat, instanceUvec4);
            this.attributeDescriptions = dropUnconsumed(withInstanceInput(getAttributeDescriptions(vertexFormat),
                    vertexFormat.getElements().size(), instanceUvec4), consumedLocations);
        }

        /** Vulkrow: the per-instance uvec4 attributes (binding 1) after the vertex format's locations */
        private static VkVertexInputAttributeDescription.Buffer withInstanceInput(VkVertexInputAttributeDescription.Buffer all, int firstLocation, int n) {
            if (n <= 0)
                return all;
            VkVertexInputAttributeDescription.Buffer out = VkVertexInputAttributeDescription.calloc(all.remaining() + n);
            for (int i = 0; i < all.remaining(); i++) {
                VkVertexInputAttributeDescription d = all.get(i);
                out.get(i).binding(d.binding()).location(d.location()).format(d.format()).offset(d.offset());
            }
            for (int i = 0; i < n; i++)
                out.get(all.remaining() + i).binding(1).location(firstLocation + i).format(VK_FORMAT_R32G32B32A32_UINT).offset(16 * i);
            MemoryUtil.memFree(all);
            return out.rewind();
        }

        /**
         * Validation warns for every attribute the vertex shader does not read. The binding stride (the vertex layout)
         * stays as the format defines it; only the attribute descriptions the shader never consumes are left out.
         */
        private static VkVertexInputAttributeDescription.Buffer dropUnconsumed(VkVertexInputAttributeDescription.Buffer all, long consumed) {
            if (consumed == 0L)
                return all;

            int kept = 0;
            for (int i = 0; i < all.remaining(); i++) {
                if (isConsumed(all.get(i).location(), consumed))
                    kept++;
            }

            if (kept == all.remaining() || kept == 0)
                return all;

            VkVertexInputAttributeDescription.Buffer out = VkVertexInputAttributeDescription.calloc(kept);
            int n = 0;
            for (int i = 0; i < all.remaining(); i++) {
                VkVertexInputAttributeDescription d = all.get(i);
                if (isConsumed(d.location(), consumed)) {
                    VkVertexInputAttributeDescription o = out.get(n++);
                    o.binding(d.binding());
                    o.location(d.location());
                    o.format(d.format());
                    o.offset(d.offset());
                }
            }
            MemoryUtil.memFree(all);
            return out.rewind();
        }

        private static boolean isConsumed(int location, long consumed) {
            return location >= 64 || (consumed & (1L << location)) != 0;
        }

        void cleanUp() {
            MemoryUtil.memFree(this.bindingDescriptions);
            MemoryUtil.memFree(this.attributeDescriptions);
        }
    }

    private static VkVertexInputBindingDescription.Buffer getBindingDescription(VertexFormat vertexFormat, int instanceUvec4) {
        VkVertexInputBindingDescription.Buffer bindingDescription = VkVertexInputBindingDescription.calloc(instanceUvec4 > 0 ? 2 : 1);

        bindingDescription.get(0).binding(0);
        bindingDescription.get(0).stride(vertexFormat.getVertexSize());
        bindingDescription.get(0).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
        if (instanceUvec4 > 0) // Vulkrow: per-instance records
            bindingDescription.get(1).binding(1).stride(16 * instanceUvec4).inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);

        return bindingDescription;
    }

    private static VkVertexInputAttributeDescription.Buffer getAttributeDescriptions(VertexFormat vertexFormat) {
        List<VertexFormatElement> elements = vertexFormat.getElements();

        int size = elements.size();

        VkVertexInputAttributeDescription.Buffer attributeDescriptions = VkVertexInputAttributeDescription.calloc(size);

        int offset = 0;

        for (int i = 0; i < size; ++i) {
            VkVertexInputAttributeDescription posDescription = attributeDescriptions.get(i);
            posDescription.binding(0);
            posDescription.location(i);

            VertexFormatElement formatElement = elements.get(i);
            VertexFormatElement.Usage usage = formatElement.usage();
            VertexFormatElement.Type type = formatElement.type();
            int elementCount = formatElement.count();

            switch (usage) {
                case POSITION -> {
                    switch (type) {
                        case FLOAT -> {
                            posDescription.format(VK_FORMAT_R32G32B32_SFLOAT);
                            posDescription.offset(offset);

                            offset += 12;
                        }
                        case SHORT -> {
                            posDescription.format(VK_FORMAT_R16G16B16A16_SINT);
                            posDescription.offset(offset);

                            offset += 8;
                        }
                        case BYTE -> {
                            posDescription.format(VK_FORMAT_R8G8B8A8_SINT);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                    }

                }

                case COLOR -> {
                    switch (type) {
                        case UBYTE -> {
                            posDescription.format(VK_FORMAT_R8G8B8A8_UNORM);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                        case UINT -> {
                            posDescription.format(VK_FORMAT_R32_UINT);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                    }
                }

                case UV -> {
                    switch (type) {
                        case FLOAT -> {
                            posDescription.format(VK_FORMAT_R32G32_SFLOAT);
                            posDescription.offset(offset);

                            offset += 8;
                        }
                        case SHORT -> {
                            posDescription.format(VK_FORMAT_R16G16_SINT);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                        case USHORT -> {
                            posDescription.format(VK_FORMAT_R16G16_UINT);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                        case UINT -> {
                            posDescription.format(VK_FORMAT_R32_UINT);
                            posDescription.offset(offset);

                            offset += 4;
                        }
                    }
                }

                case NORMAL -> {
                    posDescription.format(VK_FORMAT_R8G8B8A8_SNORM);
                    posDescription.offset(offset);

                    offset += 4;
                }

                case GENERIC -> {
                    if (type == VertexFormatElement.Type.SHORT && elementCount == 1) {
                        posDescription.format(VK_FORMAT_R16_SINT);
                        posDescription.offset(offset);

                        offset += 2;
                    }
                    else if (type == VertexFormatElement.Type.INT && elementCount == 1) {
                        posDescription.format(VK_FORMAT_R32_SINT);
                        posDescription.offset(offset);

                        offset += 4;
                    }
                    else if (type == VertexFormatElement.Type.FLOAT && elementCount >= 1 && elementCount <= 4) {
                        // Vulkrow: raw-GL program draws (dev.elemore.vulkrow.glshim.GlPrograms) feed floats
                        posDescription.format(switch (elementCount) {
                            case 1 -> VK_FORMAT_R32_SFLOAT;
                            case 2 -> VK_FORMAT_R32G32_SFLOAT;
                            case 3 -> VK_FORMAT_R32G32B32_SFLOAT;
                            default -> VK_FORMAT_R32G32B32A32_SFLOAT;
                        });
                        posDescription.offset(offset);
                        offset += 4 * elementCount;
                    }
                    else {
                        throw new RuntimeException(String.format("Unknown format: %s", usage));
                    }
                }

                default -> throw new RuntimeException(String.format("Unknown format: %s", usage));
            }

            posDescription.offset(((VertexFormatMixed) (vertexFormat)).getOffset(i));
        }

        return attributeDescriptions.rewind();
    }
}
