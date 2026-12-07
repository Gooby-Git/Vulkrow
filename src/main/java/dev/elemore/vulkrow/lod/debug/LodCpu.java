// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.debug;

import java.util.Locale;

/**
 * render-thread CPU scopes around Distant Terrain's per-frame work (nanoTime sums, no GPU, no Minecraft types).
 * {@link #begin} returns a start stamp and {@link #end} adds the elapsed time to a scope; scopes may nest (the totals
 * {@link #BEFORE} and {@link #RENDER} contain the inner ones). {@link #take} formats the window since the last call as
 * ms per frame and resets it; it is what the {@code -Dvulkrow.profile} line prints after "lodcpu". Render thread only; a scope
 * that never ran prints nothing. Cost when nobody reads the line: two nanoTime calls per scope per frame.
 */
public final class LodCpu {
    /** BEFORE = LodDriver.beforeMainPass in full; CLIENT = the residency feed's frame inside it; PREPARE = LodRenderer.prepare inside it. */
    public static final int BEFORE = 0, CLIENT = 1, PREPARE = 2, RENDER = 3, DRAW_OPAQUE = 4, COMPOSITE = 5, LATE = 6;
    public static final String[] NAMES = {"before", "client", "prepare", "render", "drawOpaque", "composite", "late"};

    private static final long[] ns = new long[NAMES.length];
    private static final int[] calls = new int[NAMES.length];

    private LodCpu() {}

    public static long begin() {
        return System.nanoTime();
    }

    public static void end(int scope, long t0) {
        ns[scope] += System.nanoTime() - t0;
        calls[scope]++;
    }

    /** "before=0.210 client=0.050 ... drawOpaque=0.31(x2.0)" ms per frame since the last call; "" when nothing ran. Resets. */
    public static String take(int frames) {
        StringBuilder b = new StringBuilder();
        double f = Math.max(1, frames);
        for (int i = 0; i < NAMES.length; i++) {
            if (calls[i] == 0) continue;
            if (b.length() > 0) b.append(' ');
            b.append(NAMES[i]).append('=').append(String.format(Locale.ROOT, "%.3f", ns[i] / 1e6 / f));
            if (calls[i] != frames) b.append("(x").append(String.format(Locale.ROOT, "%.1f", calls[i] / f)).append(')');
            ns[i] = 0;
            calls[i] = 0;
        }
        return b.toString();
    }

    /** Mean ms per call of a scope since the last {@link #take} (tests). */
    public static double meanMs(int scope) {
        return calls[scope] == 0 ? 0 : ns[scope] / 1e6 / calls[scope];
    }

    public static int calls(int scope) {
        return calls[scope];
    }
}
