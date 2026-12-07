package dev.elemore.vulkrow.texture;

/**
 * Block-atlas mip maths, pure Java with no Minecraft types so it can be unit-tested
 * (mipFilterTest). Called by {@code net.vulkanmod.mixin.texture.mip.MipmapGeneratorM}.
 * <p>
 * Texels are packed ints in NativeImage memory order: alpha in bits 24..31, the three colour channels in bits 0..23
 * (R low on little-endian). The colour maths treats the three channels alike, so the order of R/G/B does not matter.
 * <p>
 * Two modes, picked by {@code -Dvulkrow.mip.filter=legacy|ref} (default {@code ref}):
 * <ul>
 *   <li>{@link Mode#REF}: the behaviour of the Iris reference setup, written clean-room from a behaviour description (no
 *       reference code was read), the IEC 61966-2-1 sRGB curve and the public-domain stb_image_resize
 *       float to sRGB8 table. (1) every texel with alpha exactly 0 gets the alpha-weighted linear-light mean colour of the
 *       sprite, alpha stays 0; (2) each mip texel is a pairwise reduction of its 2x2 parents (top pair, bottom pair, then the
 *       two results), quantised to 8-bit sRGB after every step; (3) {@link #combine} rules for two texels.</li>
 *   <li>{@link Mode#LEGACY}: VulkanMod's filter kept for in-game A/B: texels with alpha below 50 get the plain integer sRGB
 *       mean of the non-transparent texels (alpha kept), and each mip texel is a 4-way gamma-2.2 power mean of every channel
 *       including alpha, truncated to an integer.</li>
 * </ul>
 */
public final class MipFilter {
    private MipFilter() {
    }

    public enum Mode {
        LEGACY, REF;

        static Mode parse(String s) {
            return "legacy".equalsIgnoreCase(s == null ? "" : s.trim()) ? LEGACY : REF;
        }
    }

    /** {@code -Dvulkrow.mip.filter=legacy|ref}; anything else (or unset) is {@code ref}. */
    public static final Mode MODE = Mode.parse(System.getProperty("vulkrow.mip.filter"));

    // ------------------------------------------------------------------------------------------------ sRGB transfer

    /** sRGB8 to linear, the exact IEC 61966-2-1 decode per 8-bit value (evaluated in double, stored as float). */
    private static final float[] SRGB_TO_LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    public static float decode(int srgb8) {
        return SRGB_TO_LINEAR[srgb8 & 0xFF];
    }

    /*
     * Linear float to sRGB8, the table + linear-interpolation method of stb_image_resize (v0.90, public domain;
     * table by Fabian Giesen, https://gist.github.com/rygorous/2203834, public domain). The input is clamped to
     * [2^-13, 1 - 1 ulp] (NaN -> 2^-13); the result is the correctly rounded sRGB8 value within the table's precision.
     */
    private static final int[] FP32_TO_SRGB8_TAB4 = {
        0x0073000d, 0x007a000d, 0x0080000d, 0x0087000d, 0x008d000d, 0x0094000d, 0x009a000d, 0x00a1000d,
        0x00a7001a, 0x00b4001a, 0x00c1001a, 0x00ce001a, 0x00da001a, 0x00e7001a, 0x00f4001a, 0x0101001a,
        0x010e0033, 0x01280033, 0x01410033, 0x015b0033, 0x01750033, 0x018f0033, 0x01a80033, 0x01c20033,
        0x01dc0067, 0x020f0067, 0x02430067, 0x02760067, 0x02aa0067, 0x02dd0067, 0x03110067, 0x03440067,
        0x037800ce, 0x03df00ce, 0x044600ce, 0x04ad00ce, 0x051400ce, 0x057b00c5, 0x05dd00bc, 0x063b00b5,
        0x06970158, 0x07420142, 0x07e30130, 0x087b0120, 0x090b0112, 0x09940106, 0x0a1700fc, 0x0a9500f2,
        0x0b0f01cb, 0x0bf401ae, 0x0ccb0195, 0x0d950180, 0x0e56016e, 0x0f0d015e, 0x0fbc0150, 0x10630143,
        0x11070264, 0x1238023e, 0x1357021d, 0x14660201, 0x156601e9, 0x165a01d3, 0x174401c0, 0x182401af,
        0x18fe0331, 0x1a9602fe, 0x1c1502d2, 0x1d7e02ad, 0x1ed4028d, 0x201a0270, 0x21520256, 0x227d0240,
        0x239f0443, 0x25c003fe, 0x27bf03c4, 0x29a10392, 0x2b6a0367, 0x2d1d0341, 0x2ebe031f, 0x304d0300,
        0x31d105b0, 0x34a80555, 0x37520507, 0x39d504c5, 0x3c37048b, 0x3e7c0458, 0x40a8042a, 0x42bd0401,
        0x44c20798, 0x488e071e, 0x4c1c06b6, 0x4f76065d, 0x52a50610, 0x55ac05cc, 0x5892058f, 0x5b590559,
        0x5e0c0a23, 0x631c0980, 0x67db08f6, 0x6c55087f, 0x70940818, 0x74a007bd, 0x787d076c, 0x7c330723,
    };
    private static final int MINVAL_BITS = (127 - 13) << 23;
    private static final float MINVAL = Float.intBitsToFloat(MINVAL_BITS);
    private static final float ALMOST_ONE = Float.intBitsToFloat(0x3f7fffff);

