// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.debug;

import dev.elemore.vulkrow.api.VulkrowProfile;
import dev.elemore.vulkrow.gpu.GpuCore;

import java.util.Locale;
import java.util.function.ToDoubleFunction;

/**
 * Distant Terrain's GPU pass timings through api 4.1's {@link VulkrowProfile} (owner {@value #OWNER}). The renderer
 * brackets its work with {@link #begin}/{@link #end}; the times then appear in Vulkrow's {@code -Dvulkrow.profile} line inside
 * the "api4 ..." tail as {@code lod:cull=0.050 lod:draw=1.200}. Both calls are no-ops while Vulkrow's GPU core is not up
 * (offline tests, the GL fallback), and VulkrowProfile itself measures nothing where the device has no timestamps.
 */
public final class LodProfile {
    public static final String OWNER = "lod";
    public static final String CULL = "cull", DRAW = "draw", COMPOSITE = "composite", UPLOAD = "upload";
    /**
     * lane-only coarse passes (the graph lane, {@code -Dvulkrow.rw.lod=graph}): {@value #STREAM} = its meshing
     * passes on the frame (scatter / mesh / alloc / copy; the old path's prepare, which never bracketed), {@value #SHADOW}
     * = shadow casters declared in the lane's own plan, {@value #LANE} = every lane step together (the LOD GPU cost of the frame
     * apart from {@value #UPLOAD}).
     */
    public static final String STREAM = "stream", SHADOW = "shadow", LANE = "lane";
    public static final String[] PASSES = {CULL, DRAW, COMPOSITE, UPLOAD, STREAM, SHADOW, LANE};

    /**
     * the coarse pass a lane graph step's GPU time counts under, as the old path's brackets cut its frame
     * ({@link #CULL} held cull A only; {@link #DRAW} everything from the colour clear to draw B, Hi-Z and cull B included).
     */
    public static String laneBucket(String step) {
        return switch (step) {
            case "lod.cullA", "lod.compactA" -> CULL;
            case "lod.composite" -> COMPOSITE;
            case "lod.scatter", "lod.mesh", "lod.alloc", "lod.copy" -> STREAM;
            case "lod.shadowCull", "lod.shadowCompact", "lod.shadowDraw" -> SHADOW;
            default -> DRAW; // lod.drawA (+ figures in drawB), hiz.*, lod.cullB, lod.sort, lod.compactB, lod.drawB, lod.packHandoff, lod.counts*
        };
    }

    // ------------------------------------------------------------------------------------------------ per-frame numbers
    private static volatile long upFrame, upFrames;
    private static volatile double upAvg;
    private static volatile long sections = -1, sectionsA, sectionsB;

    /** host -> GPU slice bytes of this frame (LodDriver: the residency copies of BEFORE_MAIN_PASS) */
    public static void frameUpload(long bytes) {
        upFrame = bytes;
        upAvg = upFrames++ == 0 ? bytes : upAvg * 0.95 + bytes * 0.05;
    }

    /** the lane's GPU-side list counts read back (a frame or two late): sections drawn by draw A / draw B */
    public static void gpuCounts(long a, long b) {
        sectionsA = a;
        sectionsB = b;
        sections = a + b;
    }

    /** "frame up 12 KiB (avg 340 KiB), gpu lists 1234 + 56 sections" (empty before any frame) */
    public static String frameLine() {
        StringBuilder b = new StringBuilder();
        if (upFrames > 0) b.append(String.format(Locale.ROOT, "frame up %d KiB (avg %d KiB)", upFrame >> 10, ((long) upAvg) >> 10));
        if (sections >= 0) {
            if (b.length() > 0) b.append(", ");
            b.append("gpu lists ").append(sectionsA).append(" + ").append(sectionsB).append(" sections");
        }
        return b.toString();
    }

    /** offline checks */
    static void resetFrame() {
        upFrame = upFrames = 0;
        upAvg = 0;
        sections = -1;
    }

    private LodProfile() {}

    public static void begin(String pass) {
        if (GpuCore.orNull() != null) VulkrowProfile.begin(OWNER, pass);
    }

    public static void end() {
        if (GpuCore.orNull() != null) VulkrowProfile.end(OWNER);
    }

    /** "lod:cull=0.050 lod:draw=1.200" for the passes with a non-zero time, in {@link #PASSES} order, same number format as {@code GpuCore.profileLine}. */
    public static String line(ToDoubleFunction<String> msOf) {
        StringBuilder b = new StringBuilder();
        for (String p : PASSES) {
            double ms = msOf.applyAsDouble(p);
            if (ms <= 0) continue;
            if (b.length() > 0) b.append(' ');
            b.append(OWNER).append(':').append(p).append('=').append(String.format(Locale.ROOT, "%.3f", ms));
        }
        return b.toString();
    }

    /** The live line (empty without a GPU core). */
    public static String line() {
        return GpuCore.orNull() == null ? "" : line(p -> VulkrowProfile.ms(OWNER, p));
    }

    /** ms of {@code pass} in a full profile line ("... | api4 vista:mesh=0.2 lod:draw=1.2"), or -1 when absent. */
    public static double parse(String profileLine, String pass) {
        String key = OWNER + ":" + pass + "=";
        int i = 0;
        while ((i = profileLine.indexOf(key, i)) >= 0) {
            if (i == 0 || profileLine.charAt(i - 1) == ' ') {
                int e = profileLine.indexOf(' ', i);
                try {
                    return Double.parseDouble(profileLine.substring(i + key.length(), e < 0 ? profileLine.length() : e));
                } catch (NumberFormatException ex) {
                    return -1;
                }
            }
            i += key.length();
        }
        return -1;
    }
}
