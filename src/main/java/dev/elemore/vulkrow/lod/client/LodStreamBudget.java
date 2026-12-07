// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.client;

/**
 *: how much LOD streaming a frame may do.
 * <p>
 * Three budgets move together: slice bytes handed to the GPU, the render-thread time spent handing them over, and mesh
 * jobs. Feedback from the frame time, additive increase / multiplicative decrease:
 * <ul>
 *   <li>reference = the 10th percentile of the last {@link #WINDOW} frame intervals, capped by the average of recent frames
 *       that streamed nothing: the frame as it costs without streaming (the LODs-off frame is not measurable while LODs
 *       are on; the fast and the quiet frames of the same scene are the closest stand-ins);</li>
 *   <li>a smoothed frame time (EMA, a quarter per frame) more than {@link #OVER} over the reference on a frame that
 *       streamed -> every budget halves (at most once per {@link #COOLDOWN} frames, so one decision is seen before the
 *       next);</li>
 *   <li>within the reference -> every budget grows by 1/16 of its ceiling per frame (floor to ceiling in 16 frames);</li>
 *   <li>whatever the AIMD says, the hand-over time is capped at {@link #SHARE} of the smoothed frame interval (a permanent
 *       backlog never lets a quiet frame through; the AIMD alone cannot see a constant cost);</li>
 *   <li>floors keep streaming alive on a slow machine; ceilings are the user's {@code lod.uploadMiBPerFrame} and the rung's
 *       mesh jobs (never more than the earlier limit).</li>
 * </ul>
 * Pure and allocation-free per frame (render thread). {@code -Dvulkrow.lod.stream=fixed} pins every budget at its ceiling
 * (the earlier behaviour).
 */
public final class LodStreamBudget {
    public static final int WINDOW = 240, COOLDOWN = 8, MIN_SAMPLES = 30;
    public static final double OVER = 1.05;
    /** the most of a frame the slice hand-over may take (1/12: +9 % over the base frame at the fixed point) */
    public static final double SHARE = 1.0 / 12;
    public static final boolean FIXED = "fixed".equals(System.getProperty("vulkrow.lod.stream"));

    private final long floorBytes, floorNanos;
    private long ceilBytes, ceilNanos;
    private long bytes, nanos;
    private final long[] window = new long[WINDOW], sorted = new long[WINDOW];
    private int samples, at, cooldown, sinceSort;
    private double ema, reference, quiet;
    public long halvings, frames;

    /**
     * @param ceilBytes  most slice bytes per frame (lod.uploadMiBPerFrame)
     * @param ceilNanos  most render-thread time per frame for the hand-over
     */
    public LodStreamBudget(long ceilBytes, long ceilNanos) {
        this.ceilBytes = Math.max(1, ceilBytes);
        this.ceilNanos = Math.max(1, ceilNanos);
        this.floorBytes = Math.min(this.ceilBytes, Math.max(64L << 10, this.ceilBytes / 16)); // review #6: a floor never above its ceiling
        this.floorNanos = Math.min(this.ceilNanos, Math.max(100_000L, this.ceilNanos / 16));
        bytes = this.ceilBytes;
        nanos = this.ceilNanos;
    }

    /** the user changed lod.uploadMiBPerFrame: new ceiling, current budget clamped to it */
    public void ceiling(long ceilBytes) {
        this.ceilBytes = Math.max(floorBytes, ceilBytes); // (floor fixed at construction; a smaller ceiling is lifted to it)
        bytes = Math.min(bytes, this.ceilBytes);
    }

    public long bytes() {
        return FIXED ? ceilBytes : bytes;
    }

    /**
     * Render-thread time the slice hand-over may take this frame: the AIMD value, never more than {@link #SHARE} of the smoothed
     * frame interval once there is one (a burst that never lets a quiet frame through has no frame-time reference
     * for the AIMD to react to, so the hand-over is bounded by the frame itself: interval = base + share x interval, i.e. at
     * most share / (1 - share) = 9 % over the base frame).
     */
    public long nanos() {
        if (FIXED) return ceilNanos;
        if (samples < MIN_SAMPLES || ema <= 0) return nanos;
        return Math.min(nanos, Math.max(floorNanos, (long) (ema * SHARE)));
    }

    /** mesh jobs this frame out of the rung's {@code rungJobs} (same share as the byte budget, at least one) */
    public int jobs(int rungJobs) {
        if (FIXED) return rungJobs;
        return (int) Math.max(1, Math.min(rungJobs, Math.round((double) rungJobs * bytes / ceilBytes)));
    }

    public double reference() {
        return reference;
    }

    public double smoothed() {
        return ema;
    }

    /**
     * After a frame: its interval (the time since the previous frame started) and whether it streamed anything
     * (slices handed over or mesh jobs run).
     */
    public void frame(long frameNanos, boolean streamed) {
        frames++;
        if (frameNanos <= 0) return;
        window[at] = frameNanos;
        at = (at + 1) % WINDOW;
        if (samples < WINDOW) samples++;
        ema = ema == 0 ? frameNanos : ema * 0.75 + frameNanos * 0.25;
        if (!streamed) quiet = quiet == 0 ? frameNanos : quiet * 0.9 + frameNanos * 0.1;
        else if (quiet > 0) quiet += (frameNanos - quiet) * 0.0002; // review #6: ages towards the frame (half-life ~3500 frames, ~12 s at 300 fps): no ratchet
        if (samples < MIN_SAMPLES) return; // no reference yet: stay at the ceiling (the loading screen streams at full speed)
        if (sinceSort-- <= 0 || reference == 0) { // the percentile every 16 frames (an insertion sort of 240 longs, no allocation)
            System.arraycopy(window, 0, sorted, 0, samples);
            insertionSort(sorted, samples); // Arrays.sort allocates run buffers on patterned input (measured: 28 B/frame)
            reference = sorted[samples / 10];
            sinceSort = 16;
        }
        // streaming on every frame lifts the percentile itself: the quiet frames' average, when there are any, caps it
        double ref = quiet > 0 ? Math.min(reference, quiet) : reference;
        if (cooldown > 0) cooldown--;
        if (ema > ref * OVER) {
            if (streamed && cooldown == 0) {
                bytes = Math.max(floorBytes, bytes / 2);
                nanos = Math.max(floorNanos, nanos / 2);
                cooldown = COOLDOWN;
                halvings++;
            }
        } else {
            bytes = Math.min(ceilBytes, bytes + Math.max(1, ceilBytes / 16));
            nanos = Math.min(ceilNanos, nanos + Math.max(1, ceilNanos / 16));
        }
    }

    private static void insertionSort(long[] a, int n) {
        for (int i = 1; i < n; i++) {
            long v = a[i];
            int j = i - 1;
            while (j >= 0 && a[j] > v) {
                a[j + 1] = a[j];
                j--;
            }
            a[j + 1] = v;
        }
    }

    public long floorBytes() {
        return floorBytes;
    }

    public long ceilingBytes() {
        return ceilBytes;
    }
}
