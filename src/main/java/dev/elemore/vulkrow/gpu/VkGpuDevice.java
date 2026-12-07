package dev.elemore.vulkrow.gpu;

import dev.elemore.vulkrow.perf.BindStats;
import dev.elemore.vulkrow.gpu.pipe.PipelineKey;
import dev.elemore.vulkrow.gpu.pipe.PipelineService;
import dev.elemore.vulkrow.perf.PipelineStats;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK12.*;

/**
 * The Vulkan recording shared by the headless and the in-game device: pipelines (one descriptor set 0 of storage
 * buffers then combined image samplers, one push-constant range), classic render passes per format pair (compatible
 * with every load op; no dynamic rendering needed), images kept in GENERAL layout, global barriers. Subclasses provide
 * the device, the command buffer, memory and the deferred-free rule.
 */
public abstract class VkGpuDevice implements GpuDevice {

    protected abstract VkDevice device();

    /** The command buffer to record into now (outside a render pass unless {@link #inRendering}). */
    protected abstract VkCommandBuffer cmd();

    protected abstract long pipelineCache();

    /**
     * the device's {@link PipelineService} for api 4 pipelines (mod pipelines) and Vulkrow's raw passes, or null (no
     * service on this device). Asked only while {@code Rw.PIPES} is on ({@link #pipes}); the legacy path keeps {@link #pipelineCache}.
     */
    protected PipelineService pipelineService() {
        return null;
    }

    /** the service api / raw pipelines go through now (`-Dvulkrow.rw.pipes=graph`), or null = legacy creation */
    public final PipelineService pipes() {
        return dev.elemore.vulkrow.frame.Rw.PIPES ? pipelineService() : null;
    }

    /** A descriptor set for {@code layout} valid until the recorded work finished. */
    protected abstract long allocateSet(long layout);

    protected abstract VkBuf allocBuffer(long bytes, int usage);

    protected abstract VkImg allocImage(String name, int width, int height, int format, int usage, int aspect);

    /** An image with mips for {@link #createTexture} (GENERAL layout after creation is the caller's job). */
    protected abstract VkImg allocTexture(String name, int width, int height, int levels, boolean linear);

    /** Run {@code r} once the GPU no longer uses what it frees. */
    protected abstract void deferFree(Runnable r);

    /** Nearest or linear filtering, mipmaps linear between levels, clamp to edge. */
    protected abstract long sampler(boolean linear);

    /** The device's image for an {@link GpuDevice.External} key (game: Vulkrow's live texture; offline: its stand-in). */
    protected abstract VkImg resolveExternal(String key);

    /** Nanoseconds per timestamp tick, or 0 when timestamps are unsupported. */
    protected abstract double timestampPeriodNs();

    /**
     * int-2b: a graphics pipeline was bound into {@link #cmd()}. On Vulkrow's frame command buffer this voids
     * the renderer's bound pipeline and its depth bias / line width (CmdState.foreign); nothing on a private one.
     */
    protected void graphicsPipelineBound() {}

    /**
     * raw recording for Vulkrow's own passes that are not api 4 draws (deferred.ShadowRaster: vertex-buffer geometry into
     * api 4 depth targets). The frame's command buffer (game: the renderer's, outside its pass when called inside
     * {@link #runOutsideMainPass}); the caller binds its own pipelines and calls {@link #rawPipelineBound} after.
     */
    public VkCommandBuffer rawCommandBuffer() {
        return cmd();
    }

    /** the device handle for raw objects (render passes, pipelines) */
    public VkDevice rawDevice() {
        return device();
    }

    /** frees raw objects once the frames that may use them are done (game: a frame op; offline: the device's rule) */
    public void rawDeferFree(Runnable r) {
        deferFree(r);
    }

    /** a raw pipeline was bound: the renderer must bind its own state again (game: Renderer.invalidateBoundState) */
    public void rawPipelineBound() {
        graphicsPipelineBound();
    }

    /** A buffer: Vulkan handle, size, the subclass' allocation. */
    public record VkBuf(long buffer, long size, Object alloc) {}

    /** An image in GENERAL layout with one view. */
    public static final class VkImg {
        public final long image, view;
        public final int format, width, height, aspect, levels;
        public final Object alloc;
        /** Sampled with linear filtering (else nearest); layout when sampled. */
        public final boolean linear;
        public final int sampleLayout;
        /**
         * the view descriptors use. Equals {@link #view} except for depth/stencil formats (D24S8, D32F_S8), whose own
         * view names DEPTH|STENCIL (attachments, barriers) and cannot be sampled: there a depth-only view (lessons).
         */
        public long sampleView;

