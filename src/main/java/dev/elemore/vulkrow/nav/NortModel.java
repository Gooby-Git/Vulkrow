package dev.elemore.vulkrow.nav;

/**
 * CPU twin of nav/nort_encode.comp (nortMainReplay compares the composited scene against it). The world light in
 * H units (post_grade's decode: lin = x^2.2, H = -ln(1 - lin)) goes back to the display-referred byte the scene colour holds:
 * {@code display = pow(1 - exp(-H), 1 / 2.2)}; the graph owns a pixel only when it is covered and nothing drew in front of
 * the opaque terrain (equal depth snapshots) or its front translucent surface is water.
 */
public final class NortModel {
    private NortModel() {}

    /** the display value of one channel of world light {@code h} (0..1, before UNORM rounding) */
    public static double display(double h) {
        return Math.pow(1.0 - Math.exp(-Math.max(h, 0.0)), 1.0 / 2.2);
    }

    /** the RGBA8 byte nort.encode stores for {@code h} (round to nearest, as the UNORM store) */
    public static int byteOf(double h) {
        return (int) Math.round(Math.min(1.0, display(h)) * 255.0);
    }

    /**
     * true when nort.composite replaces the pixel: world.hdr a == 1 and (the depth after the translucent layer equals the
     * depth after the opaque terrain, or the translucent word names a water material)
     */
    public static boolean owned(float a, float depthOpaque, float depthTranslucent, boolean water) {
        return a == 1f && (Float.compare(depthOpaque, depthTranslucent) == 0 || depthOpaque == depthTranslucent || water);
    }

    /**
     * Navidson's element tint (rt.RtLookModel.tint(elementWeights(x, z), amount): luminance-preserving, neutral within 1200
     * blocks of the origin) into {@code out} WITHOUT allocation, for the per-frame atmosphere settings of the graph path.
     * RtLookModel only has allocating versions (retro); this mirrors its formula and region colours, and
     * nortMainReplay checks it against RtLookModel. {@code w}: 4 floats of scratch.
     */
    public static void elementTint(double x, double z, float amount, float[] w, float[] out) {
        double ax = Math.abs(x), az = Math.abs(z);
        double w0 = sstep(-z - ax), w1 = sstep(x - az), w2 = sstep(z - ax), w3 = sstep(-x - az), sum = w0 + w1 + w2 + w3;
        double r = Math.sqrt(x * x + z * z), c = Math.max(0, Math.min(1, (r - 1200) / 1500));
        c = c * c * (3 - 2 * c);
        double k = c / Math.max(sum, 1);
        w[0] = (float) (w0 * k);
        w[1] = (float) (w1 * k);
        w[2] = (float) (w2 * k);
        w[3] = (float) (w3 * k);
        out[0] = out[1] = out[2] = 1;
        for (int e = 0; e < 4; e++) for (int i = 0; i < 3; i++) out[i] += w[e] * (ELEMENT_RGB[e][i] - 1);
        for (int i = 0; i < 3; i++) out[i] = Math.max(out[i], 0.05f);
        float l = 0.2126f * out[0] + 0.7152f * out[1] + 0.0722f * out[2];
        for (int i = 0; i < 3; i++) out[i] = Math.max(1 + (out[i] / l - 1) * amount, 0);
    }

    private static double sstep(double d) {
        double v = Math.max(0, Math.min(1, d * (0.7071 / 600.0) + 0.5));
        return v * v * (3 - 2 * v);
    }

    /** RtLookModel.RGB_E (Air -Z, Water +X, Fire +Z, Earth -X), mirrored */
    static final float[][] ELEMENT_RGB = {{1.08f, 0.98f, 1.10f}, {0.86f, 1.00f, 1.14f}, {1.18f, 0.96f, 0.80f}, {0.98f, 1.06f, 0.84f}};

    /** the water test of the encode (material id = word >> 16, bit of the 65536-bit set; word 0 = nothing translucent) */
    public static boolean water(int word, int[] waterSet) {
        if (word == 0) return false;
        int m = word >>> 16;
        return (waterSet[m >>> 5] & (1 << (m & 31))) != 0;
    }

    /**
     * the point an entity pixel (px, py) shows, as light_resolve.comp / shadow_resolve.comp spec ENTITY reconstruct
     * it: {x, y, z, nx, ny, nz} (camera-relative; the normal from the depth, per axis the nearer neighbour, facing the camera),
     * or null when the pixel is sky or not drawn over the opaque terrain after its phase. {@code dE} / {@code dO}: the depth after
     * the entities / the opaque depth (w x h, the plan's convention, sky = {@code skyDepth}); {@code invViewProj}: ndc -> world.
     */
    public static float[] entityPoint(org.joml.Matrix4fc invViewProj, float skyDepth, float[] dE, float[] dO, int w, int h, int px, int py) {
        int i = py * w + px;
        float d = dE[i], d0 = dO[i];
        if (d == skyDepth) return null;
        float[] pos = worldAt(invViewProj, w, h, px, py, d);
        if (d0 != skyDepth) {
            float[] po = worldAt(invViewProj, w, h, px, py, d0);
            if (!(dot(pos, pos) < dot(po, po) * 0.9999f)) return null;
        }
        float[] ax = step(invViewProj, skyDepth, dE, w, h, px + 1, py, px, py, pos), bx = neg(step(invViewProj, skyDepth, dE, w, h, px - 1, py, px, py, pos));
        float[] ay = step(invViewProj, skyDepth, dE, w, h, px, py + 1, px, py, pos), by = neg(step(invViewProj, skyDepth, dE, w, h, px, py - 1, px, py, pos));
        float[] dx = dot(ax, ax) <= dot(bx, bx) ? ax : bx, dy = dot(ay, ay) <= dot(by, by) ? ay : by;
        float[] n = {dx[1] * dy[2] - dx[2] * dy[1], dx[2] * dy[0] - dx[0] * dy[2], dx[0] * dy[1] - dx[1] * dy[0]};
        float l = (float) Math.sqrt(dot(n, n));
        if (l > 1e-12f && dot(dx, dx) < 1e10f && dot(dy, dy) < 1e10f) for (int c = 0; c < 3; c++) n[c] /= l;
        else {
            float lp = (float) Math.sqrt(dot(pos, pos));
            for (int c = 0; c < 3; c++) n[c] = -pos[c] / lp;
        }
        if (dot(n, pos) > 0) for (int c = 0; c < 3; c++) n[c] = -n[c];
        return new float[]{pos[0], pos[1], pos[2], n[0], n[1], n[2]};
    }

