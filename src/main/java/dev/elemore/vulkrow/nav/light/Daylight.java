package dev.elemore.vulkrow.nav.light;

/**
 * the sun / moon and sky energies of the No-RT world light (scene-referred H units), one pure function shared by
 * the game (nav.NortWorld, once per frame, no allocation) and the offline look bench (frame.vk.NortLookBench).
 */
public final class Daylight {
    private Daylight() {}

    /** luminance of the sun's direct energy at full strength (the auto exposure's working point) */
    public static final float SUN_LUM = 1.9f;
    /**
     * Sky ambient luminance / sun luminance. Used the CIE clear-sky diffuse-horizontal share 0.17, which leaves noon
     * shade ~2.6 stops under the sun before the tone map and crushes shaded walls. 0.30 (hazy / intermediate skies
     * measure 0.25-0.4, and the term also stands in for the far-field ground bounce the 6-block screen-space GI cannot reach).
     */
    public static final float SKY_RATIO = 0.30f;
    /**
     * Colours, linear sRGB at luminance 1. Sun at ground level: CIE D55 (x 0.3324, y 0.3474). Sky ambient: CIE D75 (x 0.2990,
     * y 0.3149, the standard north-sky daylight; used a 12000 K zenith colour, too blue for the light a shaded
     * surface actually gets from the whole sky dome). Moon: a cool tint (own choice, normalised to luminance 1).
     */
    public static final float[] SUN_RGB = {1.1038f, 0.9871f, 0.8235f}, SKY_RGB = {0.9284f, 1.0067f, 1.1450f}, MOON_RGB = {0.885f, 0.996f, 1.383f};
    /** sun / sky energies at full strength (H units) */
    public static final float[] SUN_E = scaled(SUN_RGB, SUN_LUM), SKY_E = scaled(SKY_RGB, SUN_LUM * SKY_RATIO);
    /**
     * Moonlight relative to sunlight at the same ShadowMath share. Lit the night with the sun's energy x
     * MOON_SHARE / SUN_SHARE (0.64: night looked like an overcast day once the exposure opened up); 0.05.
     */
    public static final float MOON_SCALE = 0.05f;
    /**
     * White balance: the daylight energies are divided by the colour of what they put on a horizontal surface (sun x its
     * elevation + sky; von Kries on the light, not the picture), so neutral stone reads neutral at noon while block lights keep
     * their own colour (warm torches) and the sun keeps its colour relative to the sky (warm low sun at sunset, cool shade).
     * Strength ramps with the sky brightness (WB_DAY0 .. WB_DAY1 of Level.getSkyDarken): nights keep their cool cast.
     */
    public static final float WB_ADAPT = 1.0f, WB_DAY0 = 0.25f, WB_DAY1 = 0.6f;
    /**
     * Night sky ambient: x NIGHT_SKY on top of vanilla's 0.2 sky darkening, coloured MOON_RGB, faded in by the same day ramp.
     * Without it the auto exposure (+2 EV) made the night sky light as bright as daytime shade (bench "night").
     */
    public static final float NIGHT_SKY = 0.4f;

    /**
     * Low-sun reddening of the direct sunlight: transmittance exp(-TAU x (airmass(elevation) - airmass(noon))) with the
     * relative optical depths of Rayleigh scattering at 610 / 550 / 465 nm (lambda^-4, green 0.075), the air mass from the
     * Kasten-Young (1989) fit, normalised to luminance 1 (the dimming stays ShadowMath.strength's). Noon (y 0.766 with the
     * -40 deg sun path) is unchanged; ~5 deg elevation gives about (1.35, 0.95, 0.45): warm sunsets.
     */
    public static final float[] TAU = {0.05f, 0.075f, 0.147f};
    public static final float NOON_Y = 0.766f;

    /** relative air mass at sun elevation sin = y (Kasten-Young 1989 fit; 38 at the horizon) */
    public static float airMass(float y) {
        float yc = Math.max(0f, Math.min(1f, y));
        double deg = Math.toDegrees(Math.asin(yc));
        return (float) (1.0 / (yc + 0.50572 * Math.pow(deg + 6.07995, -1.6364)));
    }

    static float[] scaled(float[] c, float k) { return new float[]{c[0] * k, c[1] * k, c[2] * k}; }

    public static float luminance(float r, float g, float b) { return 0.2126f * r + 0.7152f * g + 0.0722f * b; }

    /**
     * Fills {@code sunE} / {@code skyE} (3 floats each) for this frame (no allocation).
     * @param lightY    y of the unit vector toward the sun (or the moon at night)
     * @param sunScale  ShadowMath.strength(...) / SUN_SHARE (day / night share, rain, thunder)
     * @param skyScale  vanilla's sky darkening (Level.getSkyDarken: 0.2 at night .. 1 at noon, lower in rain)
     * @param sun       true when the light is the sun (false: the moon)
     */
    public static void energies(float lightY, float sunScale, float skyScale, boolean sun, float[] sunE, float[] skyE) {
        float up = Math.max(lightY, 0f);
        // the white point: the horizontal sun + sky mix, with the SUN's colour for the direct term day and night (continuous at
        // the sun / moon switch, where the strength fades to 0 on both sides)
        float wr = SUN_E[0] * sunScale * up + SKY_E[0] * skyScale, wg = SUN_E[1] * sunScale * up + SKY_E[1] * skyScale,
                wb = SUN_E[2] * sunScale * up + SKY_E[2] * skyScale;
        float wl = luminance(wr, wg, wb);
        float t = Math.max(0f, Math.min(1f, (skyScale - WB_DAY0) / (WB_DAY1 - WB_DAY0)));
        float day = t * t * (3 - 2 * t), a = WB_ADAPT * day;
        float dm = sun ? Math.max(0f, airMass(up) - airMass(NOON_Y)) : 0f;
        float tr = (float) Math.exp(-TAU[0] * dm), tg = (float) Math.exp(-TAU[1] * dm), tb = (float) Math.exp(-TAU[2] * dm);
        float tl = luminance(SUN_E[0] * tr, SUN_E[1] * tg, SUN_E[2] * tb) / luminance(SUN_E[0], SUN_E[1], SUN_E[2]);
        for (int i = 0; i < 3; i++) {
            float red = (i == 0 ? tr : i == 1 ? tg : tb) / Math.max(tl, 1e-4f);
            float w = i == 0 ? wr : i == 1 ? wg : wb;
            float gain = wl > 1e-5f && w > 1e-6f ? 1f + a * (wl / w - 1f) : 1f;
            sunE[i] = (sun ? SUN_E[i] * red : SUN_LUM * MOON_SCALE * MOON_RGB[i]) * sunScale * gain;
            skyE[i] = (SKY_E[i] * day + SUN_LUM * SKY_RATIO * MOON_RGB[i] * (1f - day)) * (NIGHT_SKY + (1f - NIGHT_SKY) * day) * skyScale * gain;
        }
    }
}
