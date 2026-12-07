// SPDX-License-Identifier: LGPL-3.0-only AND Apache-2.0
// Copyright (c) the Iris contributors (IrisShaders/Iris); Copyright (c) 2016, 2017, 2018, 2019 FabricMC (NormalHelper)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/
//   mixin/vertices/MixinBufferBuilder.java (fillExtendedData: per QUAD / TRIANGLE mean uv, tangent, glyph normal),
//   vertices/sodium/ModelToEntityVertexSerializer.java + EntityToTerrainVertexSerializer.java (entity / block quads: tangent
//   from vertex 0's packed normal), vertices/sodium/GlyphExtVertexSerializer.java (text quads: face normal + tangent), and
//   vertices/NormalHelper.java (Apache-2.0, FabricMC: computeFaceNormal, computeTangent, computeTangentSmooth, rsqrt).
// Modified by Vulkrow contributors ((a), 2026-12-04): the values go to a separate 16-byte-per-vertex
//   stream (vertex binding 2) instead of an extended vertex format; NormI8 packing re-implemented from its arithmetic
//   ((int) (c * 127) & 0xFF per byte, unpack = signed byte / 127); JOML Vector3f.normalize written out; raw memory reads.
package dev.elemore.vulkrow.shaderpack.runtime;

import org.lwjgl.system.MemoryUtil;

import java.util.List;

/**
 * Iris's per-primitive extended vertex data for the three vanilla formats it extends while a pack is in use
 * (NEW_ENTITY -> ENTITY, POSITION_COLOR_TEX_LIGHTMAP -> GLYPH, BLOCK -> TERRAIN), computed from a draw's vertices into Vulkrow's
 * aux stream: per vertex 16 bytes = {@code mc_midTexCoord} float x2 (+0), {@code at_tangent} byte x4 (+8, raw: Iris's
 * TANGENT element is GENERIC BYTE, i.e. NOT normalized: the shader reads -127..127, w = +-127 handedness), and at +12 the
 * glyph's normal (snorm8 x3 + 0: text has no Normal element; Iris writes (0, 1, 0), then per QUAD the face normal while
 * the level renders). Entity and block quads take the arithmetic of Iris's terrain-vertex serializers (the path the reference setup uses):
 * tangent from vertex 0's own normal, normals unchanged; text quads the face normal (both Iris paths agree there);
 * triangles (any format) MixinBufferBuilder's: mean of 3 uvs, per-vertex tangent from the vertex's own normal
 * (computeTangentSmooth). Other modes: Iris fills nothing (zeros; glyph normal (0, 1, 0)). TERRAIN's mc_Entity at
 * +12 (SHORT x2: the caller's ids, per complete quad as Iris's EntityToTerrainVertexSerializer: moving blocks drawn through
 * the bulk quad path (putBulkData, the path of the reference setup) carry (currentRenderedEntity,
 * currentRenderedBlockEntity) and at_midBlock 0; MixinBufferBuilder's (-1, -1) + computeMidBlock applies to addVertex writers
 * (the beacon beam): the caller passes (-1, -1) there; its computeMidBlock is NOT ported (constant (0, 0, 0, 1))).
 * Pure (raw addresses), allocation-free; render thread or tests.
 */
public final class ExtendedVertexData {
    private ExtendedVertexData() {}

    public static final int NONE = 0, ENTITY = 1, GLYPH = 2, TERRAIN = 3;
    /** bytes per vertex in the aux stream */
    public static final int STRIDE = 16;

    private static final List<String> NEW_ENTITY = List.of("Position", "Color", "UV0", "UV1", "UV2", "Normal"),
            TEXT = List.of("Position", "Color", "UV0", "UV2"), BLOCK = List.of("Position", "Color", "UV0", "UV2", "Normal");

    /** the Iris extension of a vanilla format by its element names (NONE for every other format) */
    public static int kind(List<String> elements) {
        if (elements == null)
            return NONE;
        if (elements.equals(NEW_ENTITY))
            return ENTITY;
        if (elements.equals(TEXT))
            return GLYPH;
        if (elements.equals(BLOCK))
            return TERRAIN;
        return NONE;
    }

    /** the vanilla vertex size of a kind's format (36, 28, 32) */
    public static int vertexSize(int kind) {
        return switch (kind) {
            case ENTITY -> 36;
            case GLYPH -> 28;
            case TERRAIN -> 32;
            default -> 0;
        };
    }

    /** offset of the Normal element (-1: none) */
    static int normalOffset(int kind) {
        return kind == ENTITY ? 32 : kind == TERRAIN ? 28 : -1;
    }

    /** Iris NormI8.pack: each component (int) (c * 127) & 0xFF (truncation, NaN -> 0) */
    public static int pack(float x, float y, float z, float w) {
        return ((int) (x * 127) & 0xFF) | (((int) (y * 127) & 0xFF) << 8) | (((int) (z * 127) & 0xFF) << 16) | (((int) (w * 127) & 0xFF) << 24);
    }

