package net.vulkanmod.render.chunk.cull;

import java.util.Map;

/**
 * how far the running pack's gbuffers vertex shaders can move terrain vertices, read from the
 * pack's EFFECTIVE option values (OptionModel.values(): Iris's own option discovery + the saved {@code <pack>.txt}).
 * Pure, tested by terrainCullTest (synthetic rows + the release packs' real option models when present).
 * <p>
 * A family is recognised by option names (a renamed zip still matches); each bound was derived by reading that family's
 * vertex code for the version named (third-party sources, read to classify, nothing copied). An unknown pack, or a value that does not parse, is {@link Bound#known} false:
 * the CPU path. World curvature (BSL WORLD_CURVATURE) is not a fixed bound: CPU path. Bounds are L-infinity, blocks,
 * per vertex, before {@link #SAFETY}. JITTER_PX 1.5: Chocapic13-style tables are <= 0.44 px; Photon's TAAU offset reaches
 * ~1 px at render scale 0.5.
 */
public final class PackDisplacement {
    /** the margin handed to the cull = bound * SAFETY + SLACK (blocks) */
    public static final float SAFETY = 1.25f, SLACK = 0.125f;
    /**
     * TAA jitter bound in pixels for every recognised family: Chocapic13-style jitter tables (Complementary / Navidson,
     * Bliss, BSL) offset clip xy by offset * w / viewSize, |offset| <= 0.875 = 0.44 px; 1 px covers it with room.
     */
    public static final float JITTER_PX = 1.5f;
    /**
     * the release versions whose vertex code the bounds were read from (pack name, case-insensitive substring); a family
     * matched by option names but another version / fork = unknown (CPU path). Navidson's wavingBlocks.glsl and terrain /
     * water vertex stages were byte-compared with Unbound r5.9.
     */
    static final String[][] VERIFIED = {
            {"BSL", "bsl_v10.1.1"},
            {"Complementary", "complementaryreimagined_r5.10", "complementaryunbound_r5.9", "navidson"},
            {"Bliss", "bliss_v2.1.2"},
            {"Photon", "photon_v1.4"},
            {"Solas", "solas_v3.7b"}};

    private PackDisplacement() {}

    /**
     * @param known     a recognised family whose values all parsed
     * @param curvature the pack bends the world (no box margin covers it)
     * @param blocks    the displacement bound (blocks, before SAFETY / SLACK)
     * @param jitterPx  the pack's TAA jitter bound in pixels (frustum / screen tests need it as a pixel margin)
     */
    public record Bound(boolean known, boolean curvature, float blocks, float jitterPx, String family, String why) {
        /** the margin for TerrainCull (blocks) */
        public float margin() {
            return blocks * SAFETY + SLACK;
        }
    }

    public static final Bound UNKNOWN = new Bound(false, false, 0f, 0f, "unknown", "pack family not recognised: CPU path");

    static Bound unknown(String family, String why) {
        return new Bound(false, false, 0f, 0f, family, why);
    }

    /**
     * @param packName the pack's file / folder name (PackSource.name()); a family is trusted only for a {@link #VERIFIED}
     *                 version (null = skip the version pin: tests of the formulas only)
     * @param values   option name -> effective value (booleans "true" / "false"); null = no options = unknown
     */
    public static Bound classify(String packName, Map<String, String> values) {
        Bound b;
        try {
            b = classify(values);
        } catch (RuntimeException e) {
            return unknown("error", "classification failed (" + e + "): CPU path");
        }
        if (!b.known() || packName == null) return b;
        String n = packName.toLowerCase(java.util.Locale.ROOT);
        for (String[] v : VERIFIED)
            if (v[0].equals(b.family()))
                for (int i = 1; i < v.length; i++)
                    if (n.contains(v[i])) return b;
        return unknown(b.family(), b.family() + " options, but '" + packName + "' is not a verified version: CPU path");
    }

    /** the formulas without the version pin ({@code values}: see {@link #classify(String, Map)}) */
    public static Bound classify(Map<String, String> values) {
        if (values == null || values.isEmpty()) return UNKNOWN;
        try {
            if (has(values, "WORLD_CURVATURE", "WORLD_CURVATURE_SIZE", "ANIMATION_STRENGTH")) return bsl(values);
            if (has(values, "WAVING_I", "WAVING_I_RAIN_MULT", "WAVING_FOLIAGE")) return complementary(values);
            if (has(values, "WAVY_STRENGTH", "WATER_WAVE_STRENGTH", "LARGE_WAVE_DISPLACEMENT")) return bliss(values);
            if (has(values, "WATER_DISPLACEMENT", "WAVING_PLANTS", "WEATHER_WIND_BIAS")) return photon(values);
            if (has(values, "WAVING_AMPLITUDE", "WAVING_PLANTS", "WAVING_LEAVES")) return solas(values);
        } catch (NumberFormatException e) {
            return unknown("unparsed", "an option value does not parse (" + e.getMessage() + "): CPU path");
        }
        return UNKNOWN;
    }

