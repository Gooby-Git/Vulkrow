package dev.elemore.vulkrow.apiimpl;

/**
 * "Fast" leaves. Vanilla draws leaves in the SOLID layer when Fast (alpha is ignored, the holes show the
 * texture's own colour). Vulkrow merges SOLID into the alpha-tested terrain pass (TerrainRenderType.updateMapping), so Fast leaves
 * kept their holes whatever the leavesQuality / Graphics setting said. The mesher marks such quads with vertex alpha
 * {@link #MARK_ALPHA}; terrain.fsh turns a vertex alpha in ({@link #MARK_MIN}, {@link #MARK_MAX}) (exactly byte 1; vanilla and
 * FRAPI quads carry 255, alpha 0 stays invisible) into alpha 1 before the cutout test, in alpha-tested layers only. The shader-pack vertex (wide) format never carries the mark: the pack
 * multiplies vertex alpha into its own alpha test.
 */
public final class FastLeaves {
    private FastLeaves() {}

    /** vertex alpha byte of a Fast-leaf quad */
    public static final int MARK_ALPHA = 1;
    /** shader lower bound (exclusive): alpha byte 0 is no mark */
    public static final float MARK_MIN = 0.5f / 255f;
    /** shader threshold (terrain.fsh, FAST_LEAF_MARK): vertex alpha below this is a mark; keep in step with the GLSL literal */
    public static final float MARK_MAX = 1.5f / 255f;

    /** The mesher marks this quad: a leaf block whose vanilla layer is SOLID (Fast) in the compressed (non-pack) vertex format. */
    public static boolean marks(boolean packWideVertex, boolean leavesBlock, boolean solidLayer) {
        return !packWideVertex && leavesBlock && solidLayer;
    }

    /** {@code rgba} as the compressed vertex stores it (alpha in the top byte) with the mark alpha. */
    public static int mark(int rgba) {
        return (rgba & 0x00FFFFFF) | (MARK_ALPHA << 24);
    }

    /** What the shader does to the sampled alpha: the mark makes the fragment opaque. */
    public static float effectiveAlpha(float textureAlpha, float vertexAlpha) {
        return vertexAlpha > MARK_MIN && vertexAlpha < MARK_MAX ? 1.0f : textureAlpha * vertexAlpha;
    }
}
