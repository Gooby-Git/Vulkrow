package dev.elemore.vulkrow.gpu.depth;

/**
 * the depth arithmetic of both conventions in one pure class (no Minecraft or Vulkan
 * classes), so the game, the GLSL twins (assets/vulkrow/shaders/depth/depth_convention.glsl) and the offline tests share it.
 * <ul>
 *   <li>STANDARD (zero-to-one, infinite far, what the game's matrices give): {@code d = 1 - n/z}, clear 1, LEQUAL.</li>
 *   <li>REVERSED (infinite far): {@code d = n/z}, clear 0, GEQUAL. In real arithmetic {@code reversed = 1 - standard}.</li>
 * </ul>
 * Edges, the same in Java and GLSL: NaN converts to the far value (a NaN never reaches a depth test or a linearisation);
 * conversions clamp to [0, 1] (a reversed value above 1 is nearer than the near plane, standard 0); viewDistance does not
 * clamp (a value nearer than the near plane gives a distance below near);
 * a depth of "far" ({@code 0} reversed, {@code 1} standard) linearises to +infinity (the sky).
 */
public final class DepthMath {
    private DepthMath() {}

    /** Minecraft's near plane (GameRenderer.PROJECTION_Z_NEAR) */
    public static final float GAME_NEAR = 0.05f;

    /**
     * the game's real standard depth is JOML's infinite zero-to-one perspective, {@code m22 = 1e-6f - 1},
     * {@code m32 = (1e-6f - 1) n}: {@code d = S (1 - n/z)} with {@code S = 1 - 1e-6} (the sky clear 1.0 lies beyond it). The
     * exact reversed projection gives {@code n/z}, so the boundary conversions that hand depth to code using the GAME's
     * matrices (No-RT invViewProj, temporal reprojection, mods reading depth back) are {@code S (1 - r)} and {@code 1 - s/S},
     * with the far values mapped to each other. GLSL twin: VULKROW_STD_SCALE in depth_convention.glsl.
     */
    public static final float GAME_STD_SCALE = -(1e-6f - 1.0f);

    /** reversed (exact n/z) to the game's standard depth; 0 and NaN (far) to the standard clear 1 */
    public static float toGameStandard(float reversed) {
        if (!(reversed > 0f)) return 1f;
        return GAME_STD_SCALE * (1f - Math.min(1f, reversed));
    }

    /** the game's standard depth to reversed (exact n/z); 1 and beyond, NaN (far) to 0 */
    public static float fromGameStandard(float standard) {
        if (!(standard < 1f)) return 0f;
        return Math.max(0f, 1f - Math.max(0f, standard) / GAME_STD_SCALE);
    }

    /** reversed (or standard) depth to the other convention, clamped to [0, 1]; keeps NaN (use toStandard / toReversed at a boundary) */
    public static float flip(float d) {
        if (Float.isNaN(d)) return Float.NaN;
        return 1f - Math.min(1f, Math.max(0f, d));
    }

    /** reversed to standard at a boundary: NaN to far (1) */
    public static float toStandard(float reversed) {
        return Float.isNaN(reversed) ? 1f : flip(reversed);
    }

    /** standard to reversed at a boundary: NaN to far (0) */
    public static float toReversed(float standard) {
        return Float.isNaN(standard) ? 0f : flip(standard);
    }

    /** view distance (along the view axis) of a depth value; +infinity at the far value, NaN in is far */
    public static float viewDistance(float d, boolean reversed, float near) {
        if (Float.isNaN(d)) return Float.POSITIVE_INFINITY;
        float r = reversed ? d : 1f - d; // n/z
        if (r <= 0f) return Float.POSITIVE_INFINITY;
        return near / r;
    }

    /** depth of a view distance; z <= near maps to the near value, +infinity / NaN to the far value */
    public static float depthOf(float z, boolean reversed, float near) {
        if (Float.isNaN(z) || z == Float.POSITIVE_INFINITY) return reversed ? 0f : 1f;
        float r = z <= near ? 1f : near / z;
        return reversed ? r : 1f - r;
    }

