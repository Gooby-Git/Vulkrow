package net.vulkanmod.render.chunk.cull;

/**
 * which GPU terrain cull techniques may run while a GLSL shader pack is on, and with what box
 * margin. Pure, tested by terrainCullTest (PackCullPolicyTest rows). The safety table, short form:
 *
 * <ul>
 * <li>No pack: the requested techniques, margin 0 (unchanged).</li>
 * <li>Pack in POST mode (the pack runs deferred/composite/final only; Vulkrow's own terrain pipelines draw the world through
 *     the world arena, so no pack vertex shader moves terrain): the requested techniques, margin 0. Opt-in
 *     ({@code -Dvulkrow.cull.pack=on}) until one in-game post-mode pair shows parity.</li>
 * <li>Pack in FULL mode (the pack's gbuffers / shadow programs draw the terrain, and may displace vertices: waving
 *     plants, water waves, world curvature): frustum and screen size on boxes widened by the pack's own displacement
 *     bound ({@link PackDisplacement}, read from the pack's effective option values; an unknown pack = CPU path; world
 *     curvature = CPU path), AND a pixel margin >= the pack's TAA jitter in both tests (every release pack jitters
 *     gl_Position in its gbuffers vsh, so a box a fraction of a pixel outside the frustum or between pixel centres can
 *     still rasterise a pixel; a block margin does not cover that far away). Until the consumer applies that pixel
 *     margin ({@code pixelMarginWired}) FULL stays on the CPU path. Horizon off (its occluder columns would need
 *     shrinking by the margin too); facing off on the GPU (a displaced quad can tilt out of its bucket plane; the CPU
 *     masks the pack path already applies stay); Hi-Z off until the pyramid is built from the pack's own depth with a
 *     pixel margin that covers the jitter. FULL terrain today is collected from the per-area buffers (no world arena),
 *     so the FULL decision has no consumer yet: the FULL wiring will use it.</li>
 * <li>Pack shadow pass: CPU path (ShadowCull / ortho slab in collectPackTerrain). Shadow distortion is applied after the
 *     projection; radial distortion maps points OUTSIDE the clip square inside the map (e.g. (1.1, 1.1) with k = 0.9 lands
 *     at (0.73, 0.73)), so pre-distortion clip culling is only as valid as the CPU path's own shadow-distance box.</li>
 * </ul>
 */
public final class PackCullPolicy {
    /** {@code -Dvulkrow.cull.pack=on}: let the GPU cull run with a pack (default off) */
    public static final String PROP = "vulkrow.cull.pack";
    /**
     * {@code -Dvulkrow.cull.pack.margin=<blocks>}: RAISES the FULL margin above the pack's own bound (never lowers it: a margin
     * below the displacement loses pixels); negative or above {@link #MAX_MARGIN} = CPU path
     */
    public static final String PROP_MARGIN = "vulkrow.cull.pack.margin";
    /** a margin above this (blocks) means "this pack moves terrain too far for box culling": GPU cull off */
    public static final float MAX_MARGIN = 16f;

    /**
     * the loaded pack's displacement class, set by the pack loader (PackRuntimeImpl, from the front end's
     * effective option values) and cleared when the pack is dropped; null = not read (CPU path under FULL)
     */
    public static volatile PackDisplacement.Bound packBound;

    public static final int BOX_SAFE = TerrainCull.T_FRUSTUM | TerrainCull.T_SCREEN;

    private PackCullPolicy() {}

    /**
     * what a pack lets the GPU cull do this frame; {@code pixelMargin}: pixels the frustum / screen tests must widen by
     * (FULL: the pack's TAA jitter bound; 0 = none)
     */
    public record Decision(int techniques, float margin, float pixelMargin, String why) {}

    /**
     * @param requested        the techniques the options ask for (TerrainCull.T_*)
     * @param packActive       a shader pack runs (the pack runtime is active)
     * @param packFull         PackStartup.FULL (the pack's gbuffers draw terrain)
     * @param optIn            {@link #PROP} is on
     * @param marginProp       {@link #PROP_MARGIN} (blocks; NaN = unset)
     * @param bound            the pack's displacement class ({@link PackDisplacement#classify}; null = not read = unknown)
     * @param pixelMarginWired the FULL consumer widens its frustum / screen tests by {@link Decision#pixelMargin}
     */
    public static Decision decide(int requested, boolean packActive, boolean packFull, boolean optIn, float marginProp,
                                  PackDisplacement.Bound bound, boolean pixelMarginWired) {
        if (!packActive) return new Decision(requested, 0f, 0f, "no pack");
        if (!optIn) return new Decision(0, 0f, 0f, "pack on, -D" + PROP + "=on not set: CPU path");
        if (!packFull) return new Decision(requested, 0f, 0f, "pack post mode: Vulkrow's own terrain shaders, no displacement");
        if (bound == null || !bound.known()) return new Decision(0, 0f, 0f, "pack FULL: " + (bound == null ? "options not read" : bound.why()) + ": CPU path");
        if (bound.curvature()) return new Decision(0, 0f, 0f, "pack FULL: " + bound.why());
        if (!Float.isNaN(marginProp) && !(marginProp >= 0f && marginProp <= MAX_MARGIN))
            return new Decision(0, 0f, 0f, "-D" + PROP_MARGIN + "=" + marginProp + " outside 0.." + MAX_MARGIN + ": CPU path");
        float m = Float.isNaN(marginProp) ? bound.margin() : Math.max(bound.margin(), marginProp);
        if (!(m <= MAX_MARGIN)) return new Decision(0, 0f, 0f, "pack FULL: " + bound.family() + " margin " + m + " above " + MAX_MARGIN + ": CPU path");
        float px = bound.jitterPx();
        if (px > 0f && !pixelMarginWired)
            return new Decision(0, m, px, "pack FULL: " + bound.family() + " jitters " + px + " px, frustum/screen pixel margin not wired: CPU path");
        int t = requested & BOX_SAFE;
        return new Decision(t, m, px, t == 0 ? "pack FULL: no box-safe technique requested"
                : "pack FULL: " + bound.family() + " frustum/screen on boxes + " + m + " blocks, + " + px + " px");
    }

    /** {@link #PROP} from the system properties */
    public static boolean optIn() {
        return "on".equalsIgnoreCase(System.getProperty(PROP)) || "true".equalsIgnoreCase(System.getProperty(PROP));
    }

    /** {@link #PROP_MARGIN} from the system properties, NaN when unset or unreadable */
    public static float marginProp() {
        String v = System.getProperty(PROP_MARGIN);
        if (v == null) return Float.NaN;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            return Float.NaN;
        }
    }
}
