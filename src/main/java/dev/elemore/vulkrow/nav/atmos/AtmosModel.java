// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.nav.atmos;

import dev.elemore.vulkrow.nav.light.LightModel;

import java.nio.ByteBuffer;

/**
 * the No-RT atmosphere, Minecraft-free: the per-frame block, the parameter rules,
 * and a CPU twin of deferred/atmos_apply.frag that the offline tests compare the GPU against pixel for pixel.
 * <p>
 * One full-screen draw at WORLD_END writes {@code (L, T)} with Blend.UNDER, so the scene becomes {@code L + scene x T}:
 * <ol>
 *   <li>light shafts: single scattering of the sun / moon along the view ray, the visibility of each sample read from the
 *       No-RT shadow map(s) (the cascades, or Navidson's one distorted map), Henyey-Greenstein phase, squared step
 *       distribution (dense near the eye) with a per-pixel, per-frame dither that FSR's accumulation resolves (published
 *       method: shadow-map-marched single scattering, Mitchell 2004 / Wronski 2014; own formulation and constants);</li>
 *   <li>coloured light fog: the coloured light volume (nearest voxel) marched along the near part of the ray: the air
 *       around torches, lanterns and lava glows in their hue (own);</li>
 *   <li>the height fog ({@link #heightFogAmount}; rt/height_fog.glsl) in the Overworld while Distant Terrain draws, as the mist
 *       did (moves it here: one draw, no extra copy);</li>
 *   <li>Nether and End haze: the same height-integrated fog law in each dimension's own colour (own constants);</li>
 *   <li>Navidson's fog wall (NvFogWall: border-fog distance, softness in percent), off by default.</li>
 * </ol>
 * Order of the composition: shafts and light fog first (they are near), then the distance fogs over them.
 */
public final class AtmosModel {
    private AtmosModel() {}

    public static final int BLOCK_BYTES = 208, PUSH_BYTES = 80;
    public static final int DIM_OVERWORLD = 0, DIM_NETHER = 1, DIM_END = 2;
    /** flags (camBlock.w high bits are the dimension; flags live in cs.w) */
    public static final int F_SHADOWS = 1, F_VOLUME = 2, F_NAVIDSON = 4;
    public static final int MAX_STEPS = 32;

    /** tuned constants (by eye; -Dvulkrow.nav.atmos.* for tuning runs) */
    public static final float SHAFT_SIGMA = prop("shaftSigma", 0.0025f), SHAFT_G = prop("shaftG", 0.5f), SHAFT_PHASE_MIX = 0.7f,
            SHAFT_RANGE = prop("shaftRange", 64f), LIGHT_FOG_SIGMA = prop("lightFogSigma", 0.06f), LIGHT_FOG_RANGE = prop("lightFogRange", 24f),
            LIGHT_FOG_EXP = prop("lightFogExp", 3f);
    public static final int SHAFT_STEPS = (int) prop("shaftSteps", 12f), LIGHT_FOG_STEPS = (int) prop("lightFogSteps", 8f);

    static float prop(String k, float d) {
        return Float.parseFloat(System.getProperty("vulkrow.nav.atmos." + k, Float.toString(d)));
    }

    /** One frame's inputs (the game side fills it; the harness sets it by hand). */
    public static final class Frame {
        public int camBlockX, camBlockY, camBlockZ, dimension;
        public float camFracX, camFracY, camFracZ, time;
        public int csX, csY, csZ, flags;
        /** display fog colour; height-fog overall opacity (0 = off) */
        public final float[] fog = new float[3];
        public float fogOpacity;
        /**
         * Height fog parameters (rt/height_fog.glsl, {@link #heightFogAmount}; the look fills them from RtLookModel's defaults):
         * layer base altitude, scale height above it, extinction per block below it, start distance, patchiness 0..1, far-haze
         * amount and distance, rain level 0..1. All zero = off.
         */
        public float fogBase, fogThickness, fogDensity, fogStart, fogPatchiness, fogHazeAmount, fogHazeDist, fogWeather;
        /** fog wall distance (0 = off) and softness fraction */
        public float wall, wallSoft = 0.8f;
        /** Nether / End haze: extinction per block, height H, opacity cap, layer base y; colour */
        public float dimExt, dimHeight = 24, dimCap, dimBase;
        public final float[] dimColour = new float[3];
        /** shafts: strength (0 = off), scattering per block, range, HG g; light colour (display); extinction per block */
        public float shaftStrength, shaftSigma = SHAFT_SIGMA, shaftRange = SHAFT_RANGE, shaftG = SHAFT_G, shaftExt;
        public final float[] shaftColour = new float[3];
        /** light fog: strength (0 = off), range, scattering per block, level exponent */
        public float lightFog, lightFogRange = LIGHT_FOG_RANGE, lightFogSigma = LIGHT_FOG_SIGMA, lightFogExp = LIGHT_FOG_EXP;
        public int shaftSteps = SHAFT_STEPS, lightFogSteps = LIGHT_FOG_STEPS;
        /** 0..1, added to the per-pixel dither (golden-ratio sequence over frames) */
        public float ditherOffset;

