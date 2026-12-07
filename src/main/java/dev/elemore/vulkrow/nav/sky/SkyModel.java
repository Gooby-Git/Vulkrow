package dev.elemore.vulkrow.nav.sky;

/**
 * the sky's maths on the CPU, the twin of {@code nav/sky_common.glsl} (same order of operations, float), for the
 * offline harness and for the per-frame inputs. Own code; the published methods are named in the GLSL header.
 * <ul>
 *   <li>{@link #sunDir}: vanilla's celestial rotation Ry(-90) Rz(rot) Rx(timeOfDay * 360) of the zenith (Iris
 *       sunPathRotation = rot; Navidson ships -40), the SUN even when it is below the horizon (the moon is its opposite).</li>
 *   <li>Octahedral map: {@link #octEncode} / {@link #octDecode} / {@link #octWrap} (Y-up full sphere).</li>
 *   <li>{@link #radiance}: zenith/horizon gradient, twilight band, rain grey, below-horizon fall-off, glare.</li>
 * </ul>
 */
public final class SkyModel {
    private SkyModel() {}

    /** Iris sunPathRotation Navidson ships (SHADER_STYLE 4) */
    public static final int SUN_PATH_DEG = -40;
    /** octahedral map size and celestial atlas cell size */
    public static final int OCTA_N = 512, CELL = 32;
    /** vanilla's quads at distance 100: sun half-size 30, moon 20 (tan of the half angle) */
    public static final float SUN_HALF = 0.3f, MOON_HALF = 0.2f;

    static final float[] DAY_Z = {0.030f, 0.115f, 0.370f}, DAY_H = {0.460f, 0.600f, 0.720f};
    static final float[] NIGHT_Z = {0.0003f, 0.0004f, 0.0007f}, NIGHT_H = {0.0080f, 0.0100f, 0.0170f};
    static final float[] DUSK_Z = {0.016f, 0.014f, 0.034f}, DUSK_H = {0.150f, 0.085f, 0.135f}, DUSK_SUN = {0.400f, 0.160f, 0.200f};
    static final float[] GLARE_SUN = {1.0f, 0.94f, 0.82f}, GLARE_MOON = {0.55f, 0.65f, 0.85f};
    static final float[] LUMA = {0.2126f, 0.7152f, 0.0722f};

    /** the sun's direction for vanilla's timeOfDay (0 = noon) and a sun path rotation (degrees) */
    public static void sunDir(double timeOfDay, double rotDeg, float[] out) {
        double a = timeOfDay * Math.PI * 2.0, r = Math.toRadians(rotDeg);
        out[0] = (float) -Math.sin(a);
        out[1] = (float) (Math.cos(a) * Math.cos(r));
        out[2] = (float) (-Math.cos(a) * Math.sin(r));
    }

    // ------------------------------------------------------------------------------------------------ octahedral

    public static float[] octEncode(float x, float y, float z) {
        float s = Math.abs(x) + Math.abs(y) + Math.abs(z);
        float px = x / s, pz = z / s;
        if (y / s < 0f) {
            float nx = (1f - Math.abs(pz)) * (px >= 0f ? 1f : -1f);
            float nz = (1f - Math.abs(px)) * (pz >= 0f ? 1f : -1f);
            px = nx;
            pz = nz;
        }
        return new float[]{px * 0.5f + 0.5f, pz * 0.5f + 0.5f};
    }

    public static float[] octDecode(float u, float v) {
        float px = u * 2f - 1f, pz = v * 2f - 1f;
        float y = 1f - Math.abs(px) - Math.abs(pz);
        if (y < 0f) {
            float nx = (1f - Math.abs(pz)) * (px >= 0f ? 1f : -1f);
            float nz = (1f - Math.abs(px)) * (pz >= 0f ? 1f : -1f);
            px = nx;
            pz = nz;
        }
        float l = (float) Math.sqrt(px * px + y * y + pz * pz);
        return new float[]{px / l, y / l, pz / l};
    }

