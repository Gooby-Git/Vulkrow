package dev.elemore.vulkrow.nav.water;

import dev.elemore.vulkrow.nav.sky.SkyModel;

/**
 * the No-RT water surface re-shade, Minecraft-free CPU twin of
 * {@code deferred/water_apply.frag}: the same formulas in the same order, so WaterReplay can compare GPU pixels with this
 * class within 2/255.
 * <p>
 * Own formulation (no Complementary code; the shipped Navidson option values are tuning targets only):
 * <ul>
 *   <li>vanilla's lit, fogged water texel W is recovered from the colour before (C_o) and after (C_t) the translucent
 *       layer: C_t = W a + C_o (1 - a), a = {@link #VANILLA_ALPHA} (vanilla's water textures have this alpha on every texel);</li>
 *   <li>body colour S = W x tint (Navidson WATERCOLOR_MODE 2 / WATERCOLOR_B 120: bluer than vanilla);</li>
 *   <li>opacity by Beer-Lambert over the thickness t along the view ray (surface to the floor behind it):
 *       a' = 1 - (1 - a0) exp(-sigma t); nothing behind (sky / far) = opaque;</li>
 *   <li>wave normal (up-facing water only): a sum of five sines on a 64-block torus (integer wave vectors, so the camera's
 *       block can wrap mod 64 without a seam) and a 600 s time torus, sampled at 1/16-block cells (Navidson's pixelated
 *       water); slope = sum A_i cos(phase_i) along the wave direction, normal = normalize(-bump g.x, 1, -bump g.z);</li>
 *   <li>Schlick 1994 Fresnel with F0 = 0.02 (water, n = 1.33); reflection = the sky function
 *       ({@link SkyModel#radiance}) along the reflected ray (mirrored above the horizon) + a sun glint, to display with the
 *       sky segment's 1/2.2 and its fog-colour horizon band, then vanilla's fog at the surface distance;</li>
 *   <li>out = mix(mix(C_o, S, a'), reflection, F x (0.5 + 0.5 max(n.y, 0))).</li>
 *   <li> caustics: C_o of the floor behind the water is brightened by an own animated line network (two layers of
 *       warped sine lines, periods 4 and 8 blocks on the 64-block torus, 1/16-block cells) x daylight x (1 - rain), faded by
 *       the vertical water depth: C_o' = C_o (1 + k c exp(-0.15 depth));</li>
 *   <li> foam: on up-facing water whose floor is closer than a per-cell threshold (foamDepth x 0.6..1.4, integer hash of
 *       the 1/16 cell), mix toward a foam white lit like W; the reflection fades under the foam;</li>
 *   <li> camera under water: the surface from below shows Snell's window (beyond the critical angle, cos 0.6585 for
 *       n = 1.33, total internal reflection = the deep water colour), submerged geometry gets the caustics, and every pixel
 *       is absorbed per channel toward vanilla's water fog colour: out = mix(fog, base, exp(-sigma_rgb dist)) (red first).</li>
 * </ul>
 */
public final class WaterModel {
    private WaterModel() {}

    /** alpha of every texel of vanilla's water_still / water_flow (180 / 255) */
    public static final float VANILLA_ALPHA = 180f / 255f;
    public static final float F0 = 0.02f;
    /** wave set: integer wave vectors (a, b) on a {@value #TORUS}-block torus, slope amplitude, cycles per {@value #TIME_TORUS} s */
    public static final int TORUS = 64;
    public static final float TIME_TORUS = 600f;
    static final int[][] K = {{3, 1}, {-2, 5}, {7, -4}, {-11, -6}, {17, 9}};
    static final float[] AMP = {0.30f, 0.22f, 0.12f, 0.07f, 0.04f};
    static final float[] CYCLES = {70f, 95f, 150f, 230f, 330f};
    /** pixel cells per block of the wave pattern (Navidson's texel-snapped water) */
    public static final float CELLS = 16f;

