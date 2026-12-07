package net.vulkanmod.vulkan.shader;

import dev.elemore.vulkrow.gpu.pipe.DynamicCaps;
import dev.elemore.vulkrow.gpu.pipe.PipelineKey;
import dev.elemore.vulkrow.gpu.pipe.PipelineService;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.AttachmentFormats;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * the Blaze3D pipeline creator in two forms, both reading only their arguments (no game statics, so the
 * offline harness {@code b3dPipeReplay} drives exactly this code):
 * <ul>
 *   <li>{@link #createLegacy}: VulkanMod's GraphicsPipeline.createGraphicsPipeline, moved here unchanged apart from taking the
 *       pipeline's inputs as arguments. The default path ({@code -Dvulkrow.rw.pipes} unset) and the oracle.</li>
 *   <li>{@link #key}: the same state as a {@link PipelineKey} for {@link PipelineService} ({@code -Dvulkrow.rw.pipes=graph}): one shared
 *       VkPipelineCache + file, refcounted pipelines, creation counters, pre-warm into worker caches. The key normalises what does not
 *       change the pipeline (a disabled blend's factors, a disabled logic op's function), so PipelineStates that VulkanMod
 *       compiled twice share one pipeline. Slice 3 (part b): the keys leave the device's per-draw groups dynamic ({@link #drawGroups}),
 *       CmdState records them at bind ({@link #want}, {@link #emitDynamic}) with redundant-set elimination.</li>
 * </ul>
 * Vertex input is read from the pipeline's own binding / attribute descriptions (built from its real VertexFormat), never assumed.
 */
public final class B3dPipelines {
    private B3dPipelines() {}

    /** what one GraphicsPipeline contributes to every pipeline it makes (owned by that GraphicsPipeline) */
    public static final class Shape {
        public final String name, vertId, fragId;
        public final long vertModule, fragModule, layout;
        /** fragment output locations (bit i = writes location i) */
        public final long fragOutputs;
        final VkVertexInputBindingDescription.Buffer bindingBuf;
        final VkVertexInputAttributeDescription.Buffer attributeBuf;
        /** (binding, stride, inputRate)* and (location, binding, format, offset)*: the key's copy of the buffers above */
        final int[] bindings, attributes;

        private Shape(String name, String vertId, String fragId, long layout, int[] bindings, int[] attributes) {
            this.name = name;
            this.vertId = vertId;
            this.fragId = fragId;
            this.vertModule = this.fragModule = 0;
            this.layout = layout;
            this.fragOutputs = 1;
            this.bindingBuf = null;
            this.attributeBuf = null;
            this.bindings = bindings.clone();
            this.attributes = attributes.clone();
        }

        public Shape(String name, String vertId, String fragId, long vertModule, long fragModule, long layout, long fragOutputs,
                     VkVertexInputBindingDescription.Buffer bindings, VkVertexInputAttributeDescription.Buffer attributes) {
            this.name = name;
            this.vertId = vertId;
            this.fragId = fragId;
            this.vertModule = vertModule;
            this.fragModule = fragModule;
            this.layout = layout;
            this.fragOutputs = fragOutputs;
            this.bindingBuf = bindings;
            this.attributeBuf = attributes;
            int nb = bindings.remaining(), na = attributes.remaining();
            this.bindings = new int[nb * 3];
            for (int i = 0; i < nb; i++) {
                VkVertexInputBindingDescription b = bindings.get(bindings.position() + i);
                this.bindings[3 * i] = b.binding();
                this.bindings[3 * i + 1] = b.stride();
                this.bindings[3 * i + 2] = b.inputRate();
            }
            this.attributes = new int[na * 4];
            for (int i = 0; i < na; i++) {
                VkVertexInputAttributeDescription a = attributes.get(attributes.position() + i);
                this.attributes[4 * i] = a.location();
                this.attributes[4 * i + 1] = a.binding();
                this.attributes[4 * i + 2] = a.format();
                this.attributes[4 * i + 3] = a.offset();
            }
        }
    }

    /** a key-only shape (no Vulkan objects: offline key counting); {@link #createLegacy} needs the buffer form */
    public static Shape keyOnly(String name, long layout, int[] bindingTriples, int[] attributeQuads) {
        return new Shape(name, "b3d:" + name + ".vsh", "b3d:" + name + ".fsh", layout, bindingTriples, attributeQuads);
    }

    /** a shader module's content identity for the key: pipeline name, stage, CRC32C and length of the SPIR-V */
    public static String contentId(String name, String stage, ByteBuffer spirv) {
        java.util.zip.CRC32C c = new java.util.zip.CRC32C();
        c.update(spirv.duplicate());
        return "b3d:" + name + "." + stage + "#" + Long.toHexString(c.getValue()) + "/" + spirv.remaining();
    }

    /** int-2b rule: line pipelines (line list topology or LINE polygon mode) also have dynamic line width; every one has dynamic depth bias */
    public static boolean lineWidthDynamic(int assemblyRasterState) {
        return PipelineState.AssemblyRasterState.decodeTopology(assemblyRasterState) == VK_PRIMITIVE_TOPOLOGY_LINE_LIST
                || PipelineState.AssemblyRasterState.decodePolygonMode(assemblyRasterState) == VK_POLYGON_MODE_LINE;
    }

    /**
     * b: line width with per-draw groups {@code drawGroups}: dynamic polygon mode means any pipeline may rasterise lines
     * (always declared); dynamic topology keys by class, so every line-class topology declares it; else {@link #lineWidthDynamic(int)}.
     * One rule for the key ({@link #key}) and the bind (GraphicsPipeline.dynamicStates), so keys merged by a group agree on it.
     */
    public static boolean lineWidthDynamic(int assemblyRasterState, int drawGroups) {
        if ((drawGroups & DynamicCaps.POLYGON_MODE) != 0) return true;
        if ((drawGroups & DynamicCaps.TOPOLOGY) != 0
                && DynamicCaps.topologyClass(PipelineState.AssemblyRasterState.decodeTopology(assemblyRasterState)) == VK_PRIMITIVE_TOPOLOGY_LINE_LIST)
            return true;
        return lineWidthDynamic(assemblyRasterState);
    }

    /**
     * b: the per-draw groups Blaze3D keys leave dynamic on this device ({@code DynamicCaps.of(DeviceProfile.game())},
     * all twelve CmdState groups), or 0 with {@code -Dvulkrow.rw.dynstate=off} (static keys on the graph path, slice 2a behaviour)
     */
    public static int drawGroups(DynamicCaps caps) {
        if ("off".equalsIgnoreCase(System.getProperty("vulkrow.rw.dynstate", "on"))) return 0;
        return caps.mask() & dev.elemore.vulkrow.render.CmdState.DRAW_GROUPS;
    }

    private static int gameDrawGroups = -1;

    /** {@link #drawGroups} of the game device (read once; GraphicsPipelines are built after the device) */
    static synchronized int gameDrawGroups() {
        if (gameDrawGroups < 0) {
            gameDrawGroups = drawGroups(DynamicCaps.of(dev.elemore.vulkrow.vk.DeviceProfile.game()));
            net.vulkanmod.Initializer.LOGGER.info("Vulkrow: Blaze3D per-draw dynamic state groups 0x{} (rw pipes=graph; -Dvulkrow.rw.dynstate=off: static keys)",
                    Integer.toHexString(gameDrawGroups));
        }
        return gameDrawGroups;
    }

    /**
     * The wanted per-draw values of a PipelineState for {@code cmd} (the same decoders the legacy creator reads, so the dynamic draw sets
     * exactly what the static pipeline had; the depth compare op is already the reversed-Z one: PipelineState mirrors it at encode).
     * {@code colours}: the scope's colour attachments; extras never blend and are written only where the shader declares the location.
     */
    public static void want(dev.elemore.vulkrow.render.CmdState cmd, int assembly, int blend, int depth, int logicOp, int colorMask, int colours,
                            long fragOutputs) {
        cmd.want(DynamicCaps.CULL_MODE, PipelineState.AssemblyRasterState.decodeCullMode(assembly));
        cmd.want(DynamicCaps.FRONT_FACE, dev.elemore.vulkrow.glshim.Orientation.FRONT_FACE);
        cmd.want(DynamicCaps.TOPOLOGY, PipelineState.AssemblyRasterState.decodeTopology(assembly));
        cmd.want(DynamicCaps.POLYGON_MODE, PipelineState.AssemblyRasterState.decodePolygonMode(assembly));
        cmd.want(DynamicCaps.DEPTH_TEST, PipelineState.DepthState.depthTest(depth) ? 1 : 0);
        cmd.want(DynamicCaps.DEPTH_WRITE, PipelineState.DepthState.depthMask(depth) ? 1 : 0);
        cmd.want(DynamicCaps.DEPTH_COMPARE, PipelineState.DepthState.decodeDepthFun(depth));
        cmd.want(DynamicCaps.BLEND_ENABLE, PipelineState.BlendState.enable(blend) ? 1 : 0);
        cmd.want(DynamicCaps.BLEND_EQUATION, blend & ~PipelineState.BlendState.ENABLE_BIT);
        cmd.want(DynamicCaps.WRITE_MASK, colorMask);
        cmd.want(DynamicCaps.LOGIC_OP_ENABLE, PipelineState.LogicOpState.enable(logicOp) ? 1 : 0);
        cmd.want(DynamicCaps.LOGIC_OP, PipelineState.LogicOpState.decodeFun(logicOp));
        long extra = 0;
        for (int c = 1; c < colours && c < 64; c++)
            if ((fragOutputs & (1L << c)) != 0) extra |= 1L << c;
        cmd.wantAttachments(colours, extra);
    }

    /** records one per-draw group into {@code cb} (CmdState.Backend.dynamicState for the game and the offline harness) */
    public static void emitDynamic(VkCommandBuffer cb, int group, int value, int attachments, long extraMasks) {
        switch (group) {
            case DynamicCaps.CULL_MODE -> VK13.vkCmdSetCullMode(cb, value);
            case DynamicCaps.FRONT_FACE -> VK13.vkCmdSetFrontFace(cb, value);
            case DynamicCaps.TOPOLOGY -> VK13.vkCmdSetPrimitiveTopology(cb, value);
            case DynamicCaps.DEPTH_TEST -> VK13.vkCmdSetDepthTestEnable(cb, value != 0);
            case DynamicCaps.DEPTH_WRITE -> VK13.vkCmdSetDepthWriteEnable(cb, value != 0);
            case DynamicCaps.DEPTH_COMPARE -> VK13.vkCmdSetDepthCompareOp(cb, value);
            case DynamicCaps.POLYGON_MODE -> EXTExtendedDynamicState3.vkCmdSetPolygonModeEXT(cb, value);
            case DynamicCaps.LOGIC_OP_ENABLE -> EXTExtendedDynamicState3.vkCmdSetLogicOpEnableEXT(cb, value != 0);
            case DynamicCaps.LOGIC_OP -> EXTExtendedDynamicState2.vkCmdSetLogicOpEXT(cb, value);
            case DynamicCaps.BLEND_ENABLE, DynamicCaps.BLEND_EQUATION, DynamicCaps.WRITE_MASK -> {
                try (MemoryStack s = stackPush()) {
                    if (group == DynamicCaps.BLEND_EQUATION) {
                        // the same equation on every attachment (extras never blend; identical values need no independentBlend)
                        VkColorBlendEquationEXT.Buffer eq = VkColorBlendEquationEXT.calloc(attachments, s);
                        int op = PipelineState.BlendState.blendOp(value);
                        for (int c = 0; c < attachments; c++)
                            eq.get(c).srcColorBlendFactor(PipelineState.BlendState.getSrcRgbFactor(value))
                                    .dstColorBlendFactor(PipelineState.BlendState.getDstRgbFactor(value)).colorBlendOp(op)
                                    .srcAlphaBlendFactor(PipelineState.BlendState.getSrcAlphaFactor(value))
                                    .dstAlphaBlendFactor(PipelineState.BlendState.getDstAlphaFactor(value)).alphaBlendOp(op);
                        EXTExtendedDynamicState3.vkCmdSetColorBlendEquationEXT(cb, 0, eq);
                    } else {
                        java.nio.IntBuffer v = s.mallocInt(attachments);
                        v.put(0, value);
                        for (int c = 1; c < attachments; c++)
                            v.put(c, group == DynamicCaps.BLEND_ENABLE ? 0 : (c < 64 && (extraMasks & (1L << c)) != 0 ? 0xF : 0));
                        if (group == DynamicCaps.BLEND_ENABLE) EXTExtendedDynamicState3.vkCmdSetColorBlendEnableEXT(cb, 0, v);
                        else EXTExtendedDynamicState3.vkCmdSetColorWriteMaskEXT(cb, 0, v);
                    }
                }
            }
            default -> throw new IllegalArgumentException("not a per-draw group: " + group);
        }
    }

    /**
     * The key of (state, formats) for {@code sh}. {@code reversedSpec}: DepthContract.REVERSED (the VULKROW_DEPTH_REV constant then
     * carries the state's reversed bit on both stages, as the legacy creator does). {@code dynamicGroups}: extra {@link DynamicCaps}
     * groups the caller sets per draw ({@link #drawGroups}; CmdState records them at bind, slice 3 part b).
     */
    public static PipelineKey key(Shape sh, int assembly, int blend, int depth, int logicOp, int colorMask, AttachmentFormats f, boolean reversedSpec,
                                  int dynamicGroups) {
        int[] spec = reversedSpec ? new int[]{dev.elemore.vulkrow.gpu.depth.DepthEpilogue.SPEC_ID, PipelineState.DepthState.reversed(depth) ? 1 : 0} : new int[0];
        PipelineKey.Builder b = PipelineKey.graphics()
                .stages(new PipelineKey.Stage(VK_SHADER_STAGE_VERTEX_BIT, sh.vertId, sh.vertModule, spec),
                        new PipelineKey.Stage(VK_SHADER_STAGE_FRAGMENT_BIT, sh.fragId, sh.fragModule, spec))
                .layout(sh.layout).vertexInput(sh.bindings, sh.attributes)
                .topology(PipelineState.AssemblyRasterState.decodeTopology(assembly))
                .raster(PipelineState.AssemblyRasterState.decodePolygonMode(assembly), PipelineState.AssemblyRasterState.decodeCullMode(assembly),
                        dev.elemore.vulkrow.glshim.Orientation.FRONT_FACE)
                .depth(PipelineState.DepthState.depthTest(depth), PipelineState.DepthState.depthMask(depth), PipelineState.DepthState.decodeDepthFun(depth))
                .logicOp(PipelineState.LogicOpState.enable(logicOp), PipelineState.LogicOpState.decodeFun(logicOp));
        for (int c = 0; c < f.colorCount(); c++) {
            if (c == 0) {
                int op = PipelineState.BlendState.blendOp(blend);
                b.color(f.color(0), PipelineState.BlendState.enable(blend), PipelineState.BlendState.getSrcRgbFactor(blend),
                        PipelineState.BlendState.getDstRgbFactor(blend), op, PipelineState.BlendState.getSrcAlphaFactor(blend),
                        PipelineState.BlendState.getDstAlphaFactor(blend), op, colorMask);
            } else { // integer G-buffer targets never blend; written only by shaders that declare the location
                b.color(f.color(c), false, 0, 0, 0, 0, 0, 0, c < 64 && (sh.fragOutputs & (1L << c)) != 0 ? 0xF : 0);
            }
        }
        int d = f.depth();
        b.depthFormat(d, dev.elemore.vulkrow.gpu.DynRendering.hasStencil(d) ? d : VK_FORMAT_UNDEFINED);
        b.dynamic(DynamicCaps.DEPTH_BIAS | (lineWidthDynamic(assembly, dynamicGroups) ? DynamicCaps.LINE_WIDTH : 0) | dynamicGroups);
        return b.build();
    }

    /**
     * VulkanMod's creator (the legacy path, the oracle). {@code f}: the scope's attachment formats (deferred scopes have more than
     * one colour; extras never blend). {@code reversedSpec}: DepthContract.REVERSED.
     */
    public static long createLegacy(VkDevice device, long pipelineCache, Shape sh, int assembly, int blend, int depth, int logicOp, int colorMask,
                                    AttachmentFormats f, boolean reversedSpec) {
        final int colours = f.colorCount();
        try (MemoryStack stack = stackPush()) {
            ByteBuffer entryPoint = stack.UTF8("main");

            VkPipelineShaderStageCreateInfo.Buffer shaderStages = VkPipelineShaderStageCreateInfo.calloc(2, stack);

            VkPipelineShaderStageCreateInfo vertShaderStageInfo = shaderStages.get(0);

            vertShaderStageInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO);
            vertShaderStageInfo.stage(VK_SHADER_STAGE_VERTEX_BIT);
            vertShaderStageInfo.module(sh.vertModule);
            vertShaderStageInfo.pName(entryPoint);

            VkPipelineShaderStageCreateInfo fragShaderStageInfo = shaderStages.get(1);

            fragShaderStageInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO);
            fragShaderStageInfo.stage(VK_SHADER_STAGE_FRAGMENT_BIT);
            fragShaderStageInfo.module(sh.fragModule);
            fragShaderStageInfo.pName(entryPoint);
            // DepthEpilogue's VULKROW_DEPTH_REV from the state's reversed bit (only on a reversed launch, so the
            // legacy oracle's create infos are unchanged); a module without the constant ignores the entry
            if (reversedSpec) {
                VkSpecializationInfo spec = VkSpecializationInfo.calloc(stack)
                        .pMapEntries(VkSpecializationMapEntry.calloc(1, stack).constantID(dev.elemore.vulkrow.gpu.depth.DepthEpilogue.SPEC_ID).offset(0).size(4))
                        .pData(stack.malloc(4).putInt(0, PipelineState.DepthState.reversed(depth) ? 1 : 0));
                vertShaderStageInfo.pSpecializationInfo(spec);
                fragShaderStageInfo.pSpecializationInfo(spec);
            }

            // ===> VERTEX STAGE <===

            VkPipelineVertexInputStateCreateInfo vertexInputInfo = VkPipelineVertexInputStateCreateInfo.calloc(stack);
            vertexInputInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);
            vertexInputInfo.pVertexBindingDescriptions(sh.bindingBuf);
            vertexInputInfo.pVertexAttributeDescriptions(sh.attributeBuf);

            // ===> ASSEMBLY STAGE <===

            final int topology = PipelineState.AssemblyRasterState.decodeTopology(assembly);

            VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack);
            inputAssembly.sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO);
            inputAssembly.topology(topology);
            inputAssembly.primitiveRestartEnable(false);

            // ===> VIEWPORT & SCISSOR

            VkPipelineViewportStateCreateInfo viewportState = VkPipelineViewportStateCreateInfo.calloc(stack);
            viewportState.sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO);

            viewportState.viewportCount(1);
            viewportState.scissorCount(1);

            // ===> RASTERIZATION STAGE <===

            final int polygonMode = PipelineState.AssemblyRasterState.decodePolygonMode(assembly);
            final int cullMode = PipelineState.AssemblyRasterState.decodeCullMode(assembly);

            VkPipelineRasterizationStateCreateInfo rasterizer = VkPipelineRasterizationStateCreateInfo.calloc(stack);
            rasterizer.sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO);
            rasterizer.depthClampEnable(false);
            rasterizer.rasterizerDiscardEnable(false);
            rasterizer.polygonMode(polygonMode);
            rasterizer.lineWidth(1.0f);
            rasterizer.cullMode(cullMode);
            rasterizer.frontFace(dev.elemore.vulkrow.glshim.Orientation.FRONT_FACE); // conventions: Orientation
            rasterizer.depthBiasEnable(true);

            // ===> MULTISAMPLING <===

            VkPipelineMultisampleStateCreateInfo multisampling = VkPipelineMultisampleStateCreateInfo.calloc(stack);
            multisampling.sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO);
            multisampling.sampleShadingEnable(false);
            multisampling.rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);

            // ===> DEPTH TEST <===

            VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack);
            depthStencil.sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO);
            depthStencil.depthTestEnable(PipelineState.DepthState.depthTest(depth));
            depthStencil.depthWriteEnable(PipelineState.DepthState.depthMask(depth));
            depthStencil.depthCompareOp(PipelineState.DepthState.decodeDepthFun(depth));
            depthStencil.depthBoundsTestEnable(false);
            depthStencil.minDepthBounds(0.0f); // Optional
            depthStencil.maxDepthBounds(1.0f); // Optional
            depthStencil.stencilTestEnable(false);

            // ===> COLOR BLENDING <===

            VkPipelineColorBlendAttachmentState.Buffer colorBlendAttachments = VkPipelineColorBlendAttachmentState.calloc(Math.max(1, colours), stack);
            VkPipelineColorBlendAttachmentState colorBlendAttachment = colorBlendAttachments.get(0);
            colorBlendAttachment.colorWriteMask(colorMask);
            for (int c = 1; c < colours; c++) // integer G-buffer targets: no blend; written only by shaders that declare the location
                colorBlendAttachments.get(c).blendEnable(false).colorWriteMask(c < 64 && (sh.fragOutputs & (1L << c)) != 0 ? 0xF : 0);

            if (PipelineState.BlendState.enable(blend)) {
                colorBlendAttachment.blendEnable(true);
                colorBlendAttachment.srcColorBlendFactor(PipelineState.BlendState.getSrcRgbFactor(blend));
                colorBlendAttachment.dstColorBlendFactor(PipelineState.BlendState.getDstRgbFactor(blend));
                colorBlendAttachment.colorBlendOp(PipelineState.BlendState.blendOp(blend));
                colorBlendAttachment.srcAlphaBlendFactor(PipelineState.BlendState.getSrcAlphaFactor(blend));
                colorBlendAttachment.dstAlphaBlendFactor(PipelineState.BlendState.getDstAlphaFactor(blend));
                colorBlendAttachment.alphaBlendOp(PipelineState.BlendState.blendOp(blend));
            }
            else {
                colorBlendAttachment.blendEnable(false);
            }

            VkPipelineColorBlendStateCreateInfo colorBlending = VkPipelineColorBlendStateCreateInfo.calloc(stack);
            colorBlending.sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO);
            colorBlending.logicOpEnable(PipelineState.LogicOpState.enable(logicOp));
            colorBlending.logicOp(PipelineState.LogicOpState.decodeFun(logicOp));
            colorBlending.pAttachments(colorBlendAttachments.limit(colours)); // a colour-less scope has no blend attachment
            colorBlending.blendConstants(stack.floats(0.0f, 0.0f, 0.0f, 0.0f));

            // ===> DYNAMIC STATES <===

            VkPipelineDynamicStateCreateInfo dynamicStates = VkPipelineDynamicStateCreateInfo.calloc(stack);
            dynamicStates.sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO);

            if (lineWidthDynamic(assembly)) { // int-2b: one source with the bind (GraphicsPipeline.dynamicStates)
                dynamicStates.pDynamicStates(
                        stack.ints(VK_DYNAMIC_STATE_DEPTH_BIAS, VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR,
                                   VK_DYNAMIC_STATE_LINE_WIDTH));
            }
            else {
                dynamicStates.pDynamicStates(
                        stack.ints(VK_DYNAMIC_STATE_DEPTH_BIAS, VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            }

            VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            pipelineInfo.sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO);
            pipelineInfo.pStages(shaderStages);
            pipelineInfo.pVertexInputState(vertexInputInfo);
            pipelineInfo.pInputAssemblyState(inputAssembly);
            pipelineInfo.pViewportState(viewportState);
            pipelineInfo.pRasterizationState(rasterizer);
            pipelineInfo.pMultisampleState(multisampling);
            pipelineInfo.pDepthStencilState(depthStencil);
            pipelineInfo.pColorBlendState(colorBlending);
            pipelineInfo.pDynamicState(dynamicStates);
            pipelineInfo.layout(sh.layout);
            pipelineInfo.basePipelineHandle(VK_NULL_HANDLE);
            pipelineInfo.basePipelineIndex(-1);

            pipelineInfo.pNext(f.pipelineInfo(stack).address()); // formats, no render pass

            LongBuffer pGraphicsPipeline = stack.mallocLong(1);

            Vulkan.checkResult(vkCreateGraphicsPipelines(device, pipelineCache, pipelineInfo, null, pGraphicsPipeline),
                               "Failed to create graphics pipeline " + sh.name);

            return pGraphicsPipeline.get(0);
        }
    }

    // ------------------------------------------------------------------------------------------------ the game's service

    private static PipelineService service;
    private static dev.elemore.vulkrow.frame.vk.NavDevice serviceDevice;
    private static volatile boolean shutdown;

    /**
     * the game device's {@link PipelineService} (opened on first use, cache file in DiskCache.dir(), shared with the nav creators); only
     * GraphicsPipelines built while {@code Rw.PIPES} is set ask for it, so the default path never opens it
     */
    static synchronized PipelineService service() {
        if (service == null) {
            dev.elemore.vulkrow.vk.DeviceProfile caps = dev.elemore.vulkrow.vk.DeviceProfile.game();
            serviceDevice = new dev.elemore.vulkrow.frame.vk.NavDevice(Vulkan.getVkDevice(), true, caps.bindless(), caps.gpl(),
                    net.vulkanmod.vulkan.queue.Queue.getQueueFamilies().graphicsFamily,
                    r -> {
                        if (shutdown) r.run(); // device idle (Vulkan.cleanUp), the graveyard may not be drained again
                        else net.vulkanmod.vulkan.queue.GpuClock.graveyard().retire(r);
                    });
            service = PipelineService.open(serviceDevice, dev.elemore.vulkrow.cache.DiskCache.dir());
            net.vulkanmod.Initializer.LOGGER.info("Vulkrow: Blaze3D pipelines through the pipeline service (rw pipes=graph): cache {}", service.cacheStatus);
            PipelineService svc = service;
            if (dev.elemore.vulkrow.apiimpl.FrameProfiler.ON)
                dev.elemore.vulkrow.apiimpl.FrameProfiler.addSection("pipesvc", frames -> svc.pipelineCount() + " pipes, hits " + svc.hits.get() + " driverHits "
                        + svc.driverCacheHits.get() + " inFrame " + svc.inFrame.get() + " loaded " + svc.loadedBytes / 1024 + " KiB");
        }
        return service;
    }

    /**
     * the game service for the other creators on the game device (api 4 / mod pipelines, No-RT shadow raster);
     * null once shut down (a creator torn down or built after that takes its legacy path, never a second service)
     */
    public static synchronized PipelineService gameService() {
        return shutdown ? null : service();
    }

    /** the service was opened this session (tests, report) */
    public static synchronized boolean opened() {
        return service != null;
    }

    /** shutdown (Pipeline.destroyPipelineCache, device idle, after the pre-warm worker stopped): report, then give back the service */
    static synchronized void close() {
        if (service == null) return;
        shutdown = true;
        net.vulkanmod.Initializer.LOGGER.info("Vulkrow: Blaze3D {}", service.line());
        service.close(serviceDevice);
        service = null;
    }
}