    /**
     * The smallest view-distance difference a D32F buffer resolves at distance {@code z}: the distance of the next
     * representable depth value toward the far plane, minus {@code z}. {@code epilogue}: the value is first computed in
     * standard Z and then flipped ({@code w - z} in the vertex stage, what translated foreign shaders get), so it carries the
     * standard rounding.
     */
    public static double resolvableStep(double z, boolean reversed, boolean epilogue, float near) {
        float d = depthOf((float) z, reversed && !epilogue, near);
        if (reversed && epilogue) {
            // standard value rounded, then w - z: the reversed value inherits the standard grid
            float std = 1f - near / (float) z;
            float next = Math.nextUp(std);
            return near / (1.0 - next) - near / (1.0 - std);
        }
        if (reversed) {
            float next = Math.nextDown(d);
            return near / (double) next - near / (double) d;
        }
        float next = Math.nextUp(d);
        return near / (1.0 - next) - near / (1.0 - d);
    }

    /**
     * Reversed infinite projection from a standard zero-to-one perspective {@code m} (column-major float[16], JOML / GL order:
     * m[col * 4 + row]). The near plane is recovered as {@code -m32 * m23 / m22}: exact for JOML's infinite form (m22 = e - 1,
     * m32 = (e - 1) n, m23 = -1) and still exact when the game multiplies view-bob / hurt rotations into the projection (the
     * rotation scales m22 and m23 alike); the depth row becomes {@code (0, 0, 0, n)}, which an affine view-side factor leaves
     * unchanged, so {@code d = n/w} with no cancellation (m32 / m22 was 0.4 % off under a 5 degree bob). Orthographic matrices (m23 == 0) are returned unchanged: GUI, shadow maps and packs keep standard Z.
     */
    public static float[] reversedInfinite(float[] m, float[] dest) {
        System.arraycopy(m, 0, dest, 0, 16);
        if (m[11] == 0f) return dest; // m23: orthographic
        if (m[10] == 0f) return dest; // already reversed (review: idempotent)
        float near = -m[14] * m[11] / m[10];
        if (!(near > 0f) || Float.isInfinite(near)) return dest; // not a pure zero-to-one perspective (an MVP product)
        dest[2] = 0f;   // m02
        dest[6] = 0f;   // m12
        dest[10] = 0f;  // m22
        dest[14] = near; // m32
        return dest;
    }

    /** near plane of a standard perspective (m32 / m22), NaN for an orthographic one */
    public static float nearOf(float[] m) {
        return m[11] == 0f ? Float.NaN : -m[14] * m[11] / m[10];
    }

    // ---- the Blaze3D state table (GL enums in, GL enums out) ----
    public static final int GL_NEVER = 0x200, GL_LESS = 0x201, GL_EQUAL = 0x202, GL_LEQUAL = 0x203, GL_GREATER = 0x204, GL_NOTEQUAL = 0x205,
            GL_GEQUAL = 0x206, GL_ALWAYS = 0x207;

    /** a GL depth func as it must run on a reversed buffer: order comparisons mirrored, the others unchanged */
    public static int mirrorFunc(int glFunc) {
        return switch (glFunc) {
            case GL_LESS -> GL_GREATER;
            case GL_LEQUAL -> GL_GEQUAL;
            case GL_GREATER -> GL_LESS;
            case GL_GEQUAL -> GL_LEQUAL;
            default -> glFunc;
        };
    }

    /** a VkCompareOp as it must run on a reversed buffer (LESS 1 / LEQUAL 3 <-> GREATER 4 / GEQUAL 6), the others unchanged */
    public static int mirrorVkCompare(int op) {
        return switch (op) {
            case 1 -> 4;
            case 3 -> 6;
            case 4 -> 1;
            case 6 -> 3;
            default -> op;
        };
    }

    /** depth bias (constant or slope) on a reversed buffer: "toward the camera" changes sign */
    public static float mirrorBias(float bias) {
        return bias == 0f ? 0f : -bias;
    }

    /** a depth clear value (game semantics, standard) as written into a reversed buffer */
    public static float mirrorClear(float standardClear) {
        return toReversed(standardClear);
    }
}
