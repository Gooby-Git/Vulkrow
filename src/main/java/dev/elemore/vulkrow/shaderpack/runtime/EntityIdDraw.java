package dev.elemore.vulkrow.shaderpack.runtime;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.function.IntUnaryOperator;

/**
 * , game side: BufferUploader.drawWithShader of a mesh with recorded ids (IdCarrier) while the world pass
 * runs. {@link #prepare} splits the mesh into runs and selects run 0 BEFORE the shader is applied (so the world pass's
 * bind reads run 0's values); after the bind, {@link #split} says whether the draw was substituted and has more than one
 * run, and {@link #beforeRun} re-binds the pack draw with run i's ids (WorldPass.beforeRun: only those members change). Render thread only; no allocation per draw.
 */
public final class EntityIdDraw {

    private EntityIdDraw() {}

    public static final IdRuns RUNS = new IdRuns();

    private static final class Overlay implements IntUnaryOperator {
        long addr;
        int stride, offset;

        @Override
        public int applyAsInt(int v) {
            return offset < 0 ? DrawIds.NO_OVERLAY_ELEMENT : MemoryUtil.memGetInt(addr + (long) v * stride + offset);
        }
    }

    private static final class Index implements IntUnaryOperator {
        long addr;

        @Override
        public int applyAsInt(int e) {
            return MemoryUtil.memGetShort(addr + 2L * e) & 0xFFFF;
        }
    }

    private static final Overlay OVERLAY = new Overlay();
    private static final Index INDEX = new Index();

    /** runs for {@code mesh} with run 0 selected, or null (no record, no world pass, a layout the split does not handle) */
    public static IdRuns prepare(MeshData mesh) {
        IdRecord rec = ((IdCarrier) (Object) mesh).vulkrow$ids();
        if (rec == null || rec.transitions() == 0 || SubstitutionHook.active == null)
            return null;
        MeshData.DrawState ds = mesh.drawState();
        VertexFormat f = ds.format();
        boolean quads = ds.mode() == VertexFormat.Mode.QUADS;
        if (!quads && ds.mode() != VertexFormat.Mode.TRIANGLES)
            return null;
        ByteBuffer ib = mesh.indexBuffer();
        if (ib != null && (!quads || ds.indexType() != VertexFormat.IndexType.SHORT))
            return null; // sorted triangles / 32-bit sorted indices: drawn as before (one run of the first vertex's ids)
        ByteBuffer vb = mesh.vertexBuffer();
        OVERLAY.addr = MemoryUtil.memAddress(vb);
        OVERLAY.stride = f.getVertexSize();
        OVERLAY.offset = f.contains(VertexFormatElement.UV1) ? f.getOffset(VertexFormatElement.UV1) : -1;
        IntUnaryOperator indexAt = null;
        if (ib != null) {
            INDEX.addr = MemoryUtil.memAddress(ib);
            indexAt = INDEX;
        }
        int verticesPer = quads ? 4 : 3;
        RUNS.compute(rec, ds.vertexCount() / verticesPer, quads ? 6 : 3, verticesPer, indexAt, OVERLAY);
        if (RUNS.n == 0)
            return null;
        RUNS.select(0);
        return RUNS;
    }

    /** after the shader bind: the draw is substituted and needs more than one run */
    public static boolean split(IdRuns runs) {
        WorldPass w = SubstitutionHook.active;
        return runs != null && runs.n > 1 && w != null && w.substitutedPending();
    }

    /**
     * Drawer.drawRuns callback: bind run {@code i}'s values. False = the world pass failed on this bind (it is off for the
     * session from the next frame, SubstitutionHook.beforeDraw): the remaining runs of this one draw are dropped.
     */
    public static boolean beforeRun(int i) {
        RUNS.select(i);
        WorldPass w = SubstitutionHook.active;
        if (w == null)
            return false;
        try {
            return w.beforeRun();
        } catch (RuntimeException e) {
            w.failNow("draw run: " + e);
            return false;
        }
    }

    public static void done() {
        DrawIds.runSet = false;
    }
}
