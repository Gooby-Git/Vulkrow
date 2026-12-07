package dev.elemore.vulkrow.shaderpack.runtime;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * hand-off between the world pass and VulkanMod's Drawer for Iris's extended vertex data
 * ({@link ExtendedVertexData}). {@link WorldPass#beforeDraw} arms {@link #kind} when the bound pack pipeline reads the aux
 * stream (vertex binding 2: mc_midTexCoord / at_tangent / the glyph normal); the Drawer's immediate draw consumes it,
 * computes the stream from the draw's vertices into {@link #compute}'s reused buffer, uploads it next to the vertices and
 * binds it. A pipeline with binding 2 always has a fallback bound first (VkPackBackend.bindExternalDraw: zeros), so a draw
 * that never reaches the Drawer's CPU path (a VBO) stays valid. Render thread only; no allocation once the buffer is large
 * enough.
 */
public final class AuxStream {
    private AuxStream() {}

    /** the next immediate draw's {@link ExtendedVertexData} kind (0 = no aux stream wanted); consumed by the draw */
    public static int kind;
    /** the next draw's TERRAIN mc_Entity ({@link ExtendedVertexData#terrainIds}), set with {@link #kind} */
    public static int terrainIds;
    /** tests / diagnostics: aux streams filled */
    public static long filled;

    private static ByteBuffer scratch;

    /**
     * the aux stream of {@code vertexCount} vertices at {@code vertexData}'s position in {@code kind}'s format (null when
     * the draw's vertex size is not that format's: the fallback binding stays), {@code primVerts} 4 QUADS / 3 TRIANGLES
     */
    public static ByteBuffer compute(ByteBuffer vertexData, int vertexSize, int kind, int primVerts, int vertexCount) {
        if (vertexSize != ExtendedVertexData.vertexSize(kind) || vertexCount <= 0
                || vertexData.remaining() < (long) vertexSize * vertexCount)
            return null;
        int bytes = vertexCount * ExtendedVertexData.STRIDE;
        ByteBuffer s = scratch;
        if (s == null || s.capacity() < bytes) {
            if (s != null)
                MemoryUtil.memFree(s);
            scratch = s = MemoryUtil.memAlloc(Math.max(bytes + bytes / 2, 64 * 1024));
        }
        ExtendedVertexData.fill(MemoryUtil.memAddress(vertexData), kind, primVerts, vertexCount, MemoryUtil.memAddress0(s), terrainIds);
        s.position(0).limit(bytes);
        filled++;
        return s;
    }
}