        /** true when the draw changes nothing (it is skipped) */
        public boolean idle() {
            boolean shafts = shaftStrength > 0 && (flags & F_SHADOWS) != 0;
            boolean lf = lightFog > 0 && (flags & F_VOLUME) != 0;
            boolean mist = fogOpacity > 0 && dimension == DIM_OVERWORLD;
            boolean dim = dimCap > 0 && (dimension == DIM_NETHER || dimension == DIM_END);
            boolean w = wall > 0 && dimension == DIM_OVERWORLD;
            return !shafts && !lf && !mist && !dim && !w;
        }
    }

    /** the std430 block of atmos_apply.frag (binding 0) */
    public static void writeBlock(ByteBuffer b, Frame f) {
        b.clear();
        b.putFloat(0, f.camFracX).putFloat(4, f.camFracY).putFloat(8, f.camFracZ).putFloat(12, f.time);
        b.putInt(16, f.camBlockX).putInt(20, f.camBlockY).putInt(24, f.camBlockZ).putInt(28, f.dimension);
        b.putInt(32, f.csX).putInt(36, f.csY).putInt(40, f.csZ).putInt(44, f.flags);
        b.putFloat(48, f.fog[0]).putFloat(52, f.fog[1]).putFloat(56, f.fog[2]).putFloat(60, f.fogOpacity);
        b.putFloat(64, f.fogBase).putFloat(68, f.fogThickness).putFloat(72, f.fogDensity).putFloat(76, f.fogStart);
        b.putFloat(80, f.fogPatchiness).putFloat(84, f.fogHazeAmount).putFloat(88, f.fogHazeDist).putFloat(92, f.fogWeather);
        b.putFloat(96, f.wall).putFloat(100, f.wallSoft).putFloat(104, 0).putFloat(108, 0);
        b.putFloat(112, f.dimExt).putFloat(116, f.dimHeight).putFloat(120, f.dimCap).putFloat(124, f.dimBase);
        b.putFloat(128, f.dimColour[0]).putFloat(132, f.dimColour[1]).putFloat(136, f.dimColour[2]).putFloat(140, 0);
        b.putFloat(144, f.shaftStrength).putFloat(148, f.shaftSigma).putFloat(152, f.shaftRange).putFloat(156, f.shaftG);
        b.putFloat(160, f.shaftColour[0]).putFloat(164, f.shaftColour[1]).putFloat(168, f.shaftColour[2]).putFloat(172, f.shaftExt);
        b.putFloat(176, f.lightFog).putFloat(180, f.lightFogRange).putFloat(184, f.lightFogSigma).putFloat(188, f.lightFogExp);
        b.putFloat(192, f.shaftSteps).putFloat(196, f.lightFogSteps).putFloat(200, f.ditherOffset).putFloat(204, 0);
        b.position(0).limit(BLOCK_BYTES);
    }

    // ------------------------------------------------------------------------------------------------ parameter rules

    /**
     * Shaft scattering per block for the conditions: thin by day in the open (no grey veil over a sunny view), thicker with
     * a low sun and when the eye is out of the sky (caves, forests, interiors: the beams through openings are the point),
     * thinner in rain. {@code sunHeight} = sin of the light's elevation, {@code eyeSky} 0..1 eased, {@code rain} 0..1.
     */
    public static float shaftSigma(float base, float sunHeight, float eyeSky, float rain) {
        float lowSun = 1f - smooth(0.10f, 0.60f, Math.abs(sunHeight));
        return base * (0.4f + 0.6f * lowSun) * (1f + 1.5f * (1f - eyeSky)) * (1f - 0.7f * rain);
    }

    /** the shaft light colour (display): the sun warm white, orange near the horizon; the moon cool and dim */
    public static float[] shaftColour(float sunHeight, boolean moon, float rain) {
        float[] c;
        if (moon) c = new float[]{0.30f, 0.38f, 0.62f};
        else {
            float t = smooth(0.02f, 0.35f, sunHeight);
            c = new float[]{1.0f, mix(0.55f, 0.92f, t), mix(0.25f, 0.80f, t)};
        }
        float k = 1f - 0.85f * rain;
        for (int i = 0; i < 3; i++) c[i] *= k;
        return c;
    }

