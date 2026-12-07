package dev.elemore.vulkrow.render;

/**
 * Vulkrow's view of the frame command buffer's graphics bind point: the bound pipeline and the two dynamic states whose
 * declaration differs between Vulkrow's pipelines (depth bias: every GraphicsPipeline; line width: line-list / polygon-mode
 * LINE pipelines only). Free of Vulkan so the rules are tested offline (passResumeTest with VkDynModel). int-2b,
 * int-2 set line width eagerly after a pass resume while a GUI pipeline was bound between its bind and its
 * draw (VUID-vkCmdDrawIndexed-None-08608 on the title screen).
 *
 * <p>Vulkan rules (spec "Pipeline Dynamic State"; VUID-vkCmdDraw*-None-08608, -07833 line width, -07834 depth bias):
 * <ol>
 *   <li>no dynamic-state command for a state the BOUND pipeline makes static may be recorded between its bind and a
 *       draw with it;</li>
 *   <li>a draw with a pipeline that declares a state dynamic needs the state set and not invalidated since; binding a
 *       pipeline that makes the state static invalidates it.</li>
 * </ol>
 * So a wanted value is emitted at once only while nothing is bound or the bound pipeline declares the state dynamic;
 * otherwise the state is marked stale and emitted right after the next bind of a pipeline that declares it. A bind of a
 * pipeline that makes a state static marks that state stale. Anything that binds a graphics pipeline into the frame
 * command buffer outside Vulkrow's renderer calls {@link #foreign()} (or runs through {@link PassResume}, which also binds
 * Vulkrow's pipeline again: the recording may sit between an Vulkrow bind and its draw, e.g. VTextureSelector flushing
 * in-frame uploads after the bind).
 *
 * <p>Render thread only. Everything off, no pass break: exactly the commands, except that a line pipeline bound after
 * a non-line pipeline gets its line width set again (rule 2; left it invalidated).
 */
public final class CmdState {
    public static final int DEPTH_BIAS = 1, LINE_WIDTH = 2, ALL = DEPTH_BIAS | LINE_WIDTH;

    /** records into the frame command buffer (only called while it records) */
    public interface Backend {
        void bindPipeline(long handle);

        void depthBias(float constant, float slope);

        void lineWidth(float width);

        /**
         * one per-draw dynamic state group ({@link dev.elemore.vulkrow.gpu.pipe.DynamicCaps} bit) with its value; the
         * per-attachment groups (blend enable / equation, write mask) cover {@code attachments} colour attachments: attachment 0
         * takes {@code value}, the extras never blend and take their write mask from {@code extraMasks} (bit c: 0xF, else 0)
         */
        default void dynamicState(int group, int value, int attachments, long extraMasks) {
            throw new UnsupportedOperationException("per-draw dynamic state on a backend without it");
        }
    }

    /**
     * b: the per-draw groups a pipeline keyed with dynamic state declares ({@link dev.elemore.vulkrow.gpu.pipe.DynamicCaps}
     * bits 0..11: Vulkan 1.3 core cull / front face / topology / depth test, write, compare; EDS3 blend enable, blend equation, colour
     * write mask, polygon mode, logic-op enable; EDS2 logic op). Same rules as depth bias / line width, plus redundant-set elimination:
     * a group is recorded only when it is not validly in the command buffer (new command buffer, foreign recorder, bind of a pipeline
     * that makes it static) or its wanted value differs from the recorded one. A blend equation while blending is off, and a logic op
     * while the logic op is off, are "don't care" (recorded only when invalid).
     */
    public static final int DRAW_GROUPS = (1 << 12) - 1;
    private static final int PER_ATTACHMENT = dev.elemore.vulkrow.gpu.pipe.DynamicCaps.BLEND_ENABLE | dev.elemore.vulkrow.gpu.pipe.DynamicCaps.BLEND_EQUATION
            | dev.elemore.vulkrow.gpu.pipe.DynamicCaps.WRITE_MASK;
    private static final int I_BLEND_ENABLE = Integer.numberOfTrailingZeros(dev.elemore.vulkrow.gpu.pipe.DynamicCaps.BLEND_ENABLE),
            I_LOGIC_ENABLE = Integer.numberOfTrailingZeros(dev.elemore.vulkrow.gpu.pipe.DynamicCaps.LOGIC_OP_ENABLE);
    private final int[] want = new int[12], have = new int[12];
    private int drawDyn;          // per-draw groups the bound pipeline declares
    private int drawValid;        // groups whose `have` value is validly in the command buffer
    private int wantAttachments = 1, haveAttachments = -1;
    private long wantExtra, haveExtra;
    /** per-draw dynamic-state commands recorded (tests, profile) */
    public long drawSets;

    private final Backend vk;
    private long handle;        // Vulkrow pipeline bound in the command buffer; 0 = none or unknown (next bind is recorded)
    private Object owner;       // the Pipeline object of {@code handle}
    private int dynamic = ALL;  // dynamic states of what is bound: ALL = nothing bound, 0 = a foreign pipeline may be bound
    private int stale;          // states whose wanted value is not validly in the command buffer
    private float biasConstant, biasSlope, lineWidth = 1.0F;

    public CmdState(Backend vk) {
        this.vk = vk;
    }

    public long boundHandle() {
        return handle;
    }

    public Object boundOwner() {
        return owner;
    }

    public int boundDynamic() {
        return dynamic;
    }

    public int stale() {
        return stale;
    }

    /** the per-draw groups of what is bound (0: none, a pipeline without them, or a foreign one) */
    public int boundDrawDynamic() {
        return drawDyn;
    }

