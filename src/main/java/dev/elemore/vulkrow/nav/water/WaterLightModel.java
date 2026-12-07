package dev.elemore.vulkrow.nav.water;

import dev.elemore.vulkrow.nav.light.LightChain;
import org.joml.Vector4f;

/**
 * CPU twin of water_light.glsl, ssr_hiz.comp and light.resolve's WATER composite (same maths in float).
 * The SSR march itself is checked against analytic mirror rays in the harness, not twinned.
 */
public final class WaterLightModel {
    private WaterLightModel() {}

    static final float[][] WAVES = {{29, 17, 0.060f, 124}, {-19, 31, 0.050f, 105}, {41, -9, 0.035f, 162}, {-11, -47, 0.030f, 201}};

    static float smoothstep(float a, float b, float x) {
        float t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    static float[] normalize(float x, float y, float z) {
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / l, y / l, z / l};
    }

    /** the shading normal at camera-relative p with geometric normal g */
    public static float[] waterNormal(LightChain.Settings s, float[] p, float[] g) {
        if (g[1] < 0.9f || s.waveStrength <= 0) return g;
        float xx = (s.camBlock[0] & 255) + s.camFrac[0] + p[0], xz = (s.camBlock[2] & 255) + s.camFrac[2] + p[2];
        float t = (float) (((s.seconds % 600.0) + 600.0) % 600.0), sx = 0, sz = 0;
        for (float[] w : WAVES) {
            double ph = 6.28318531 * ((w[0] * xx + w[1] * xz) / 256.0 - w[3] * t / 600.0);
            float l = (float) Math.sqrt(w[0] * w[0] + w[1] * w[1]), c = (float) Math.cos(ph) * w[2];
            sx += c * w[0] / l;
            sz += c * w[1] / l;
        }
        return normalize(-sx * s.waveStrength, 1, -sz * s.waveStrength);
    }

    public static float fresnel(LightChain.Settings s, float c) {
        float m = 1 - Math.max(0, Math.min(1, c)), m2 = m * m;
        return s.waterF0 + (1 - s.waterF0) * m2 * m2 * m;
    }