        public VkImg(long image, long view, int format, int width, int height, int aspect, Object alloc) {
            this(image, view, format, width, height, aspect, 1, false, VK_IMAGE_LAYOUT_GENERAL, alloc);
        }

        public VkImg(long image, long view, int format, int width, int height, int aspect, int levels, boolean linear, int sampleLayout, Object alloc) {
            this.image = image;
            this.view = view;
            this.format = format;
            this.width = width;
            this.height = height;
            this.aspect = aspect;
            this.levels = levels;
            this.linear = linear;
            this.sampleLayout = sampleLayout;
            this.alloc = alloc;
            this.sampleView = view;
        }
    }

    protected static final class Pipe {
        final long pipeline, layout, setLayout;
        final int storage, textures, push;
        final boolean compute;
        final int colorFormat, depthFormat;
        /** the service and key that own {@link #pipeline} (null: created and destroyed here, legacy) */
        PipelineService svc;
        PipelineKey key;

        Pipe(long pipeline, long layout, long setLayout, int storage, int textures, int push, boolean compute, int colorFormat, int depthFormat) {
            this.pipeline = pipeline;
            this.layout = layout;
            this.setLayout = setLayout;
            this.storage = storage;
            this.textures = textures;
            this.push = push;
            this.compute = compute;
            this.colorFormat = colorFormat;
            this.depthFormat = depthFormat;
        }
    }

    protected boolean inRendering;

    public static void check(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException(what + " failed: VkResult " + r);
    }

    // ------------------------------------------------------------------------------------------------ raw access
    // For Vulkrow-internal recorders that need more than the api-4 surface (the RT core: acceleration structures, ray-query
    // pipelines). Not public api; callers live in dev.elemore.vulkrow.rt.vk and must follow the device's recording rules.

    /** The Vulkan device. */
    public final VkDevice vkDevice() {
        return device();
    }

    /** The command buffer recording now (begins one on the headless device). */
    public final VkCommandBuffer recordingCommandBuffer() {
        return cmd();
    }

    /** A raw buffer with exactly these Vulkan usage flags, under the device's memory rules (cap, deferred free). */
    public final VkBuf rawBuffer(long bytes, int vkUsage) {
        return allocBuffer(bytes, vkUsage);
    }

    /**
     * true while commands would land inside a render pass (dynamic rendering here; the game device also counts the
     * main pass), where transfer commands and non-subpass barriers are invalid (VUID-vkCmdUpdateBuffer-renderpass). Pure.
     */
    public boolean insideRenderPass() {
        return inRendering;
    }

    /** Run {@code r} once the GPU no longer uses what it frees (the device's deferred-free rule). */
    public final void deferRelease(Runnable r) {
        deferFree(r);
    }

    /** True when buffers may carry SHADER_DEVICE_ADDRESS (needed by acceleration structures). */
    public boolean supportsDeviceAddress() {
        return false;
    }

    // ------------------------------------------------------------------------------------------------ buffers

    @Override
    public Object createBuffer(long bytes, int usage) {
        int vk = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        if ((usage & GpuCore.STORAGE) != 0) vk |= VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        if ((usage & GpuCore.INDIRECT) != 0) vk |= VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        if ((usage & GpuCore.INDEX) != 0) vk |= VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
        if ((usage & GpuCore.VERTEX) != 0) vk |= VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
        return allocBuffer(bytes, vk);
    }

    @Override
    public long bufferSize(Object buffer) {
        return ((VkBuf) buffer).size();
    }

    // ------------------------------------------------------------------------------------------------ pipelines

