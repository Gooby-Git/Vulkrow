package dev.elemore.vulkrow.nav.post;

/**
 * CPU twin of the No-RT tone stage (post_grade.comp OUT_HDR, exposure_hist.comp, exposure_adapt.comp,
 * post_tone.comp). Every constant the shaders use lives here and is pushed or mirrored from here; the replay harness
 * (navExposureReplay) compares the GPU against these functions.
 * <ul>
 *   <li>{@link #decode}: the RGBA8 display-referred scene back to scene-referred light H: lin = x^2.2, then the inverse of
 *       the display shoulder T(x) = 1 - exp(-x) (the shoulder the composite already assumes), capped at 1 - 2^-9.</li>
 *   <li>Histogram auto exposure: log2 luminance over [{@value #LOG_MIN}, {@value #LOG_MAX}] EV in {@value #BINS} bins,
 *       the darkest {@value #LOW_PCT} and the brightest (1 - {@value #HIGH_PCT}) of the samples dropped, the mean log of the
 *       rest steered toward the key {@value #KEY} with partial strength {@value #STRENGTH} (night stays darker than day),
 *       clamped to [{@value #EV_MIN}, {@value #EV_MAX}] EV, exponential adaptation (brightening slower than darkening).</li>
 *   <li>{@link #agx}: own formulation of the published AgX method (inset toward achromatic, log2 encoding round middle
 *       grey, a monotonic sigmoid, outset), no third-party code or constants. Grey stays grey, black maps to 0, output in
 *       [0, 1) display encoding (pure 2.2 power, as the rest of the chain).</li>
 * </ul>
 */
public final class ToneModel {
    private ToneModel() {}

    /** setting noRtToneMap: AgX (default) or the classic display shoulder (the look) */
    public enum ToneMap {
        AGX, CLASSIC;

        public static ToneMap parse(String s) {
            for (ToneMap t : values()) if (t.name().equalsIgnoreCase(s)) return t;
            return AGX;
        }
    }

    /** setting noRtExposure: histogram auto exposure (default) or fixed (only the bias) */
    public enum Exposure {
        AUTO, FIXED;

        public static Exposure parse(String s) {
            for (Exposure t : values()) if (t.name().equalsIgnoreCase(s)) return t;
            return AUTO;
        }
    }

    /** exposure bias setting (tenths of an EV) to EV, clamped to -2 .. +2 */
    public static float biasEv(int tenths) {
        return Math.max(-20, Math.min(20, tenths)) / 10f;
    }

    public static final float H_CAP_LIN = 1f - 1f / 512f;
    public static final int BINS = 256;
    public static final float LOG_MIN = -10f, LOG_MAX = 6f;
    /** samples per histogram tile side (the tile covers TILE_PX display pixels, one sample per STRIDE x STRIDE block) */
    public static final int TILE_PX = 128, STRIDE = 4, TILE_SAMPLES = (TILE_PX / STRIDE) * (TILE_PX / STRIDE);
    public static final float LOW_PCT = 0.35f, HIGH_PCT = 0.95f;
    /**
     * The meter: the samples between LOW_PCT and HIGH_PCT. LOW_PCT 0.5 -> 0.35 (the darkest 35 % are dropped, not half:
     * interiors and shade weigh in) and KEY 0.45 -> 0.6 (the No-RT world light puts sunlit ground well above vanilla, so the old
     * key pulled noon to -0.7 EV and greyed it; noon now sits near -0.3 EV). STRENGTH 0.55 and the EV clamp are unchanged.
     */
    public static final float KEY = 0.6f;
    public static final float STRENGTH = 0.55f, EV_MIN = -1.5f, EV_MAX = 2f;
    public static final float TAU_UP = 1.1f, TAU_DOWN = 0.4f;

    // ---------------------------------------------------------------------------------------------- decode / luma

    public static float lin(float display) {
        return (float) Math.pow(Math.max(0f, Math.min(1f, display)), 2.2);
    }

    /** scene-referred light from one display channel value in [0, 1] */
    public static float decode(float display) {
        return (float) -Math.log(1.0 - Math.min(lin(display), H_CAP_LIN));
    }