    /** tunable look values (one frame block); defaults = tuning targets for the Iris + Navidson pairs */
    public static final class Look {
        public float surfaceAlpha = 0.55f, extinction = 0.15f, bump = 0.35f, glint = 1.2f, reflect = 1f;
        public final float[] tint = {0.80f, 0.88f, 1.06f};
        /** foam depth (blocks) and strength, caustic strength, under-water extinction per channel (per block) */
        public float foamDepth = 0.6f, foam = 0.7f, caustics = 0.6f;
        public final float[] absorb = {0.060f, 0.022f, 0.016f};
    }

    /** cos of the critical angle under water (n = 1.33): sqrt(1 - 1 / 1.33^2) */
    public static final float COS_CRITICAL = 0.6585f;
    static final int[] CAUSTIC_CYCLES = {40, 55, 33, 47};

    /** one frame's scene values */
    public static final class Frame {
        /** camera block (integer) and fraction; only (block mod 64) + fraction matters */
        public int camBlockX, camBlockZ;
        public float camFracX, camFracZ;
        /** seconds, any range (wrapped to the time torus) */
        public double time;
        public final float[] sun = {0, 1, 0};
        public float rain;
        /** 1 = the overworld sky reflects, 0 = only the fog colour (Nether, End) */
        public float sky = 1f;
        /** the camera is under water */
        public boolean under;
        /** rain amount for wetness 0..1 (vanilla rain level x the camera's biome rains, eased over seconds) */
        public float wetRain;
        /** sky segment's horizon band and its strength (SkyChain.Settings fogBand / fogStrength) */
        public float fogBand = 0.22f, fogStrength = 1f;
        /** vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour rgba */
        public float fogStart = 1e9f, fogEnd = 2e9f, fogShape;
        public final float[] fogColor = {0.75f, 0.85f, 1f, 1f};

        /** time wrapped to the time torus (what the block carries) */
        public float wrappedTime() {
            return (float) (time - Math.floor(time / TIME_TORUS) * TIME_TORUS);
        }
    }

    static float smoothstep(float e0, float e1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** vanilla linear fog factor (fog.glsl linear_fog x colour alpha) */
    public static float fogFactor(float dist, Frame f) {
        if (dist <= f.fogStart) return 0f;
        return (dist < f.fogEnd ? smoothstep(f.fogStart, f.fogEnd, dist) : 1f) * f.fogColor[3];
    }

    /** the wave normal at the camera-relative surface point {@code p} (up-facing water) */
    public static float[] waveNormal(float[] p, Frame f, Look look) {
        float x = (f.camBlockX & (TORUS - 1)) + f.camFracX + p[0], z = (f.camBlockZ & (TORUS - 1)) + f.camFracZ + p[2];
        x = (float) Math.floor(x * CELLS) / CELLS + 0.5f / CELLS;
        z = (float) Math.floor(z * CELLS) / CELLS + 0.5f / CELLS;
        float t = f.wrappedTime();
        float gx = 0, gz = 0;
        for (int i = 0; i < K.length; i++) {
            float a = K[i][0], b = K[i][1];
            float ph = 6.2831855f * ((a * x + b * z) / TORUS + CYCLES[i] * t / TIME_TORUS);
            float c = AMP[i] * (float) Math.cos(ph) / (float) Math.sqrt(a * a + b * b);
            gx += c * a;
            gz += c * b;
        }
        return normalize(-look.bump * gx, 1f, -look.bump * gz);
    }

    static float[] normalize(float x, float y, float z) {
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / l, y / l, z / l};
    }

    /** Schlick Fresnel for the cosine between the view ray (reversed) and the normal */
    public static float fresnel(float cos) {
        float m = 1f - Math.min(1f, Math.max(0f, cos));
        float m2 = m * m;
        return F0 + (1f - F0) * m2 * m2 * m;
    }