    public static int encode(float linear) {
        float in = linear;
        if (!(in > MINVAL)) in = MINVAL;
        if (in > ALMOST_ONE) in = ALMOST_ONE;
        int u = Float.floatToRawIntBits(in);
        int tab = FP32_TO_SRGB8_TAB4[(u - MINVAL_BITS) >>> 20];
        int bias = (tab >>> 16) << 9;
        int scale = tab & 0xffff;
        int t = (u >>> 12) & 0xff;
        return (bias + scale * t) >>> 16;
    }

    // ------------------------------------------------------------------------------------------------ REF rules

    private static int a(int p) {
        return p >>> 24;
    }

    /** Linear-light mean of two same-alpha texels (digest 3, first bullet). */
    private static int meanRgb(int p, int q) {
        int out = 0;
        for (int s = 0; s < 24; s += 8) {
            out |= encode((decode(p >> s) + decode(q >> s)) * 0.5f) << s;
        }
        return out;
    }

    /** Linear-light mean weighted by each texel's share of the alpha sum (digest 3, last bullet). */
    private static int weightedRgb(int p, int ap, int q, int aq) {
        float sum = ap + aq;
        float wp = ap / sum, wq = aq / sum;
        int out = 0;
        for (int s = 0; s < 24; s += 8) {
            out |= encode(decode(p >> s) * wp + decode(q >> s) * wq) << s;
        }
        return out;
    }

    /**
     * Shift applied to the alpha of the opaque side when the other side is fully transparent. The digest states "divided by 4
     * (integer shift by 2; NOT by 2)" for a single pair combine; kept as a named constant so an in-game measurement can flip it.
     */
    static final int ONE_SIDED_ALPHA_SHIFT = 2;

    /** Combine two texels into one 8-bit sRGB texel (digest rule 3). */
    public static int combine(int p, int q) {
        int ap = a(p), aq = a(q);
        if (ap == aq) return meanRgb(p, q) | (ap << 24);
        if (ap == 0) return (q & 0xFFFFFF) | ((aq >> ONE_SIDED_ALPHA_SHIFT) << 24);
        if (aq == 0) return (p & 0xFFFFFF) | ((ap >> ONE_SIDED_ALPHA_SHIFT) << 24);
        return weightedRgb(p, ap, q, aq) | (((ap + aq) >> 1) << 24);
    }

    /** One mip texel from its 2x2 parents: (x0,y0)+(x1,y0), (x0,y1)+(x1,y1), then the two results (digest rule 2). */
    public static int reduceRef(int p00, int p10, int p01, int p11) {
        return combine(combine(p00, p10), combine(p01, p11));
    }