    static float unpack(int packed, int shift) {
        return ((byte) ((packed >> shift) & 0xFF)) * (1.0f / 127.0f);
    }

    /** (0, 1, 0) as vanilla BufferBuilder.setNormal stores it (Iris's glyph default) */
    public static final int GLYPH_UP = pack(0, 1, 0, 0);

    /**
     * Fills {@code vertexCount} aux records at {@code dst} from the vanilla vertices at {@code src} ({@link #vertexSize} of
     * {@code kind} bytes each, Position at 0, UV0 at 16 in all three formats). {@code primVerts} 4 = QUADS, 3 = TRIANGLES,
     * anything else = no per-primitive data. Vertices of an incomplete last primitive get zeros.
     */
    public static void fill(long src, int kind, int primVerts, int vertexCount, long dst) {
        fill(src, kind, primVerts, vertexCount, dst, 0);
    }

    /** {@code terrainIds} = TERRAIN's mc_Entity (entity in the low short, block entity in the high), written per complete quad */
    public static void fill(long src, int kind, int primVerts, int vertexCount, long dst, int terrainIds) {
        int vs = vertexSize(kind);
        if (vs == 0)
            throw new IllegalArgumentException("kind " + kind);
        MemoryUtil.memSet(dst, 0, (long) vertexCount * STRIDE);
        int done = 0;
        if (primVerts == 4) {
            for (; done + 4 <= vertexCount; done += 4)
                quad(src + (long) done * vs, vs, kind, dst + (long) done * STRIDE);
        } else if (primVerts == 3) {
            for (; done + 3 <= vertexCount; done += 3)
                tri(src + (long) done * vs, vs, kind, dst + (long) done * STRIDE);
        }
        if (kind == GLYPH)
            for (int v = done; v < vertexCount; v++)
                MemoryUtil.memPutInt(dst + (long) v * STRIDE + 12, GLYPH_UP);
        if (kind == TERRAIN && primVerts == 4 && terrainIds != 0)
            for (int v = 0; v < done; v++)
                MemoryUtil.memPutInt(dst + (long) v * STRIDE + 12, terrainIds);
    }

    /** TERRAIN mc_Entity (entity, blockEntity) as the aux record's +12 int (two shorts, little endian) */
    public static int terrainIds(int entity, int blockEntity) {
        return (entity & 0xFFFF) | (blockEntity << 16);
    }

    private static float x(long p) { return MemoryUtil.memGetFloat(p); }
    private static float y(long p) { return MemoryUtil.memGetFloat(p + 4); }
    private static float z(long p) { return MemoryUtil.memGetFloat(p + 8); }
    private static float u(long p) { return MemoryUtil.memGetFloat(p + 16); }
    private static float v(long p) { return MemoryUtil.memGetFloat(p + 20); }

    private static void quad(long s, int vs, int kind, long d) {
        long p0 = s, p1 = s + vs, p2 = s + 2L * vs, p3 = s + 3L * vs;
        float midU = (u(p0) + u(p1) + u(p2) + u(p3)) * 0.25f, midV = (v(p0) + v(p1) + v(p2) + v(p3)) * 0.25f;
        int tangent, normal = 0;
        if (kind == GLYPH) { // GlyphExtVertexSerializer / MixinBufferBuilder: face normal (NormalHelper.computeFaceNormal)
            float dx0 = x(p2) - x(p0), dy0 = y(p2) - y(p0), dz0 = z(p2) - z(p0);
            float dx1 = x(p3) - x(p1), dy1 = y(p3) - y(p1), dz1 = z(p3) - z(p1);
            float nx = dy0 * dz1 - dz0 * dy1, ny = dz0 * dx1 - dx0 * dz1, nz = dx0 * dy1 - dy0 * dx1;
            float inv = 1.0f / (float) Math.sqrt(nx * nx + (ny * ny + nz * nz)); // JOML Vector3f.normalize (0 -> NaN, as Iris)
            nx *= inv;
            ny *= inv;
            nz *= inv;
            normal = pack(nx, ny, nz, 0);
            tangent = tangent(nx, ny, nz, p0, p1, p2, false, false);
        } else { // Model/EntityToTerrainVertexSerializer: vertex 0's normal, -1 for a zero tangent
            int n = MemoryUtil.memGetInt(p0 + normalOffset(kind));
            tangent = tangent(unpack(n, 0), unpack(n, 8), unpack(n, 16), p0, p1, p2, false, true);
        }
        for (int i = 0; i < 4; i++) {
            long o = d + (long) i * STRIDE;
            MemoryUtil.memPutFloat(o, midU);
            MemoryUtil.memPutFloat(o + 4, midV);
            MemoryUtil.memPutInt(o + 8, tangent);
            MemoryUtil.memPutInt(o + 12, normal);
        }
    }