    /** display colour (0..1) of the sky reflected along unit {@code r} (r.y >= 0) */
    public static float[] reflection(float[] r, Frame f, Look look) {
        float[] c = new float[3];
        if (f.sky > 0.5f) {
            SkyModel.radiance(r, f.sun, f.rain, c);
            float mu = Math.max(0f, r[0] * f.sun[0] + r[1] * f.sun[1] + r[2] * f.sun[2]);
            float day = smoothstep(-0.10f, 0.30f, f.sun[1]);
            float g = look.glint * day * (1f - f.rain) * (float) Math.pow(mu, 600.0);
            float h = 1f - smoothstep(-0.02f, Math.max(f.fogBand, 1e-3f), r[1]);
            for (int i = 0; i < 3; i++) {
                float o = (float) Math.pow(Math.max(c[i] + g * GLINT[i], 0f), 1.0 / 2.2);
                c[i] = mix(o, f.fogColor[i], h * f.fogStrength);
            }
        } else {
            for (int i = 0; i < 3; i++) c[i] = f.fogColor[i];
        }
        return c;
    }

    static final float[] GLINT = {1.0f, 0.92f, 0.78f};

    static float line(float u) {
        float a = 1f - Math.abs((float) Math.sin(u));
        float a2 = a * a, a4 = a2 * a2;
        return a4 * a4;
    }

    /** caustic line network 0..1 at a camera-relative point (world xz on the 64-block torus, 1/16 cells) */
    public static float caustic(float[] p, Frame f) {
        float x = (f.camBlockX & (TORUS - 1)) + f.camFracX + p[0], z = (f.camBlockZ & (TORUS - 1)) + f.camFracZ + p[2];
        x = (float) Math.floor(x * CELLS) / CELLS + 0.5f / CELLS;
        z = (float) Math.floor(z * CELLS) / CELLS + 0.5f / CELLS;
        float t = 6.2831855f * f.wrappedTime() / TIME_TORUS;
        float qx = 6.2831855f * x / 4f, qz = 6.2831855f * z / 4f;
        float u = qx + 1.5f * (float) Math.sin(qz + CAUSTIC_CYCLES[0] * t), v = qz + 1.5f * (float) Math.sin(qx - CAUSTIC_CYCLES[1] * t);
        float c1 = 0.5f * (line(u) + line(v));
        float rx = 6.2831855f * (x + z) / 8f, rz = 6.2831855f * (x - z) / 8f;
        float u2 = rx + 1.5f * (float) Math.sin(rz - CAUSTIC_CYCLES[2] * t), v2 = rz + 1.5f * (float) Math.sin(rx + CAUSTIC_CYCLES[3] * t);
        float c2 = 0.5f * (line(u2) + line(v2));
        return 0.5f * (c1 + c2);
    }

