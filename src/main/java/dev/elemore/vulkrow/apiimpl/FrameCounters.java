// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.apiimpl;

import java.util.Locale;

/**
 * how many render pass instances each recorder begins per frame (the engine rewrite wants these numbers before it
 * merges the recorders). One counter per recorder, bumped where the Vulkan pass begins; render thread only, plain long adds.
 * The profile line prints them as {@code passes/frame main=3.0 api4=7.0 ...} (see {@link FrameProfiler}).
 */
public final class FrameCounters {
    /** VulkanMod's own render passes (the main pass and its re-begins), nav graph, shader-pack executor, api 4, shadow raster. */
    public static final int MAIN = 0, NAV = 1, PACK = 2, API4 = 3, SHADOW = 4;
    public static final String[] NAMES = {"main", "nav", "pack", "api4", "shadow"};
    private static final long[] passes = new long[NAMES.length];

    private FrameCounters() {}

    public static void pass(int kind) {
        passes[kind]++;
    }

    /** Total since the last {@link #takePasses}; tests. */
    public static long passes(int kind) {
        return passes[kind];
    }

    /** "main=3.0 api4=7.0" per frame since the last call; "" when none. Resets. */
    public static String takePasses(int frames) {
        StringBuilder b = new StringBuilder();
        double f = Math.max(1, frames);
        for (int i = 0; i < NAMES.length; i++) {
            if (passes[i] == 0) continue;
            if (b.length() > 0) b.append(' ');
            b.append(NAMES[i]).append('=').append(String.format(Locale.ROOT, "%.1f", passes[i] / f));
            passes[i] = 0;
        }
        return b.toString();
    }
}
