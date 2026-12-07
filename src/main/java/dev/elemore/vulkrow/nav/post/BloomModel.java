package dev.elemore.vulkrow.nav.post;

/**
 * the No-RT bloom's maths in one pure place. The shaders repeat these functions; the
 * harness (navBloomReplay) checks the GPU against them. Minecraft-free.
 * <ul>
 *   <li>Threshold: soft knee of half-width K = clamp(min(T, |T - 1|), 0, 0.5) round T, on the max channel of the energy. Energy
 *       {@code <= 1} (anything a display-referred lit surface can show) passes exactly 0 whenever T >= 1. T may go
 *       down to 0 (everything passes); K is continuous in T and 0 at T = 0 and T = 1, so above(0) stays 0 and nothing jumps.</li>
 *   <li> whole-picture glow (Navidson-style soft glow): of each texel's energy above T, the part already IN the picture
 *       (A(lin scene)) is MOVED, not added: the source takes g x A(lin) plus whatever lies beyond the picture (emissive gain,
 *       sky lobes: max(0, A(E) - A(lin))), and the composite takes s g A(lin) back out at the pixel (H' = H + s (b - g A(lin))).
 *       The glow then keeps the picture's energy (sum H' = sum H while s g <= 1): it neither brightens the picture nor moves the
 *       exposure meter. g = 0 or T >= 1 is the old additive halo exactly. Exact with the plain first downsample; the Karis
 *       first step (default) weighs bright texels down, so at hard edges a little of the taken light is not returned
 *       (slightly darker, never brighter). Light drawn after the WORLD_END source copy (hand, late translucents) is also
 *       taken back without having entered the source (small, local, clamped at 0).</li>
 *   <li>Pyramid: level 0 = the half-res source, level k = ceil(level k-1 / 2), down kernel [1,3,3,1]/8 per axis, up kernel the
 *       exact 2x tent-bilinear ([1,5,7,3]/16 even, [3,7,5,1]/16 odd). Each kernel spreads a texel's weight over exactly its
 *       area at the other size, so every level holds the source's energy (sum of texels x texel area).</li>
 *   <li>Levels combined with weights w_k ~ a^k, a = 0.5 + radius, sum 1: the bloom image holds the source's energy.</li>
 *   <li>Composite in linear light: 1 - (1 - L) exp(-s b), the display shoulder T(x) = 1 - exp(-x) inverted, the energy
 *       added, T applied again (b = 0: identity; never above 1).</li>
 * </ul>
 */
public final class BloomModel {
    private BloomModel() {}

    /** the No-RT defaults (options noRtBloomThreshold x 100 and noRtGlow %): the Navidson-style whole-picture glow */
    public static final int THRESHOLD_DEFAULT_PCT = 35, GLOW_DEFAULT_PCT = 30;
    /** the threshold every vulkrow.json saved before the glow held as its default (migrated once, VulkrowOptions) */
    public static final int THRESHOLD_OLD_DEFAULT_PCT = 150;

    /** most down levels below the source (level 6 = 1/128 of render res) */
    public static final int MAX_LEVELS = 6;
    /** a level is only made while both sides stay at least this big */
    public static final int MIN_SIDE = 2;
    /** energy cap per texel: one firefly cannot flood the pyramid */
    public static final float E_MAX = 64f;

    /** soft-knee half width for threshold {@code t} */
    public static float knee(float t) {
        return Math.max(0f, Math.min(0.5f, Math.min(t, Math.abs(t - 1f))));
    }

    /** the option's threshold x 100 as T (0 .. 4) */
    public static float thresholdOf(int pct) {
        return Math.max(0, Math.min(400, pct)) / 100f;
    }

    /** the option's glow amount in % as the moved share g (0 .. 1) */
    public static float glowOf(int pct) {
        return Math.max(0, Math.min(100, pct)) / 100f;
    }

    /** the thresholded rgb A(c) of a linear colour (NaN / negative -> 0), a fresh array */
    public static float[] aboveRgb(float[] c, float t) {
        float[] e = c.clone();
        threshold(e, t);
        return e;
    }

    /**
     * twin of bloom_source.frag's per-texel source: {@code e} = the scene-referred energy (emissive / sky / lin),
     * {@code lin} = the linear scene colour clamped to [0, 1], g = the glow share. Writes max(0, A(e) - A(lin)) + g A(lin) into e.
     */
    public static void glowSource(float[] e, float[] lin, float t, float g) {
        float[] a = aboveRgb(e, t), p = aboveRgb(lin, t);
        for (int c = 0; c < 3; c++) e[c] = Math.max(0f, a[c] - p[c]) + g * p[c];
    }

    /** twin of post_grade.comp OUT_HDR: H' = max(0, H + s (b - g A(lin))), {@code ap} = A(lin) of this channel */
    public static float compositeH(float h, float b, float ap, float s, float g) {
        return Math.max(0f, h + s * (Math.max(0f, b) - g * ap));
    }