    public static float luma(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    /** histogram bin of a luminance (0 for black and everything below LOG_MIN) */
    public static int bin(float y) {
        if (!(y > 0f)) return 0;
        float t = ((float) (Math.log(y) / Math.log(2)) - LOG_MIN) / (LOG_MAX - LOG_MIN);
        return Math.max(0, Math.min(BINS - 1, (int) Math.floor(t * BINS)));
    }

    public static float binCentre(int i) {
        return LOG_MIN + (i + 0.5f) * (LOG_MAX - LOG_MIN) / BINS;
    }

    // ---------------------------------------------------------------------------------------------- exposure

    /** mean log2 luminance of the samples between the LOW_PCT and HIGH_PCT quantiles; NaN when the histogram is empty */
    public static float trimmedMeanLog(float[] bins) {
        double total = 0;
        for (float c : bins) total += c;
        if (total <= 0) return Float.NaN;
        double lo = LOW_PCT * total, hi = HIGH_PCT * total, acc = 0, w = 0, s = 0;
        for (int i = 0; i < bins.length; i++) {
            double a = acc, b = acc + bins[i];
            double take = Math.max(0, Math.min(b, hi) - Math.max(a, lo));
            w += take;
            s += take * binCentre(i);
            acc = b;
        }
        return w > 0 ? (float) (s / w) : binCentre(0);
    }

    /** target exposure in EV for a trimmed mean log luminance and a user bias in EV */
    public static float targetEv(float meanLog, float bias) {
        float key = (float) (Math.log(KEY) / Math.log(2));
        return Math.max(EV_MIN, Math.min(EV_MAX, STRENGTH * (key - meanLog))) + bias;
    }

    /** one adaptation step from {@code prev} toward {@code target} over {@code dt} seconds */
    public static float adapt(float prev, float target, float dt) {
        float tau = target > prev ? TAU_UP : TAU_DOWN;
        return prev + (target - prev) * (1f - (float) Math.exp(-Math.max(0f, dt) / tau));
    }

    // ---------------------------------------------------------------------------------------------- AgX (own)

    /** inset amount per output row (R, G, B) toward the luma weights; the outset inverts {@value #OUTSET} of it */
    public static final float[] INSET = {0.18f, 0.12f, 0.12f};
    public static final float OUTSET = 0.8f;
    /** log2 encoding range round middle grey 0.18, in EV (-10 .. +6.5 -> -9 .. +5: more contrast per EV, white concrete in
     * the noon sun reaches ~208/255 instead of ~180) */
    public static final float AGX_EV_MIN = -9f, AGX_EV_MAX = 5f;
    /** sigmoid pivot: middle grey's log position maps to Y0 (display), slope M there, toe / shoulder sharpness (Y0 0.46 -> 0.48,
     * M 2.2 -> 2.4, P_TOE 3 -> 2: a softer toe keeps shaded saturated colours readable) */
    public static final float Y0 = 0.48f, M = 2.4f, P_TOE = 2f, P_SHOULDER = 2f;

    /** row-major 3x3: row i = (1 - a_i) e_i + a_i luma */
    public static float[] insetMatrix(float scale) {
        float[] lw = {0.2126f, 0.7152f, 0.0722f};
        float[] m = new float[9];
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++) m[i * 3 + j] = (i == j ? 1f - INSET[i] * scale : 0f) + INSET[i] * scale * lw[j];
        return m;
    }