    // ------------------------------------------------------------------------------------------------ CPU twin (shader maths)

    /** the shadow side the twin needs: visibility of a camera-relative air point (1 lit, 0 shadowed) */
    public interface AirVisibility {
        float at(float x, float y, float z);
    }

    /** the light volume side: the light word at a world block, or 0 (outside / not uploaded) */
    public interface Volume {
        int word(int x, int y, int z);
    }

    /** interleaved gradient noise of pixel centre (x + 0.5, y + 0.5), as the shader's gl_FragCoord */
    public static float dither(int x, int y, float offset) {
        float fx = x + 0.5f, fy = y + 0.5f;
        float n = fract(52.9829189f * fract(fx * 0.06711056f + fy * 0.00583715f));
        return fract(n + offset);
    }

    /** Henyey-Greenstein x 4 pi (isotropic = 1) */
    public static float hg4pi(float cosT, float g) {
        float d = 1f + g * g - 2f * g * cosT;
        return (1f - g * g) / (d * (float) Math.sqrt(d));
    }

    // ------------------------------------------------------------------------------------------------ height fog (twin of rt/height_fog.glsl)

    /** the callers' clock wraps every hour of game time ((game time % 72000 ticks) / 20 s); the drift closes a circle per period */
    public static final float HF_TIME_PERIOD = 3600f, HF_DRIFT_RATE = 0.0017453292f;
    /** lattices (1 / cell size), drift circle radii (blocks), swings at full patchiness, rain response (the shader's constants) */
    public static final float HF_LUMP_CELL = 0.013888889f, HF_PATCH_CELL = 0.033333335f, HF_LUMP_DRIFT = 40f, HF_PATCH_DRIFT = 28f,
            HF_LUMP_SWING = 0.35f, HF_PATCH_SWING = 0.35f, HF_RAIN_DENSITY = 0.83f, HF_RAIN_HAZE = 2.45f;
    static final int HF_SEED_LUMP = 0x6d2b79f5, HF_SEED_PATCH = 0x1b873593;

    /** the shader's hfMix: two-round xor-shift-multiply integer mixer (lowbias32, Chris Wellons, public domain) */
    static int hfMix(int x) {
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        x ^= x >>> 16;
        return x;
    }

    /** the shader's hfLattice: [0, 1) for an integer lattice point and a seed */
    static float hfLattice(int cx, int cy, int seed) {
        int h = hfMix(cy ^ hfMix(cx ^ seed));
        return (h >>> 8) * (1f / 16777216f);
    }

    /** the shader's hfNoise: smooth value noise in [0, 1) */
    public static float hfNoise(float x, float y, int seed) {
        float ix = (float) Math.floor(x), iy = (float) Math.floor(y);
        float fx = x - ix, fy = y - iy;
        float ux = fx * fx * (3f - 2f * fx), uy = fy * fy * (3f - 2f * fy);
        int cx = (int) ix, cy = (int) iy;
        float a = hfLattice(cx, cy, seed), b = hfLattice(cx + 1, cy, seed);
        float d = hfLattice(cx, cy + 1, seed), e = hfLattice(cx + 1, cy + 1, seed);
        float lo = a + (b - a) * ux, hi = d + (e - d) * ux;
        return lo + (hi - lo) * uy;
    }

    static float hfColumn(float y, float base, float h) {
        return y < base ? y - base - h : -h * (float) Math.exp((base - y) / h);
    }

    /** mean relative density of the layer along a straight ray between heights y0 and y1 (closed-form integral over height) */
    public static float hfMeanDensity(float y0, float y1, float base, float h) {
        float dy = y1 - y0;
        if (abs(dy) > 0.05f) return (hfColumn(y1, base, h) - hfColumn(y0, base, h)) / dy;
        float ym = 0.5f * (y0 + y1);
        return ym < base ? 1f : (float) Math.exp((base - ym) / h);
    }

