// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * the frame's ONE Hi-Z pyramid. Declared at most once per {@link RenderGraph}; whoever needs it first (the LOD frontend today, the terrain retest
 * when it moves onto the graph) declares it and every later reader gets the same resource, so there is never a second
 * pyramid (cause C4).
 * <p>
 * Form: a storage buffer (the graph has no per-mip image views), level after level. Level 0 is half the render size
 * ({@code max(1, W / 2)} x {@code max(1, H / 2)}), level k is {@code max(1, level k-1 / 2)}. Texel p of a level covers the
 * texels [2p, 2p + 1] of the level below, and the LAST texel of a row (column) also every leftover one, so every pixel
 * belongs to a texel of every level. A texel holds the FARTHEST view distance of its pixels (+inf = nothing drawn), so the
 * pyramid is convention-free: the base pass converts depth to distance through the {@link LodDepthContract}, and readers
 * compare distances. Inputs of the base pass: {@code world.depth} and, in PRIVATE mode, the LOD's private depth (each
 * pixel's nearest surface of the two).
 * <p>
 * Passes: {@code hiz.base} (depth -> level 0) and {@code hiz.L1..} (one dispatch per level; the graph puts one global
 * barrier between them). Pure declaration; {@link LodLaneVk} records them.
 */
public final class SharedHiZ {
    public static final int MAX_LEVELS = 15;

    private static final Map<RenderGraph, SharedHiZ> DECLARED = Collections.synchronizedMap(new WeakHashMap<>());

    public final Resource pyramid;
    public final Resource worldDepth, lodDepth;
    public final LodDepthContract contract;
    public final int width, height;
    /** per level: width, height, first texel */
    public final int[][] dims;
    public final List<Pass> passes;

    private SharedHiZ(RenderGraph g, LodDepthContract contract, Resource worldDepth, Resource lodDepth, int width, int height) {
        this.contract = contract;
        this.worldDepth = worldDepth;
        this.lodDepth = lodDepth;
        this.width = width;
        this.height = height;
        this.dims = dims(width, height);
        long texels = 0;
        for (int[] d : dims) texels += (long) d[0] * d[1];
        pyramid = g.transientBuffer("hiz.pyramid", texels * 4);
        List<Pass> ps = new ArrayList<>();
        Pass base = g.compute("hiz.base").use(worldDepth, Access.SAMPLED_DEPTH_COMPUTE).use(pyramid, Access.BUFFER_WRITE_COMPUTE);
        if (lodDepth != null) base.use(lodDepth, Access.SAMPLED_DEPTH_COMPUTE);
        ps.add(base);
        for (int l = 1; l < dims.length; l++) ps.add(g.compute("hiz.L" + l).use(pyramid, Access.BUFFER_RW_COMPUTE));
        passes = List.copyOf(ps);
    }

    /**
     * The graph's pyramid: declared now (passes appended at this point of the declaration order) if this graph has none,
     * else the existing one, which must have been declared from the same inputs.
     */
    public static SharedHiZ declare(RenderGraph g, LodDepthContract contract, Resource worldDepth, Resource lodDepth, int width, int height) {
        synchronized (DECLARED) {
            SharedHiZ h = DECLARED.get(g);
            if (h != null) {
                if (h.worldDepth != worldDepth || h.lodDepth != lodDepth || h.width != width || h.height != height || !h.contract.equals(contract))
                    throw new IllegalStateException("render graph: the shared Hi-Z was declared from other inputs (one pyramid per frame)");
                return h;
            }
            h = new SharedHiZ(g, contract, worldDepth, lodDepth, width, height);
            DECLARED.put(g, h);
            return h;
        }
    }

    /** the graph's pyramid, or null when nobody declared one */
    public static SharedHiZ of(RenderGraph g) {
        return DECLARED.get(g);
    }

    /** level sizes and offsets for a render size (CPU twin + shaders' {@code hizDim}) */
    public static int[][] dims(int width, int height) {
        int w = Math.max(1, width / 2), h = Math.max(1, height / 2);
        List<int[]> out = new ArrayList<>();
        int first = 0;
        while (true) {
            out.add(new int[]{w, h, first});
            first += w * h;
            if ((w == 1 && h == 1) || out.size() == MAX_LEVELS) break;
            w = Math.max(1, w / 2);
            h = Math.max(1, h / 2);
        }
        return out.toArray(new int[0][]);
    }

    /** source range [lo, hi] (inclusive) a texel of a level covers in the level below / the pixels (base) */
    public static int srcLo(int p) {
        return 2 * p;
    }

    public static int srcHi(int p, int dstSize, int srcSize) {
        return p == dstSize - 1 ? srcSize - 1 : Math.min(2 * p + 1, srcSize - 1);
    }

    /** {@code cull.comp}'s virtual level count (virtual 0 = pixels, virtual v >= 1 = shared level v - 1) */
    public int cullLevels() {
        return dims.length + 1;
    }
}
