package dev.elemore.vulkrow.nav.shadow;

import dev.elemore.vulkrow.nav.gbuffer.GBufferCompact;
import org.joml.Vector4f;

/**
 * CPU twin of shadow_resolve.comp and shadow_up.comp (same maths in float; the harness feeds it the maps
 * the GPU drew, read back, so the compare checks the resolve and the upsample, not the rasteriser).
 */
public final class ShadowModel {
    private ShadowModel() {}

    public static final int GB_VALID = 1;

    /** inputs of one frame (render res {@code w x h}; maps row-major, {@code size x size}) */
    public record Frame(ShadowChain.Settings s, int w, int h, float[] depth, int[] w0, float[][] maps, int size) {}

    static float fract(float x) {
        return x - (float) Math.floor(x);
    }

    static float ign(float x, float y) {
        return fract(52.9829189f * fract(0.06711056f * x + 0.00583715f * y));
    }

    static void vogel(int i, int n, float r, float[] out) {
        double a = i * 2.39996323 + r * 6.28318531, d = Math.sqrt((i + 0.5) / n);
        out[0] = (float) (Math.cos(a) * d);
        out[1] = (float) (Math.sin(a) * d);
    }

    static float[] worldAt(Frame f, float px, float py, float d) {
        Vector4f v = new Vector4f((px + 0.5f) / f.w * 2 - 1, (py + 0.5f) / f.h * 2 - 1, d, 1).mul(f.s.invViewProj);
        return new float[]{v.x / v.w, v.y / v.w, v.z / v.w};
    }

