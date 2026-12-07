package dev.elemore.vulkrow.nav.water;

/**
 * rain wetness and puddles on opaque terrain, Minecraft-free CPU twin of
 * {@code deferred/wet_apply.frag} (same formulas, same order; WaterReplay compares within 2/255).
 * <p>
 * Own formulation (Navidson RAIN_PUDDLES 1 as the tuning target, no Complementary code):
 * <ul>
 *   <li>wet = rain x exposure x (1 - fog); rain = the frame's smoothed rain amount (vanilla rain level x "the camera's
 *       biome rains", eased over seconds so surfaces dry slowly); exposure = smoothstep(0.86, 0.97, sky light of the texel)
 *       (only what is under the open sky gets wet);</li>
 *   <li>puddles on up-facing texels: a world-anchored two-octave value noise (lattice 2 and 0.5 blocks on the 64-block
 *       torus, sampled at 1/16-block cells: Navidson's pixel look), mask = smoothstep(cov, cov + 0.12, noise) x wet;</li>
 *   <li>draw 1 (MULTIPLY): factor = 1 - dark x wet - 0.25 x mask (wet ground is darker, puddles more so);</li>
 *   <li>draw 2 (ALPHA): the sky reflected straight up the view ray (WaterModel.reflection, flat water), alpha =
 *       Schlick(F0 0.02) x mask x strength.</li>
 * </ul>
 */
public final class WetModel {
    private WetModel() {}

    public static final class Look {
        public float dark = 0.30f, puddles = 1f, coverage = 0.58f;
    }

    static float smoothstep(float e0, float e1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    static int hash(int x, int z) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return h;
    }

    static float lattice(int x, int z) {
        return (hash(x, z) & 0xFFFF) / 65535f;
    }

    /** value noise with lattice spacing {@code s} blocks (64 / s cells around the torus) at torus coordinates (x, z) */
    static float valueNoise(float x, float z, float s, int cellsMask) {
        float gx = x / s, gz = z / s;
        int ix = (int) Math.floor(gx), iz = (int) Math.floor(gz);
        float fx = gx - ix, fz = gz - iz;
        fx = fx * fx * (3f - 2f * fx);
        fz = fz * fz * (3f - 2f * fz);
        float a = lattice(ix & cellsMask, iz & cellsMask), b = lattice(ix + 1 & cellsMask, iz & cellsMask);
        float c = lattice(ix & cellsMask, iz + 1 & cellsMask), d = lattice(ix + 1 & cellsMask, iz + 1 & cellsMask);
        float ab = a + (b - a) * fx, cd = c + (d - c) * fx;
        return ab + (cd - ab) * fz;
    }

    /** puddle noise 0..1 at a camera-relative point (world xz on the 64-block torus, 1/16 cells) */
    public static float puddleNoise(float[] p, WaterModel.Frame f) {
        float x = (f.camBlockX & (WaterModel.TORUS - 1)) + f.camFracX + p[0], z = (f.camBlockZ & (WaterModel.TORUS - 1)) + f.camFracZ + p[2];
        x = (float) Math.floor(x * WaterModel.CELLS) / WaterModel.CELLS + 0.5f / WaterModel.CELLS;
        z = (float) Math.floor(z * WaterModel.CELLS) / WaterModel.CELLS + 0.5f / WaterModel.CELLS;
        return (valueNoise(x, z, 2f, 31) + 0.35f * valueNoise(x, z, 0.5f, 127)) / 1.35f;
    }

    /** wetness 0..1 of a terrain texel (sky light 0..1) at camera-relative {@code p}; {@code rain} = the frame's amount */
    public static float wet(float rain, float skyLight, float[] p, WaterModel.Frame f) {
        float fog = WaterModel.fogFactor(WaterModel.fogDist(p, f), f);
        return rain * smoothstep(0.86f, 0.97f, skyLight) * (1f - fog);
    }

    /** puddle mask 0..1 (up-facing texels only) */
    public static float puddle(float wet, float[] n, float[] p, WaterModel.Frame f, Look look) {
        if (n[1] <= 0.9f || wet <= 0f) return 0f;
        float m = puddleNoise(p, f);
        return smoothstep(look.coverage, look.coverage + 0.12f, m) * wet;
    }

    /** the MULTIPLY factor of draw 1 */
    public static float factor(float wet, float mask, Look look) {
        return 1f - look.dark * wet - 0.25f * mask;
    }

    /** draw 2: rgba (rgb = reflected sky, a = Fresnel x mask x strength) */
    public static float[] reflection(float mask, float[] p, WaterModel.Frame f, WaterModel.Look wl, Look look) {
        float d = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        float[] r = {p[0] / d, Math.abs(p[1] / d), p[2] / d};
        float[] c = WaterModel.reflection(r, f, wl);
        float fog = WaterModel.fogFactor(WaterModel.fogDist(p, f), f);
        float a = WaterModel.fresnel(-p[1] / d) * mask * look.puddles;
        return new float[]{c[0] + (f.fogColor[0] - c[0]) * fog, c[1] + (f.fogColor[1] - c[1]) * fog, c[2] + (f.fogColor[2] - c[2]) * fog, a};
    }
}