    /** the per-draw groups whose value is validly in the command buffer */
    public int drawValid() {
        return drawValid;
    }

    /** the wanted value of per-draw {@code group} for the next draws (recorded by {@link #bind} / {@link #applyDraw}) */
    public void want(int group, int value) {
        want[Integer.numberOfTrailingZeros(group)] = value;
    }

    /** the colour attachments the per-attachment groups cover, and the extras' write masks (bit c: attachment c written) */
    public void wantAttachments(int attachments, long extraMasks) {
        wantAttachments = attachments;
        wantExtra = extraMasks;
    }

    /** records the wanted per-draw groups the bound pipeline declares and that are not validly in the command buffer */
    public void applyDraw() {
        int dyn = drawDyn;
        if (dyn == 0)
            return;
        int e = dyn & ~drawValid;
        if ((haveAttachments != wantAttachments || haveExtra != wantExtra))
            e |= dyn & PER_ATTACHMENT;
        for (int g = dyn & ~e; g != 0; g &= g - 1) {
            int bit = g & -g, i = Integer.numberOfTrailingZeros(bit);
            if (have[i] == want[i]) continue;
            if (bit == dev.elemore.vulkrow.gpu.pipe.DynamicCaps.BLEND_EQUATION && want[I_BLEND_ENABLE] == 0) continue;
            if (bit == dev.elemore.vulkrow.gpu.pipe.DynamicCaps.LOGIC_OP && want[I_LOGIC_ENABLE] == 0) continue;
            e |= bit;
        }
        if (e == 0)
            return;
        if (wantAttachments == 0)
            e &= ~PER_ATTACHMENT; // no colour attachment: nothing to set (attachmentCount must be > 0)
        for (int g = e; g != 0; g &= g - 1) {
            int bit = g & -g, i = Integer.numberOfTrailingZeros(bit);
            vk.dynamicState(bit, want[i], wantAttachments, wantExtra);
            have[i] = want[i];
            drawSets++;
        }
        drawValid |= e;
        if ((e & PER_ATTACHMENT) != 0) {
            haveAttachments = wantAttachments;
            haveExtra = wantExtra;
        }
    }

    /** a new command buffer began: nothing bound; frame-start values depth bias 0, line width 1 */
    public void newCommandBuffer() {
        handle = 0;
        owner = null;
        dynamic = ALL;
        stale = 0;
        drawDyn = 0;
        drawValid = 0;
        setDepthBias(0.0F, 0.0F);
        setLineWidth(1.0F);
    }

    /** start of a frame (descriptor pools reset): forget the bound pipeline, the command buffer is new */
    public void forgetBinding() {
        handle = 0;
        owner = null;
        dynamic = ALL;
        drawDyn = 0;
        drawValid = 0; // a new command buffer holds no dynamic state
    }

    /** records the bind of {@code h} (the caller checked h != boundHandle()); {@code dyn} = states it declares */
    public void bind(long h, int dyn, Object pipeline) {
        bind(h, dyn, 0, pipeline);
    }

    /**
     * as {@link #bind(long, int, Object)} for a pipeline that also declares the per-draw groups {@code drawGroups}
     * (set {@link #want} first): records the bind, the stale depth bias / line width, then the per-draw groups ({@link #applyDraw})
     */
    public void bind(long h, int dyn, int drawGroups, Object pipeline) {
        vk.bindPipeline(h);
        handle = h;
        owner = pipeline;
        bound(dyn);
        drawValid &= drawGroups; // static in this pipeline: invalidated for the next one that declares it
        drawDyn = drawGroups;
        applyDraw();
    }

    private void bound(int dyn) {
        stale |= ALL & ~dyn; // static in this pipeline: invalidated for the next one that declares it
        dynamic = dyn;
        int e = stale & dyn;
        if (e != 0)
            emit(e);
    }

    private void emit(int e) {
        if ((e & DEPTH_BIAS) != 0)
            vk.depthBias(biasConstant, biasSlope);
        if ((e & LINE_WIDTH) != 0)
            vk.lineWidth(lineWidth);
        stale &= ~e;
    }

    public void setDepthBias(float constant, float slope) {
        biasConstant = constant;
        biasSlope = slope;
        if ((dynamic & DEPTH_BIAS) != 0)
            emit(DEPTH_BIAS);
        else
            stale |= DEPTH_BIAS;
    }

    public void setLineWidth(float width) {
        lineWidth = width;
        if ((dynamic & LINE_WIDTH) != 0)
            emit(LINE_WIDTH);
        else
            stale |= LINE_WIDTH;
    }

    /** something else bound (or may have bound) a graphics pipeline: every state is undefined, the next bind records */
    public void foreign() {
        handle = 0;
        owner = null;
        dynamic = 0;
        stale = ALL;
        drawDyn = 0;
        drawValid = 0; // a foreign recorder may have set any per-draw group (lessons: caches keyed on a shared command buffer)
    }

    /**
     * After a foreign recording (PassResume): bind Vulkrow's pipeline {@code h} again when one was bound before it (a draw
     * may follow without a bind of its own) and set the states it declares; with none, the next bind sets them.
     */
    public void restore(long h, int dyn, Object pipeline) {
        restore(h, dyn, 0, pipeline);
    }

    /** {@link #restore(long, int, Object)} with the per-draw groups of the pipeline bound before (wanted values kept) */
    public void restore(long h, int dyn, int drawGroups, Object pipeline) {
        foreign();
        if (h != 0)
            bind(h, dyn, drawGroups, pipeline);
    }
}
