package dev.elemore.vulkrow.nav.light;

/**
 * the No-RT terrain lighting computed from the G-buffer albedo with Vulkrow's own model,
 * Minecraft-free. This class is the CPU twin of the lit path of {@code deferred/light_apply.frag}
 * ({@code litTerrain} / {@code litRatio}); LightReplay compares the two.
 * <p>
 * Everything is per colour channel, in LINEAR light (display value ^ {@value #GAMMA}):
 * <pre>
 *   a      = lin(albedo)                                   G-buffer albedo (texture x biome tint x face shade x vanilla AO)
 *   E_sky  = lin(Ls) - lin(L00) by day, E_moon by night     Ls = vanilla lm(0, s), L00 = lm(0, 0); E_moon = Vulkrow's moonlight
 *                                                          (measured colour) x vanilla's sky share at s / share at 15; the
 *                                                          moonlit share sees a scotopic albedo (desaturated toward luma)
 *   E_amb  = ambient x lin(L00)                            the dark floor every texel keeps
 *   E_blk  = intensity x C(Le) x h^sat(Le) x day(E_sky)    C = measured energy per light level (max channel 1), h = lin of
 *                                                          the light's displayed colour (max channel 1) at level 8,
 *   sat(L) = clamp(satA + satB x L, 0, 1)                  colourfulness grows with the light (measured: a torch is near
 *                                                          white at level 2, its level-8 hue from level 8 on)
 *   Le     = L + boost x min(L, 1), clamped 0..15          L = vanilla's (smooth) block level, boost = the emitter's
 *                                                          brightness as a level offset (soul +2, sea lantern -1)
 *   day(x) = 1 / (1 + dayK x max channel of x)             block light reads weaker under a bright sky (eye adaptation)
 *   N      = enc(tone(a x ((1 - night) E_sky + E_amb + E_blk) + scotopic(a) x night x E_moon))
 * </pre>
 * By day with no block light and ambient 1 the result IS vanilla's albedo x lm(0, s) (a pure power law turns a product of display
 * values into a product of linear ones), so daylight terrain, sky-lit night ground and the No-RT shadow delta (computed in
 * vanilla's terms) stay consistent. tone() is the identity below the knee and an exponential shoulder above it (C1, bounded
 * by 1), Vulkrow's own curve. C(L) is fitted from rendered output (Iris + Navidson nv3falloff / nv3close shots: displayed stone
 * value per level, linearised, minus the measured floor); no pack code or constants are used.
 */
public final class LitModel {
    private LitModel() {}

    public static final double GAMMA = 2.2;
    /** {@code -Dvulkrow.nav.lit=off}: the re-tint path (vanilla's lit colour recoloured) instead of this model */
    public static final boolean ON = !"off".equalsIgnoreCase(System.getProperty("vulkrow.nav.lit", "on"));
    /** the apply's switch (starts as {@link #ON}; LightReplay flips it to test both paths on one volume) */
    public static boolean enabled = ON;
    /** tone knee (linear): identity below, shoulder above */
    public static float knee = clamp(parse(System.getProperty("vulkrow.nav.lit.knee"), 0.8f), 0.3f, 0.99f);
    /** eye adaptation: block light x 1 / (1 + dayK x sky energy) */
    public static float dayK = clamp(parse(System.getProperty("vulkrow.nav.lit.day"), 1.0f), 0f, 8f);
    /** multiplier on vanilla's dark floor lm(0, 0) (the measured reference floor is about vanilla's) */
    public static float ambient = clamp(parse(System.getProperty("vulkrow.nav.lit.ambient"), 1.0f), 0f, 4f);
    /** hue exponent sat(L) = min(satA + satB x L, 1) (measured: torch corridor linear g/r 0.46 at level 4, 0.315 at 8; the
     *  reference's held-torch and near-torch floors keep the level-8 hue, so it stops at 1) */
    public static float satA = 0.12f, satB = 0.11f;
    /** moonlight energy (linear rgb) at full sky light, full night: from the reference's unlit grass at midnight (16, 20, 15)
     *  with the scotopic albedo below; {@code -Dvulkrow.nav.lit.moon=r,g,b} */
    public static final float[] moonE = parse3(System.getProperty("vulkrow.nav.lit.moon"), new float[]{0.0144f, 0.0188f, 0.018f});
    /** scotopic desaturation of the albedo for the moonlit share (rods see no colour): 0 = full colour, 1 = grey */
    public static float desat = clamp(parse(System.getProperty("vulkrow.nav.lit.desat"), 0.7f), 0f, 1f);