    public static float[] inverse(float[] m) {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], k = m[8];
        double det = a * (e * k - f * h) - b * (d * k - f * g) + c * (d * h - e * g);
        return new float[]{(float) ((e * k - f * h) / det), (float) ((c * h - b * k) / det), (float) ((b * f - c * e) / det),
                (float) ((f * g - d * k) / det), (float) ((a * k - c * g) / det), (float) ((c * d - a * f) / det),
                (float) ((d * h - e * g) / det), (float) ((b * g - a * h) / det), (float) ((a * e - b * d) / det)};
    }

    public static final float[] IN = insetMatrix(1f), OUT = inverse(insetMatrix(OUTSET));

    static float h(float t, float p) {
        return t / (float) Math.pow(1.0 + Math.pow(t, p), 1.0 / p);
    }

    static final float X0 = -AGX_EV_MIN / (AGX_EV_MAX - AGX_EV_MIN);
    static final float S0 = sigmoidRaw(0f);

    static float sigmoidRaw(float x) {
        return x >= X0 ? Y0 + (1f - Y0) * h(M * (x - X0) / (1f - Y0), P_SHOULDER) : Y0 - Y0 * h(M * (X0 - x) / Y0, P_TOE);
    }

    /** the curve on the log position x in [0, 1]: monotonic, 0 at x = 0, below 1 everywhere */
    public static float sigmoid(float x) {
        x = Math.max(0f, Math.min(1f, x));
        return (sigmoidRaw(x) - S0) / (1f - S0);
    }

    public static float encodeLog(float v) {
        double l = Math.log(Math.max(v, 1e-10) / 0.18) / Math.log(2);
        return (float) Math.max(0, Math.min(1, (l - AGX_EV_MIN) / (AGX_EV_MAX - AGX_EV_MIN)));
    }

    static float[] mul(float[] m, float[] v) {
        return new float[]{m[0] * v[0] + m[1] * v[1] + m[2] * v[2], m[3] * v[0] + m[4] * v[1] + m[5] * v[2], m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
    }

    /** scene-referred rgb (already exposed) -> display rgb in [0, 1] */
    public static float[] agx(float[] rgb) {
        float[] c = {fin(rgb[0]), fin(rgb[1]), fin(rgb[2])};
        float[] i = mul(IN, c);
        float[] y = new float[3];
        for (int k = 0; k < 3; k++) y[k] = (float) Math.pow(sigmoid(encodeLog(Math.max(0f, i[k]))), 2.2);
        float[] o = mul(OUT, y);
        for (int k = 0; k < 3; k++) o[k] = (float) Math.pow(Math.max(0f, Math.min(1f, o[k])), 1 / 2.2);
        return o;
    }

    /** the classic display shoulder in the new chain: T(e H) = 1 - exp(-e H), display encoded */
    public static float classic(float h) {
        return (float) Math.pow(Math.max(0f, Math.min(1f, 1f - (float) Math.exp(-fin(h)))), 1 / 2.2);
    }

    static float fin(float v) {
        return Float.isFinite(v) ? Math.max(0f, Math.min(v, 65504f)) : (v == Float.POSITIVE_INFINITY ? 65504f : 0f);
    }

    // ---------------------------------------------------------------------------------------------- RCAS + views

    /**
     * RCAS (the published method of AMD FidelityFX RCAS, own code) for one pixel: centre c and the 4-neighbour cross, each
     * rgb in [0, 1]; strength 0..1. The lobe is the largest negative weight that keeps every channel inside the cross range.
     */
    public static float[] rcas(float[] c, float[] n, float[] s, float[] e, float[] w, float strength) {
        float lobe = -Float.MAX_VALUE;
        for (int k = 0; k < 3; k++) {
            float lo = Math.min(c[k], Math.min(Math.min(n[k], s[k]), Math.min(e[k], w[k])));
            float hi = Math.max(c[k], Math.max(Math.max(n[k], s[k]), Math.max(e[k], w[k])));
            float a = -lo / Math.max(4 * hi, 1e-5f), b = (1 - hi) / Math.min(4 * lo - 4, -1e-5f);
            lobe = Math.max(lobe, Math.max(a, b));
        }
        lobe = Math.max(-0.1875f, Math.min(0f, lobe)) * strength;
        float[] o = new float[3];
        for (int k = 0; k < 3; k++) o[k] = Math.max(0f, Math.min(1f, (lobe * (n[k] + s[k] + e[k] + w[k]) + c[k]) / (4 * lobe + 1)));
        return o;
    }

    /** debug view 1: one colour band per stop of exposed luminance against 0.18, -4 .. +4 EV */
    public static final float[][] BANDS = {{0.1f, 0, 0.3f}, {0, 0, 0.8f}, {0, 0.5f, 1}, {0, 0.7f, 0.3f}, {0.5f, 0.5f, 0.5f}, {0.6f, 0.9f, 0},
            {1, 0.9f, 0}, {1, 0.5f, 0}, {1, 0, 0}};

    public static float[] falseColour(float lumaExposed) {
        double lv = Math.log(Math.max(lumaExposed, 1e-6) / 0.18) / Math.log(2);
        return BANDS[(int) Math.max(0, Math.min(8, Math.floor(lv + 0.5) + 4))];
    }

    /** -Dvulkrow.nav.view value -> post.tone view id (0 = off; G-buffer views stay -Dvulkrow.deferred.view's) */
    public static int viewId(String s) {
        return switch (s == null ? "" : s) {
            case "ev" -> 1;
            case "clip" -> 2;
            case "meter" -> 3;
            default -> 0;
        };
    }

    // ---------------------------------------------------------------------------------------------- Karis

    /** Karis weight of one tap (fireflies weigh little; a flat field is unchanged after renormalising) */
    public static float karis(float r, float g, float b) {
        return 1f / (1f + luma(r, g, b));
    }
}
