package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.nav.gbuffer.GBufferCompact;
import org.joml.Vector4f;

/**
 * CPU twin of light_resolve.comp (one G-buffer texel -> scene-referred light) and of the volume
 * sampling light_common.glsl shares with gi.trace. Pure; the harness navLightReplay compares the GPU against it.
 */
public final class ResolveModel {
    private ResolveModel() {}

    public static final int GB_VALID = 1, GB_EMISSIVE = 32;

    static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static float smoothstep(float a, float b, float x) {
        float t = clamp((x - a) / (b - a), 0, 1);
        return t * t * (3 - 2 * t);
    }

    public static float curveAt(float[] curve, float le) {
        float c = clamp(le, 0, 15);
        int i = Math.min((int) c, 14);
        float f = c - i;
        return curve[i] + (curve[i + 1] - curve[i]) * f;
    }

    /** light_common.glsl lvLookup: voxel index of block b, or -1 */
    static int lookup(int[] tags, int bx, int by, int bz, int[] cs) {
        int sx = bx >> 4, sy = by >> 4, sz = bz >> 4;
        if (!LightModel.inVolume(sx, cs[0]) || !LightModel.inVolume(sy, cs[1]) || !LightModel.inVolume(sz, cs[2])) return -1;
        int t = tags[LightModel.slot(sx, sy, sz)];
        if ((t & LightModel.TAG_VALID) == 0 || (t & 0x3FFFFFFF) != LightModel.tagOf(sx, sy, sz)) return -1;
        return LightModel.index(bx, by, bz);
    }

    /**
     * light_common.glsl volumeAt: rgb hue (max 1) + level 0..1 (normalised over the uploaded voxels) + boost in levels at a
     * camera-relative point; all zero when no light is in reach
     */
    public static float[] volumeAt(int[] words, int[] tags, LightChain.Settings s, float rx, float ry, float rz) {
        float[] f = {s.camFrac[0] + rx, s.camFrac[1] + ry, s.camFrac[2] + rz};
        int[] b0 = new int[3];
        float[] w1 = new float[3];
        for (int a = 0; a < 3; a++) {
            int base = s.camBlock[a] + (int) Math.floor(f[a]);
            float t = (f[a] - (float) Math.floor(f[a])) - 0.5f;
            int o = t < 0 ? 1 : 0;
            b0[a] = base - o;
            w1[a] = t + o;
        }
        float hr = 0, hg = 0, hb = 0, lsum = 0, wsum = 0, hsum = 0, bsum = 0;
        for (int i = 0; i < 8; i++) {
            int cx = i & 1, cy = i >> 1 & 1, cz = i >> 2 & 1;
            int n = lookup(tags, b0[0] + cx, b0[1] + cy, b0[2] + cz, s.cs);
            if (n < 0) continue;
            int p = words[n];
            float w = (cx == 1 ? w1[0] : 1 - w1[0]) * (cy == 1 ? w1[1] : 1 - w1[1]) * (cz == 1 ? w1[2] : 1 - w1[2]);
            lsum += w * (p & 240) / 240f;
            wsum += w;
            float we = (p & 240) == 0 ? 0 : w * LightModel.hueWeight(p & 240, p & 15);
            hsum += we;
            hr += we * (p >>> 8 & 255) / 255f;
            hg += we * (p >>> 16 & 255) / 255f;
            hb += we * (p >>> 24 & 255) / 255f;
            bsum += we * (p & 15);
        }
        if (lsum <= 1e-5f || hsum <= 0) return new float[5];
        hr /= hsum;
        hg /= hsum;
        hb /= hsum;
        float m = Math.max(Math.max(Math.max(hr, hg), hb), 1e-4f);
        return new float[]{hr / m, hg / m, hb / m, lsum / Math.max(wsum, 1e-5f), (bsum / hsum - 8f) * 0.5f};
    }

    /** light_common.glsl blockTint */
    public static float[] blockTint(LightChain.Settings s, float b, float[] v) {
        float[] t = s.blockColour.clone();
        if (v[3] > 0) {
            float w = v[3] / Math.max(Math.max(b, v[3]), 1e-5f);
            for (int c = 0; c < 3; c++) {
                float sat = t[c] + (v[c] - t[c]) * s.saturation;
                t[c] = t[c] + (sat - t[c]) * w;
            }
        }
        float m = Math.max(Math.max(Math.max(t[0], t[1]), t[2]), 1e-4f);
        return new float[]{t[0] / m, t[1] / m, t[2] / m};
    }