    private static void tri(long s, int vs, int kind, long d) {
        long p0 = s, p1 = s + vs, p2 = s + 2L * vs;
        float midU = (u(p0) + u(p1) + u(p2)) / 3, midV = (v(p0) + v(p1) + v(p2)) / 3;
        for (int i = 0; i < 3; i++) {
            long o = d + (long) i * STRIDE;
            int n = kind == GLYPH ? GLYPH_UP : MemoryUtil.memGetInt(s + (long) i * vs + normalOffset(kind));
            MemoryUtil.memPutFloat(o, midU);
            MemoryUtil.memPutFloat(o + 4, midV);
            MemoryUtil.memPutInt(o + 8, tangent(unpack(n, 0), unpack(n, 8), unpack(n, 16), p0, p1, p2, true, false));
            if (kind == GLYPH)
                MemoryUtil.memPutInt(o + 12, GLYPH_UP);
        }
    }

    /** NormalHelper.rsqrt: 1 / sqrt, and 1 for 0 (a zero vector stays zero) */
    private static float rsqrt(float value) {
        return value == 0.0f ? 1.0f : (float) (1.0 / Math.sqrt(value));
    }

    /**
     * NormalHelper.computeTangent (smooth = computeTangentSmooth: the positions are first projected onto the normal's plane;
     * zeroMinusOne = the 18-argument variant's "zero tangent -> -1")
     */
    static int tangent(float normalX, float normalY, float normalZ, long p0, long p1, long p2, boolean smooth, boolean zeroMinusOne) {
        float x0 = x(p0), y0 = y(p0), z0 = z(p0), x1 = x(p1), y1 = y(p1), z1 = z(p1), x2 = x(p2), y2 = y(p2), z2 = z(p2);
        if (smooth) {
            float d0 = x0 * normalX + y0 * normalY + z0 * normalZ;
            float d1 = x1 * normalX + y1 * normalY + z1 * normalZ;
            float d2 = x2 * normalX + y2 * normalY + z2 * normalZ;
            x0 -= d0 * normalX;
            y0 -= d0 * normalY;
            z0 -= d0 * normalZ;
            x1 -= d1 * normalX;
            y1 -= d1 * normalY;
            z1 -= d1 * normalZ;
            x2 -= d2 * normalX;
            y2 -= d2 * normalY;
            z2 -= d2 * normalZ;
        }
        float edge1x = x1 - x0, edge1y = y1 - y0, edge1z = z1 - z0;
        float edge2x = x2 - x0, edge2y = y2 - y0, edge2z = z2 - z0;
        float u0 = u(p0), v0 = v(p0);
        float deltaU1 = u(p1) - u0, deltaV1 = v(p1) - v0, deltaU2 = u(p2) - u0, deltaV2 = v(p2) - v0;
        float fdenom = deltaU1 * deltaV2 - deltaU2 * deltaV1;
        float f = fdenom == 0.0 ? 1.0f : 1.0f / fdenom;
        float tangentx = f * (deltaV2 * edge1x - deltaV1 * edge2x);
        float tangenty = f * (deltaV2 * edge1y - deltaV1 * edge2y);
        float tangentz = f * (deltaV2 * edge1z - deltaV1 * edge2z);
        float tcoeff = rsqrt(tangentx * tangentx + tangenty * tangenty + tangentz * tangentz);
        tangentx *= tcoeff;
        tangenty *= tcoeff;
        tangentz *= tcoeff;
        if (zeroMinusOne && tangentx == 0.0f && tangenty == 0.0f && tangentz == 0.0f)
            return -1;
        float bitangentx = f * (-deltaU2 * edge1x + deltaU1 * edge2x);
        float bitangenty = f * (-deltaU2 * edge1y + deltaU1 * edge2y);
        float bitangentz = f * (-deltaU2 * edge1z + deltaU1 * edge2z);
        float bitcoeff = rsqrt(bitangentx * bitangentx + bitangenty * bitangenty + bitangentz * bitangentz);
        bitangentx *= bitcoeff;
        bitangenty *= bitcoeff;
        bitangentz *= bitcoeff;
        // predicted bitangent = tangent x normal; its sign against the uv bitangent is the handedness
        float pbitangentx = tangenty * normalZ - tangentz * normalY;
        float pbitangenty = tangentz * normalX - tangentx * normalZ;
        float pbitangentz = tangentx * normalY - tangenty * normalX;
        float dot = bitangentx * pbitangentx + bitangenty * pbitangenty + bitangentz * pbitangentz;
        return pack(tangentx, tangenty, tangentz, dot < 0 ? -1.0f : 1.0f);
    }
}
