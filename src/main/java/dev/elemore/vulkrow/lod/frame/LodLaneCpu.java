// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

/**
 * CPU twins of the new path's compute passes (the offline harnesses compare the GPU against them).
 */
public final class LodLaneCpu {
    private LodLaneCpu() {}

    /**
     * The shared pyramid ({@link SharedHiZ}) of a depth image: per level, the farthest view distance of the texel's
     * pixels; a pixel's distance is the nearest of the world depth and (PRIVATE) the LOD's private depth.
     */
    public static float[][] pyramid(LodDepthContract c, float[] worldDepth, float[] lodDepth, int w, int h) {
        int[][] dims = SharedHiZ.dims(w, h);
        float[][] out = new float[dims.length][];
        float[] dist = new float[w * h];
        for (int i = 0; i < dist.length; i++) {
            float d = c.worldDistance(worldDepth[i]);
            if (lodDepth != null) d = Math.min(d, LodDepthContract.lodDistance(lodDepth[i]));
            dist[i] = d;
        }
        float[] src = dist;
        int sw = w, sh = h;
        for (int l = 0; l < dims.length; l++) {
            int dw = dims[l][0], dh = dims[l][1];
            float[] dst = new float[dw * dh];
            for (int y = 0; y < dh; y++)
                for (int x = 0; x < dw; x++) {
                    float far = 0;
                    for (int sy = SharedHiZ.srcLo(y); sy <= SharedHiZ.srcHi(y, dh, sh); sy++)
                        for (int sx = SharedHiZ.srcLo(x); sx <= SharedHiZ.srcHi(x, dw, sw); sx++) far = Math.max(far, src[sy * sw + sx]);
                    dst[y * dw + x] = far;
                }
            out[l] = dst;
            src = dst;
            sw = dw;
            sh = dh;
        }
        return out;
    }
}