    /** integer hash of the 1/16 cell of a camera-relative point (world xz on the torus) to 0..1; the shader repeats it */
    public static float cellHash(float[] p, Frame f) {
        float x = (f.camBlockX & (TORUS - 1)) + f.camFracX + p[0], z = (f.camBlockZ & (TORUS - 1)) + f.camFracZ + p[2];
        int cx = (int) Math.floor(x * CELLS) & (TORUS * (int) CELLS - 1), cz = (int) Math.floor(z * CELLS) & (TORUS * (int) CELLS - 1);
        int h = cx * 0x27d4eb2d ^ cz * 0x165667b1;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFF) / 65535f;
    }

    static float day(Frame f) {
        return smoothstep(-0.10f, 0.30f, f.sun[1]);
    }

    /**
     * One water pixel seen from above. {@code co}, {@code ct}: rgb 0..1 before / after the translucent layer; {@code ps}:
     * camera-relative surface point; {@code pf}: camera-relative floor point behind it along the same ray (null = none);
     * {@code n}: the surface's geometric normal (facing the camera). Returns rgb 0..1.
     */
    public static float[] shade(float[] co, float[] ct, float[] ps, float[] pf, float[] n, Frame f, Look look) {
        float dist = (float) Math.sqrt(ps[0] * ps[0] + ps[1] * ps[1] + ps[2] * ps[2]);
        float[] v = {ps[0] / dist, ps[1] / dist, ps[2] / dist};
        float opacity = 1f, causticGain = 0f, foam = 0f;
        if (pf != null) {
            float floorDist = (float) Math.sqrt(pf[0] * pf[0] + pf[1] * pf[1] + pf[2] * pf[2]);
            opacity = 1f - (1f - look.surfaceAlpha) * (float) Math.exp(-look.extinction * Math.max(floorDist - dist, 0f));
            float depthV = Math.max(ps[1] - pf[1], 0f);
            causticGain = look.caustics * caustic(pf, f) * day(f) * (1f - f.rain) * (float) Math.exp(-0.15f * depthV);
            if (n[1] > 0.9f) {
                float th = look.foamDepth * (0.6f + 0.8f * cellHash(ps, f));
                float q = Math.min(1f, Math.max(0f, 1f - depthV / th));
                foam = q * q * look.foam;
            }
        }
        float[] nn = n[1] > 0.9f ? waveNormal(ps, f, look) : n;
        float vn = v[0] * nn[0] + v[1] * nn[1] + v[2] * nn[2];
        float[] r = {v[0] - 2f * vn * nn[0], Math.abs(v[1] - 2f * vn * nn[1]), v[2] - 2f * vn * nn[2]};
        float fr = fresnel(-vn) * look.reflect * (0.5f + 0.5f * Math.max(n[1], 0f)) * (1f - foam);
        float[] refl = reflection(r, f, look);
        float fog = fogFactor(fogDist(ps, f), f);
        float[] w = new float[3];
        for (int i = 0; i < 3; i++) w[i] = Math.min(1f, Math.max(0f, (ct[i] - co[i] * (1f - VANILLA_ALPHA)) / VANILLA_ALPHA));
        float lw = Math.min(1f, Math.max(0.05f, 2.5f * (0.2126f * w[0] + 0.7152f * w[1] + 0.0722f * w[2])));
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            float s = Math.min(1f, w[i] * look.tint[i]);
            float c = Math.min(1f, co[i] * (1f + causticGain));
            float body = mix(mix(c, s, opacity), FOAM[i] * lw, foam);
            float rf = mix(refl[i], f.fogColor[i], fog);
            out[i] = Math.min(1f, Math.max(0f, mix(body, rf, fr)));
        }
        return out;
    }

    static final float[] FOAM = {0.90f, 0.95f, 1.0f};

    public static float fogDist(float[] p, Frame f) {
        return f.fogShape < 0.5f ? (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2])
                : Math.max((float) Math.sqrt(p[0] * p[0] + p[2] * p[2]), Math.abs(p[1]));
    }

    /**
     * , camera under water: one pixel. {@code ct}: rgb after the translucent layer; {@code p}: its camera-relative point
     * (null = sky / nothing); {@code waterSurface}: the pixel's front translucent surface is water, normal {@code n} (facing
     * the camera). Returns rgb 0..1.
     */
    public static float[] shadeUnder(float[] ct, float[] p, boolean waterSurface, float[] n, Frame f, Look look) {
        float[] base = ct.clone();
        float dist = Float.POSITIVE_INFINITY;
        if (p != null) {
            dist = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
            if (waterSurface) {
                float cos = -(p[0] * n[0] + p[1] * n[1] + p[2] * n[2]) / dist;
                float tir = cos >= COS_CRITICAL ? fresnel((cos - COS_CRITICAL) / (1f - COS_CRITICAL)) : 1f;
                for (int i = 0; i < 3; i++) base[i] = mix(ct[i], f.fogColor[i] * 0.6f, tir);
            } else {
                float g = look.caustics * caustic(p, f) * day(f) * (1f - f.rain);
                for (int i = 0; i < 3; i++) base[i] = Math.min(1f, ct[i] * (1f + g));
            }
        }
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            float t = Float.isInfinite(dist) ? 0f : (float) Math.exp(-look.absorb[i] * dist);
            out[i] = Math.min(1f, Math.max(0f, mix(f.fogColor[i], base[i], t)));
        }
        return out;
    }
}
