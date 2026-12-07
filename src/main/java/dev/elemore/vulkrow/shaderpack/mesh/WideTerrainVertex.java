package dev.elemore.vulkrow.shaderpack.mesh;

import net.vulkanmod.render.vertex.PlaneSnap;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The PACK-path terrain vertex (spec, GeometryNeeds.WIDE_TERRAIN; 36 bytes). Used only while Navidson is
 * active; the raster path keeps the 16-byte compressed vertex (net.vulkanmod.render.vertex.VertexBuilder), so the
 * x2.25 section memory applies only with the pack on. Pure packing, no renderer state: the mesher integration point is
 * BlockRenderer.bufferQuad.
 * <pre>
 * +0  int16 x3  position, 1/2048 block, -4 block offset, PlaneSnap rounding (identical to the 16-byte format)
 * +6  uint8 x2  lightmap coordinate block, sky (0..240 as vanilla packs it; gl_TextureMatrix[1] maps it, Iris)
 * +8  unorm16x2 uv0
 * +12 RGBA8     colour: tint x face shade; separateAo -> alpha = AO, else AO multiplied into rgb (alpha = 1)
 * +16 snorm8x3  normal, then uint8 uv0 bias bits (bit 0 u, bit 1 v: set = the corner's uv is below the quad's uv centroid;
 *               , Iris's +-u_TexCoordShrink nudge, read by the pack vertex shader as vulkrow_InUv0Bias, location 24)
 * +20 snorm8x4  tangent xyz + handedness (at_tangent.w)
 * +24 unorm16x2 mc_midTexCoord (sprite centre)
 * +28 int8 x3   at_midBlock = (int) ((block centre - UNSNAPPED vertex) x 64), byte-wrapped (Iris packMidBlock), uint8 light emission (at_midBlock.w)
 * +32 uint16    mc_Entity.x block id (block.properties), uint8 mc_Entity.y render type, uint8 pad
 * </pre>
 */
public final class WideTerrainVertex {

    public static final int BYTES = 36;
    /** gl_TextureMatrix[0] scale for uv0 read as UNORM16 (stored x32768) */
    public static final double UV0_TO_UNIT = 65535.0 / 32768.0;
    public static final int QUAD_BYTES = 4 * BYTES;
    static final float POS_OFFSET = -4.0f;

    /**
     * One quad as the mesher has it: section-relative float positions (UNSNAPPED), per-vertex colour (ARGB tint x shade,
     * AO not applied), per-vertex AO 0..1, uv 0..1, vanilla packed light (block | sky << 16 in 0..240 each), face normal,
     * sprite bounds (u0, v0, u1, v1), the block's section-relative min corner, its light emission, block.properties id
     * and render type.
     */
    public record Quad(float[] pos, int[] argb, float[] ao, float[] uv, int[] light, float[] normal, float[] sprite,
                       float[] blockOrigin, int emission, int blockId, int renderType) {}

    private WideTerrainVertex() {}

    public static void writeQuad(ByteBuffer dst, int off, Quad q, boolean separateAo) {
        ByteBuffer b = dst.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        byte[] tangent = tangent(q);
        // mc_midTexCoord as Iris (XHFPTerrainVertex: XHFPModelVertexType.encodeOld of the CENTROID of the quad's four
        // uvs, Math.round on the x32768 grid; Iris 1.8.14, LGPL logic): was the sprite centre, which differs on partial quads
        float[] t = q.uv();
        short midU = unorm16(Math.round((t[0] + t[2] + t[4] + t[6]) * 0.25f * UV_GRID) / UV_GRID);
        short midV = unorm16(Math.round((t[1] + t[3] + t[5] + t[7]) * 0.25f * UV_GRID) / UV_GRID);
        float cu = (t[0] + t[2] + t[4] + t[6]) * 0.25f, cv = (t[1] + t[3] + t[5] + t[7]) * 0.25f;
        for (int i = 0; i < 4; i++) {
            int o = off + i * BYTES;
            float x = q.pos()[3 * i], y = q.pos()[3 * i + 1], z = q.pos()[3 * i + 2];
            b.putShort(o, snapPos(x));
            b.putShort(o + 2, snapPos(y));
            b.putShort(o + 4, snapPos(z));
            int light = q.light()[i];
            b.put(o + 6, (byte) (light & 0xFF));
            b.put(o + 7, (byte) ((light >>> 16) & 0xFF));
            // uv0 on the compressed format's x32768 grid (the raster fallback reads these 16 bytes as-is); the
            // pack pipeline reads it as UNORM16 and gl_TextureMatrix[0] scales by 65535/32768 (UV0_TO_UNIT)
            // ROUNDED as Iris (XHFPTerrainVertex.encodeTexture: Math.round(u * 32768) +-1 toward the centroid, the
            // shader adds back +-u_TexCoordShrink, just under one quantum: net round(u * 32768) / 32768). The truncation it replaces put
            // texel edges up to 1/32 texel off on every pack (texel-edge lines at grazing angles, Iris gate fast-all3)
            b.putShort(o + 8, uv16(q.uv()[2 * i]));
            b.putShort(o + 10, uv16(q.uv()[2 * i + 1]));
            int c = q.argb()[i];
            float ao = q.ao()[i];
            float r = ((c >> 16) & 0xFF) / 255f, g = ((c >> 8) & 0xFF) / 255f, bl = (c & 0xFF) / 255f;
            if (!separateAo) {
                r *= ao;
                g *= ao;
                bl *= ao;
            }
            b.put(o + 12, u8(r)).put(o + 13, u8(g)).put(o + 14, u8(bl)).put(o + 15, u8(separateAo ? ao : ((c >>> 24) & 0xFF) / 255f));
            b.put(o + 16, s8(q.normal()[0])).put(o + 17, s8(q.normal()[1])).put(o + 18, s8(q.normal()[2]))
                    .put(o + 19, uvBiasBits(t[2 * i], t[2 * i + 1], cu, cv));
            b.put(o + 20, tangent[0]).put(o + 21, tangent[1]).put(o + 22, tangent[2]).put(o + 23, tangent[3]);
            b.putShort(o + 24, midU).putShort(o + 26, midV);
            for (int a = 0; a < 3; a++) {
                float centre = q.blockOrigin()[a] + 0.5f;
                // Iris ExtendedDataHelper.packMidBlock, (int) (d * 64) & 0xFF: truncation toward zero and a byte
                // wrap past +-2 blocks (was Math.round + clamp to +-127: 1/64 off on offset plants)
                b.put(o + 28 + a, (byte) (int) ((centre - q.pos()[3 * i + a]) * 64));
            }
            b.put(o + 31, (byte) Math.max(0, Math.min(255, q.emission())));
            b.putShort(o + 32, (short) (q.blockId() & 0xFFFF));
            b.put(o + 34, (byte) q.renderType()).put(o + 35, (byte) 0);
        }
    }

    /**
     * Iris's per-corner uv nudge (Iris 1.21.1 XHFPTerrainVertex.encodeTexture stores round(u * 32768) + bias,
     * bias = u < centroid ? +1 : -1, and the terrain program sets u_TexCoordShrink = 1/32768 - (1/atlasWidth) / 2^subTexelBits, so the
     * vertex shader's uv is round(u * 32768) / 32768 + bias * (1/atlasWidth) / 2^subTexelBits: every corner pulled toward the quad's
     * uv centroid by 1/2^subTexelBits texel). The bits say which corners are below the centroid (bias +1); the shader adds
     * (bit ? +1 : -1) * vulkrow_Uv0Decode.yz. Without it a texel boundary that crosses a pixel centre exactly (the gate's camera sits
     * on .5 block coordinates, so many do) picked the other texel on whole rows and along every receding texel edge.
     */
    public static byte uvBiasBits(float u, float v, float centroidU, float centroidV) {
        return (byte) ((u < centroidU ? 1 : 0) | (v < centroidV ? 2 : 0));
    }

    /** sub-texel precision Iris's shrink assumes (GL sub-texel bits; 8 on RADV / radeonsi, Vulkan subTexelPrecisionBits 8 on most GPUs) */
    public static final int SUB_TEXEL_BITS = Integer.getInteger("vulkrow.pack.uvShrinkBits", 8);

    /** the per-axis nudge vulkrow_Uv0Decode.yz for a block atlas of the given size: (1 / size) / 2^SUB_TEXEL_BITS, 0 when off */
    public static double uvNudge(double atlasSize) {
        return atlasSize > 0 && SUB_TEXEL_BITS > 0 ? 1.0 / atlasSize / (1 << SUB_TEXEL_BITS) : 0;
    }

    /** -Dvulkrow.pack.uvUnshrink=false keeps vanilla's shrunk uvs in the pack mesher (A/B) */
    public static final boolean UNSHRINK = !"false".equals(System.getProperty("vulkrow.pack.uvUnshrink"));

    /**
     * undo vanilla's bake-time uv shrink, per axis, in place. FaceBakery (and the fluid top) lerp every corner
     * toward the face's uv centre by TextureAtlasSprite.uvShrinkRatio() = 4 / max(atlas width, height); the Iris gate's terrain
     * (the reference mesher) shows texel boundaries at the UNSHRUNK positions (measured). The
     * centre is the quad's uv centroid (the lerp keeps it). Applied only when the unshrunk corners land on the quarter-texel grid
     * and the given ones do not, so quads that were never shrunk (FRAPI spriteBake, rotated fluid flow) stay as they are.
     * Returns true if an axis changed.
     */
    public static boolean unshrinkVanillaUv(float[] uv, int atlasW, int atlasH) {
        int size = Math.max(atlasW, atlasH);
        if (!UNSHRINK || size < 16)
            return false;
        double k = 1 / (1 - 4.0 / size);
        boolean changed = false;
        double[] un = new double[4];
        for (int a = 0; a < 2; a++) {
            double grid = 4.0 * (a == 0 ? atlasW : atlasH);
            double c = ((double) uv[a] + uv[2 + a] + uv[4 + a] + uv[6 + a]) * 0.25;
            boolean rawOn = true, unOn = true;
            for (int i = 0; i < 4; i++) {
                double x = uv[2 * i + a];
                un[i] = c + (x - c) * k;
                rawOn &= onGrid(x * grid);
                unOn &= onGrid(un[i] * grid);
            }
            if (unOn && !rawOn) {
                for (int i = 0; i < 4; i++)
                    uv[2 * i + a] = (float) un[i];
                changed = true;
            }
        }
        return changed;
    }

    private static boolean onGrid(double v) {
        return Math.abs(v - Math.rint(v)) < 0.01;
    }

    /** same rounding as the 16-byte format (PlaneSnap) */
    public static short snapPos(float v) {
        return (short) Math.round(PlaneSnap.snap(v) * PlaneSnap.STEPS + POS_OFFSET * PlaneSnap.STEPS);
    }

    public static float unpackPos(short s) {
        return s / PlaneSnap.STEPS - POS_OFFSET;
    }

    /** per-quad tangent from positions and uvs (vertices 0, 1, 2), snorm8 xyz + handedness */
    static byte[] tangent(Quad q) {
        float[] p = q.pos(), t = q.uv();
        float e1x = p[3] - p[0], e1y = p[4] - p[1], e1z = p[5] - p[2];
        float e2x = p[6] - p[0], e2y = p[7] - p[1], e2z = p[8] - p[2];
        float du1 = t[2] - t[0], dv1 = t[3] - t[1], du2 = t[4] - t[0], dv2 = t[5] - t[1];
        float det = du1 * dv2 - du2 * dv1;
        float f = Math.abs(det) < 1e-12f ? 0 : 1 / det;
        float tx = f * (dv2 * e1x - dv1 * e2x), ty = f * (dv2 * e1y - dv1 * e2y), tz = f * (dv2 * e1z - dv1 * e2z);
        float bx = f * (du1 * e2x - du2 * e1x), by = f * (du1 * e2y - du2 * e1y), bz = f * (du1 * e2z - du2 * e1z);
        float l = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (l < 1e-12f) {
            // degenerate uv: any vector perpendicular to the normal
            float[] n = q.normal();
            tx = Math.abs(n[1]) > 0.9f ? 1 : 0;
            ty = 0;
            tz = Math.abs(n[1]) > 0.9f ? 0 : 1;
            l = 1;
        }
        tx /= l;
        ty /= l;
        tz /= l;
        float[] n = q.normal();
        // handedness against the predicted bitangent cross(t, n), as Iris (NormalHelper.computeTangent):
        // packs build binormal = cross(at_tangent.xyz, gl_Normal) * at_tangent.w, which must be the uv V direction. Vulkrow
        // used cross(n, t) (the negation), so every normal map's green axis and the packs' own tangent-space effects
        // (water normals, POM) were flipped against Iris.
        float cx = ty * n[2] - tz * n[1], cy = tz * n[0] - tx * n[2], cz = tx * n[1] - ty * n[0];
        float w = (cx * bx + cy * by + cz * bz) < 0 ? -1 : 1;
        return new byte[]{s8(tx), s8(ty), s8(tz), s8(w)};
    }

    static byte u8(float v) {
        return (byte) Math.round(Math.max(0, Math.min(1, v)) * 255);
    }

    static byte s8(float v) {
        return (byte) Math.round(Math.max(-1, Math.min(1, v)) * 127);
    }

    /** the x32768 uv grid (Iris TEXTURE_MAX_VALUE) */
    static final float UV_GRID = 32768f;

    /** uv0 on the x32768 grid, rounded to nearest as Iris; 1.0 stays 32768 (0x8000 read as UNORM16 x 65535/32768 = 1.0) */
    public static short uv16(float u) {
        return (short) Math.round(u * UV_GRID);
    }

    static short unorm16(float v) {
        return (short) Math.round(Math.max(0, Math.min(1, v)) * 65535);
    }
}