    /**
     * Height fog amount 0..1 (CPU twin of rt/height_fog.glsl heightFogAmount; the model is described there): world eye / point,
     * dist = view distance. Parameters from {@code f}: fogBase, fogThickness, fogDensity, fogStart, fogPatchiness, fogOpacity,
     * fogHazeAmount, fogHazeDist, fogWeather (rain level), time.
     */
    public static float heightFogAmount(Frame f, double ox, double oy, double oz, double px, double py, double pz, float dist) {
        return heightFogAmount(f.fogBase, f.fogThickness, f.fogDensity, f.fogStart, f.fogPatchiness, f.fogOpacity, f.fogHazeAmount,
                f.fogHazeDist, f.fogWeather, f.time, (float) px, (float) py, (float) pz, (float) oy, dist);
    }

    /** the same with the parameters spelled out (the RT block's knobs) and the point as floats (eye: only its height matters) */
    public static float heightFogAmount(float base0, float thickness, float density, float start0, float patchiness, float opacity,
                                        float hazeAmount, float hazeDistance, float weather, float time, float px, float py, float pz,
                                        float eyeY, float dist) {
        float start = Math.max(start0, 0f);
        if (!(opacity > 0f) || !(dist > start)) return 0f;
        float run = dist - start;
        float h = Math.max(thickness, 0.05f);
        float q = clamp01(patchiness);
        float w = clamp01(weather);
        float ph = time * HF_DRIFT_RATE;
        float cs = (float) Math.cos(ph), sn = (float) Math.sin(ph);
        float pax = (px + HF_LUMP_DRIFT * cs) * HF_LUMP_CELL, pay = (pz + HF_LUMP_DRIFT * sn) * HF_LUMP_CELL;
        float rx = px + HF_PATCH_DRIFT * -sn, ry = pz + HF_PATCH_DRIFT * cs;
        float pbx = (0.8f * rx - 0.6f * ry) * HF_PATCH_CELL, pby = (0.6f * rx + 0.8f * ry) * HF_PATCH_CELL;
        float lump = 2f * hfNoise(pax, pay, HF_SEED_LUMP) - 1f;
        float spot = 2f * hfNoise(pbx, pby, HF_SEED_PATCH) - 1f;
        float base = base0 + q * HF_LUMP_SWING * h * lump;
        float k = Math.max(density, 0f) * (1f + HF_RAIN_DENSITY * w) * (1f + q * HF_PATCH_SWING * spot);
        float depth = k * hfMeanDensity(eyeY, py, base, h) * run;
        float mist = Math.min(opacity, 1f) * (1f - (float) Math.exp(-depth));
        float x = run / Math.max(hazeDistance, 1f);
        float haze = clamp01(hazeAmount * (1f + HF_RAIN_HAZE * w)) * (1f - (float) Math.exp(-x * x));
        return mist + haze - mist * haze;
    }

    static float integral(float y, float base, float H) {
        return y < base ? y - base - H : -H * (float) Math.exp((base - y) / H);
    }

    /** Nether / End haze: the same height law (no patches), its own base, height, extinction and cap */
    public static float dimFog(Frame f, float camY, float ptY, float viewDist) {
        float H = f.dimHeight, base = f.dimBase;
        float density = abs(ptY - camY) > 0.5f ? (integral(ptY, base, H) - integral(camY, base, H)) / (ptY - camY) : (ptY < base ? 1f : (float) Math.exp((base - ptY) / H));
        float dist = Math.max(0f, viewDist - 8f);
        return (1f - (float) Math.exp(-dist * density * f.dimExt)) * f.dimCap;
    }

    /** Navidson's NvFogWall: 0 where the wall has not begun, 1 where it is solid (border-fog distance of a relative point) */
    public static float fogWall(Frame f, float x, float y, float z) {
        float l = Math.max((float) Math.sqrt(x * x + z * z), abs(y));
        return smooth(f.wall * (1f - f.wallSoft), f.wall, l);
    }