    private long setLayout(MemoryStack s, int storage, int textures, int stages) {
        VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(Math.max(1, storage + textures), s);
        for (int i = 0; i < storage; i++)
            b.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(stages);
        for (int i = 0; i < textures; i++)
            b.get(storage + i).binding(storage + i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(stages);
        b.limit(storage + textures);
        LongBuffer lb = s.mallocLong(1);
        check(vkCreateDescriptorSetLayout(device(), VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lb), "set layout");
        return lb.get(0);
    }

    private long pipelineLayout(MemoryStack s, long setLayout, int push, int stages) {
        VkPipelineLayoutCreateInfo ci = VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(setLayout));
        if (push > 0)
            ci.pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(stages).offset(0).size(push));
        LongBuffer lb = s.mallocLong(1);
        check(vkCreatePipelineLayout(device(), ci, null, lb), "pipeline layout");
        return lb.get(0);
    }

    private long module(MemoryStack s, ByteBuffer spirv) {
        LongBuffer lb = s.mallocLong(1);
        check(vkCreateShaderModule(device(), VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(spirv), null, lb), "shader module");
        return lb.get(0);
    }

    @Override
    public Object createComputePipeline(String name, ByteBuffer spirv, int storageBuffers, int sampledTextures, int pushBytes) {
        try (MemoryStack s = stackPush()) {
            long sl = setLayout(s, storageBuffers, sampledTextures, VK_SHADER_STAGE_COMPUTE_BIT);
            long pl = pipelineLayout(s, sl, pushBytes, VK_SHADER_STAGE_COMPUTE_BIT);
            long mod = module(s, spirv);
            PipelineService svc = pipes();
            if (svc != null) { // a static compute key (the layout is this pipeline's own, so the key never aliases another)
                PipelineKey k = PipelineKey.compute(new PipelineKey.Stage(VK_SHADER_STAGE_COMPUTE_BIT,
                        PipelineKey.Stage.contentId("api:" + name + ".comp", spirv), mod), pl).build();
                long h;
                try {
                    h = svc.acquire(k);
                } finally {
                    vkDestroyShaderModule(device(), mod, null);
                }
                return owned(new Pipe(h, pl, sl, storageBuffers, sampledTextures, pushBytes, true, 0, 0), svc, k);
            }
            VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(pl);
            ci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(mod).pName(s.UTF8("main"));
            LongBuffer lb = s.mallocLong(1);
            long pipeT0 = System.nanoTime();
            check(vkCreateComputePipelines(device(), pipelineCache(), ci, null, lb), "compute pipeline " + name);
            PipelineStats.created(PipelineStats.Kind.COMPUTE, System.nanoTime() - pipeT0);
            vkDestroyShaderModule(device(), mod, null);
            return new Pipe(lb.get(0), pl, sl, storageBuffers, sampledTextures, pushBytes, true, 0, 0);
        }
    }

    @Override
    public Object createDrawPipeline(String name, ByteBuffer vs, ByteBuffer fs, int storageBuffers, int sampledTextures, int pushBytes,
                                     int colorFormat, int depthFormat, int depthCompare, boolean depthWrite, int blend) {
        int stages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
        try (MemoryStack s = stackPush()) {
            long sl = setLayout(s, storageBuffers, sampledTextures, stages);
            long pl = pipelineLayout(s, sl, pushBytes, stages);
            long vm = module(s, vs), fm = module(s, fs);
            PipelineService svc = pipes();
            if (svc != null) { // a static key with the state below (viewport + scissor the only dynamic state)
                PipelineKey.Builder b = PipelineKey.graphics().stages(
                                new PipelineKey.Stage(VK_SHADER_STAGE_VERTEX_BIT, PipelineKey.Stage.contentId("api:" + name + ".vert", vs), vm),
                                new PipelineKey.Stage(VK_SHADER_STAGE_FRAGMENT_BIT, PipelineKey.Stage.contentId("api:" + name + ".frag", fs), fm))
                        .layout(pl).depth(depthFormat != 0, depthWrite && depthFormat != 0, depthCompare)
                        .depthFormat(depthFormat, DynRendering.hasStencil(depthFormat) ? depthFormat : VK_FORMAT_UNDEFINED);
                if (colorFormat != 0) {
                    int[] f = blendFactors(blend);
                    b.color(colorFormat, blend != BLEND_NONE, f[0], f[1], f[2], f[3], f[4], f[5], 0xF);
                }
                PipelineKey k = b.build();
                long h;
                try {
                    h = svc.acquire(k, svc.cache(), false); // monolithic, as the legacy path (no fast-linked mod pipelines)
                } finally {
                    vkDestroyShaderModule(device(), vm, null);
                    vkDestroyShaderModule(device(), fm, null);
                }
                return owned(new Pipe(h, pl, sl, storageBuffers, sampledTextures, pushBytes, false, colorFormat, depthFormat), svc, k);
            }
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
            st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vm).pName(s.UTF8("main"));
            st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fm).pName(s.UTF8("main"));
            VkPipelineColorBlendAttachmentState.Buffer cb = VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(0xF)
                    .blendEnable(blend != BLEND_NONE);
            if (blend == BLEND_ALPHA) // GL blendFuncSeparate(SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA)
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA).dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                        .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            else if (blend == BLEND_UNDER) // GL blendFunc(ONE, SRC_ALPHA): what is drawn goes under the image (frame x alpha)
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_ONE).dstColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
                        .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            else if (blend == BLEND_SUBTRACT) // dst - src, alpha kept
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_ONE).dstColorBlendFactor(VK_BLEND_FACTOR_ONE)
                        .colorBlendOp(VK_BLEND_OP_REVERSE_SUBTRACT).srcAlphaBlendFactor(VK_BLEND_FACTOR_ZERO).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            else if (blend == BLEND_MULTIPLY) // dst * src, alpha kept
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_ZERO).dstColorBlendFactor(VK_BLEND_FACTOR_SRC_COLOR)
                        .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ZERO).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            else if (blend == BLEND_ADD) // dst + src, alpha kept
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_ONE).dstColorBlendFactor(VK_BLEND_FACTOR_ONE)
                        .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ZERO).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            else if (blend == BLEND_BOOST) // dst + dst * src, alpha kept
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_DST_COLOR).dstColorBlendFactor(VK_BLEND_FACTOR_ONE)
                        .colorBlendOp(VK_BLEND_OP_ADD).srcAlphaBlendFactor(VK_BLEND_FACTOR_ZERO).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE)
                        .alphaBlendOp(VK_BLEND_OP_ADD);
            if (colorFormat == 0) cb.limit(0);
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                    .pStages(st)
                    .pVertexInputState(VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default()) // vertex pulling only
                    .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                    .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1))
                    .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                            .cullMode(VK_CULL_MODE_NONE).frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1f))
                    .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                    .pDepthStencilState(VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(depthFormat != 0)
                            .depthWriteEnable(depthWrite && depthFormat != 0).depthCompareOp(depthCompare))
                    .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(cb))
                    .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)))
                    .layout(pl).pNext(DynRendering.pipeline(s, colorFormat, depthFormat).address());
            LongBuffer lb = s.mallocLong(1);
            long pipeT0 = System.nanoTime();
            check(vkCreateGraphicsPipelines(device(), pipelineCache(), ci, null, lb), "draw pipeline " + name);
            PipelineStats.created(PipelineStats.Kind.GRAPHICS, System.nanoTime() - pipeT0);
            vkDestroyShaderModule(device(), vm, null);
            vkDestroyShaderModule(device(), fm, null);
            return new Pipe(lb.get(0), pl, sl, storageBuffers, sampledTextures, pushBytes, false, colorFormat, depthFormat);
        }
    }

    private static Pipe owned(Pipe p, PipelineService svc, PipelineKey k) {
        p.svc = svc;
        p.key = k;
        return p;
    }

    /**
     * {@code (srcColor, dstColor, colorOp, srcAlpha, dstAlpha, alphaOp)} of an api 4 blend mode, the factors the
     * legacy creator writes (all zero for BLEND_NONE)
     */
    static int[] blendFactors(int blend) {
        return switch (blend) {
            case BLEND_ALPHA -> new int[]{VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD};
            case BLEND_UNDER -> new int[]{VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_OP_ADD};
            case BLEND_SUBTRACT -> new int[]{VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_REVERSE_SUBTRACT, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD};
            case BLEND_MULTIPLY -> new int[]{VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD};
            case BLEND_ADD -> new int[]{VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD};
            case BLEND_BOOST -> new int[]{VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_ADD};
            default -> new int[6];
        };
    }

    @Override
    public void destroyPipeline(Object pipeline) {
        Pipe p = (Pipe) pipeline;
        VkDevice d = device();
        if (p.svc != null) p.svc.release(p.key); // the service frees it (deferred) when the last holder lets go
        deferFree(() -> {
            if (p.svc == null) vkDestroyPipeline(d, p.pipeline, null);
            vkDestroyPipelineLayout(d, p.layout, null);
            vkDestroyDescriptorSetLayout(d, p.setLayout, null);
        });
    }

    // ------------------------------------------------------------------------------------------------ images

    @Override
    public Object createImage(String name, int width, int height, int format, boolean depth) {
        int usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | (depth ? VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT : VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_STORAGE_BIT);
        // all aspects of the format (D24S8 / D32F_S8 barriers and attachment views name DEPTH|STENCIL)
        VkImg img = allocImage(name, width, height, format, usage, depth ? DepthFormats.aspects(format) : VK_IMAGE_ASPECT_COLOR_BIT);
        try (MemoryStack s = stackPush()) { // UNDEFINED -> GENERAL once
            if (img.aspect == (VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT))
                img.sampleView = createView(s, img.image, format, VK_IMAGE_ASPECT_DEPTH_BIT);
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT).oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(img.image);
            b.subresourceRange().aspectMask(img.aspect).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, GpuCore.TARGET_STAGES, 0, null, null, b); // targets are only used in these stages
        } catch (RuntimeException | Error e) { // a failed constructor frees what it made (image, view, memory)
            destroyImage(img);
            throw e;
        }
        return img;
    }

    // ------------------------------------------------------------------------------------------------ recording

    @Override
    public void barrier(int srcStages, int srcAccess, int dstStages, int dstAccess) {
        try (MemoryStack s = stackPush()) {
            VkMemoryBarrier.Buffer b = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
            vkCmdPipelineBarrier(cmd(), srcStages, dstStages, 0, b, null, null);
        }
    }

    private VkImg[] texScratch = new VkImg[8];

    private void bind(MemoryStack s, Pipe p, Object[] buffers, Object[] textures, ByteBuffer push, int bindPoint, int pushStages) {
        VkCommandBuffer c = cmd();
        // textures first: resolving a game texture may record its layout change (in-game device), which must not
        // land between this pipeline bind and the draw
        if (texScratch.length < p.textures) texScratch = new VkImg[p.textures];
        VkImg[] tex = texScratch; // no per-bind allocation (packPerfTest bytes/frame)
        for (int i = 0; i < p.textures; i++) tex[i] = texture(textures[i]);
        vkCmdBindPipeline(c, bindPoint, p.pipeline);
        if (bindPoint == VK_PIPELINE_BIND_POINT_GRAPHICS)
            graphicsPipelineBound();
        int n = p.storage + p.textures;
        if (n > 0) {
            long set = allocateSet(p.setLayout);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(n, s);
            for (int i = 0; i < p.storage; i++) {
                VkBuf b = (VkBuf) buffers[i];
                w.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(b.buffer()).offset(0)
                                .range(DescriptorRanges.whole("storage buffer " + i, b.size(), maxStorageBufferRange())));
            }
            for (int i = 0; i < p.textures; i++) {
                VkImg t = tex[i];
                w.get(p.storage + i).sType$Default().dstSet(set).dstBinding(p.storage + i).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler((t.aspect & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 || integerFormat(t.format) ? depthSampler() : sampler(t.linear))
                                .imageView(t.sampleView).imageLayout(t.sampleLayout));
            }
            vkUpdateDescriptorSets(device(), w, null);
            vkCmdBindDescriptorSets(c, bindPoint, p.layout, 0, s.longs(set), null);
            // counters: api 4 allocates, writes and binds one set per call
            BindStats.inc(BindStats.API, BindStats.ALLOCS);
            BindStats.inc(BindStats.API, BindStats.UPDATES);
            BindStats.add(BindStats.API, BindStats.WRITES, n);
            BindStats.inc(BindStats.API, BindStats.BINDS);
        }
        if (p.push > 0 && push != null)
            vkCmdPushConstants(c, p.layout, pushStages, 0, push);
    }

    @Override
    public boolean sampledHandles(Object texture, long[] out, int at) {
        VkImg t = texture instanceof External e ? resolveExternal(e.key()) : (VkImg) texture;
        if (t == null) return false;
        out[at] = t.sampleView;
        out[at + 1] = (t.aspect & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 || integerFormat(t.format) ? depthSampler() : sampler(t.linear);
        out[at + 2] = t.sampleLayout;
        return true;
    }

    /** A sampled texture: our images, or an Vulkrow-owned one resolved now. */
    protected VkImg texture(Object texture) {
        if (texture instanceof External e) {
            VkImg img = resolveExternal(e.key());
            if (img == null) throw new IllegalStateException("texture " + e.key() + " is not available now");
            return img;
        }
        return (VkImg) texture;
    }

    @Override
    public void dispatch(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, int x, int y, int z) {
        try (MemoryStack s = stackPush()) {
            bind(s, (Pipe) pipeline, buffers, textures, push, VK_PIPELINE_BIND_POINT_COMPUTE, VK_SHADER_STAGE_COMPUTE_BIT);
            vkCmdDispatch(cmd(), x, y, z);
        }
    }

    @Override
    public void dispatchIndirect(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object indirect, long offset) {
        try (MemoryStack s = stackPush()) {
            bind(s, (Pipe) pipeline, buffers, textures, push, VK_PIPELINE_BIND_POINT_COMPUTE, VK_SHADER_STAGE_COMPUTE_BIT);
            vkCmdDispatchIndirect(cmd(), ((VkBuf) indirect).buffer(), offset);
        }
    }

    @Override
    public void draw(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, int vertexCount, int instanceCount) {
        try (MemoryStack s = stackPush()) {
            bind(s, (Pipe) pipeline, buffers, textures, push, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            vkCmdDraw(cmd(), vertexCount, instanceCount, 0, 0);
        }
    }

    // ------------------------------------------------------------------------------------------------ api 4.1 images

    @Override
    public Object createTexture(String name, int width, int height, int levels, ByteBuffer texels, boolean linear) {
        VkImg img = allocTexture(name, width, height, levels, linear);
        transitionGeneral(img);
        uploadImage(img, texels);
        return img;
    }

    protected void transitionGeneral(VkImg img) {
        try (MemoryStack s = stackPush()) {
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT).oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(img.image);
            b.subresourceRange().aspectMask(img.aspect).baseMipLevel(0).levelCount(img.levels).baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, b);
        }
    }

    @Override
    public void copyImage(Object src, Object dst) {
        VkImg a = (VkImg) src, b = (VkImg) dst;
        if (a.width != b.width || a.height != b.height || a.format != b.format)
            throw new IllegalArgumentException("copy " + a.width + "x" + a.height + " fmt " + a.format + " -> " + b.width + "x" + b.height + " fmt " + b.format);
        barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
        try (MemoryStack s = stackPush()) {
            VkImageCopy.Buffer r = VkImageCopy.calloc(1, s);
            r.srcSubresource().aspectMask(a.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.dstSubresource().aspectMask(b.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.extent().width(a.width).height(a.height).depth(1);
            vkCmdCopyImage(cmd(), a.image, VK_IMAGE_LAYOUT_GENERAL, b.image, VK_IMAGE_LAYOUT_GENERAL, r);
        }
        barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }

    /** buffer-to-buffer copy recorded now; barriers are the caller's ({@link GpuCore#copyFromHost}). */
    @Override
    public void copyInFrame(Object src, long srcOffset, Object dst, long dstOffset, long bytes) {
        try (MemoryStack s = stackPush()) {
            vkCmdCopyBuffer(cmd(), ((VkBuf) src).buffer(), ((VkBuf) dst).buffer(),
                    VkBufferCopy.calloc(1, s).srcOffset(srcOffset).dstOffset(dstOffset).size(bytes));
        }
    }

    // ------------------------------------------------------------------------------------------------ timestamps

    private long[] queryPools;
    private static final int QUERIES = 256;

    @Override
    public int timestampCapacity() {
        return timestampPeriodNs() > 0 ? QUERIES : 0;
    }

    private long pool(int slot) {
        if (queryPools == null) {
            long[] made = new long[framesInFlight()];
            int n = 0;
            try (MemoryStack s = stackPush()) {
                for (; n < made.length; n++) {
                    LongBuffer lb = s.mallocLong(1);
                    check(vkCreateQueryPool(device(), VkQueryPoolCreateInfo.calloc(s).sType$Default().queryType(VK_QUERY_TYPE_TIMESTAMP)
                            .queryCount(QUERIES), null, lb), "query pool");
                    made[n] = lb.get(0);
                }
            } catch (RuntimeException | Error e) { // all-or-nothing, reverse order
                for (int i = n - 1; i >= 0; i--) vkDestroyQueryPool(device(), made[i], null);
                throw e;
            }
            queryPools = made;
        }
        return queryPools[slot];
    }

    @Override
    public boolean resetTimestamps() {
        if (timestampPeriodNs() <= 0 || !canRecordOutsideMainPass()) return false;
        vkCmdResetQueryPool(cmd(), pool(frameSlot()), 0, QUERIES);
        return true;
    }

    @Override
    public void writeTimestamp(int index) {
        vkCmdWriteTimestamp(cmd(), VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool(frameSlot()), index);
    }

    @Override
    public long[] readTimestamps(int slot, int count) {
        if (count <= 0 || queryPools == null) return null;
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(count);
            int r = vkGetQueryPoolResults(device(), pool(slot), 0, count, lb, 8, VK_QUERY_RESULT_64_BIT);
            if (r != VK_SUCCESS) return null;
            long[] out = new long[count];
            double p = timestampPeriodNs();
            for (int i = 0; i < count; i++) out[i] = (long) (lb.get(i) * p);
            return out;
        }
    }

    protected void destroyQueryPools() {
        if (queryPools != null) for (long p : queryPools) vkDestroyQueryPool(device(), p, null);
        queryPools = null;
    }


    /**
     * a dynamic-rendering scope over api 4 targets (GENERAL in and out, as every api 4 image lives), LOAD or
     * CLEAR. Pipelines name the same (colour, depth) formats, so a draw inside the game's main scope with the main formats
     * is valid too (VulkrowGpuDevice's join).
     */
    @Override
    public void beginRendering(Object color, Object depth, float[] clearRgba, float clearDepth, boolean clear) {
        VkImg c = (VkImg) color, d = (VkImg) depth;
        int w = c != null ? c.width : d.width, h = c != null ? c.height : d.height;
        int load = clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
        dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.API4);
        DynRendering.beginSimple(cmd(), w, h, c == null ? 0L : c.view, VK_IMAGE_LAYOUT_GENERAL, load, clearRgba,
                d == null ? 0L : d.view, d == null ? 0 : d.format, VK_IMAGE_LAYOUT_GENERAL, load, clearDepth);
        try (MemoryStack s = stackPush()) {
            vkCmdSetViewport(cmd(), 0, VkViewport.calloc(1, s).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1));
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.extent().width(w).height(h);
            vkCmdSetScissor(cmd(), 0, sc);
        }
        inRendering = true;
    }

    @Override
    public void endRendering() {
        DynRendering.end(cmd());
        inRendering = false;
    }

    // ------------------------------------------------------------------------------------------------ depth

    /** A view of {@code aspect} of a single-level 2D image (freed with {@link #releaseSampleView} or by the caller). */
    public long createView(MemoryStack s, long image, int format, int aspect) {
        VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(image).viewType(VK_IMAGE_VIEW_TYPE_2D).format(format);
        vi.subresourceRange().aspectMask(aspect).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        LongBuffer lb = s.mallocLong(1);
        check(vkCreateImageView(device(), vi, null, lb), "depth-only view");
        return lb.get(0);
    }

    /** Subclasses' destroyImage: the extra depth-only view of a depth/stencil image (deferred like the image). */
    protected void releaseSampleView(VkImg img) {
        if (img.sampleView == img.view || img.sampleView == VK_NULL_HANDLE) return;
        long v = img.sampleView;
        VkDevice d = device();
        deferFree(() -> vkDestroyImageView(d, v, null));
    }

    private long depthSampler = VK_NULL_HANDLE;

    /**
     * Depth textures: nearest, mip NEAREST, clamp. The colour samplers' mipmapMode LINEAR would need FILTER_LINEAR on the
     * depth format (VUID-vkCmdDraw-mipmapMode-04770), which D24S8 does not promise; single-level images read the same.
     */
    /**
     * integer colour formats (the No-RT G-buffer RGBA32UI / RGBA16UI, R16_UINT tables) cannot be filtered either: the
     * colour samplers' mipmapMode LINEAR is VUID-vkCmdDraw-mipmapMode-04770 on them (shadowReplay, lavapipe). They take the
     * nearest / mip-nearest depth sampler (texelFetch reads ignore the sampler anyway).
     */
    static boolean integerFormat(int f) {
        return switch (f) {
            case VK_FORMAT_R8_UINT, VK_FORMAT_R16_UINT, VK_FORMAT_R32_UINT, VK_FORMAT_R16G16_UINT, VK_FORMAT_R32G32_UINT,
                 VK_FORMAT_R8G8B8A8_UINT, VK_FORMAT_R16G16B16A16_UINT, VK_FORMAT_R32G32B32A32_UINT, VK_FORMAT_R32_SINT -> true;
            default -> false;
        };
    }

    protected long depthSampler() {
        if (depthSampler == VK_NULL_HANDLE)
            try (MemoryStack s = stackPush()) {
                LongBuffer lb = s.mallocLong(1);
                check(vkCreateSampler(device(), VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                        .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "depth sampler");
                depthSampler = lb.get(0);
            }
        return depthSampler;
    }

    @Override
    public boolean supportsDepthTarget(int vkFormat) {
        return DepthFormats.aspects(vkFormat) != VK_IMAGE_ASPECT_COLOR_BIT && DepthFormats.has(device().getPhysicalDevice(), vkFormat,
                VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
                        | VK_FORMAT_FEATURE_TRANSFER_DST_BIT);
    }

    private Pipe depthResolve;

    /**
     * {@code src} (any depth format, read through its {@link VkImg#sampleView} in {@link VkImg#sampleLayout})
     * into {@code dst} (D32F, GENERAL) by a full-screen pass writing gl_FragDepth = the sampled depth (texelFetch, no filtering).
     * D32F values pass unchanged; D24 values arrive as their unorm conversion. Outside any render pass; barriers around it
     * (earlier writes of both images -> this pass -> everything after). Cost: one small pass, one pipeline built once.
     */
    public void resolveDepth(VkImg src, VkImg dst) {
        if (dst.format != VK_FORMAT_D32_SFLOAT) throw new IllegalArgumentException("depth resolve into D32F only (got " + dst.format + ")");
        if ((src.aspect & VK_IMAGE_ASPECT_DEPTH_BIT) == 0) throw new IllegalArgumentException("depth resolve from a depth image only");
        if (src.width != dst.width || src.height != dst.height)
            throw new IllegalArgumentException("depth resolve " + src.width + "x" + src.height + " -> " + dst.width + "x" + dst.height);
        if (depthResolve == null) {
            ByteBuffer vs = Glsl.compile("vulkrow:depthResolve.vert", """
                    #version 450
                    void main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }
                    """, Glsl.VERTEX);
            ByteBuffer fs = Glsl.compile("vulkrow:depthResolve.frag", """
                    #version 450
                    layout(set = 0, binding = 0) uniform sampler2D src;
                    void main() { gl_FragDepth = texelFetch(src, ivec2(gl_FragCoord.xy), 0).r; }
                    """, Glsl.FRAGMENT);
            try {
                depthResolve = (Pipe) createDrawPipeline("vulkrow depth resolve", vs, fs, 0, 1, 0, 0, VK_FORMAT_D32_SFLOAT, VK_COMPARE_OP_ALWAYS, true, BLEND_NONE);
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(vs);
                org.lwjgl.system.MemoryUtil.memFree(fs);
            }
        }
        barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        beginRendering(null, dst, new float[4], 1f, false);
        try {
            draw(depthResolve, new Object[0], new Object[]{src}, null, 3, 1);
        } finally {
            endRendering();
        }
        barrier(VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    }

    @Override
    public void drawIndexedIndirectCount(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object index, int indexType,
                                         Object commands, long commandOffset, Object count, long countOffset, int maxDraws, int stride) {
        try (MemoryStack s = stackPush()) {
            bind(s, (Pipe) pipeline, buffers, textures, push, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            vkCmdBindIndexBuffer(cmd(), ((VkBuf) index).buffer(), 0, indexType);
            vkCmdDrawIndexedIndirectCount(cmd(), ((VkBuf) commands).buffer(), commandOffset, ((VkBuf) count).buffer(), countOffset, maxDraws, stride);
        }
    }

    @Override
    public void drawIndexedIndirect(Object pipeline, Object[] buffers, Object[] textures, ByteBuffer push, Object index, int indexType,
                                    Object commands, long commandOffset, int drawCount, int stride) {
        try (MemoryStack s = stackPush()) {
            bind(s, (Pipe) pipeline, buffers, textures, push, VK_PIPELINE_BIND_POINT_GRAPHICS, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            vkCmdBindIndexBuffer(cmd(), ((VkBuf) index).buffer(), 0, indexType);
            vkCmdDrawIndexedIndirect(cmd(), ((VkBuf) commands).buffer(), commandOffset, drawCount, stride);
        }
    }

    /** Destroys the shared objects (device teardown). */
    protected void destroyShared() {
        destroyQueryPools();
        if (depthResolve != null) {
            if (depthResolve.svc != null) depthResolve.svc.release(depthResolve.key); // (no-op after the service closed)
            else vkDestroyPipeline(device(), depthResolve.pipeline, null);
            vkDestroyPipelineLayout(device(), depthResolve.layout, null);
            vkDestroyDescriptorSetLayout(device(), depthResolve.setLayout, null);
            depthResolve = null;
        }
        if (depthSampler != VK_NULL_HANDLE) vkDestroySampler(device(), depthSampler, null);
        depthSampler = VK_NULL_HANDLE;
    }
}
