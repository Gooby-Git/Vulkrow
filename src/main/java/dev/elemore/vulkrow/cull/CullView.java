package dev.elemore.vulkrow.cull;

import dev.elemore.vulkrow.frame.DepthConvention;

/**
 * one view the section cull tests records against, set by its owner every frame before the graph records
 * (mutable, made once per view: no per-frame allocation). Slice 1 fills {@link Kind#MAIN} (vanilla and No-RT main camera);
 * the other kinds are the interface the later slices fill:
 * <ul>
 *   <li>{@link Kind#SHADOW}: a No-RT shadow cascade (light-space MVP, orthographic: no Hi-Z of its own, frustum only;
 *       {@code techniques} = FRUSTUM). One view per cascade, its own command region.</li>
 *   <li>{@link Kind#PACK_MAIN} / {@link Kind#PACK_SHADOW}: a GLSL pack's gbuffer / shadow pass. Boxes widen by
 *       {@link #marginBlocks} (PackCullPolicy displacement bound) and rectangles by {@link #marginPx} (TAA jitter,
 *       ); the pyramid comes from the pack's own depth. A pack the policy cannot bound keeps the CPU path.</li>
 * </ul>
 * Depth convention: {@link #convention} must be the convention of the depth the pyramid is built from (the graph checks a
 * declared resource's convention; a mismatch is a silent perf loss, so the replay mutates it on purpose).
 */
public final class CullView {
    public enum Kind { MAIN, SHADOW, PACK_MAIN, PACK_SHADOW }

    /**
     * techniques; slice 3 adds screen size and facing (TerrainCull's T_SCREEN / T_FACING rules; facing needs back-face culling),
     * slice 4 the horizon (TerrainCull's T_HORIZON rule on a CPU-built table, HorizonTable; off under a displacement margin).
     * A {@link Kind#SHADOW} view uses T_FRUSTUM only, as the legacy light-box test.
     */
    public static final int T_FRUSTUM = 1, T_HIZ = 2, T_SCREEN = 4, T_FACING = 8, T_HORIZON = 16;

    public final Kind kind;
    public final String name;
    /** this frame's MVP (column-major, camera-relative positions) */
    public final float[] mvp = new float[16];
    /** pass 1: the MVP of the frame whose depth the pyramid holds; prevShift = camera now - camera then (blocks) */
    public final float[] prevMvp = new float[16];
    public float prevShiftX, prevShiftY, prevShiftZ;
    /** the pyramid holds a real earlier frame of THIS view at this size (false after a resize, a cut the owner chose to reset, or frame 0) */
    public boolean prevValid;
    public int camSecX, camSecY, camSecZ;
    public float camFracX, camFracY, camFracZ;
    /** the viewport of the depth image the pyramid is built from (pixels) */
    public float vpX, vpY, vpW, vpH;
    public int depthW, depthH, depthFormat;
    public DepthConvention convention = DepthConvention.STANDARD;
    public int techniques = T_FRUSTUM | T_HIZ;
    /** world-space box margin (blocks) and screen margin (pixels): pack displacement and jitter (later slices); 0 = none */
    public float marginBlocks, marginPx;
    /** test mutation only (sectionCullReplay): frustum on the box centre; never set by game code */
    public boolean mutateCenter;

    public CullView(Kind kind, String name) {
        this.kind = kind;
        this.name = name;
    }

    public boolean reversed() {
        return this.convention == DepthConvention.REVERSED;
    }

    /** Hi-Z rectangle margin (pixels, vertex snapping) on top of {@link #marginPx}: the legacy cull's value */
    public static final float HIZ_MARGIN_PX = net.vulkanmod.render.chunk.cull.TerrainCull.HIZ_MARGIN;
    /** box padding (blocks) on top of {@link #marginBlocks}, as the legacy cull's cmdBox pads every box (review: vertex rounding) */
    public static final float BOX_PAD = 0.0625f;

    private boolean floatDepth() {
        return this.depthFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT || this.depthFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT_S8_UINT;
    }

    /** absolute Hi-Z depth slack (TerrainCull.hizSlack without its array: rule) */
    public float slackAbs() {
        return reversed() && floatDepth() ? net.vulkanmod.render.chunk.cull.TerrainCull.HIZ_EPS_REVERSED : net.vulkanmod.render.chunk.cull.TerrainCull.HIZ_EPS;
    }

    /** Hi-Z depth slack relative to the box's nearest depth (reversed float depth only) */
    public float slackRel() {
        return reversed() && floatDepth() ? net.vulkanmod.render.chunk.cull.TerrainCull.HIZ_REL_REVERSED : 0f;
    }

    /** the camera: section and fraction from a world position (blocks) */
    public CullView camera(double x, double y, double z) {
        this.camSecX = (int) Math.floor(x / 16);
        this.camSecY = (int) Math.floor(y / 16);
        this.camSecZ = (int) Math.floor(z / 16);
        this.camFracX = (float) (x - this.camSecX * 16.0);
        this.camFracY = (float) (y - this.camSecY * 16.0);
        this.camFracZ = (float) (z - this.camSecZ * 16.0);
        return this;
    }

    /** depth target size and the full-target viewport */
    public CullView target(int w, int h, int depthFormat) {
        this.depthW = w;
        this.depthH = h;
        this.depthFormat = depthFormat;
        this.vpX = 0;
        this.vpY = 0;
        this.vpW = w;
        this.vpH = h;
        return this;
    }

    /**
     * Ends a frame of this view: saves what pass 1 of the next frame reprojects with (this MVP and camera). Set the next
     * frame's camera, then call {@link #shiftFromPrevious}.
     */
    public void endFrame() {
        System.arraycopy(this.mvp, 0, this.prevMvp, 0, 16);
        this.prevValid = true;
        this.prevCamSecX = this.camSecX;
        this.prevCamSecY = this.camSecY;
        this.prevCamSecZ = this.camSecZ;
        this.prevCamFracX = this.camFracX;
        this.prevCamFracY = this.camFracY;
        this.prevCamFracZ = this.camFracZ;
    }

    private int prevCamSecX, prevCamSecY, prevCamSecZ;
    private float prevCamFracX, prevCamFracY, prevCamFracZ;

    /** sets prevShift = camera now - camera of the frame {@link #endFrame} saved (exact in sections + fraction) */
    public void shiftFromPrevious() {
        this.prevShiftX = (this.camSecX - this.prevCamSecX) * 16f + (this.camFracX - this.prevCamFracX);
        this.prevShiftY = (this.camSecY - this.prevCamSecY) * 16f + (this.camFracY - this.prevCamFracY);
        this.prevShiftZ = (this.camSecZ - this.prevCamSecZ) * 16f + (this.camFracZ - this.prevCamFracZ);
    }
}