    /**
     * Digest rule 1: every texel with alpha exactly 0 gets the alpha-weighted linear-light mean colour of the sprite (alpha
     * stays 0). A sprite without any non-zero alpha is left alone. Returns true when {@code px} was changed.
     */
    public static boolean fillRef(int[] px) {
        float s0 = 0, s1 = 0, s2 = 0;
        long aSum = 0;
        boolean anyZero = false;
        for (int p : px) {
            int al = a(p);
            if (al == 0) {
                anyZero = true;
                continue;
            }
            s0 += decode(p) * al;
            s1 += decode(p >> 8) * al;
            s2 += decode(p >> 16) * al;
            aSum += al;
        }
        if (aSum == 0 || !anyZero) return false;
        float sum = aSum;
        int fill = encode(s0 / sum) | encode(s1 / sum) << 8 | encode(s2 / sum) << 16;
        for (int i = 0; i < px.length; i++) {
            if (a(px[i]) == 0) px[i] = fill;
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------ LEGACY (VulkanMod)

    static final int LEGACY_ALPHA_CUTOFF = 50;

    /** vanilla MipmapGenerator's POW22 table, bit for bit */
    private static final float[] POW22 = new float[256];

    static {
        for (int i = 0; i < 256; i++) POW22[i] = (float) Math.pow((double) ((float) i / 255.0F), 2.2);
    }

    private static int legacyGamma(int i, int j, int k, int l, int m) {
        float f = POW22[(i >> m) & 0xFF];
        float g = POW22[(j >> m) & 0xFF];
        float h = POW22[(k >> m) & 0xFF];
        float n = POW22[(l >> m) & 0xFF];
        float o = (float) Math.pow((double) (f + g + h + n) * 0.25, 0.45454545454545453);
        return (int) ((double) o * 255.0);
    }

    public static int reduceLegacy(int p0, int p1, int p2, int p3) {
        return legacyGamma(p0, p1, p2, p3, 24) << 24 | legacyGamma(p0, p1, p2, p3, 16) << 16
                | legacyGamma(p0, p1, p2, p3, 8) << 8 | legacyGamma(p0, p1, p2, p3, 0);
    }

    /** VulkanMod's transparent fill: only when some texel has alpha 0; texels with alpha below 50 take the integer mean. */
    public static boolean fillLegacy(int[] px) {
        boolean anyZero = false;
        for (int p : px) {
            if (a(p) == 0) {
                anyZero = true;
                break;
            }
        }
        if (!anyZero) return false;
        int sumR = 0, sumG = 0, sumB = 0, count = 0;
        for (int p : px) {
            if (a(p) > 0) {
                sumR += p & 0xFF;
                sumG += (p >> 8) & 0xFF;
                sumB += (p >> 16) & 0xFF;
                count++;
            }
        }
        int avg = count == 0 ? 0 : ((sumR / count) & 0xFF) | ((sumG / count) & 0xFF) << 8 | ((sumB / count) & 0xFF) << 16;
        for (int i = 0; i < px.length; i++) {
            if (a(px[i]) < LEGACY_ALPHA_CUTOFF) px[i] = avg | (px[i] & 0xFF000000);
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------ entry points

    /** Fill step for the base level of a sprite; returns true when {@code px} changed. */
    public static boolean fill(int[] px, Mode mode) {
        return mode == Mode.LEGACY ? fillLegacy(px) : fillRef(px);
    }

    /** The next mip level of a {@code w x h} image (row stride {@code w}); result is {@code (w>>1) x (h>>1)}. */
    public static int[] downsample(int[] src, int w, int h, Mode mode) {
        int dw = w >> 1, dh = h >> 1;
        int[] dst = new int[dw * dh];
        boolean ref = mode != Mode.LEGACY;
        for (int y = 0; y < dh; y++) {
            int r0 = (2 * y) * w, r1 = r0 + w;
            for (int x = 0; x < dw; x++) {
                int x0 = 2 * x;
                int p00 = src[r0 + x0], p10 = src[r0 + x0 + 1], p01 = src[r1 + x0], p11 = src[r1 + x0 + 1];
                dst[x + y * dw] = ref ? reduceRef(p00, p10, p01, p11) : reduceLegacy(p00, p10, p01, p11);
            }
        }
        return dst;
    }
}
