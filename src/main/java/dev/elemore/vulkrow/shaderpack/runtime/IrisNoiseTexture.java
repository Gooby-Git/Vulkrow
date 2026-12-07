// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/targets/backed/
//   NativeImageBackedNoiseTexture.java (create: Random(0), one nextInt per pixel, x outer / y inner, alpha 255),
//   pipeline/CustomTextureManager.java (the generated noisetex when the pack has no texture.noise).
// Modified by Vulkrow contributors (2026-12-04): NativeImage replaced by an RGBA float array in Vulkrow's
// upload order (texel index y * size + x); the NativeImage RGBA int is ABGR, so R is the int's low byte.
package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * Iris's generated {@code noisetex} (no {@code texture.noise} in the pack): {@code noiseTextureResolution}^2 texels,
 * linear filter, repeat wrap, no mipmaps (NativeImage.upload blur=true, clamp=false, mipmap=false).
 */
public final class IrisNoiseTexture {

    private IrisNoiseTexture() {}

    /** RGBA in [0,1], texel (x, y) at index 4 * (y * size + x) */
    public static float[] rgba(int size) {
        float[] px = new float[4 * size * size];
        java.util.Random random = new java.util.Random(0);
        for (int x = 0; x < size; x++)
            for (int y = 0; y < size; y++) {
                int color = random.nextInt() | (255 << 24); // NativeImage RGBA int: A B G R from the high byte down
                int i = 4 * (y * size + x);
                px[i] = (color & 0xFF) / 255f;
                px[i + 1] = ((color >>> 8) & 0xFF) / 255f;
                px[i + 2] = ((color >>> 16) & 0xFF) / 255f;
                px[i + 3] = ((color >>> 24) & 0xFF) / 255f;
            }
        return px;
    }
}
