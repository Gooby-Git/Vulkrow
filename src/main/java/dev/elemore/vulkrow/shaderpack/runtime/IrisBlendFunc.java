package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.List;
import java.util.Map;

/**
 * Iris's {@code blendFunc} uniform (ivec4: srcRgb, dstRgb, srcAlpha, dstAlpha as GL enums, all 0 while blending is off;
 * CommonUniforms.addDynamicUniforms reads GlStateManager's BLEND state at the draw). Behaviour matched without copying
 * code: what that GL state is per Vulkrow draw kind:
 * <ul>
 *   <li>a program-level {@code blend.<program>} directive (BlendModeOverride.apply: enable + blendFuncSeparate, or
 *   disableBlend for {@code off}) wins for every kind; per-buffer directives use glBlendFuncSeparatei, which GlStateManager
 *   does not track;</li>
 *   <li>composite / deferred / final and the other full-screen passes: blending disabled (CompositeRenderer /
 *   FinalPassRenderer call disableBlend) -> 0;</li>
 *   <li>terrain: solid layers unblended (0), the translucent layer with vanilla's translucent transparency
 *   (SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA);</li>
 *   <li>a substituted vanilla draw: the draw's own blend state.</li>
 * </ul>
 */
public final class IrisBlendFunc {
    private IrisBlendFunc() {}

    static final double[] OFF = {0, 0, 0, 0}, TRANSLUCENT = {770, 771, 1, 771};

    /** {@link #override(PassGraph.Pass)}'s memo on the pass (immutable, so one field read publishes it whole) */
    private record Memo(Object blend, double[] value) {}

    /**
     * {@link #override(Object)} of the pass's blend, computed once per pass (and again only when {@code p.blend} is replaced):
     * a factor list would otherwise build a new double[4] every frame (packPerfTest zero-allocation contract). The returned
     * array is shared: callers read it, never write it (as OFF / TRANSLUCENT).
     */
    public static double[] override(dev.elemore.vulkrow.shaderpack.graph.PassGraph.Pass p) {
        Object blend = p.blend;
        if (p.blendMemo instanceof Memo m && m.blend == blend)
            return m.value;
        double[] v = override(blend);
        p.blendMemo = new Memo(blend, v);
        return v;
    }

    /** GL enum of a directive factor name (Iris BlendModeFunction), -1 = unknown */
    static int gl(Object name) {
        return switch (String.valueOf(name).trim().toUpperCase(java.util.Locale.ROOT)) {
            case "ZERO" -> 0;
            case "ONE" -> 1;
            case "SRC_COLOR" -> 0x0300;
            case "ONE_MINUS_SRC_COLOR" -> 0x0301;
            case "SRC_ALPHA" -> 0x0302;
            case "ONE_MINUS_SRC_ALPHA" -> 0x0303;
            case "DST_ALPHA" -> 0x0304;
            case "ONE_MINUS_DST_ALPHA" -> 0x0305;
            case "DST_COLOR" -> 0x0306;
            case "ONE_MINUS_DST_COLOR" -> 0x0307;
            case "SRC_ALPHA_SATURATE" -> 0x0308;
            default -> -1;
        };
    }

    /** GL enum of a VkBlendFactor (what PipelineState.BlendInfo holds) */
    public static int glOfVk(int vk) {
        return switch (vk) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 0x0300;
            case 3 -> 0x0301;
            case 4 -> 0x0306;
            case 5 -> 0x0307;
            case 6 -> 0x0302;
            case 7 -> 0x0303;
            case 8 -> 0x0304;
            case 9 -> 0x0305;
            case 10 -> 0x8001;
            case 11 -> 0x8002;
            case 12 -> 0x8003;
            case 13 -> 0x8004;
            case 14 -> 0x0308;
            default -> 0;
        };
    }

    /**
     * The program-level override of a pass's resolved blend (PassGraph.Pass.blend: "vanilla" | "off" | [4 factors] |
     * {buffer: value} when per-buffer entries exist, whose common non-buffer value is the program's): {@link #OFF} for
     * off, the four GL enums for a factor list, null = no program-level override.
     */
    static double[] override(Object blend) {
        Object b = blend;
        if (b instanceof Map<?, ?> m) { // per-buffer entries present: the program-level value is the one they all share
            Object first = null;
            for (Object v : m.values()) {
                if (first == null)
                    first = v;
                else if (!first.equals(v))
                    return null;
            }
            b = first;
        }
        if (b instanceof Boolean f && !f || "off".equals(b) || "false".equals(b))
            return OFF;
        if (b instanceof List<?> l && l.size() == 4) {
            double[] r = new double[4];
            for (int i = 0; i < 4; i++) {
                int g = gl(l.get(i));
                if (g < 0)
                    return null;
                r[i] = g;
            }
            return r;
        }
        return null;
    }

    /** a full-screen pass (composite, deferred, final, prepare, begin, shadowcomp) */
    public static double[] fullscreen(Object passBlend) {
        double[] o = override(passBlend);
        return o != null ? o : OFF;
    }

    /** a terrain geometry pass; {@code translucent} = the translucent layer (gbuffers_water) */
    public static double[] terrain(Object passBlend, boolean translucent) {
        return terrainOf(override(passBlend), translucent);
    }

    /** {@link #terrain(Object, boolean)} through the pass's memo (no per-frame allocation) */
    public static double[] terrain(dev.elemore.vulkrow.shaderpack.graph.PassGraph.Pass p, boolean translucent) {
        return terrainOf(override(p), translucent);
    }

    private static double[] terrainOf(double[] o, boolean translucent) {
        return o != null ? o : translucent ? TRANSLUCENT : OFF;
    }

    /** a substituted vanilla draw with its own blend state (VkBlendFactors), into {@code out} (returned) */
    public static double[] draw(Object passBlend, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, double[] out) {
        return drawOf(override(passBlend), blend, srcRgb, dstRgb, srcA, dstA, out);
    }

    /** {@link #draw(Object, boolean, int, int, int, int, double[])} through the pass's memo (no per-draw allocation) */
    public static double[] draw(dev.elemore.vulkrow.shaderpack.graph.PassGraph.Pass p, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, double[] out) {
        return drawOf(override(p), blend, srcRgb, dstRgb, srcA, dstA, out);
    }

    private static double[] drawOf(double[] o, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, double[] out) {
        if (o != null) {
            System.arraycopy(o, 0, out, 0, 4);
        } else if (!blend) {
            out[0] = out[1] = out[2] = out[3] = 0;
        } else {
            out[0] = glOfVk(srcRgb);
            out[1] = glOfVk(dstRgb);
            out[2] = glOfVk(srcA);
            out[3] = glOfVk(dstA);
        }
        return out;
    }
}