    /** the part of energy {@code m} (max channel) above threshold {@code t}, soft knee; the source multiplies E by this / m */
    public static float above(float m, float t) {
        float k = knee(t);
        if (k <= 0f) return Math.max(0f, m - t);
        if (m <= t - k) return 0f;
        if (m < t + k) {
            float d = m - t + k;
            return d * d / (4f * k);
        }
        return m - t;
    }

    /** thresholded energy of one texel (rgb in place); NaN / Inf -> 0, capped at {@link #E_MAX} */
    public static void threshold(float[] e, float t) {
        for (int i = 0; i < 3; i++) {
            float v = e[i];
            e[i] = !Float.isFinite(v) || v < 0f ? 0f : Math.min(v, E_MAX);
        }
        float m = Math.max(e[0], Math.max(e[1], e[2]));
        float f = m > 0f ? above(m, t) / m : 0f;
        for (int i = 0; i < 3; i++) e[i] *= f;
    }

    /** what the pyramid's first steps do to the imported source: NaN / Inf / negative -> 0, capped at {@link #E_MAX} */
    public static float[][][] sanitize(float[][][] src) {
        float[][][] o = new float[3][src[0].length][src[0][0].length];
        for (int c = 0; c < 3; c++)
            for (int y = 0; y < o[0].length; y++)
                for (int x = 0; x < o[0][0].length; x++) {
                    float v = src[c][y][x];
                    o[c][y][x] = Float.isNaN(v) || Float.isInfinite(v) || v < 0f ? 0f : Math.min(v, E_MAX);
                }
        return o;
    }

    /** sizes of levels 0..n (level 0 = the source) */
    public static int[][] levels(int sw, int sh) {
        int n = 0, w = sw, h = sh;
        int[][] tmp = new int[MAX_LEVELS + 1][];
        tmp[0] = new int[]{sw, sh};
        while (n < MAX_LEVELS) {
            int nw = (w + 1) / 2, nh = (h + 1) / 2;
            if (nw < MIN_SIDE || nh < MIN_SIDE) break;
            tmp[++n] = new int[]{nw, nh};
            w = nw;
            h = nh;
        }
        return java.util.Arrays.copyOf(tmp, n + 1);
    }

    /** level weights w_0..w_n (sum 1): {@code radius} 0 = tight core, 0.5 = flat, 1 = wide halo */
    public static float[] weights(float radius, int levels) {
        float a = 0.5f + Math.max(0f, Math.min(1f, radius));
        float[] w = new float[levels];
        float s = 0f, p = 1f;
        for (int k = 0; k < levels; k++) {
            w[k] = p;
            s += p;
            p *= a;
        }
        for (int k = 0; k < levels; k++) w[k] /= s;
        return w;
    }

    static final float[] DOWN = {1 / 8f, 3 / 8f, 3 / 8f, 1 / 8f};
    static final float[] UP_EVEN = {1 / 16f, 5 / 16f, 7 / 16f, 3 / 16f}, UP_ODD = {3 / 16f, 7 / 16f, 5 / 16f, 1 / 16f};

    /**
     * CPU twin of bloom_down.comp: rgb planes [3][h][w] -> (dw, dh). The source is read as if padded with zeros to 2 x the
     * new size (an odd side gets one empty texel) and mirrored about that padded edge: every source texel then gives exactly
     * its area to the new level (energy kept, odd sides included).
     */
    public static float[][][] down(float[][][] src, int dw, int dh) {
        int sh = src[0].length, sw = src[0][0].length;
        float[][][] o = new float[3][dh][dw];
        for (int y = 0; y < dh; y++)
            for (int x = 0; x < dw; x++)
                for (int j = 0; j < 4; j++) {
                    int sy = mirror(2 * y - 1 + j, 2 * dh);
                    if (sy >= sh) continue;
                    for (int i = 0; i < 4; i++) {
                        int sx = mirror(2 * x - 1 + i, 2 * dw);
                        if (sx >= sw) continue;
                        float wgt = DOWN[i] * DOWN[j];
                        for (int c = 0; c < 3; c++) o[c][y][x] += wgt * src[c][sy][sx];
                    }
                }
        return o;
    }