    static float[] octEncode(float[] d) {
        float a = Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]), x = d[0] / a, y = d[1] / a, z = d[2] / a, px = x, py = z;
        if (y < 0) {
            px = (1 - Math.abs(z)) * (x >= 0 ? 1 : -1);
            py = (1 - Math.abs(x)) * (z >= 0 ? 1 : -1);
        }
        return new float[]{px * 0.5f + 0.5f, py * 0.5f + 0.5f};
    }

    static int[] octWrap(int tx, int ty, int n) {
        if (tx < 0) {
            tx = -1 - tx;
            ty = n - 1 - ty;
        } else if (tx >= n) {
            tx = 2 * n - 1 - tx;
            ty = n - 1 - ty;
        }
        if (ty < 0) {
            tx = n - 1 - tx;
            ty = -1 - ty;
        } else if (ty >= n) {
            tx = n - 1 - tx;
            ty = 2 * n - 1 - ty;
        }
        return new int[]{tx, ty};
    }

    /** the sky map along d in scene-referred units ({@code octa}: n x n rgb, row-major) */
    public static float[] skyH(float[][] octa, int n, float[] d) {
        float[] e = octEncode(d);
        float fx = e[0] * n - 0.5f, fy = e[1] * n - 0.5f;
        int ix = (int) Math.floor(fx), iy = (int) Math.floor(fy);
        float tx = fx - ix, ty = fy - iy;
        float[] out = new float[3];
        int[][] q = {octWrap(ix, iy, n), octWrap(ix + 1, iy, n), octWrap(ix, iy + 1, n), octWrap(ix + 1, iy + 1, n)};
        for (int c = 0; c < 3; c++) {
            float a = octa[q[0][1] * n + q[0][0]][c], b = octa[q[1][1] * n + q[1][0]][c], cc = octa[q[2][1] * n + q[2][0]][c], ee = octa[q[3][1] * n + q[3][0]][c];
            float lin = Math.max(0, (a + (b - a) * tx) + ((cc + (ee - cc) * tx) - (a + (b - a) * tx)) * ty);
            out[c] = (float) -Math.log(1 - Math.min(lin, 1 - 1 / 512f));
        }
        return out;
    }

    /**
     * light.resolve's water composite at camera-relative surface pw (geometric normal g): {@code valid} floor at floorPos with
     * lit radiance rad, sky light floorSky, block light eBlk; {@code refl} the bilinear SSR value or null (sky map instead).
     */
    public static float[] shade(LightChain.Settings s, float[] pw, float[] g, boolean valid, float[] floorPos, float[] rad, float floorSky, float[] eBlk,
                                float[] refl, float[][] octa, int n) {
        float[] nn = waterNormal(s, pw, g), v = normalize(pw[0], pw[1], pw[2]);
        float lw = len(pw);
        float path = valid ? Math.max(len(floorPos) - lw, 0) : 1e4f;
        float skyS = valid ? Math.max(0, Math.min(1, floorSky + Math.max(pw[1] - floorPos[1], 0) / 15f)) : 1f;
        float lit = smoothstep(0.3f, 0.9f, skyS);
        float vn = v[0] * nn[0] + v[1] * nn[1] + v[2] * nn[2];
        float[] r = {v[0] - 2 * vn * nn[0], v[1] - 2 * vn * nn[1], v[2] - 2 * vn * nn[2]};
        if (g[1] > 0.9f) r = normalize(r[0], Math.max(r[1], 0.02f), r[2]);
        float[] rf = refl;
        if (rf == null) {
            rf = skyH(octa, n, r);
            float k = smoothstep(0.2f, 0.8f, skyS);
            for (int c = 0; c < 3; c++) rf[c] *= k;
        }
        float F = fresnel(s, -vn);
        float sun = (float) Math.pow(Math.max(r[0] * s.sunDir[0] + r[1] * s.sunDir[1] + r[2] * s.sunDir[2], 0), 900.0) * 25f * lit;
        float[] out = new float[3];
        for (int c = 0; c < 3; c++) {
            float tr = (float) Math.exp(-s.waterSigma[c] * Math.min(path, 1e4f));
            float body = s.waterAlbedo[c] * (s.skyE[c] * skyS * skyS + s.sunE[c] * Math.max(s.sunDir[1], 0) * 0.5f * lit + eBlk[c]);
            float under = rad[c] * tr + body * (1 - tr);
            out[c] = Math.max(0, Math.min(60000f, under + (rf[c] - under) * F + s.sunE[c] * sun * F));
        }
        return out;
    }

    static float len(float[] p) {
        return (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
    }

    /** clip w of camera-relative p (the view distance ssr.hiz stores) */
    public static float viewW(LightChain.Settings s, float[] p) {
        return new Vector4f(p[0], p[1], p[2], 1).mul(s.viewProj).w;
    }

    /**
     * ssr.hiz on the CPU: {@code viewW} per render pixel (60000 = no G-buffer), RGBA per half-res texel, the shader's 8 x 8
     * half-texel workgroup tiles included (levels 2..4 are mins over aligned 2 / 4 / 8 half-texel squares of each tile).
     */
    public static float[][] hiz(int w, int h, float[] viewW) {
        int hw = (w + 1) / 2, hh = (h + 1) / 2, tw = (hw + 7) / 8 * 8, th = (hh + 7) / 8 * 8;
        float[] m1 = new float[tw * th];
        for (int y = 0; y < th; y++)
            for (int x = 0; x < tw; x++) {
                float m = 60000f;
                for (int k = 0; k < 4; k++) {
                    int px = Math.min(x * 2 + (k & 1), w - 1), py = Math.min(y * 2 + (k >> 1), h - 1);
                    m = Math.min(m, Math.min(60000f, viewW[py * w + px]));
                }
                m1[y * tw + x] = m;
            }
        float[][] out = new float[hw * hh][];
        for (int y = 0; y < hh; y++)
            for (int x = 0; x < hw; x++) {
                float[] o = new float[4];
                o[0] = m1[y * tw + x];
                for (int lv = 1; lv < 4; lv++) {
                    int n = 1 << lv, bx = x / n * n, by = y / n * n;
                    float m = 60000f;
                    for (int yy = by; yy < by + n; yy++) for (int xx = bx; xx < bx + n; xx++) m = Math.min(m, m1[yy * tw + xx]);
                    o[lv] = m;
                }
                for (int c = 0; c < 4; c++) o[c] = Float.float16ToFloat(Float.floatToFloat16(o[c]));
                out[y * hw + x] = o;
            }
        return out;
    }
}