    static float lin(float s) {
        return (float) Math.pow(Math.max(s, 0), 2.2);
    }

    /**
     * light_resolve.comp for one texel: {@code g} = the three G-buffer words, {@code px, py} pixel, {@code d} depth,
     * {@code sun, ao} the shadow mask (1, 1 without one), {@code gi} the upsampled GI (null = off). Returns rgba.
     */
    public static float[] resolve(LightChain.Settings s, int[] g, int px, int py, int w, int h, float d, float sun, float ao0, float[] gi,
                                  int[] words, int[] tags) {
        return resolve(s, g, px, py, w, h, d, new float[]{sun, sun, sun}, ao0, gi, words, tags);
    }

    /** with the sun visibility per channel (the tinted mask's r, b, a = vis x transmission through translucent casters) */
    public static float[] resolve(LightChain.Settings s, int[] g, int px, int py, int w, int h, float d, float[] sun, float ao0, float[] gi,
                                  int[] words, int[] tags) {
        int flags = GBufferCompact.flags(g);
        if ((flags & GB_VALID) == 0) return new float[4];
        Vector4f p = new Vector4f((px + 0.5f) / w * 2 - 1, (py + 0.5f) / h * 2 - 1, d, 1).mul(s.invViewProj);
        float x = p.x / p.w, y = p.y / p.w, z = p.z / p.w;
        float[] n = GBufferCompact.normal(g);
        float[] a = GBufferCompact.albedo(g);
        float[] alb = {lin(a[0]), lin(a[1]), lin(a[2])};
        float sky = GBufferCompact.skyLight(g), blk = GBufferCompact.blockLight(g);
        float ao = 1 + (ao0 - 1) * s.aoStrength;
        float[] v = volumeAt(words, tags, s, x + n[0] * 0.5f, y + n[1] * 0.5f, z + n[2] * 0.5f);
        float le = Math.max(blk * 15f, v[3] > 0 ? clamp(v[3] * 15f + v[4], 0, 15) : 0);
        float[] tint = blockTint(s, blk, v);
        float eb = curveAt(s.curve, le) * s.blockIntensity;
        float ndl = Math.max(n[0] * s.sunDir[0] + n[1] * s.sunDir[1] + n[2] * s.sunDir[2], 0);
        float sk = smoothstep(0.3f, 0.9f, sky);
        float[] o = new float[4];
        for (int c = 0; c < 3; c++) {
            float e = s.sunE[c] * (ndl * sun[c] * sk) + ambient(s, c, sky, ao, n[1]) + eb * tint[c] + (gi != null ? gi[c] * s.giStrength * ao : 0);
            float r = alb[c] * e;
            if ((flags & GB_EMISSIVE) != 0) r = Math.max(r, alb[c] * s.emissiveGain);
            o[c] = clamp(r, 0, 60000);
        }
        o[3] = 1;
        return o;
    }

    /** albedo of the far-field ground whose bounce the lower hemisphere sees (light_common.glsl GROUND_ALBEDO) */
    public static final float GROUND_ALBEDO = 0.25f;

    /**
     * light_common.glsl ambientE, channel c: sky dome + far-field ground bounce, x sky^2 x ao; + the open-shade
     * bounce s.openShade x horizontal sun x (1 - 0.4 max(N.y, 0)) (1 + min(N.y, 0)) x smoothstep(0.6, 1, sky) x ao
     */
    public static float ambient(LightChain.Settings s, int c, float sky, float ao, float ny) {
        return (s.skyE[c] * (0.6f + 0.4f * ny) + GROUND_ALBEDO * (s.sunE[c] * Math.max(s.sunDir[1], 0f) + s.skyE[c]) * (0.5f - 0.5f * ny)) * (sky * sky * ao)
                + s.openShade * s.sunE[c] * Math.max(s.sunDir[1], 0f) * (1f - 0.4f * Math.max(ny, 0f)) * (1f + Math.min(ny, 0f)) * (smoothstep(0.6f, 1f, sky) * ao);
    }
}