    /** cap of the hue exponent sat(L): above 1 the light near its source is a little more saturated than its
     *  level-8 hue (richer pools); {@code -Dvulkrow.nav.lit.satmax}, 1 = the picture */
    public static float satMax = clamp(parse(System.getProperty("vulkrow.nav.lit.satmax"), 1.15f), 1f, 2f);
    /** emissive texels (G-buffer flag) are drawn as lin(albedo) x gain through the tone curve (glow above the
     *  albedo, for the bloom to pick up); {@code -Dvulkrow.nav.lit.emissive}, 1 = untouched (vanilla's full-bright) */
    public static float emissiveGain = clamp(parse(System.getProperty("vulkrow.nav.lit.emissive"), 1.6f), 1f, 4f);
    /** screen-space one-bounce GI strength k ({@code -Dvulkrow.nav.gi}, 0 = off: picture byte-identical to no GI)
     *  and gather radius in blocks ({@code -Dvulkrow.nav.gi.radius}) */
    public static float giK = clamp(parse(System.getProperty("vulkrow.nav.gi"), 1.0f), 0f, 4f),
            giRadius = clamp(parse(System.getProperty("vulkrow.nav.gi.radius"), 1.5f), 0.25f, 4f);
    /** bent-normal AO ({@code -Dvulkrow.nav.ao.bent=true}): the AO visibility scales only the sky / floor terms inside
     *  the lit model (block light and GI are not dimmed), instead of the MULTIPLY draw over everything */
    public static boolean aoBent = Boolean.parseBoolean(System.getProperty("vulkrow.nav.ao.bent", "false"));

    static float[] parse3(String v, float[] def) {
        if (v == null) return def;
        String[] p = v.split(",");
        if (p.length != 3) return def;
        float[] o = new float[3];
        for (int i = 0; i < 3; i++) {
            o[i] = parse(p[i], -1f);
            if (!(o[i] >= 0f && o[i] <= 4f)) return def;
        }
        return o;
    }

    static {
        String v = System.getProperty("vulkrow.nav.lit.sat");
        if (v != null) {
            String[] p = v.split(",");
            if (p.length == 2) {
                satA = clamp(parse(p[0], 0.12f), -1f, 2f);
                satB = clamp(parse(p[1], 0.11f), 0f, 0.5f);
            }
        }
    }

    /** boost code: 4 bits, {@value #BOOST_ZERO} = no offset, {@value #BOOST_STEP} level per step (-4 .. +3.5 levels) */
    public static final int BOOST_ZERO = 8;
    public static final float BOOST_STEP = 0.5f;

    /**
     * Energy per block light level 0..15 for a light of max channel 1 (linear, the floor excluded). Fitted from
     * nv3falloff (Iris + Navidson, torch corridor, midnight, sky 0, stone): levels 1..8 measured (rows 0.3..0.7 inside a
     * block, red channel, linearised, minus the level-0 floor); 9 from the nv3light L1 floor (two torches, level ~9);
     * 10..15 provisional (a saturating taper toward the L4 held-torch floor, ~1.4) until the close-range pose (slice e).
     */
    public static final float[] CURVE_DEFAULT = {0f, 0.0017f, 0.0045f, 0.0132f, 0.0348f, 0.0775f, 0.1455f, 0.2596f, 0.477f, 0.80f,
            1.0f, 1.15f, 1.28f, 1.38f, 1.45f, 1.5f};
    public static final float[] curve = parseCurve(System.getProperty("vulkrow.nav.lit.curve", ""));

    static float[] parseCurve(String v) {
        String[] p = v.split(",");
        if (p.length != 16) return CURVE_DEFAULT.clone();
        float[] o = new float[16];
        try {
            for (int i = 0; i < 16; i++) {
                o[i] = Float.parseFloat(p[i].trim());
                if (!(o[i] >= 0f && o[i] <= 16f)) return CURVE_DEFAULT.clone();
            }
        } catch (RuntimeException e) {
            return CURVE_DEFAULT.clone();
        }
        return o;
    }

    static float parse(String v, float def) {
        if (v == null) return def;
        try {
            float f = Float.parseFloat(v.trim());
            return Float.isNaN(f) ? def : f;
        } catch (RuntimeException e) {
            return def;
        }
    }

    static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public static double lin(double d) {
        return Math.pow(Math.max(d, 0), GAMMA);
    }

    public static double enc(double l) {
        return Math.pow(Math.max(l, 0), 1 / GAMMA);
    }

    /** identity below the knee k, then k + (1 - k)(1 - exp(-(x - k) / (1 - k))): slope 1 at the knee, bounded by 1 */
    public static double tone(double x) {
        double k = knee;
        if (x <= k) return x;
        return k + (1 - k) * (1 - Math.exp(-(x - k) / (1 - k)));
    }