    /**
     * BSL v10.1.1 (lib/vertex/waving.glsl, gbuffers_water WavingWater): CalcMove noise in [-0.5, 0.5] times mult up to 1.0
     * (fire, y) times ANIMATION_STRENGTH; grass / crops / plants also get CalcGrassBend (player push, NOT scaled by
     * ANIMATION_STRENGTH): |p| * max(2 / max(|4p|, 1) - 0.35, 0) peaks at 0.4125 (x, z; |p| = 0.25), plus grass CalcMove
     * 0.125 * A; water / lava / lily pad 2 * 0.0125 * A; lanterns: three rotations <= 0.0503 rad of |v| <= 1.22, ~0.075
     * per axis (0.1 used). WORLD_CURVATURE: y -= |xz|^2 / WORLD_CURVATURE_SIZE: unbounded. (Review found the
     * grass bend and the lantern 0.06 underestimate.)
     */
    static Bound bsl(Map<String, String> v) {
        if (on(v, "WORLD_CURVATURE"))
            return new Bound(true, true, 0f, JITTER_PX, "BSL", "BSL WORLD_CURVATURE on: CPU path");
        float a = Math.abs(num(v, "ANIMATION_STRENGTH"));
        float b = Math.max(Math.max(0.5f * a, 0.125f * a + 0.4125f), 0.1f);
        return new Bound(true, false, b, JITTER_PX, "BSL", "BSL waving + grass bend, ANIMATION_STRENGTH " + a);
    }

    /**
     * Complementary Reimagined r5.10 / Unbound r5.9 / Navidson (same wavingBlocks.glsl): GetRawWave magnitude <= 0.08 times
     * WAVING_I * max(1, WAVING_I_RAIN_MULT / 100); the largest axis factor is the firefly bush's 8 + 4 = 12, times the
     * 0.1 indoor clamp; water / lily pad |0.2 * 0.125 - 0.05| <= 0.075; lava 0.025.
     */
    static Bound complementary(Map<String, String> v) {
        float i = Math.abs(num(v, "WAVING_I"));
        float r = Math.max(1f, Math.abs(num(v, "WAVING_I_RAIN_MULT")) / 100f);
        return new Bound(true, false, Math.max(0.08f * 12f * 0.1f * i * r, 0.075f), JITTER_PX, "Complementary",
                "Complementary waving, WAVING_I " + i + " x rain " + r);
    }

    /**
     * Bliss v2.1.2 (dimensions/all_solid.vsh, all_translucent.vsh): plants calcWave per axis <= 1.1 * 1.22 * 0.013, y =
     * -length, times 5 * WAVY_STRENGTH: <= 0.13 * WAVY_STRENGTH; leaves <= 0.08 * WAVY_STRENGTH. LARGE_WAVE_DISPLACEMENT
     * (off by default): y -= (1 - g) * 0.5 - 0.2 with g in [0, WATER_WAVE_STRENGTH]: <= 0.3 + 0.5 * WATER_WAVE_STRENGTH.
     * DOF_QUALITY 5 adds a depth-growing clip-space jitter (JITTER_STRENGTH up to 20, not times w) to gl_Position.xy:
     * no box or pixel margin bounds it: CPU path.
     */
    static Bound bliss(Map<String, String> v) {
        if ("5".equals(v.get("DOF_QUALITY") == null ? null : v.get("DOF_QUALITY").trim()))
            return unknown("Bliss", "Bliss DOF_QUALITY 5 jitters gl_Position by depth: CPU path");
        float plants = 0.13f * Math.abs(num(v, "WAVY_STRENGTH"));
        float water = on(v, "LARGE_WAVE_DISPLACEMENT") ? 0.3f + 0.5f * Math.abs(num(v, "WATER_WAVE_STRENGTH")) : 0f;
        return new Bound(true, false, Math.max(plants, water), JITTER_PX, "Bliss", "Bliss waving / waves");
    }

    /**
     * Photon v1.4 (include/vertex/displacement.glsl): wind strength <= skylight^2 * (0.25 + 0.66) * (0.5 + 1) = 1.365;
     * tall-plant top gust 2 * cos(30 deg) + wobble 0.1 * 0.5 * 1.75 per axis = 1.82 -> 2.49, plus the player push
     * 6 r 2^-6r <= 0.53: plants 3.1; leaves 0.5 * 1.365 * (0.87 + 0.175) = 0.72; water gerstner <= 0.025.
     */
    static Bound photon(Map<String, String> v) {
        float b = on(v, "WAVING_PLANTS") ? 3.1f : on(v, "WAVING_LEAVES") ? 0.75f : 0.05f;
        return new Bound(true, false, b, JITTER_PX, "Photon", "Photon wind / water displacement");
    }

    /**
     * Solas V3.7b (lib/pbr/waving.glsl): calculateMovement noise in [-0.5, 0.5] times mult <= 0.15, times skylight <= 1:
     * 0.075. WAVING_AMPLITUDE is declared but not read by the vertex code in 3.7b; scaled in anyway (bigger is safe).
     */
    static Bound solas(Map<String, String> v) {
        float amp = Math.max(1f, Math.abs(num(v, "WAVING_AMPLITUDE")) / 2.25f);
        return new Bound(true, false, 0.08f * amp, JITTER_PX, "Solas", "Solas waving");
    }

    static boolean has(Map<String, String> v, String... names) {
        for (String n : names) if (!v.containsKey(n)) return false;
        return true;
    }

    static boolean on(Map<String, String> v, String name) {
        return "true".equalsIgnoreCase(v.get(name));
    }

    static float num(Map<String, String> v, String name) {
        String s = v.get(name);
        if (s == null) throw new NumberFormatException(name + " missing");
        float f = Float.parseFloat(s.trim());
        if (!Float.isFinite(f)) throw new NumberFormatException(name + "=" + s);
        return f;
    }
}
