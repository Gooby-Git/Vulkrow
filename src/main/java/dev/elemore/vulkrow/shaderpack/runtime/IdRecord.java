package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * the {@link DrawIds#key} of every vertex of one BufferBuilder, stored where it changes (vertex index,
 * key). Iris writes the key into each vertex (iris_Entity); Vulkrow keeps the vanilla vertex bytes and this side record,
 * handed from the BufferBuilder to its MeshData. Render thread only.
 */
public final class IdRecord {

    private int[] first = new int[8];
    private long[] keys = new long[8];
    private int n;
    private long last;

    /** vertex {@code index} (0-based, in write order) carries {@code key} */
    public void vertex(int index, long key) {
        if (n > 0 && key == last)
            return;
        if (n == first.length) {
            first = java.util.Arrays.copyOf(first, n * 2);
            keys = java.util.Arrays.copyOf(keys, n * 2);
        }
        first[n] = index;
        keys[n++] = key;
        last = key;
    }

    public int transitions() {
        return n;
    }

    /** the key of vertex {@code v}: the last transition at or before it (the first one for a vertex before any) */
    public long keyAt(int v) {
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (first[mid] <= v)
                lo = mid;
            else
                hi = mid - 1;
        }
        return keys[lo];
    }
}
