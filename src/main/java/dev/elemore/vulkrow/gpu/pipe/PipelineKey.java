package dev.elemore.vulkrow.gpu.pipe;

import java.util.Arrays;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the one pipeline key of {@link PipelineService}. Everything a {@code vkCreate*Pipelines}
 * call depends on, and nothing else: shader stages (content identity + specialization constants), the pipeline layout, vertex
 * input, the static state, the attachment formats (dynamic rendering: no VkRenderPass in any key), and the set of state groups
 * that are DYNAMIC ({@link DynamicCaps}). {@link Builder#build} clears every field a dynamic group covers, so two draws that
 * differ only in dynamic state share one key (one pipeline). Immutable; hash precomputed.
 * <p>
 * Equality ignores the runtime module handles in {@link Stage} (content identity is {@link Stage#module}) and includes the
 * layout handle (a layout is an object, not a value). {@link #part} is non-zero only for a VK_EXT_graphics_pipeline_library part
 * key made by {@link #libraryPart}.
 */
public final class PipelineKey {
    public enum Kind { COMPUTE, GRAPHICS }

    /** GPL library part bits (VkGraphicsPipelineLibraryFlagBitsEXT values) */
    public static final int PART_VERTEX_INPUT = 1, PART_PRE_RASTER = 2, PART_FRAGMENT_SHADER = 4, PART_FRAGMENT_OUTPUT = 8;

    /** one shader stage: {@code module} is the content identity (e.g. "nav:CLASSIC:post_grade.comp"), {@code handle} the VkShaderModule */
    public static final class Stage {
        public final int stage;
        public final String module;
        public final long handle;
        final int[] spec;

        public Stage(int stage, String module, long handle, int... specPairs) {
            if (module == null || module.isEmpty()) throw new IllegalArgumentException("stage needs a module identity");
            if ((specPairs.length & 1) != 0) throw new IllegalArgumentException("spec pairs: (constant_id, value)*");
            this.stage = stage;
            this.module = module;
            this.handle = handle;
            this.spec = specPairs.clone();
        }

        /**
         * a module identity from its SPIR-V: {@code prefix} (creator + shader name), CRC32C and length. Creators
         * whose modules are built at run time (api 4, No-RT shadows) use it, so a recycled module handle can never alias another shader.
         */
        public static String contentId(String prefix, java.nio.ByteBuffer spirv) {
            java.util.zip.CRC32C c = new java.util.zip.CRC32C();
            c.update(spirv.duplicate());
            return prefix + "#" + Long.toHexString(c.getValue()) + "/" + spirv.remaining();
        }

        /** (constant_id, value) pairs, a copy */
        public int[] spec() {
            return spec.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Stage s && s.stage == stage && s.module.equals(module) && Arrays.equals(s.spec, spec);
        }

        @Override
        public int hashCode() {
            return (stage * 31 + module.hashCode()) * 31 + Arrays.hashCode(spec);
        }

        @Override
        public String toString() {
            return module + (spec.length == 0 ? "" : Arrays.toString(spec));
        }
    }

    public final Kind kind;
    public final int part;
    final Stage[] stages;
    public final long layout;
    /** (binding, stride, inputRate)* and (location, binding, format, offset)* */
    final int[] bindings, attributes;
    public final int topology, polygonMode, cullMode, frontFace;
    public final boolean depthTest, depthWrite;
    public final int depthCompare;
    /** per colour attachment: enable(0/1), srcColor, dstColor, colorOp, srcAlpha, dstAlpha, alphaOp, writeMask */
    final int[] blend;
    public final boolean logicOpEnable;
    public final int logicOp;
    final int[] colorFormats;
    public final int depthFormat, stencilFormat, samples;
    /** {@link DynamicCaps} group bits that are dynamic in this pipeline (viewport + scissor always are) */
    public final int dynamic;
    private final int hash;

    public static final int BLEND_INTS = 8;

    private PipelineKey(Builder b, int part) {
        this.kind = b.kind;
        this.part = part;
        this.stages = b.stages.clone();
        this.layout = b.layout;
        this.bindings = b.bindings.clone();
        this.attributes = b.attributes.clone();
        int dyn = b.kind == Kind.COMPUTE ? 0 : b.dynamic;
        this.dynamic = dyn;
        // a dynamic group's static value is meaningless: normalise it so keys that differ only there are equal
        this.topology = (dyn & DynamicCaps.TOPOLOGY) != 0 ? DynamicCaps.topologyClass(b.topology) : b.topology;
        this.polygonMode = (dyn & DynamicCaps.POLYGON_MODE) != 0 ? 0 : b.polygonMode;
        this.cullMode = (dyn & DynamicCaps.CULL_MODE) != 0 ? 0 : b.cullMode;
        this.frontFace = (dyn & DynamicCaps.FRONT_FACE) != 0 ? 0 : b.frontFace;
        this.depthTest = (dyn & DynamicCaps.DEPTH_TEST) == 0 && b.depthTest;
        this.depthWrite = (dyn & DynamicCaps.DEPTH_WRITE) == 0 && b.depthWrite;
        this.depthCompare = (dyn & DynamicCaps.DEPTH_COMPARE) != 0 ? 0 : b.depthCompare;
        int[] bl = b.blend.clone();
        for (int a = 0; a + BLEND_INTS <= bl.length; a += BLEND_INTS) {
            if ((dyn & DynamicCaps.BLEND_ENABLE) != 0) bl[a] = 0;
            if ((dyn & DynamicCaps.BLEND_EQUATION) != 0 || ((dyn & DynamicCaps.BLEND_ENABLE) == 0 && bl[a] == 0))
                Arrays.fill(bl, a + 1, a + 7, 0); // factors of a disabled blend do not matter either
            if ((dyn & DynamicCaps.WRITE_MASK) != 0) bl[a + 7] = 0;
        }
        this.blend = bl;
        this.logicOpEnable = (dyn & DynamicCaps.LOGIC_OP_ENABLE) == 0 && b.logicOpEnable;
        this.logicOp = (dyn & DynamicCaps.LOGIC_OP) != 0 || (!b.logicOpEnable && (dyn & DynamicCaps.LOGIC_OP_ENABLE) == 0) ? 0 : b.logicOp;
        this.colorFormats = b.colorFormats.clone();
        this.depthFormat = b.depthFormat;
        this.stencilFormat = b.stencilFormat;
        this.samples = b.samples;
        int h = kind.ordinal();
        h = h * 31 + part;
        h = h * 31 + Arrays.hashCode(stages);
        h = h * 31 + Long.hashCode(layout);
        h = h * 31 + Arrays.hashCode(bindings);
        h = h * 31 + Arrays.hashCode(attributes);
        h = h * 31 + topology;
        h = h * 31 + polygonMode;
        h = h * 31 + cullMode;
        h = h * 31 + frontFace;
        h = h * 31 + (depthTest ? 1 : 0) + (depthWrite ? 2 : 0);
        h = h * 31 + depthCompare;
        h = h * 31 + Arrays.hashCode(blend);
        h = h * 31 + (logicOpEnable ? 1 : 0);
        h = h * 31 + logicOp;
        h = h * 31 + Arrays.hashCode(colorFormats);
        h = h * 31 + depthFormat;
        h = h * 31 + stencilFormat;
        h = h * 31 + samples;
        h = h * 31 + dynamic;
        this.hash = h;
    }

    public Stage[] stages() {
        return stages.clone();
    }

    public int stageCount() {
        return stages.length;
    }

    public Stage stage(int i) {
        return stages[i];
    }

    public int[] colorFormats() {
        return colorFormats.clone();
    }

    public int colorCount() {
        return colorFormats.length;
    }

    public int colorFormat(int i) {
        return colorFormats[i];
    }

    public int blend(int attachment, int field) {
        return blend[attachment * BLEND_INTS + field];
    }

    public int bindingCount() {
        return bindings.length / 3;
    }

    public int binding(int i, int field) {
        return bindings[i * 3 + field];
    }

    public int attributeCount() {
        return attributes.length / 4;
    }

    public int attribute(int i, int field) {
        return attributes[i * 4 + field];
    }

    /**
     * The key of one VK_EXT_graphics_pipeline_library part: only the fields that part's library depends on survive
     * (vertex input: bindings, attributes, topology; pre-raster: non-fragment stages, raster state, layout, formats;
     * fragment shader: fragment stage, depth state, layout, formats; fragment output: blend, logic op, formats).
     */
    public PipelineKey libraryPart(int part) {
        if (kind != Kind.GRAPHICS) throw new IllegalStateException("compute pipelines have no library parts");
        Builder b = toBuilder();
        b.dynamic(dynamic & DynamicCaps.groupsOf(part));
        if (part != PART_PRE_RASTER && part != PART_FRAGMENT_SHADER) b.layout = 0;
        if (part == PART_VERTEX_INPUT) b.colorFormats = new int[0];
        if (part == PART_VERTEX_INPUT) b.depthFormat = b.stencilFormat = 0;
        if (part != PART_VERTEX_INPUT) {
            b.bindings = new int[0];
            b.attributes = new int[0];
            b.topology = part == PART_PRE_RASTER ? DynamicCaps.topologyClass(b.topology) : 0; // pre-raster sees the class only
        }
        if (part != PART_PRE_RASTER) b.polygonMode = b.cullMode = b.frontFace = 0;
        if (part != PART_FRAGMENT_SHADER) {
            b.depthTest = b.depthWrite = false;
            b.depthCompare = 0;
        }
        if (part != PART_FRAGMENT_OUTPUT) {
            b.blend = new int[0];
            b.logicOpEnable = false;
            b.logicOp = 0;
        }
        java.util.List<Stage> keep = new java.util.ArrayList<>();
        for (Stage s : stages) {
            boolean frag = s.stage == VK_SHADER_STAGE_FRAGMENT_BIT;
            if ((part == PART_FRAGMENT_SHADER && frag) || (part == PART_PRE_RASTER && !frag)) keep.add(s);
        }
        b.stages = keep.toArray(new Stage[0]);
        return new PipelineKey(b, part);
    }

    public Builder toBuilder() {
        Builder b = new Builder(kind);
        b.stages = stages.clone();
        b.layout = layout;
        b.bindings = bindings.clone();
        b.attributes = attributes.clone();
        b.topology = topology;
        b.polygonMode = polygonMode;
        b.cullMode = cullMode;
        b.frontFace = frontFace;
        b.depthTest = depthTest;
        b.depthWrite = depthWrite;
        b.depthCompare = depthCompare;
        b.blend = blend.clone();
        b.logicOpEnable = logicOpEnable;
        b.logicOp = logicOp;
        b.colorFormats = colorFormats.clone();
        b.depthFormat = depthFormat;
        b.stencilFormat = stencilFormat;
        b.samples = samples;
        b.dynamic = dynamic;
        return b;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PipelineKey k) || k.hash != hash) return false;
        return k.kind == kind && k.part == part && Arrays.equals(k.stages, stages) && k.layout == layout && Arrays.equals(k.bindings, bindings)
                && Arrays.equals(k.attributes, attributes) && k.topology == topology && k.polygonMode == polygonMode && k.cullMode == cullMode
                && k.frontFace == frontFace && k.depthTest == depthTest && k.depthWrite == depthWrite && k.depthCompare == depthCompare
                && Arrays.equals(k.blend, blend) && k.logicOpEnable == logicOpEnable && k.logicOp == logicOp
                && Arrays.equals(k.colorFormats, colorFormats) && k.depthFormat == depthFormat && k.stencilFormat == stencilFormat
                && k.samples == samples && k.dynamic == dynamic;
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        if (kind == Kind.COMPUTE) return "compute " + Arrays.toString(stages);
        return (part != 0 ? "part" + part + " " : "graphics ") + Arrays.toString(stages) + " fmt " + Arrays.toString(colorFormats) + "/" + depthFormat
                + " topo " + topology + " cull " + cullMode + " depth " + (depthTest ? "T" : "") + (depthWrite ? "W" : "") + depthCompare
                + " blend " + Arrays.toString(blend) + " dyn 0x" + Integer.toHexString(dynamic);
    }

    // ------------------------------------------------------------------------------------------------ builder

    public static Builder compute(Stage stage, long layout) {
        return new Builder(Kind.COMPUTE).stages(stage).layout(layout);
    }

    public static Builder graphics() {
        return new Builder(Kind.GRAPHICS);
    }

    public static final class Builder {
        final Kind kind;
        Stage[] stages = new Stage[0];
        long layout;
        int[] bindings = new int[0], attributes = new int[0];
        int topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, polygonMode = VK_POLYGON_MODE_FILL, cullMode = VK_CULL_MODE_NONE,
                frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
        boolean depthTest, depthWrite;
        int depthCompare;
        int[] blend = new int[0];
        boolean logicOpEnable;
        int logicOp;
        int[] colorFormats = new int[0];
        int depthFormat, stencilFormat, samples = VK_SAMPLE_COUNT_1_BIT;
        int dynamic;

        Builder(Kind kind) {
            this.kind = kind;
        }

        public Builder stages(Stage... s) {
            stages = s.clone();
            return this;
        }

        public Builder layout(long l) {
            layout = l;
            return this;
        }

        public Builder vertexInput(int[] bindingTriples, int[] attributeQuads) {
            if (bindingTriples.length % 3 != 0 || attributeQuads.length % 4 != 0) throw new IllegalArgumentException("vertex input arrays");
            bindings = bindingTriples.clone();
            attributes = attributeQuads.clone();
            return this;
        }

        public Builder topology(int t) {
            topology = t;
            return this;
        }

        public Builder raster(int polygon, int cull, int front) {
            polygonMode = polygon;
            cullMode = cull;
            frontFace = front;
            return this;
        }

        public Builder depth(boolean test, boolean write, int compareOp) {
            depthTest = test;
            depthWrite = write;
            depthCompare = compareOp;
            return this;
        }

        /** one colour attachment: its format and blend (see {@link PipelineKey#blend}) */
        public Builder color(int format, boolean enable, int srcColor, int dstColor, int colorOp, int srcAlpha, int dstAlpha, int alphaOp, int writeMask) {
            colorFormats = Arrays.copyOf(colorFormats, colorFormats.length + 1);
            colorFormats[colorFormats.length - 1] = format;
            int a = blend.length;
            blend = Arrays.copyOf(blend, a + BLEND_INTS);
            blend[a] = enable ? 1 : 0;
            blend[a + 1] = srcColor;
            blend[a + 2] = dstColor;
            blend[a + 3] = colorOp;
            blend[a + 4] = srcAlpha;
            blend[a + 5] = dstAlpha;
            blend[a + 6] = alphaOp;
            blend[a + 7] = writeMask;
            return this;
        }

        /** an opaque colour attachment writing RGBA */
        public Builder color(int format) {
            return color(format, false, 0, 0, 0, 0, 0, 0, 0xF);
        }

        public Builder logicOp(boolean enable, int op) {
            logicOpEnable = enable;
            logicOp = op;
            return this;
        }

        public Builder depthFormat(int depth, int stencil) {
            depthFormat = depth;
            stencilFormat = stencil;
            return this;
        }

        /** the {@link DynamicCaps} groups this pipeline leaves dynamic (masked to what the creator will set per draw) */
        public Builder dynamic(int groups) {
            dynamic = groups;
            return this;
        }

        public PipelineKey build() {
            if (stages.length == 0) throw new IllegalStateException("a pipeline needs at least one stage");
            if (kind == Kind.COMPUTE && (stages.length != 1 || stages[0].stage != VK_SHADER_STAGE_COMPUTE_BIT))
                throw new IllegalStateException("compute key: exactly one compute stage");
            return new PipelineKey(this, 0);
        }
    }
}
