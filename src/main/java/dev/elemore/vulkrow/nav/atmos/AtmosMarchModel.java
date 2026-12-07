// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.nav.atmos;

import dev.elemore.vulkrow.nav.sky.SkyModel;
import org.joml.Vector4f;

/**
 * CPU twin of the atmosphere graph passes (atmos_march.comp, atmos_up.comp, atmos_over.frag). The march
 * is {@link AtmosModel#shade} (the oracle's twin) at render pixel 2h, with the graph's air visibility (ShadowChain's
 * cascades, constant bias) and the aerial-perspective fog colour; the harness (navAtmosReplay) compares the GPU to it.
 * Not used in game. Allocates freely (tests only).
 */
public final class AtmosMarchModel {
    private AtmosMarchModel() {}

    /** a CPU picture of the frame: render-res depth, per cascade a square depth map, an optional sky octa map (rgb, n x n) */
    public static final class Inputs {
        public int width, height;
        public float[] depth;
        public float[][] maps;
        public int mapSize;
        public float[][] octa;
        public int octaN;
        public AtmosModel.Volume volume = (x, y, z) -> 0;
    }

    static boolean sky(AtmosChain.Settings s, float z) {
        return s.skyDepth > 0.5f ? z >= 1f : z <= 0f;
    }

    static float[] world(AtmosChain.Settings s, int qx, int qy, float z, int w, int h) {
        Vector4f v = new Vector4f((qx + 0.5f) * 2f / w - 1f, (qy + 0.5f) * 2f / h - 1f, z, 1f).mul(s.invViewProj);
        return new float[]{v.x / v.w, v.y / v.w, v.z / v.w};
    }

    /** the shader's air visibility over the CPU maps */
    public static float airVis(AtmosChain.Settings s, Inputs in, float x, float y, float z) {
        int n = s.cascades();
        float viewZ = x * s.viewFwd[0] + y * s.viewFwd[1] + z * s.viewFwd[2];
        if (n < 1 || viewZ > s.shadow.split[n - 1]) return 1f;
        float[] sp = s.shadow.split;
        int c0 = viewZ < sp[0] ? 0 : viewZ < sp[Math.min(1, n - 1)] ? 1 : viewZ < sp[Math.min(2, n - 1)] ? 2 : 3;
        for (int c = c0; c < n; c++) {
            float[] m = s.shadow.sample[c];
            float lx = m[0] * x + m[4] * y + m[8] * z + m[12], ly = m[1] * x + m[5] * y + m[9] * z + m[13], lz = m[2] * x + m[6] * y + m[10] * z + m[14];
            if (Math.abs(lx) > 1f || Math.abs(ly) > 1f || lz >= 1f || lz <= 0f) continue;
            int tx = clamp((int) ((lx * 0.5f + 0.5f) * in.mapSize), in.mapSize), ty = clamp((int) ((ly * 0.5f + 0.5f) * in.mapSize), in.mapSize);
            return lz - s.bias(c) <= in.maps[c][ty * in.mapSize + tx] ? 1f : 0f;
        }
        return 1f;
    }

    static int clamp(int v, int n) {
        return Math.max(0, Math.min(n - 1, v));
    }

    /** the aerial-perspective fog colour of view direction {@code dir} (atmos_march.comp fogColour) */
    public static float[] fogColour(AtmosChain.Settings s, Inputs in, float[] dir) {
        float[] fc = s.frame.fog.clone();
        if (in.octa == null || s.skyMix <= 0f) return fc;
        float dx = dir[0], dy = Math.max(dir[1], 0f) + 1e-4f, dz = dir[2];
        float l = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        dx /= l;
        dy /= l;
        dz /= l;
        int n = in.octaN;
        float[] e = SkyModel.octEncode(dx, dy, dz);
        float fx = e[0] * n - 0.5f, fy = e[1] * n - 0.5f;
        int ix = (int) Math.floor(fx), iy = (int) Math.floor(fy);
        float tx = fx - ix, ty = fy - iy;
        float[] a = oct(in, ix, iy), b = oct(in, ix + 1, iy), c = oct(in, ix, iy + 1), d = oct(in, ix + 1, iy + 1);
        float band = Math.max(s.skyBand, 1e-3f), hh = 1f - AtmosModel.smooth(-0.02f, band, dy);
        for (int k = 0; k < 3; k++) {
            float lin = Math.max(0f, AtmosModel.mix(AtmosModel.mix(a[k], b[k], tx), AtmosModel.mix(c[k], d[k], tx), ty));
            float sk = (float) Math.pow(lin, 1 / 2.2);
            sk = AtmosModel.clamp01(AtmosModel.mix(sk, fc[k], hh * s.skyFogStrength));
            fc[k] = AtmosModel.mix(s.frame.fog[k], sk, s.skyMix);
        }
        return fc;
    }

    static float[] oct(Inputs in, int x, int y) {
        int[] t = SkyModel.octWrap(x, y, in.octaN);
        return in.octa[t[1] * in.octaN + t[0]];
    }

