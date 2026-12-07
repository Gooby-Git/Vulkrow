// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.shaderpack.runtime.PackLod;

import java.util.List;
import java.util.Map;

/**
 * what a shader pack's {@code dh_terrain} / {@code dh_water} programs
 * draw on the GLSL tier ({@link LodDepthContract.Mode#PACK}). The new path hands over the COMPACTED lists: per phase one
 * early-Z list + one discard list (one indirect-count draw each) instead of 2 x 40 region lists, and the water list.
 * The pack frontend declares its dh passes after {@link LodLaneGraph#phaseA} (lists A, then
 * {@link LodLaneGraph#pyramid} from the pack's depth) and after {@link LodLaneGraph#phaseB} (lists B + water), each with
 * BUFFER_INDIRECT reads of the list resources; no prefill, no second depth copy: the Hi-Z cull against the pack's own
 * depth does that job.
 */
public final class LodLanePack {
    private LodLanePack() {}

    /** the shaderpack.LodPull bindings (Vista contract numbers) of the section data, in LodLaneSource names */
    static final int[] BINDINGS = {21, 22, 23, 24, 25, 26, 27, 28};
    static final String[] NAMES = {LodLaneSource.SECTIONS, LodLaneSource.PAGES, LodLaneSource.QUADS, LodLaneSource.MATERIALS, LodLaneSource.BIOMES,
            LodLaneSource.FACES, LodLaneSource.LOADED, LodLaneSource.FADE};

    /** phase A (false) or B (true) lists for this frame; buffer handles from the executor's plan and the data layer */
    public static PackLod lists(GraphExecutor exec, LodLaneGraph g, LodLaneSource src, boolean phaseB) {
        Map<Integer, Long> b = new java.util.HashMap<>();
        for (int i = 0; i < NAMES.length; i++) b.put(BINDINGS[i], src.buffer(NAMES[i]));
        int max = LodLaneVk.REGIONS * src.region();
        long early = exec.buffer(phaseB ? g.earlyB : g.earlyA), discard = exec.buffer(phaseB ? g.discardB : g.discardA);
        List<PackLod.DrawList> opaque = List.of(
                new PackLod.DrawList(early, LodLaneVk.LIST_HEADER, early, 0, max, LodLaneVk.CMD_BYTES, true),
                new PackLod.DrawList(discard, LodLaneVk.LIST_HEADER, discard, 0, max, LodLaneVk.CMD_BYTES, false));
        long sorted = exec.buffer(g.sorted);
        List<PackLod.DrawList> water = phaseB ? List.of(new PackLod.DrawList(sorted, LodLaneVk.LIST_HEADER, sorted, 0, src.slots(), LodLaneVk.CMD_BYTES, false))
                : List.of();
        long index = src.buffer(LodLaneSource.INDEX);
        return new PackLod() {
            @Override public Map<Integer, Long> buffers() { return b; }
            @Override public long indexBuffer() { return index; }
            @Override public List<DrawList> opaque() { return opaque; }
            @Override public List<DrawList> water() { return water; }
        };
    }
}