    /**
     * The shader's output {L.rgb, T} for one pixel: {@code dir} unit camera-relative ray, {@code dist} distance to the
     * surface (ignored for sky), {@code sky} the depth is the far plane, {@code light} unit direction toward the light
     * (the shadow block's), {@code jitter} = {@link #dither}.
     */
    public static float[] shade(Frame f, float[] dir, float dist, boolean sky, float[] light, float jitter, AirVisibility vis, Volume vol) {
        float[] L = new float[3];
        float T = 1f;
        if (f.shaftStrength > 0 && (f.flags & F_SHADOWS) != 0) {
            float tEnd = sky ? f.shaftRange : Math.min(dist, f.shaftRange);
            int n = Math.max(1, Math.min(MAX_STEPS, f.shaftSteps));
            float acc = 0f;
            for (int i = 0; i < n; i++) {
                float u = (i + jitter) / n;
                float t = tEnd * u * u;
                float dt = tEnd * (2 * i + 1) / (float) (n * n);
                acc += vis.at(dir[0] * t, dir[1] * t, dir[2] * t) * (float) Math.exp(-f.shaftExt * t) * dt;
            }
            float cosT = dir[0] * light[0] + dir[1] * light[1] + dir[2] * light[2];
            float ph = mix(1f, hg4pi(cosT, f.shaftG), SHAFT_PHASE_MIX);
            float k = f.shaftStrength * f.shaftSigma * ph * acc;
            for (int c = 0; c < 3; c++) L[c] += f.shaftColour[c] * k;
            T *= (float) Math.exp(-f.shaftExt * tEnd);
        }
        if (f.lightFog > 0 && (f.flags & F_VOLUME) != 0) {
            float tEnd = sky ? f.lightFogRange : Math.min(dist, f.lightFogRange);
            int n = Math.max(1, Math.min(MAX_STEPS, f.lightFogSteps));
            float[] acc = new float[3];
            for (int i = 0; i < n; i++) {
                float u = (i + jitter) / n;
                float t = tEnd * u * u;
                float dt = tEnd * (2 * i + 1) / (float) (n * n);
                float wx = f.camFracX + dir[0] * t, wy = f.camFracY + dir[1] * t, wz = f.camFracZ + dir[2] * t;
                int w = vol.word(f.camBlockX + (int) Math.floor(wx), f.camBlockY + (int) Math.floor(wy), f.camBlockZ + (int) Math.floor(wz));
                int lev = w & 240;
                if (lev == 0) continue;
                float e = (float) Math.pow(lev / 240f, f.lightFogExp) * dt;
                acc[0] += e * ((w >>> 8) & 255) / 255f;
                acc[1] += e * ((w >>> 16) & 255) / 255f;
                acc[2] += e * (w >>> 24) / 255f;
            }
            float k = f.lightFog * f.lightFogSigma;
            for (int c = 0; c < 3; c++) L[c] += acc[c] * k;
        }
        if (!sky) {
            float px = dir[0] * dist, py = dir[1] * dist, pz = dir[2] * dist;
            if (f.fogOpacity > 0 && f.dimension == DIM_OVERWORLD) {
                double ox = f.camBlockX + (double) f.camFracX, oy = f.camBlockY + (double) f.camFracY, oz = f.camBlockZ + (double) f.camFracZ;
                float m = clamp01(heightFogAmount(f, ox, oy, oz, ox + px, oy + py, oz + pz, dist));
                for (int c = 0; c < 3; c++) L[c] = L[c] * (1f - m) + f.fog[c] * m;
                T *= 1f - m;
            }
            if (f.dimCap > 0 && (f.dimension == DIM_NETHER || f.dimension == DIM_END)) {
                float camY = f.camBlockY + f.camFracY;
                float m = clamp01(dimFog(f, camY, camY + py, dist));
                for (int c = 0; c < 3; c++) L[c] = L[c] * (1f - m) + f.dimColour[c] * m;
                T *= 1f - m;
            }
            if (f.wall > 0 && f.dimension == DIM_OVERWORLD) {
                float w = fogWall(f, px, py, pz);
                for (int c = 0; c < 3; c++) L[c] = L[c] * (1f - w) + f.fog[c] * w;
                T *= 1f - w;
            }
        }
        return new float[]{L[0], L[1], L[2], T};
    }

    /** the light volume twin over LightModel's toroidal layout: {@code light} words, {@code tags} slot tags, camera section */
    public static Volume volume(int[] light, int[] tags, int csx, int csy, int csz) {
        return (x, y, z) -> {
            int sx = x >> 4, sy = y >> 4, sz = z >> 4;
            if (!LightModel.inVolume(sx, csx) || !LightModel.inVolume(sy, csy) || !LightModel.inVolume(sz, csz)) return 0;
            int t = tags[LightModel.slot(sx, sy, sz)];
            if ((t & LightModel.TAG_VALID) == 0 || (t & 0x3FFFFFFF) != LightModel.tagOf(sx, sy, sz)) return 0;
            return light[LightModel.index(x, y, z)];
        };
    }

    // ------------------------------------------------------------------------------------------------ helpers (shader twins)

    public static float smooth(float e0, float e1, float x) {
        float t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3 - 2 * t);
    }

    static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static float clamp01(float x) {
        return Math.max(0f, Math.min(1f, x));
    }

    static float abs(float x) {
        return Math.abs(x);
    }

    static float fract(float x) {
        return x - (float) Math.floor(x);
    }
}
