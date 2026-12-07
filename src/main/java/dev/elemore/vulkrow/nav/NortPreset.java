package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.nav.atmos.AtmosModel;

/**
 * the No-RT quality preset (setting {@code noRtPreset}, default HIGH): one table of the passes' cost knobs,
 * applied by each chain's {@code Settings.apply(cfg)} (LightChain, ShadowChain, AtmosChain, PostChain) once per frame without
 * allocation. LOW is aimed at a GTX 1650 class GPU at 1080p, ULTRA at an RX 9070 XT at 1440p, 300+ fps No-RT in total.
 * <p>
 * Rules: a knob that already has its own option (shadow quality = map size / cascades / taps / PCSS / contact, GI strength,
 * reflections, shafts, sharpness) keeps it, and the preset is its CEILING: the option chooses at or below it (an option set
 * lower always wins; a LOW preset turns GI, shafts, PCSS and RCAS off whatever their option says). A knob with no option of its
 * own (contact shadow reach, SSR step scale, shaft / light-fog march steps) is SET by the preset. HIGH's ceilings are above
 * every option value and its own values are the pre-preset ones, so HIGH (the default) changes nothing.
 * Test: nortPresetTest (table), nortMainReplay
 * (the nort plan compiles for every preset).
 */
public enum NortPreset {
    //     cascades size taps pcss  contact contactMax gi  ssrScale shafts shaftSteps fogSteps sharpen
    LOW(2, 1024, 4, false, false, 32f, false, 0.5f, false, 6, 4, false),
    MEDIUM(3, 2048, 8, false, true, 40f, true, 0.75f, true, 8, 6, true),
    HIGH(4, 4096, 16, true, true, 48f, true, 1f, true, AtmosModel.SHAFT_STEPS, AtmosModel.LIGHT_FOG_STEPS, true),
    ULTRA(4, 4096, 16, true, true, 64f, true, 1.34f, true, 16, 12, true);

    /** shadow ceilings: cascades, map size (texels), PCF taps; PCSS and contact shadows allowed */
    public final int maxCascades, maxMapSize, maxTaps;
    public final boolean pcss, contact;
    /** contact shadow reach in blocks (set: ShadowChain.Settings.contactMax) */
    public final float contactMax;
    /** GI passes allowed (ceiling of noRtGi > 0) */
    public final boolean gi;
    /** SSR march steps = the noRtReflections steps x this (set; 8..64) */
    public final float ssrStepScale;
    /** light shafts allowed (ceiling of noRtShafts > 0) */
    public final boolean shafts;
    /** atmos.march steps of the shafts and of the coloured light fog (set: AtmosModel.Frame) */
    public final int shaftSteps, lightFogSteps;
    /** the RCAS sharpen pass allowed (ceiling of noRtSharpness > 0) */
    public final boolean sharpen;

    NortPreset(int maxCascades, int maxMapSize, int maxTaps, boolean pcss, boolean contact, float contactMax, boolean gi, float ssrStepScale,
               boolean shafts, int shaftSteps, int lightFogSteps, boolean sharpen) {
        this.maxCascades = maxCascades;
        this.maxMapSize = maxMapSize;
        this.maxTaps = maxTaps;
        this.pcss = pcss;
        this.contact = contact;
        this.contactMax = contactMax;
        this.gi = gi;
        this.ssrStepScale = ssrStepScale;
        this.shafts = shafts;
        this.shaftSteps = shaftSteps;
        this.lightFogSteps = lightFogSteps;
        this.sharpen = sharpen;
    }

    private static final NortPreset[] VALUES = values();

    /** the name (any case, surrounding blanks ignored) or HIGH (null, unknown) */
    public static NortPreset parse(String s) {
        if (s != null) for (NortPreset p : VALUES) if (p.name().equalsIgnoreCase(s.strip())) return p;
        return HIGH;
    }

    // the config string parsed only when it changes (per-frame callers: no allocation; one small record per change)
    private record Cached(String key, NortPreset preset) {}

    private static volatile Cached cached = new Cached(null, HIGH);

    /** this config's preset (cached on the string's identity) */
    public static NortPreset of(net.vulkanmod.config.Config cfg) {
        String k = cfg.noRtPreset;
        Cached c = cached;
        if (c.key == k) return c.preset;
        NortPreset p = parse(k);
        cached = new Cached(k, p);
        return p;
    }

    /**
     * coloured translucent shadows (graph cascades only): tint maps on this many nearest cascades (RGBA16F at the
     * cascade size: 8 B per texel, 32 MiB each at 2048). LOW none (GTX 1650 class), MEDIUM 1, HIGH 2 (the legacy
     * count), ULTRA 3. Capped by the cascade count; one cascade (NAVIDSON) has none.
     */
    public int tintCascades() {
        return switch (this) {
            case LOW -> 0;
            case MEDIUM -> 1;
            case HIGH -> 2;
            case ULTRA -> 3;
        };
    }

    /** SSR march steps for the noRtReflections steps {@code base} (HIGH: base unchanged) */
    public int ssrSteps(int base) {
        return ssrStepScale == 1f ? base : Math.max(8, Math.min(64, Math.round(base * ssrStepScale)));
    }
}