    /**
     * CPU twin of bloom_up.comp: w D + cs up(C) at D's size. C is read with mirror addressing (its edges line up with the
     * padded fine size 2 x C); on an odd fine side the padded texel past the edge does not exist, so the last texel also
     * gathers its share (energy kept).
     */
    /**
     * the first down step with Karis weighting (bloom_down.comp KARIS): each of the 16 B-spline taps weighs
     * k_i k_j / (1 + luma), renormalised over the taps that fall inside the source. A flat field is unchanged; a lone
     * bright texel (firefly) loses most of its energy.
     */
    public static float[][][] downKaris(float[][][] src, int dw, int dh) {
        int sh = src[0].length, sw = src[0][0].length;
        float[][][] o = new float[3][dh][dw];
        for (int y = 0; y < dh; y++)
            for (int x = 0; x < dw; x++) {
                float wk = 0;
                float[] acc = new float[3];
                for (int j = 0; j < 4; j++) {
                    int sy = mirror(2 * y - 1 + j, 2 * dh);
                    for (int i = 0; i < 4; i++) {
                        int sx = mirror(2 * x - 1 + i, 2 * dw);
                        float k = DOWN[i] * DOWN[j];
                        if (sy >= sh || sx >= sw) continue;
                        float w = k * ToneModel.karis(src[0][sy][sx], src[1][sy][sx], src[2][sy][sx]);
                        wk += w;
                        for (int c = 0; c < 3; c++) acc[c] += w * src[c][sy][sx];
                    }
                }
                // renormalise to the plain filter's in-source weight (zero padding outside stays zero)
                float inside = 0;
                for (int j = 0; j < 4; j++) {
                    int sy = mirror(2 * y - 1 + j, 2 * dh);
                    for (int i = 0; i < 4; i++) {
                        int sx = mirror(2 * x - 1 + i, 2 * dw);
                        if (sy < sh && sx < sw) inside += DOWN[i] * DOWN[j];
                    }
                }
                for (int c = 0; c < 3; c++) o[c][y][x] = wk > 0 ? acc[c] / wk * inside : 0f;
            }
        return o;
    }

    public static float[][][] up(float[][][] d, float w, float[][][] coarse, float cs) {
        int h = d[0].length, wd = d[0][0].length;
        float[][][] o = new float[3][h][wd];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < wd; x++) {
                for (int c = 0; c < 3; c++) o[c][y][x] = w * d[c][y][x];
                if (coarse == null) continue;
                int ey = y == h - 1 && (h & 1) == 1 ? 1 : 0, ex = x == wd - 1 && (wd & 1) == 1 ? 1 : 0;
                for (int oy = 0; oy <= ey; oy++)
                    for (int ox = 0; ox <= ex; ox++) gather(o, x, y, x + ox, y + oy, coarse, cs);
            }
        return o;
    }

    private static void gather(float[][][] o, int x, int y, int fx, int fy, float[][][] coarse, float cs) {
        int ch = coarse[0].length, cw = coarse[0][0].length;
        float[] kx = (fx & 1) == 0 ? UP_EVEN : UP_ODD, ky = (fy & 1) == 0 ? UP_EVEN : UP_ODD;
        int bx = (fx >> 1) - ((fx & 1) == 0 ? 2 : 1), by = (fy >> 1) - ((fy & 1) == 0 ? 2 : 1);
        for (int j = 0; j < 4; j++) {
            int cy = mirror(by + j, ch);
            for (int i = 0; i < 4; i++) {
                int cx = mirror(bx + i, cw);
                float wgt = cs * kx[i] * ky[j];
                for (int c = 0; c < 3; c++) o[c][y][x] += wgt * coarse[c][cy][cx];
            }
        }
    }

    /** the whole pyramid on the CPU: the bloom image (level 0 size) for a source and level weights */
    public static float[][][] bloom(float[][][] source, float[] w) {
        return bloom(source, w, false);
    }

    /** {@code karis} = the first down step Karis-weighted ({@link #downKaris}) */
    public static float[][][] bloom(float[][][] source, float[] w, boolean karis) {
        int[][] lv = levels(source[0][0].length, source[0].length);
        int n = lv.length - 1;
        float[][][][] d = new float[n + 1][][][];
        d[0] = source;
        for (int k = 1; k <= n; k++) d[k] = k == 1 && karis ? downKaris(d[0], lv[1][0], lv[1][1]) : down(d[k - 1], lv[k][0], lv[k][1]);
        if (n == 0) return up(d[0], w[0], null, 0f);
        float[][][] u = up(d[n - 1], w[n - 1], d[n], w[n]);
        for (int k = n - 2; k >= 0; k--) u = up(d[k], w[k], u, 1f);
        return u;
    }

    /** CPU twin of the composite on one display channel value {@code c} (0..1): bloom {@code b}, strength {@code s} */
    public static float composite(float c, float b, float s) {
        return composite(c, b, s, 0f, 0f);
    }

    /** the classic composite with the glow share taken back out: 1 - (1 - L) exp(-s (b - g ap)), clamped to [0, 1] */
    public static float composite(float c, float b, float s, float ap, float g) {
        if (s <= 0f) return c;
        double l = Math.pow(c, 2.2);
        l = 1.0 - (1.0 - l) * Math.exp(-s * (Math.max(0f, b) - g * ap));
        return (float) Math.pow(Math.max(0.0, Math.min(1.0, l)), 1 / 2.2);
    }

    /**
     * Half-sample mirror addressing (texel -1 = texel 0, -2 = 1, n = n-1): the image continues as its mirror image across each
     * edge, so a kernel's weight that would fall outside folds back inside and the pyramid keeps the energy at the borders too
     * (mirror addressing loses it: a 4x4 level lost 6 % per texel next to the edge). Clamped after for sizes below the reach.
     */
    static int mirror(int v, int n) {
        if (v < 0) v = -1 - v;
        else if (v >= n) v = 2 * n - 1 - v;
        return v < 0 ? 0 : v >= n ? n - 1 : v;
    }
}
