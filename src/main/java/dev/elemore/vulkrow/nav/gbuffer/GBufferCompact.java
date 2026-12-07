package dev.elemore.vulkrow.nav.gbuffer;

/**
 * the compact No-RT G-buffer the Navidson-exact default needs, as the bit-exact reference codec (pure).
 * <p>
 * Audit of the wide layout (deferred.GBufferLayout: opaque RGBA32UI 16 B + translucent RGBA16UI 8 B = 24 B/px plus depth)
 * against what shipped Navidson reads per pixel (the notes, internal and not in the tree, 1.1/1.2: colortex1/4 normals as RGB8_SNORM, colortex6
 * smoothness/material/skylight as RGB8; PBR reflections off, BLOCK_REFLECT_QUALITY 1; water reflections sky-only):
 * <ul>
 *   <li>needed: shading normal (Navidson's own precision is 8 bit SNORM per axis; oct 12+12 beats it), albedo sRGB rgb8
 *       (the relight delta), block + sky light 8+8, material id u16 + flags u8;</li>
 *   <li>not needed by the default: the separate geometric normal (equal to the shading normal without LabPBR normal maps;
 *       the GB_AXIS flag carries the face case), perceptual roughness and the f0 byte (PBR is off). Those stay in the WIDE
 *       layout (16 B), selected by specialization when the Vulkrow-extra LabPBR option is on.</li>
 * </ul>
 * COMPACT opaque (12 B, three R32_UINT attachments, RG32UI is broken on lavapipe):
 * <pre>
 *   w0: shading normal oct 12 + 12 (snorm-style, axes exact) | flags u8 << 24
 *   w1: albedo sRGB r8 | g8 << 8 | b8 << 16 | sky light u8 << 24
 *   w2: material id u16 | block light u8 << 16 | LabPBR byte u8 << 24 (0 with PBR off)
 * </pre>
 * COMPACT translucent front surface (4 B, R32_UINT): normal oct 8 + 8 | material id u16 << 16 (the medium comes from the
 * material record's flags; water normals are computed, the stored one is the geometric surface).
 * Total 16 B/px of G-buffer (was 24) at 1440p: 59 MB/frame instead of 88.
 * <p>
 * the GLSL twin is the second half of {@code assets/vulkanmod/shaders/include/gbuffer.glsl} ({@link #DEFINE}
 * selects it in the terrain variants and the readers); deferredReplay checks GPU codes against this class bit for bit.
 * Written by the terrain G-buffer variants into three R32_UINT opaque attachments + one R32_UINT translucent one
 * (deferred.GBufferTargets) when the No-RT tier runs under the nav render graph (-Dvulkrow.nav.post=on, or
 * -Dvulkrow.nav.gbuffer=compact); read by shadow_apply / gbview through deferred/gbuffer_read.glsl.
 */
public final class GBufferCompact {
    private GBufferCompact() {}

    public static final int OPAQUE_BYTES = 12, TRANSLUCENT_BYTES = 4;
    /** the GLSL define of the compact variants (terrain.fsh, terrain_early_z.fsh, shadow_apply.frag, gbview.frag) */
    public static final String DEFINE = "VULKROW_GB_COMPACT";

    static int u8(float v) {
        return Math.round(Math.max(0, Math.min(1, v)) * 255f);
    }

    /** octahedral projection, folded lower hemisphere; returns (u, v) in -1..1 */
    static float[] oct(float x, float y, float z) {
        float s = Math.abs(x) + Math.abs(y) + Math.abs(z);
        x /= s;
        y /= s;
        z /= s;
        if (z < 0) {
            float ox = (1 - Math.abs(y)) * (x >= 0 ? 1 : -1), oy = (1 - Math.abs(x)) * (y >= 0 ? 1 : -1);
            x = ox;
            y = oy;
        }
        return new float[]{Math.max(-1, Math.min(1, x)), Math.max(-1, Math.min(1, y))};
    }

    static float[] unoct(float u, float v) {
        float x = u, y = v, z = 1 - Math.abs(u) - Math.abs(v);
        if (z < 0) {
            float ox = (1 - Math.abs(y)) * (x >= 0 ? 1 : -1), oy = (1 - Math.abs(x)) * (y >= 0 ? 1 : -1);
            x = ox;
            y = oy;
        }
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / l, y / l, z / l};
    }

    /** {@code bits} per axis, snorm-style (round(q * h) + h, h = 2^(bits-1) - 1): 0 and +-1 exact */
    public static int octN(float x, float y, float z, int bits) {
        float[] o = oct(x, y, z);
        int h = (1 << (bits - 1)) - 1;
        int a = Math.round(o[0] * h) + h + 1, b = Math.round(o[1] * h) + h + 1;
        return a | b << bits;
    }

    public static float[] unoctN(int v, int bits) {
        int h = (1 << (bits - 1)) - 1, m = (1 << bits) - 1;
        float u = Math.max(-1, Math.min(1, ((v & m) - h - 1) / (float) h)), w = Math.max(-1, Math.min(1, ((v >>> bits & m) - h - 1) / (float) h));
        return unoct(u, w);
    }

    public static int[] packOpaque(float[] n, float[] albedoSrgb, float blockLight, float skyLight, int materialId, int flags, int pbrByte) {
        return new int[]{
                octN(n[0], n[1], n[2], 12) | (flags & 0xFF) << 24,
                u8(albedoSrgb[0]) | u8(albedoSrgb[1]) << 8 | u8(albedoSrgb[2]) << 16 | u8(skyLight) << 24,
                (materialId & 0xFFFF) | u8(blockLight) << 16 | (pbrByte & 0xFF) << 24};
    }

    public static float[] normal(int[] g) { return unoctN(g[0] & 0xFFFFFF, 12); }
    public static int flags(int[] g) { return g[0] >>> 24; }
    public static float[] albedo(int[] g) { return new float[]{(g[1] & 0xFF) / 255f, (g[1] >>> 8 & 0xFF) / 255f, (g[1] >>> 16 & 0xFF) / 255f}; }
    public static float skyLight(int[] g) { return (g[1] >>> 24) / 255f; }
    public static int material(int[] g) { return g[2] & 0xFFFF; }
    public static float blockLight(int[] g) { return (g[2] >>> 16 & 0xFF) / 255f; }
    public static int pbrByte(int[] g) { return g[2] >>> 24; }

    public static int packTranslucent(float[] n, int materialId) {
        return octN(n[0], n[1], n[2], 8) | (materialId & 0xFFFF) << 16;
    }

    public static float[] translucentNormal(int t) { return unoctN(t & 0xFFFF, 8); }
    public static int translucentMaterial(int t) { return t >>> 16; }

    /** bytes per frame at w x h: compact opaque + translucent (depth excluded) */
    public static long bytes(int w, int h) {
        return (long) w * h * (OPAQUE_BYTES + TRANSLUCENT_BYTES);
    }
}