    static float dot(float[] a, float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    static float[] mul(float[] m, float x, float y, float z) {
        return new float[]{m[0] * x + m[4] * y + m[8] * z + m[12], m[1] * x + m[5] * y + m[9] * z + m[13], m[2] * x + m[6] * y + m[10] * z + m[14],
                m[3] * x + m[7] * y + m[11] * z + m[15]};
    }

    static float texel(Frame f, int c, int x, int y) {
        x = Math.max(0, Math.min(f.size - 1, x));
        y = Math.max(0, Math.min(f.size - 1, y));
        return f.maps[c][y * f.size + x];
    }

    /** textureGather order: x (i, j+1), y (i+1, j+1), z (i+1, j), w (i, j) */
    static float[] gather(Frame f, int c, float u, float v) {
        int i = (int) Math.floor(u * f.size - 0.5f), j = (int) Math.floor(v * f.size - 0.5f);
        return new float[]{texel(f, c, i, j + 1), texel(f, c, i + 1, j + 1), texel(f, c, i + 1, j), texel(f, c, i, j)};
    }

    static float tap(Frame f, int c, float u, float v, float z, float gu, float gv) {
        float[] g = gather(f, c, u, v);
        float fx = fract(u * f.size - 0.5f), fy = fract(v * f.size - 0.5f), su = gu / f.size, sv = gv / f.size;
        float zx = z + su * -fx + sv * (1 - fy), zy = z + su * (1 - fx) + sv * (1 - fy), zz = z + su * (1 - fx) + sv * -fy, zw = z + su * -fx + sv * -fy;
        float lx = g[0] >= zx ? 1 : 0, ly = g[1] >= zy ? 1 : 0, lz = g[2] >= zz ? 1 : 0, lw = g[3] >= zw ? 1 : 0;
        float a = lw + (lz - lw) * fx, b = lx + (ly - lx) * fx;
        return a + (b - a) * fy;
    }

    static float cascadeVis(Frame f, int c, float[] pos, float[] n, float nl, float rot) {
        ShadowChain.Settings s = f.s;
        float tex = s.texel[c], range = s.range[c], size = f.size;
        float cosT = Math.max(1e-3f, Math.min(1f, nl));
        float slope = Math.min(3f, (float) Math.sqrt(1 - cosT * cosT) / cosT);
        float off = tex * (0.5f + 0.5f * slope);
        float[] m = s.sample[c];
        float[] sc = mul(m, pos[0] + n[0] * off, pos[1] + n[1] * off, pos[2] + n[2] * off);
        float u = sc[0] * 0.5f + 0.5f, v = sc[1] * 0.5f + 0.5f, z = sc[2] - 0.5f * tex / range;
        if (u < 0 || v < 0 || u > 1 || v > 1 || z >= 1) return -1;
        float[] r0 = {m[0], m[4], m[8]}, r1 = {m[1], m[5], m[9]}, r2 = {m[2], m[6], m[10]};
        float nz = Math.min(dot(n, r2), -0.2f * (float) Math.sqrt(dot(r2, r2)));
        float gmax = 3f * tex / range * size, k = -2f * dot(r2, r2) / nz;
        float gu = Math.max(-gmax, Math.min(gmax, k * dot(n, r0) / dot(r0, r0))), gv = Math.max(-gmax, Math.min(gmax, k * dot(n, r1) / dot(r1, r1)));
        float radius = s.pcfRadius;
        float[] o = new float[2];
        if (s.pcss) {
            float search = Math.max(1.5f, Math.min(16f, s.lightTan * 48f / tex)), eps = 1.5f * tex / range;
            float sum = 0, cnt = 0;
            for (int i = 0; i < 12; i++) {
                vogel(i, 12, rot, o);
                float ou = o[0] * (search / size), ov = o[1] * (search / size), zt = z + gu * ou + gv * ov;
                for (float di : gather(f, c, u + ou, v + ov))
                    if (di <= zt - eps) {
                        sum += zt - di;
                        cnt++;
                    }
            }
            if (cnt < 0.5f) return 1;
            radius = Math.max(1f, Math.min(16f, sum / cnt * range * s.lightTan / tex));
        }
        int taps = Math.max(1, Math.min(16, s.taps));
        float acc = 0;
        for (int i = 0; i < taps; i++) {
            vogel(i, taps, rot, o);
            float ou = o[0] * (radius / size), ov = o[1] * (radius / size);
            acc += tap(f, c, u + ou, v + ov, z + gu * ou + gv * ov, gu, gv);
        }
        return acc / taps;
    }

    /** sun visibility of one receiver (camera-relative pos, unit normal) with a fixed disc rotation (harness line probes) */
    public static float visibility(Frame f, float[] pos, float[] n, float rot) {
        float nl = dot(n, f.s.sunDir);
        return nl <= 0 ? 0 : sunVis(f, pos, n, nl, dot(pos, f.s.viewFwd), rot);
    }

    /**
     * shadow_resolve.comp spec ENTITY at one entity point (nav.NortModel.entityPoint: pos + depth normal) of full-res
     * pixel (px, py); {@code f.depth} = the depth after the entities (the contact march reads it)
     */
    public static float entityVisibility(Frame f, float[] pos, float[] n, int px, int py) {
        ShadowChain.Settings s = f.s;
        float dist = dot(pos, s.viewFwd), nl = dot(n, s.sunDir), rot = ign(px, py);
        if (!s.sunUp || nl <= 0) return 0;
        float vis = sunVis(f, pos, n, nl, dist, rot);
        if (s.contact && vis > 0) vis *= contact(f, pos, n, dist, rot);
        return vis;
    }

    static float smoothstep(float a, float b, float x) {
        float t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    static float sunVis(Frame f, float[] pos, float[] n, float nl, float dist, float rot) {
        ShadowChain.Settings s = f.s;
        int count = Math.max(1, Math.min(4, s.cascades));
        for (int c = 0; c < count; c++) {
            float far = s.split[c];
            if (dist > far) continue;
            float v = cascadeVis(f, c, pos, n, nl, rot);
            if (v < 0) continue;
            float near = c == 0 ? 0 : s.split[c - 1];
            float t = (dist - near) / Math.max(far - near, 1e-3f);
            if (t > 0.88f && c + 1 < count) {
                float v2 = cascadeVis(f, c + 1, pos, n, nl, rot);
                if (v2 >= 0) v = v + (v2 - v) * smoothstep(0.88f, 1f, t);
            } else if (c + 1 == count) v = v + (1 - v) * smoothstep(0.9f, 1f, t);
            return v;
        }
        return 1;
    }

    static float depthAt(Frame f, float[] px) {
        return f.depth[(int) px[1] * f.w + (int) px[0]];
    }

    /** the render pixel q projects to (floor, clamped), or null when behind the camera / off screen */
    static float[] project(Frame f, float[] q) {
        Vector4f c = new Vector4f(q[0], q[1], q[2], 1).mul(f.s.viewProj);
        if (c.w <= 0) return null;
        float nx = c.x / c.w, ny = c.y / c.w;
        if (Math.abs(nx) > 1 || Math.abs(ny) > 1) return null;
        return new float[]{Math.min((float) Math.floor((nx * 0.5f + 0.5f) * f.w), f.w - 1), Math.min((float) Math.floor((ny * 0.5f + 0.5f) * f.h), f.h - 1)};
    }

    static float contact(Frame f, float[] pos, float[] n, float dist, float jitter) {
        ShadowChain.Settings s = f.s;
        if (s.contactStrength <= 0 || dist > s.contactMax) return 1;
        float len = s.contactLength * (1 + dist * 0.02f), lift = 0.02f + 0.004f * dist, eps = 0.015f + 0.006f * dist, occ = 0;
        for (int i = 0; i < 12; i++) {
            float t = (i + 0.5f + jitter) / 12f, k = len * t * t;
            float[] q = {pos[0] + n[0] * lift + s.sunDir[0] * k, pos[1] + n[1] * lift + s.sunDir[1] * k, pos[2] + n[2] * lift + s.sunDir[2] * k};
            Vector4f c = new Vector4f(q[0], q[1], q[2], 1).mul(s.viewProj);
            if (c.w <= 0) break;
            if (Math.abs(c.x / c.w) > 1 || Math.abs(c.y / c.w) > 1) break;
            float[] px = project(f, q);
            float d = depthAt(f, px);
            if (d == s.skyDepth) continue;
            float behind = dot(q, s.viewFwd) - dot(worldAt(f, px[0], px[1], d), s.viewFwd);
            if (behind > eps && behind < s.contactThickness + eps) occ = Math.max(occ, 1 - t);
        }
        return 1 - s.contactStrength * occ * smoothstep(s.contactMax, s.contactMax * 0.6f, dist);
    }

    static float ao(Frame f, float[] pos, float[] n, float dist, float rot) {
        ShadowChain.Settings s = f.s;
        float[] t = Math.abs(n[1]) < 0.99f ? cross(n, new float[]{0, 1, 0}) : cross(n, new float[]{1, 0, 0});
        float tl = (float) Math.sqrt(dot(t, t));
        t = new float[]{t[0] / tl, t[1] / tl, t[2] / tl};
        float[] b = cross(n, t), o = new float[2];
        float R = s.aoRadius, occ = 0;
        for (int i = 0; i < 8; i++) {
            vogel(i, 8, rot, o);
            float sc = R * (0.25f + 0.75f * (i + 0.5f) / 8f), up = 0.05f + (float) Math.sqrt(Math.max(0, 1 - o[0] * o[0] - o[1] * o[1])) * sc;
            float[] q = new float[3];
            for (int k = 0; k < 3; k++) q[k] = pos[k] + n[k] * up + (t[k] * o[0] + b[k] * o[1]) * sc;
            float[] px = project(f, q);
            if (px == null) continue;
            float d = depthAt(f, px);
            if (d == s.skyDepth) continue;
            float sz = dot(worldAt(f, px[0], px[1], d), s.viewFwd), qz = dot(q, s.viewFwd);
            if (sz < qz - 0.02f) occ += Math.max(0, Math.min(1, R / Math.max(Math.abs(dist - sz), 1e-3f)));
        }
        return 1 - occ / 8f * (1 - smoothstep(s.aoFade * 0.7f, s.aoFade, dist));
    }

    static float[] cross(float[] a, float[] b) {
        return new float[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    static float h16(float v) {
        return Float.float16ToFloat(Float.floatToFloat16(v));
    }

    /** shadow.resolve: RGBA per half-res texel (fp16-rounded like the RGBA16F image) */
    public static float[][] resolve(Frame f) {
        int hw = (f.w + 1) / 2, hh = (f.h + 1) / 2;
        ShadowChain.Settings s = f.s;
        float[][] out = new float[hw * hh][];
        for (int y = 0; y < hh; y++)
            for (int x = 0; x < hw; x++) {
                int px = Math.min(x * 2, f.w - 1), py = Math.min(y * 2, f.h - 1), i = py * f.w + px;
                int w0 = f.w0[i];
                if (((w0 >>> 24) & GB_VALID) == 0) {
                    out[y * hw + x] = new float[]{1, 1, -1, 0};
                    continue;
                }
                float[] pos = worldAt(f, px, py, f.depth[i]), n = GBufferCompact.unoctN(w0 & 0xFFFFFF, 12);
                float dist = dot(pos, s.viewFwd), nl = dot(n, s.sunDir), rot = ign(x, y);
                float vis = 0;
                if (s.sunUp && nl > 0) {
                    vis = sunVis(f, pos, n, nl, dist, rot);
                    if (s.contact && vis > 0) vis *= contact(f, pos, n, dist, rot);
                }
                float a = s.ao ? ao(f, pos, n, dist, rot) : 1;
                out[y * hw + x] = new float[]{h16(vis), h16(a), h16(dist), h16(nl)};
            }
        return out;
    }

    /** shadow.up: (vis, AO) per render pixel from the half-res texels */
    public static float[][] up(Frame f, float[][] half) {
        int hw = (f.w + 1) / 2, hh = (f.h + 1) / 2;
        ShadowChain.Settings s = f.s;
        float[][] out = new float[f.w * f.h][];
        for (int y = 0; y < f.h; y++)
            for (int x = 0; x < f.w; x++) {
                int i = y * f.w + x, w0 = f.w0[i];
                if (((w0 >>> 24) & GB_VALID) == 0) {
                    out[i] = new float[]{1, 1};
                    continue;
                }
                float zf = dot(worldAt(f, x, y, f.depth[i]), s.viewFwd);
                boolean lit = dot(GBufferCompact.unoctN(w0 & 0xFFFFFF, 12), s.sunDir) > 0;
                float tol = 0.1f + 0.03f * zf, best = 1e30f, wsum = 0, ax = 0, ay = 0, nx = 1, ny = 1;
                for (int dy = -1; dy <= 1; dy++)
                    for (int dx = -1; dx <= 1; dx++) {
                        int qx = Math.max(0, Math.min(hw - 1, x / 2 + dx)), qy = Math.max(0, Math.min(hh - 1, y / 2 + dy));
                        float[] t = half[qy * hw + qx];
                        if (t[2] < 0) continue;
                        float rel = Math.abs(zf - t[2]) / tol;
                        if (rel < best) {
                            best = rel;
                            nx = t[0];
                            ny = t[1];
                        }
                        if (lit != t[3] > 0) continue;
                        float w = (dx == 0 ? 1f : 0.5f) * (dy == 0 ? 1f : 0.5f) * (float) Math.exp(-4.0 * rel * rel);
                        ax += w * t[0];
                        ay += w * t[1];
                        wsum += w;
                    }
                out[i] = wsum > 1e-3f ? new float[]{ax / wsum, ay / wsum} : new float[]{nx, ny};
            }
        return out;
    }

    // ---------------------------------------------------------------------------------------------- coloured translucent shadows

    /**
     * shadow_up.comp tintOf: the transmission of one tint texel {@code t} (rgb product, negative = a water surface above; a = the
     * nearest translucent light depth, 1 = none) at receiver light depth {@code z}; {@code range}: blocks per unit z; {@code sigma}:
     * the water's extinction per block. 1 when the receiver is not behind a translucent caster.
     */
    public static float[] tintOf(float[] t, float z, float range, float[] sigma) {
        if (t[3] >= 1f || z <= t[3] + 6e-4f) return new float[]{1, 1, 1};
        float[] o = new float[3];
        float path = Math.max(0f, Math.min(64f, (z - t[3]) * range));
        for (int c = 0; c < 3; c++) {
            float v = Math.abs(t[c]);
            if (t[0] < 0f) v *= (float) Math.exp(-sigma[c] * path);
            o[c] = Math.max(0f, Math.min(1f, v));
        }
        return o;
    }

    /**
     * shadow_up.comp tintAt at camera-relative {@code pos}: the first of {@code n} tint cascades whose split and map hold it ({@code
     * tints[c]}: RGBA rows of {@code size x size} texels read back from the GPU), faded to 1 over the last 10 % of the last one
     */
    public static float[] tintAt(ShadowChain.Settings s, float[][][] tints, int n, int size, float[] pos) {
        float dist = dot(pos, s.viewFwd);
        for (int c = 0; c < Math.min(3, n); c++) {
            float far = s.split[Math.min(c, s.cascades - 1)];
            if (dist > far) continue;
            float[] m = s.sample[Math.min(c, s.cascades - 1)];
            float x = m[0] * pos[0] + m[4] * pos[1] + m[8] * pos[2] + m[12], y = m[1] * pos[0] + m[5] * pos[1] + m[9] * pos[2] + m[13],
                    z = m[2] * pos[0] + m[6] * pos[1] + m[10] * pos[2] + m[14], w = m[3] * pos[0] + m[7] * pos[1] + m[11] * pos[2] + m[15];
            x /= w;
            y /= w;
            z /= w;
            float u = x * 0.5f + 0.5f, v = y * 0.5f + 0.5f;
            if (u < 0 || v < 0 || u >= 1 || v >= 1 || z >= 1) continue;
            int tx = Math.min(size - 1, (int) (u * size)), ty = Math.min(size - 1, (int) (v * size));
            float[] t = tints[c][ty * size + tx];
            float[] o = tintOf(t, z, s.range[Math.min(c, s.cascades - 1)], s.waterSigma);
            if (c + 1 == n) {
                float near = c == 0 ? 0 : s.split[c - 1], k = smoothstep(0.9f, 1f, (dist - near) / Math.max(far - near, 1e-3f));
                for (int i = 0; i < 3; i++) o[i] += (1 - o[i]) * k;
            }
            return o;
        }
        return new float[]{1, 1, 1};
    }
}