    /**
     * light_resolve.comp spec ENTITY at the entity point {@code e} ({@link #entityPoint}): the per-channel scale on
     * its forward display colour, f^(1/2.2) with f = E / E0 clamped to 0..4. {@code w0}, {@code w1}: the G-buffer words behind
     * the pixel (its sky light; open sky without a valid texel); {@code vis}: the entity mask's r (1 = lit).
     */
    public static float[] entityScale(dev.elemore.vulkrow.nav.light.LightChain.Settings s, float[] e, int w0, int w1, float vis, int[] words, int[] tags) {
        return entityScale(s, e, w0, w1, new float[]{vis, vis, vis}, words, tags);
    }

    /** with the sun visibility per channel (mask r x shadow.tintAt: the sun through glass / water) */
    public static float[] entityScale(dev.elemore.vulkrow.nav.light.LightChain.Settings s, float[] e, int w0, int w1, float[] vis, int[] words, int[] tags) {
        float[] pos = {e[0], e[1], e[2]}, n = {e[3], e[4], e[5]};
        float sky = ((w0 >>> 24) & dev.elemore.vulkrow.nav.light.ResolveModel.GB_VALID) != 0 ? (w1 >>> 24) / 255f : 1f;
        float[] v = dev.elemore.vulkrow.nav.light.ResolveModel.volumeAt(words, tags, s, pos[0] + n[0] * 0.5f, pos[1] + n[1] * 0.5f, pos[2] + n[2] * 0.5f);
        float le = v[3] > 0 ? Math.max(0, Math.min(15, v[3] * 15f + v[4])) : 0, le0 = v[3] * 15f;
        float ndl = Math.max(n[0] * s.sunDir[0] + n[1] * s.sunDir[1] + n[2] * s.sunDir[2], 0);
        float t = Math.max(0, Math.min(1, (sky - 0.3f) / 0.6f)), sunK = ndl * t * t * (3 - 2 * t);
        float[] tint = dev.elemore.vulkrow.nav.light.ResolveModel.blockTint(s, v[3], v), tint0 = dev.elemore.vulkrow.nav.light.ResolveModel.blockTint(s, v[3], new float[5]);
        float eb = dev.elemore.vulkrow.nav.light.ResolveModel.curveAt(s.curve, le) * s.blockIntensity, eb0 = dev.elemore.vulkrow.nav.light.ResolveModel.curveAt(s.curve, le0) * s.blockIntensity;
        float[] o = new float[3];
        for (int c = 0; c < 3; c++) {
            float amb = dev.elemore.vulkrow.nav.light.ResolveModel.ambient(s, c, sky, 1f, n[1]);
            float ec = s.sunE[c] * sunK * vis[c] + amb + eb * tint[c], ec0 = s.sunE[c] * sunK + amb + eb0 * tint0[c];
            float f = ec0 > 1e-3f ? ec / ec0 : 1f;
            o[c] = (float) Math.pow(Math.max(0, Math.min(4, f)), 1 / 2.2);
        }
        return o;
    }

    private static float[] worldAt(org.joml.Matrix4fc inv, int w, int h, int px, int py, float d) {
        org.joml.Vector4f p = new org.joml.Vector4f((px + 0.5f) / w * 2 - 1, (py + 0.5f) / h * 2 - 1, d, 1).mul(inv);
        return new float[]{p.x / p.w, p.y / p.w, p.z / p.w};
    }

    private static float[] step(org.joml.Matrix4fc inv, float sky, float[] dE, int w, int h, int qx, int qy, int px, int py, float[] pos) {
        qx = Math.max(0, Math.min(w - 1, qx));
        qy = Math.max(0, Math.min(h - 1, qy));
        float d = dE[qy * w + qx];
        if (qx == px && qy == py || d == sky) return new float[]{1e9f, 1e9f, 1e9f};
        float[] q = worldAt(inv, w, h, qx, qy, d);
        return new float[]{q[0] - pos[0], q[1] - pos[1], q[2] - pos[2]};
    }

    private static float[] neg(float[] a) {
        return new float[]{-a[0], -a[1], -a[2]};
    }

    private static float dot(float[] a, float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