    /** C at an effective level 0..15 (linear between the table's levels) */
    public static double curveAt(double le) {
        double x = Math.max(0, Math.min(15, le));
        int i = Math.min((int) x, 14);
        return curve[i] + (curve[i + 1] - curve[i]) * (x - i);
    }

    /** the global block-light multiplier (-Dvulkrow.nav.light.intensity) as the lit path uses it: clamped 0..8 (review: no Inf / NaN) */
    public static float litIntensity() {
        float i = LightApply.intensity;
        return Float.isNaN(i) ? 1f : Math.max(0f, Math.min(8f, i));
    }

    /** the hue exponent at effective level le */
    public static double sat(double le) {
        return Math.max(0, Math.min(satMax, satA + satB * le));
    }

    public static double boostLevels(int code) {
        return ((code & 15) - BOOST_ZERO) * BOOST_STEP;
    }

    public static int boostCode(double levels) {
        return (int) Math.max(0, Math.min(15, Math.round(levels / BOOST_STEP) + BOOST_ZERO));
    }

    /** the effective level of vanilla level L (0..15) with an emitter boost in levels: the boost fades in over the first level */
    public static double effLevel(double l, double boost) {
        if (l <= 0) return 0;
        return Math.max(0, Math.min(15, l + boost * Math.min(l, 1)));
    }

    static double lumaLin(double r, double g, double b) {
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /**
     * Terms of the model at one texel, linear per channel: [0] the day sky energy, [1] the moon energy, [2] the floor energy,
     * [3] the block energy (hue, curve, adaptation applied). ls = display vanilla lm(0, s), l00 = lm(0, 0), l15 = lm(0, 15),
     * night 0..1, hue = the light's display colour (any scale), level = vanilla block level 0..15, boost in levels.
     */
    static double[][] terms(double[] ls, double[] l00, double[] l15, double night, double[] hue, double level, double boost) {
        double[] day = new double[3], moon = new double[3], amb = new double[3], blk = new double[3];
        double[] full = new double[3];
        for (int c = 0; c < 3; c++) {
            day[c] = Math.max(lin(ls[c]) - lin(l00[c]), 0);
            full[c] = Math.max(lin(l15[c]) - lin(l00[c]), 0);
            amb[c] = ambient * lin(l00[c]);
        }
        // moonlight: Vulkrow's own colour and strength (measured), shaped by vanilla's sky level falloff (share at s / share at 15)
        double rel = Math.min(1, lumaLin(day[0], day[1], day[2]) / Math.max(lumaLin(full[0], full[1], full[2]), 1e-6));
        double n = Math.max(0, Math.min(1, night)), sMax = 0;
        for (int c = 0; c < 3; c++) {
            moon[c] = moonE[c] * rel;
            sMax = Math.max(sMax, (1 - n) * day[c] + n * moon[c]);
        }
        double hm = Math.max(1e-4, Math.max(hue[0], Math.max(hue[1], hue[2])));
        double le = effLevel(level, boost), cb = litIntensity() * curveAt(le) / (1 + dayK * sMax), sx = sat(le);
        for (int c = 0; c < 3; c++) blk[c] = cb * Math.pow(Math.max(lin(hue[c] / hm), 1e-6), sx);
        return new double[][]{day, moon, amb, blk};
    }

    /** the lit terrain colour (display rgb 0..1) of a display albedo; night uses the scotopic albedo for the moonlit share */
    public static double[] terrain(double[] albedo, double[] ls, double[] l00, double[] l15, double night, double[] hue, double level, double boost) {
        double[][] t = terms(ls, l00, l15, night, hue, level, boost);
        double n = Math.max(0, Math.min(1, night));
        double[] a = {lin(albedo[0]), lin(albedo[1]), lin(albedo[2])};
        double la = lumaLin(a[0], a[1], a[2]);
        double[] o = new double[3];
        for (int c = 0; c < 3; c++) {
            double as = a[c] + (la - a[c]) * desat;
            double x = (1 - n) * a[c] * t[0][c] + n * as * t[1][c] + a[c] * (t[2][c] + t[3][c]);
            o[c] = Math.min(1, enc(tone(x)));
        }
        return o;
    }

    /** the total light energy (linear) for an albedo-free surface (entities): day / moon sky by night + floor + block */
    public static double[] energy(double[] ls, double[] l00, double[] l15, double night, double[] hue, double level, double boost) {
        double[][] t = terms(ls, l00, l15, night, hue, level, boost);
        double n = Math.max(0, Math.min(1, night));
        double[] e = new double[3];
        for (int c = 0; c < 3; c++) e[c] = (1 - n) * t[0][c] + n * t[1][c] + t[2][c] + t[3][c];
        return e;
    }
}