    /** atmos.march at half texel (hx, hy): {L.rgb, T} */
    public static float[] march(AtmosChain.Settings s, Inputs in, int hx, int hy) {
        int px = Math.min(2 * hx, in.width - 1), py = Math.min(2 * hy, in.height - 1);
        float z = in.depth[py * in.width + px];
        boolean sky = sky(s, z);
        float[] dir;
        float dist = 0f;
        if (sky) {
            float[] a = world(s, px, py, 1f - s.skyDepth, in.width, in.height), b = world(s, px, py, s.skyDepth, in.width, in.height);
            dir = norm(b[0] - a[0], b[1] - a[1], b[2] - a[2]);
        } else {
            float[] p = world(s, px, py, z, in.width, in.height);
            dist = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
            float k = 1f / Math.max(dist, 1e-6f);
            dir = new float[]{p[0] * k, p[1] * k, p[2] * k};
        }
        float jitter = AtmosModel.dither(px, py, s.frame.ditherOffset);
        AtmosModel.Frame f = s.frame;
        float[] saved = f.fog.clone(), fc = !sky && f.dimension == AtmosModel.DIM_OVERWORLD ? fogColour(s, in, dir) : saved;
        int flags = f.flags;
        if (in.maps == null) f.flags &= ~AtmosModel.F_SHADOWS; // no maps declared: spec SHAFTS 0
        System.arraycopy(fc, 0, f.fog, 0, 3);
        try {
            return AtmosModel.shade(f, dir, dist, sky, s.lightDir, jitter, (x, y, zz) -> airVis(s, in, x, y, zz), in.volume);
        } finally {
            System.arraycopy(saved, 0, f.fog, 0, 3);
            f.flags = flags;
        }
    }

    static float[] norm(float x, float y, float z) {
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / l, y / l, z / l};
    }

    /** the march over the whole half-res image (row-major, (w + 1) / 2 x (h + 1) / 2) */
    public static float[][] marchAll(AtmosChain.Settings s, Inputs in) {
        int hw = (in.width + 1) / 2, hh = (in.height + 1) / 2;
        float[][] o = new float[hw * hh][];
        for (int y = 0; y < hh; y++) for (int x = 0; x < hw; x++) o[y * hw + x] = march(s, in, x, y);
        return o;
    }

    static float dist(AtmosChain.Settings s, Inputs in, int qx, int qy) {
        float z = in.depth[qy * in.width + qx];
        if (sky(s, z)) return 1e5f;
        float[] p = world(s, qx, qy, z, in.width, in.height);
        return (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
    }

    /** atmos.up over {@code half} (row-major half-res (L, T)): the render-res (L, T) */
    public static float[][] up(AtmosChain.Settings s, Inputs in, float[][] half) {
        int w = in.width, h = in.height, hw = (w + 1) / 2, hh = (h + 1) / 2;
        float[] hd = new float[hw * hh];
        for (int y = 0; y < hh; y++) for (int x = 0; x < hw; x++) hd[y * hw + x] = dist(s, in, Math.min(2 * x, w - 1), Math.min(2 * y, h - 1));
        float[][] o = new float[w * h][];
        for (int py = 0; py < h; py++)
            for (int px = 0; px < w; px++) {
                float zf = dist(s, in, px, py), tol = 0.1f + 0.03f * zf, best = 1e30f, wsum = 0f;
                float[] acc = new float[4], nearest = {0, 0, 0, 1}, lo = {1e30f, 1e30f, 1e30f, 1e30f}, hi = {-1e30f, -1e30f, -1e30f, -1e30f};
                for (int dy = -1; dy <= 1; dy++)
                    for (int dx = -1; dx <= 1; dx++) {
                        int qx = Math.max(0, Math.min(hw - 1, px / 2 + dx)), qy = Math.max(0, Math.min(hh - 1, py / 2 + dy));
                        float[] t = half[qy * hw + qx];
                        float rel = Math.abs(zf - hd[qy * hw + qx]) / tol;
                        if (rel < best) {
                            best = rel;
                            nearest = t;
                        }
                        float ex = Math.abs(px - 2 * qx), ey = Math.abs(py - 2 * qy);
                        float wt = Math.max(0f, 1f - ex / 3f) * Math.max(0f, 1f - ey / 3f) * (float) Math.exp(-4f * rel * rel);
                        for (int c = 0; c < 4; c++) {
                            acc[c] += wt * t[c];
                            if (wt > 0f) {
                                lo[c] = Math.min(lo[c], t[c]);
                                hi[c] = Math.max(hi[c], t[c]);
                            }
                        }
                        wsum += wt;
                    }
                if (wsum > 1e-3f) for (int c = 0; c < 4; c++) acc[c] = Math.max(lo[c], Math.min(hi[c], acc[c] / wsum));
                else acc = nearest.clone();
                o[py * w + px] = acc;
            }
        return o;
    }

    /** atmos.apply on one RGBA8 channel value: L + scene x T (the discard rule of atmos_over.frag keeps the scene) */
    public static int apply(int scene8, float l, float t, float lMax) {
        if (t >= 0.9995f && lMax < 0.0005f) return scene8;
        float v = AtmosModel.clamp01(l) + scene8 / 255f * (1f - (1f - AtmosModel.clamp01(t)));
        return Math.round(AtmosModel.clamp01(v) * 255f);
    }
}
