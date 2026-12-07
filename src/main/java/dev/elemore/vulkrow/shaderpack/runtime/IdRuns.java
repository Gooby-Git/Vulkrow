package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.function.IntUnaryOperator;

/**
 * one batched draw split into runs of consecutive primitives with the same ids (IdRecord key) and
 * overlay (UV1), so each run is drawn with its own entityId / blockEntityId / currentRenderedItemId / entityColor, which
 * is what Iris's per-vertex iris_Entity and overlay give a shader (constant over a primitive). Units are draw elements:
 * indices for an indexed draw (QUADS through the auto or the sorted index buffer: 6 per quad), vertices for a plain
 * TRIANGLES draw (3 per triangle). Game-free (offline tests); reused arrays, no allocation per draw once grown.
 */
public final class IdRuns {

    public int n;
    public int[] first = new int[16], count = new int[16], overlay = new int[16];
    public long[] key = new long[16];

    /**
     * @param rec           the buffer's ids per vertex
     * @param primitives    number of primitives (quads or triangles)
     * @param elementsPer   draw elements per primitive (6 indices per quad, 3 vertices per triangle)
     * @param verticesPer   vertices per primitive (4 per quad, 3 per triangle)
     * @param indexAt       element -> vertex for a sorted index buffer, null = sequential primitives
     * @param overlayAt     vertex -> its UV1 int ({@link DrawIds#NO_OVERLAY_ELEMENT} when the format has none)
     */
    public void compute(IdRecord rec, int primitives, int elementsPer, int verticesPer, IntUnaryOperator indexAt, IntUnaryOperator overlayAt) {
        n = 0;
        for (int p = 0; p < primitives; p++) {
            int v = indexAt == null ? p * verticesPer : indexAt.applyAsInt(p * elementsPer);
            long k = rec.keyAt(v);
            int ov = overlayAt.applyAsInt(v);
            if (n > 0 && key[n - 1] == k && overlay[n - 1] == ov) {
                count[n - 1] += elementsPer;
                continue;
            }
            if (n == first.length) {
                first = java.util.Arrays.copyOf(first, n * 2);
                count = java.util.Arrays.copyOf(count, n * 2);
                overlay = java.util.Arrays.copyOf(overlay, n * 2);
                key = java.util.Arrays.copyOf(key, n * 2);
            }
            first[n] = p * elementsPer;
            count[n] = elementsPer;
            key[n] = k;
            overlay[n++] = ov;
        }
    }

    /** DrawIds' run values for run {@code i} (read by the world pass when the run's draw is bound) */
    public void select(int i) {
        long k = key[i];
        DrawIds.runSet = true;
        DrawIds.runEntity = DrawIds.keyEntity(k);
        DrawIds.runBlockEntity = DrawIds.keyBlockEntity(k);
        DrawIds.runItem = DrawIds.keyItem(k);
        DrawIds.overlayColor(overlay[i], DrawIds.runColor);
    }
}
