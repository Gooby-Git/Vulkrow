package dev.elemore.vulkrow.perf;

/**
 * descriptor-binding counters per binding path, the measurement behind the binding model.
 * Plain counters, cheap enough for every draw (one array add); the render thread writes nearly all of them, another thread's adds
 * may be lost (approximate then, never wrong by more than the racing adds). {@link #frame()} rolls the per-frame window: the
 * {@code -Dvulkrow.profile} section {@code binds} and the quit log print the last whole frame plus the totals.
 * <p>
 * Paths: {@link #B3D} Blaze3D pipelines (net.vulkanmod Pipeline, legacy per-pipeline pools or push descriptors), {@link #NAV_CLASSIC}
 * / {@link #NAV_BINDLESS} the nav ResourceHeap, {@link #API} api 4 (VkGpuDevice, one set per call). Counters: {@link #UPDATES}
 * vkUpdateDescriptorSets calls, {@link #WRITES} descriptors written by them, {@link #ALLOCS} sets allocated, {@link #BINDS}
 * vkCmdBindDescriptorSets calls, {@link #PUSHES} vkCmdPushDescriptorSet calls, {@link #PUSH_WRITES} descriptors pushed,
 * {@link #UBO_BYTES} uniform bytes written into the per-frame ring (B3D only).
 */
public final class BindStats {
    private BindStats() {
    }

    public static final int B3D = 0, NAV_CLASSIC = 1, NAV_BINDLESS = 2, API = 3, PATHS = 4;
    public static final int UPDATES = 0, WRITES = 1, ALLOCS = 2, BINDS = 3, PUSHES = 4, PUSH_WRITES = 5, UBO_BYTES = 6, COUNTERS = 7;
    static final String[] PATH_NAMES = {"b3d", "nav.classic", "nav.bindless", "api"};
    static final String[] NAMES = {"updates", "writes", "allocs", "binds", "pushes", "pushWrites", "uboBytes"};

    private static final long[] total = new long[PATHS * COUNTERS];
    private static final long[] cur = new long[PATHS * COUNTERS];
    private static final long[] last = new long[PATHS * COUNTERS];
    private static long frames;

    public static void add(int path, int counter, long n) {
        cur[path * COUNTERS + counter] += n;
    }

    public static void inc(int path, int counter) {
        cur[path * COUNTERS + counter]++;
    }

    /** render thread, once per frame (Renderer.beginFrame): the window that just ended becomes {@link #last} */
    public static void frame() {
        for (int i = 0; i < cur.length; i++) {
            total[i] += cur[i];
            last[i] = cur[i];
            cur[i] = 0;
        }
        frames++;
    }

    /** the current (unrolled) window */
    public static long current(int path, int counter) {
        return cur[path * COUNTERS + counter];
    }

    public static long lastFrame(int path, int counter) {
        return last[path * COUNTERS + counter];
    }

    public static long total(int path, int counter) {
        return total[path * COUNTERS + counter] + cur[path * COUNTERS + counter];
    }

    public static long frames() {
        return frames;
    }

    /** harness: forget everything */
    public static void reset() {
        java.util.Arrays.fill(total, 0);
        java.util.Arrays.fill(cur, 0);
        java.util.Arrays.fill(last, 0);
        frames = 0;
    }

    /** "b3d updates 3 writes 9 ...; nav.classic ..." of the given window (non-zero counters of non-empty paths only) */
    static String line(long[] a) {
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < PATHS; p++) {
            StringBuilder ps = new StringBuilder();
            for (int c = 0; c < COUNTERS; c++) {
                long v = a[p * COUNTERS + c];
                if (v != 0) ps.append(' ').append(NAMES[c]).append(' ').append(v);
            }
            if (ps.length() == 0) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(PATH_NAMES[p]).append(ps);
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    /** the current window as one line (harness frames) */
    public static String currentLine() {
        return line(cur);
    }

    /** "last frame: ...; total over N frames: ..." (quit log, -Dvulkrow.profile) */
    public static String line() {
        long[] t = new long[total.length];
        for (int i = 0; i < t.length; i++) t[i] = total[i] + cur[i];
        return "descriptor binds last frame: " + line(last) + " | total over " + frames + " frames: " + line(t);
    }
}
