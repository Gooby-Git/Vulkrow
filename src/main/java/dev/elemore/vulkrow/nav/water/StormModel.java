// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.nav.water;

/**
 * storm fog and the lightning flash, Minecraft-free CPU twin of
 * {@code deferred/storm_apply.frag} (same formulas, same order; WaterReplay compares within 2/255).
 * <p>
 * The storm fog is the owner's own Navidson code (lib/navidson/weather.glsl: NvStormAmount, NvStormFogColor,
 * NvStormFogDensity, NvBlizzardFog, NvStormFog; owner-written, licensed to Vulkrow by its owner, NOTICE) ported with the
 * shipped options as constants (NV_STORM_FOG 0.60, visibility rain 128 / snow 8, gusts 0.75, light reach 4, light glow
 * 1.50; the defaults NV_STORM_FOG_DAY 0.50, NV_BLIZZARD_FOG_DISTANCE 128 / night 32). Modified for Vulkrow: the base pack's
 * ambient / sun light luminances are Vulkrow's own day curves ({@link #ambientLuma}, {@link #lightLuma}), the element sky tint
 * is 1, the fog colour goes to display space with 1/2.2 (the scene is display UNORM here, the pack's is linear HDR), and
 * without Tempest's maps the snow-here / blizzard-here terms are vanilla's (thunder x the camera's snowy biome) as the pack
 * does without Tempest. The flash is Vulkrow's own: vanilla's sky flash amount (skyFlashTime, x 0.45 as vanilla) lifts sky
 * pixels toward vanilla's flash colour and sky-lit terrain texels by {@link #FLASH_TERRAIN}.
 */
public final class StormModel {
    private StormModel() {}

    public static final float NV_STORM_FOG = 0.60f, VISIBILITY_RAIN = 128f, VISIBILITY_SNOW = 8f, GUSTS = 0.75f, FOG_DAY = 0.50f,
            BLIZZARD_DISTANCE = 128f, BLIZZARD_NIGHT_DISTANCE = 32f, LIGHT_REACH = 4f, LIGHT_GLOW = 1.50f, SKY_DIST = 100000f,
            FLASH_TERRAIN = 1.5f;

    /** one frame's storm inputs (smoothed on the CPU as the pack's uniforms are) */
    public static final class Frame {
        /** thunder 0..1 (the pack's thunderFactor), snowy 0..1 (inSnowy), eye sky brightness 0..1 (eyeBrightnessM),
         *  height factor (heightRelativeToCloud), sun visibility squared (sunVisibility2), weather clock seconds, flash 0..1 */
        public float thunder, snowy, eyeBright = 1f, heightRel = 1f, sunVis2 = 1f, clock, flash;
        public boolean underWater;
    }

    static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static float sqrt1(float x) {
        return x * (2f - x);
    }

    public static float ambientLuma(float sunVis2) {
        return mix(0.06f, 0.75f, sunVis2);
    }

    public static float lightLuma(float sunVis2) {
        return mix(0.02f, 1.0f, sunVis2);
    }

    public static float amount(Frame s) {
        if (s.underWater) return 0f;
        return s.thunder * NV_STORM_FOG * sqrt1(s.eyeBright) * s.heightRel;
    }

    /** display-space fog colour */
    public static float[] fogColor(Frame s) {
        float[] lo = {0.30f, 0.34f, 0.41f}, hi = {0.74f, 0.78f, 0.84f};
        float k = (ambientLuma(s.sunVis2) * mix(1.15f, 1.5f, s.snowy) + lightLuma(s.sunVis2) * 0.2f) * mix(0.3f, 1f, s.sunVis2);
        float[] c = new float[3];
        for (int i = 0; i < 3; i++) c[i] = (float) Math.pow(Math.max(mix(lo[i], hi[i], s.snowy) * k, 0f), 1.0 / 2.2);
        return c;
    }

    public static float density(Frame s) {
        float visibility = mix(VISIBILITY_RAIN, VISIBILITY_SNOW, s.snowy);
        float gust = 1f + GUSTS * s.snowy * (0.22f * (float) Math.sin(s.clock * 0.61f) + 0.14f * (float) Math.sin(s.clock * 1.73f + 1.3f));
        return 2.5f / (visibility * gust) * mix(1f, FOG_DAY, s.sunVis2);
    }

    public static float blizzardFog(float l, Frame s) {
        float night = 1f - s.sunVis2;
        float solidAt = mix(BLIZZARD_DISTANCE, Math.min(BLIZZARD_DISTANCE, BLIZZARD_NIGHT_DISTANCE), night);
        float steep = mix(3f, 8f, night);
        float x = Math.min(l / solidAt, 1f);
        return (1f - (float) Math.exp(-steep * x)) / (1f - (float) Math.exp(-steep));
    }

    /** the storm-fogged colour of a pixel: {@code c} rgb 0..1, {@code l} its distance (SKY_DIST for sky), skyAmount as the pack */
    public static float[] fog(float[] c, float l, float skyAmount, Frame s) {
        float storm = amount(s);
        if (storm < 0.002f) return c.clone();
        float density = density(s);
        float blizzard = s.thunder * s.snowy * s.snowy; // blizzardHere (thunder x snowy biome) x snowy
        float fog = 1f - (float) Math.exp(-density * l);
        fog = mix(fog, 1f, skyAmount) * mix(0.97f, 0.995f, s.snowy);
        fog = mix(fog, Math.max(blizzardFog(l, s), skyAmount), blizzard) * Math.min(storm, 1f);
        float[] fc = fogColor(s);
        float through = mix((float) Math.exp(-density * l / LIGHT_REACH), (float) Math.exp(-1.6f * l / BLIZZARD_DISTANCE), blizzard) - (1f - fog);
        float gk = Math.max(through, 0f) * LIGHT_GLOW * (1f + blizzard) * Math.min(storm, 1f) * (1f - skyAmount);
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            float glow = Math.max(c[i] - fc[i] * mix(1.5f, 1f, blizzard) - 0.03f, 0f) * gk;
            out[i] = Math.min(1f, Math.max(0f, mix(c[i], fc[i], fog) + glow));
        }
        return out;
    }

    /** the pack's sky-pixel skyAmount: mix(1, 0.82 + 0.12 snowy, max(view y, 0)) */
    public static float skyAmount(float viewY, Frame s) {
        return mix(1f, 0.82f + 0.12f * s.snowy, Math.max(viewY, 0f));
    }

    static final float[] FLASH_SKY = {0.8f, 0.8f, 1.0f};

    /** the lightning flash on top: sky pixels toward vanilla's flash colour, sky-lit terrain texels brighter */
    public static float[] flash(float[] c, boolean sky, float skyLight, Frame s) {
        if (s.flash <= 0f) return c.clone();
        float[] out = new float[3];
        float lit = smooth(0.5f, 1f, skyLight);
        for (int i = 0; i < 3; i++)
            out[i] = Math.min(1f, sky ? mix(c[i], FLASH_SKY[i], s.flash) : c[i] * (1f + FLASH_TERRAIN * s.flash * lit));
        return out;
    }

    static float smooth(float e0, float e1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }
}
