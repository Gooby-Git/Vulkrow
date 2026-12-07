package dev.elemore.vulkrow.upscale.fg;

/**
 * pacing math of the frame generation presenter. Pure: no Vulkan, no
 * clock of its own, no allocation. Per real frame N the presenter shows the generated picture (between N-1 and N) and then N:
 * <pre>
 *   gen(N)  at  max(handoff(N), real(N-1) + d/2)
 *   real(N) at  gen(N) + d/2      (uncapped present modes: IMMEDIATE / MAILBOX / FIFO_RELAXED)
 *   real(N) at  gen(N)            (FIFO: the presentation engine spaces the two by one refresh each)
 * </pre>
 * {@code d} = median of the last 8 intervals between real frames handed to the presenter (a hitch moves the median by one
 * sample only). Half intervals are capped at {@link #maxHalfNs}; below {@link #floorNs} per real frame (default 20 fps) no
 * picture is generated (interpolating across 50+ ms shows warping, AMD's guidance is a 60 fps base). {@link #reset} on a
 * swapchain recreate, a resize, a world change: two real frames are needed again before the next generated one.
 */
public final class FgPacer {
    public static final int RING = 8;
    private final long[] hist = new long[RING], sorted = new long[RING];
    private int count, head;
    private long lastHandoff = Long.MIN_VALUE, lastReal = Long.MIN_VALUE;
    /** longest real-frame interval that still gets a generated frame (default 50 ms = 20 fps) */
    public long floorNs = 50_000_000L;
    /** cap of one half interval (a long stall never parks a present for longer) */
    public long maxHalfNs = 25_000_000L;
    /** the last plan (fields, no allocation): when to present the generated and the real picture */
    public long genAt, realAt;

    public void reset() {
        count = 0;
        head = 0;
        lastHandoff = Long.MIN_VALUE;
        lastReal = Long.MIN_VALUE;
    }

    /** a real frame was handed to the presenter at {@code nowNs} (render thread or presenter thread, one caller) */
    public void handoff(long nowNs) {
        if (lastHandoff != Long.MIN_VALUE) {
            long dt = nowNs - lastHandoff;
            if (dt > 0) {
                hist[head] = dt;
                head = (head + 1) % RING;
                if (count < RING) count++;
            }
        }
        lastHandoff = nowNs;
    }

    /** median real-frame interval, 0 with fewer than two handoffs */
    public long interval() {
        if (count == 0) return 0;
        System.arraycopy(hist, 0, sorted, 0, count);
        for (int i = 1; i < count; i++) { // insertion sort of at most 8 longs: no allocation
            long v = sorted[i];
            int j = i - 1;
            while (j >= 0 && sorted[j] > v) sorted[j + 1] = sorted[j--];
            sorted[j + 1] = v;
        }
        return sorted[count / 2];
    }

    /** true when the next generated picture is worth showing (history known, real frame rate above the floor) */
    public boolean interpolate() {
        long d = interval();
        return d > 0 && d <= floorNs;
    }

    /**
     * Plans the two presents of the real frame handed over at {@code nowNs} ({@link #handoff} called first): fills
     * {@link #genAt} / {@link #realAt}. {@code fifo}: the present mode paces by itself (no wait between the two).
     */
    public void plan(long nowNs, boolean fifo) {
        long half = Math.min(interval() / 2, maxHalfNs);
        genAt = lastReal == Long.MIN_VALUE || fifo ? nowNs : Math.max(nowNs, Math.min(lastReal + half, nowNs + half));
        realAt = fifo ? genAt : genAt + half;
    }

    /** the real picture was presented at {@code ns} (the next generated picture is placed half an interval after it) */
    public void realPresented(long ns) {
        lastReal = ns;
    }
}
