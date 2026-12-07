// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   MixinTheEndPortalRenderer.java (six faces in the order UP, DOWN, NORTH, WEST, SOUTH, EAST with their corner order,
//   colour (0.075, 0.15, 0.2, 1), uv 0..0.2 + frameTimeCounter x 0.01 % 1, the face's normal, faces the block entity hides
//   skipped).
// Modified by Vulkrow contributors ((c), 2026-12-04): the geometry as a pure function over a vertex
//   sink (tested offline); the mixin (VulkrowEndPortalM) feeds it the renderer's heights and a VertexConsumer.
package dev.elemore.vulkrow.shaderpack.runtime;

import java.util.function.IntPredicate;

/**
 * Iris replaces the end portal / gateway shader draw with entitySolid quads of the portal texture, drawn in
 * the block-entity phase, so a pack's gbuffers_block sees them with the block entity id (Complementary: block.5025 =
 * end_portal end_gateway, SPECIAL_PORTAL_EFFECT). Pure (no Minecraft types): face indices are Minecraft Direction ordinals
 * (DOWN 0, UP 1, NORTH 2, SOUTH 3, WEST 4, EAST 5).
 */
public final class EndPortalQuads {

    private EndPortalQuads() {}

    public static final float RED = 0.075f, GREEN = 0.15f, BLUE = 0.2f;
    public static final int DOWN = 0, UP = 1, NORTH = 2, SOUTH = 3, WEST = 4, EAST = 5;

    /** one vertex: position in the block, texture coordinate, the face normal (colour is {@link #RED} .. alpha 1) */
    @FunctionalInterface
    public interface Sink {
        void vertex(float x, float y, float z, float u, float v, float nx, float ny, float nz);
    }

    /** Iris: the animation has a period of 100 s (frameTimeCounter x 0.01 % 1; texture coordinates wrap) */
    public static float progress(float frameTimeCounter) {
        return (frameTimeCounter * 0.01f) % 1f;
    }

    /** Iris's faces, in its order; per face the direction then the four corners (x, y-selector, z: 1 = top, 0 = bottom) */
    private static final int[][] FACES = {
            {UP, 0, 1, 1, 1, 1, 1, 1, 1, 0, 0, 1, 0},
            {DOWN, 0, 0, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1},
            {NORTH, 0, 1, 0, 1, 1, 0, 1, 0, 0, 0, 0, 0},
            {WEST, 0, 1, 1, 0, 1, 0, 0, 0, 0, 0, 0, 1},
            {SOUTH, 0, 1, 1, 0, 0, 1, 1, 0, 1, 1, 1, 1},
            {EAST, 1, 1, 1, 1, 0, 1, 1, 0, 0, 1, 1, 0}};
    private static final float[][] NORMAL = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};
    private static final float[][] UV = {{0, 0}, {0, 0.2f}, {0.2f, 0.2f}, {0.2f, 0}};

    /** emits the visible faces' quads (4 vertices each); returns the number of faces drawn */
    public static int emit(float top, float bottom, float progress, IntPredicate faceVisible, Sink out) {
        int n = 0;
        for (int[] f : FACES) {
            int dir = f[0];
            if (!faceVisible.test(dir))
                continue;
            float[] nm = NORMAL[dir];
            for (int c = 0; c < 4; c++) {
                float x = f[1 + 3 * c], z = f[3 + 3 * c];
                float y = f[2 + 3 * c] == 1 ? top : bottom;
                out.vertex(x, y, z, UV[c][0] + progress, UV[c][1] + progress, nm[0], nm[1], nm[2]);
            }
            n++;
        }
        return n;
    }
}
