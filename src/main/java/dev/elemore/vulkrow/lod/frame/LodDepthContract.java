// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import org.joml.Matrix4f;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_GREATER;
import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_GREATER_OR_EQUAL;
import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_LESS;

/**
 * the one seam between the LOD frontend and the world's depth contract.
 * <ul>
 *   <li>{@link Mode#SHARED}: LOD draws straight into {@code world.depth}, D32F, reversed infinite
 *       ({@code d = near / distance}, clear 0, GREATER_OR_EQUAL) with the WORLD's near plane, so near terrain and LODs
 *       compare in one buffer and early-Z rejects LOD fragments behind terrain. No private targets, no composite.</li>
 *   <li>{@link Mode#PRIVATE} (world depth standard {@code d = 1 - near / distance}, or reversed {@code near / distance} on a
 *       reversed launch): LOD keeps a private reversed D32F depth with near {@link #LOD_NEAR} (the shipped look) and one
 *       composite merges it, writing the world's convention with its nearer-wins test (LESS / GREATER) into
 *       {@code world.depth} (no depth copy, no prefill).</li>
 * </ul>
 * {@link Mode#PACK} (the GLSL tier): the pack owns a standard depth with its finite GL projection; LOD only culls (against
 * the shared pyramid built from that depth) and hands the compacted lists to the pack's dh_* programs ({@link LodLanePack}).
 * Everything convention-dependent goes through here: the projection's depth row, the compare op, the clear value, and the
 * depth-to-distance conversions the shared Hi-Z base pass applies (the pyramid itself holds view distances, so its readers
 * are convention-free).
 */
public record LodDepthContract(Mode mode, float worldNear, float worldFar, boolean worldReversed) {
    /** PACK: the GLSL tier; the pack's dh_* programs draw the LOD lists into the pack's own standard depth (finite GL far) */
    public enum Mode { SHARED, PRIVATE, PACK }

    /** the private LOD depth's near plane (the old path's {@code LodRenderer.LOD_NEAR}: the shipped LOD image) */
    public static final float LOD_NEAR = 4f;
    /** Minecraft's near plane (0.05 blocks) */
    public static final float GAME_NEAR = 0.05f;
    /**
     * the far plane the legacy composite (lod.render.LodRenderer V_FAR, composite.fsh) computes the standard world
     * depth with; the lane's PRIVATE composite repeats those operations so both leave the same depth bits (No-RT reads them).
     */
    public static final float LEGACY_GL_FAR = 1e30f;

    public LodDepthContract {
        if (mode == Mode.SHARED && !worldReversed)
            throw new IllegalArgumentException("SHARED LOD depth needs the reversed world depth (standard Z cannot hold 12288 blocks)");
        if (worldNear <= 0) throw new IllegalArgumentException("near " + worldNear);
        if (worldFar != 0 && (worldReversed || worldFar <= worldNear)) throw new IllegalArgumentException("far " + worldFar + " (0 = infinite; finite only for standard Z)");
        if (mode == Mode.PACK && worldReversed) throw new IllegalArgumentException("PACK depth is the pack's standard depth (REWRITE.md 2.3: packs never see reversed Z)");
    }

    /** : one reversed world depth */
    public static LodDepthContract sharedDepth() {
        return new LodDepthContract(Mode.SHARED, GAME_NEAR, 0f, true);
    }

    /** today: standard world depth, private reversed LOD depth + one composite */
    public static LodDepthContract privateDepth() {
        return privateDepth(false);
    }

    /**
     * PRIVATE on either world convention ({@code -Dvulkrow.rw.depth=reversed}: the frame's
     * {@code DepthPhase.worldReversed} / {@code MainGraph.worldDepthConvention()}). The private LOD depth is reversed either
     * way; only the composite's test and written depth and the Hi-Z base pass's world-depth read follow the world.
     */
    public static LodDepthContract privateDepth(boolean worldReversed) {
        return new LodDepthContract(Mode.PRIVATE, GAME_NEAR, 0f, worldReversed);
    }

    /** the frame-graph convention of the world depth this contract reads / writes */
    public dev.elemore.vulkrow.frame.DepthConvention worldConvention() {
        return worldReversed ? dev.elemore.vulkrow.frame.DepthConvention.REVERSED : dev.elemore.vulkrow.frame.DepthConvention.STANDARD;
    }

    /** GLSL tier: the pack's depth, GL window depth of a finite projection (near, far); 0 far = infinite */
    public static LodDepthContract pack(float near, float far) {
        return new LodDepthContract(Mode.PACK, near, far, false);
    }

    public boolean shared() {
        return mode == Mode.SHARED;
    }

    /** the LOD frontend draws itself (SHARED, PRIVATE); PACK leaves the drawing to the pack's dh_* programs */
    public boolean draws() {
        return mode != Mode.PACK;
    }

    /** near plane of the depth the LOD draws write */
    public float lodNear() {
        return shared() ? worldNear : LOD_NEAR;
    }

    /** depth test of the LOD draws (both modes draw reversed); SHARED takes equal too, as every reversed Vulkrow pass */
    public int drawCompareOp() {
        return shared() ? VK_COMPARE_OP_GREATER_OR_EQUAL : VK_COMPARE_OP_GREATER;
    }

    /** PRIVATE composite: nearer wins in the world's convention (standard LESS, reversed GREATER) */
    public int compositeCompareOp() {
        return worldReversed ? VK_COMPARE_OP_GREATER : VK_COMPARE_OP_LESS;
    }

    /** clear value of the LOD depth (PRIVATE) / of the world depth (SHARED): reversed "nothing" = 0 */
    public float lodClearDepth() {
        return 0f;
    }

    /** {@code proj} with its depth row replaced: reversed, infinite, {@link #lodNear()} (in place; returns it) */
    public Matrix4f reverse(Matrix4f proj) {
        return proj.m02(0).m12(0).m22(0).m32(lodNear());
    }

    /** view distance of a world-depth value (the CPU twin of the Hi-Z base pass); far / cleared = +inf */
    public float worldDistance(float d) {
        if (worldReversed) return d <= 0f ? Float.POSITIVE_INFINITY : worldNear / d;
        if (d >= 1f) return Float.POSITIVE_INFINITY;
        if (worldFar == 0) return worldNear / (1f - d);
        float z = d * 2f - 1f; // GL window depth of a finite projection (the pack path's depthtex, the old hiz_base formula)
        return 2f * worldNear * worldFar / (worldFar + worldNear - z * (worldFar - worldNear));
    }

    /** view distance of a private LOD depth value (PRIVATE only) */
    public static float lodDistance(float d) {
        return d <= 0f ? Float.POSITIVE_INFINITY : LOD_NEAR / d;
    }

    /** world depth of a view distance in this contract's convention (PRIVATE composite's gl_FragDepth) */
    public float worldDepthOf(float distance) {
        if (worldReversed) return worldNear / distance;
        if (worldFar == 0) return 1f - worldNear / distance;
        float ndc = (worldFar + worldNear - 2f * worldNear * worldFar / distance) / (worldFar - worldNear);
        return ndc * 0.5f + 0.5f;
    }
}