    /** a texel index outside 0..n-1 folded back into the map (the edge mirrored about its midpoint) */
    public static int[] octWrap(int x, int y, int n) {
        if (x < 0) {
            x = -1 - x;
            y = n - 1 - y;
        } else if (x >= n) {
            x = 2 * n - 1 - x;
            y = n - 1 - y;
        }
        if (y < 0) {
            x = n - 1 - x;
            y = -1 - y;
        } else if (y >= n) {
            x = n - 1 - x;
            y = 2 * n - 1 - y;
        }
        return new int[]{x, y};
    }

    // ------------------------------------------------------------------------------------------------ radiance

    static float smoothstep(float e0, float e1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    static float hg(float mu, float g) {
        float k = 1f + g * g - 2f * g * mu;
        return (1f - g * g) / (12.566371f * k * (float) Math.sqrt(k));
    }

    static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** sky radiance (linear) along unit {@code d} for the sun direction {@code sun} and rain 0..1, into {@code out[0..2]} */
    public static void radiance(float[] d, float[] sun, float rain, float[] out) {
        float up = d[1], sh = sun[1];
        float day = smoothstep(-0.10f, 0.30f, sh);
        float q = sh / 0.16f;
        float dusk = (float) Math.exp(-q * q);
        float h = 1f - Math.min(1f, Math.max(0f, up));
        float t = (float) Math.pow(h, mix(mix(2f, 1f, day), 3f, dusk));
        float mu = d[0] * sun[0] + d[1] * sun[1] + d[2] * sun[2];
        float side = 0.5f + 0.5f * mu;
        float h2 = h * h;
        float sunset = dusk * side * side * side * h2 * h;
        float[] c = new float[3];
        for (int i = 0; i < 3; i++) {
            float zen = mix(mix(NIGHT_Z[i], DAY_Z[i], day), DUSK_Z[i], dusk * 0.8f);
            float hor = mix(mix(NIGHT_H[i], DAY_H[i], day), DUSK_H[i], dusk);
            c[i] = mix(mix(zen, hor, t), DUSK_SUN[i], sunset);
        }
        float l = c[0] * LUMA[0] + c[1] * LUMA[1] + c[2] * LUMA[2];
        float below = (float) Math.exp(Math.min(up, 0f) * 5f);
        float clear = 1f - 0.8f * rain;
        float gs = 0.20f * day * clear * hg(mu, 0.82f), gm = 0.010f * (1f - day) * clear * hg(-mu, 0.88f);
        for (int i = 0; i < 3; i++) {
            float v = mix(c[i], l * 0.7f, rain * 0.75f) * below;
            out[i] = v + GLARE_SUN[i] * gs + GLARE_MOON[i] * gm;
        }
    }

    // ------------------------------------------------------------------------------------------------ celestial quads

    /**
     * Where unit {@code d} hits vanilla's sun or moon quad: {x, y} texel in the celestial atlas (2 CELL x CELL), or null.
     * Sun uvs: local x / 60 + 0.5, local z / 60 + 0.5; moon cell: u = 0.5 - x / 40, v = 0.5 + z / 40 (vanilla's vertex uvs).
     */
    public static int[] celestialTexel(float[] d, float[] sun, int rotDeg) {
        double r = Math.toRadians(rotDeg);
        float ux = 0f, uy = (float) Math.sin(r), uz = (float) Math.cos(r);
        // z axis = cross(u, sun)
        float zx = uy * sun[2] - uz * sun[1], zy = uz * sun[0] - ux * sun[2], zz = ux * sun[1] - uy * sun[0];
        float dn = d[0] * sun[0] + d[1] * sun[1] + d[2] * sun[2];
        float qx = (d[0] * ux + d[1] * uy + d[2] * uz) / dn, qy = (d[0] * zx + d[1] * zy + d[2] * zz) / dn;
        if (dn > 0f && Math.max(Math.abs(qx), Math.abs(qy)) < SUN_HALF)
            return new int[]{Math.min((int) ((qx / 0.6f + 0.5f) * CELL), CELL - 1), Math.min((int) ((qy / 0.6f + 0.5f) * CELL), CELL - 1)};
        if (dn < 0f && Math.max(Math.abs(qx), Math.abs(qy)) < MOON_HALF)
            return new int[]{Math.min((int) ((0.5f + qx / 0.4f) * CELL), CELL - 1) + CELL, Math.min((int) ((0.5f - qy / 0.4f) * CELL), CELL - 1)};
        return null;
    }
}
