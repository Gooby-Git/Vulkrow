// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK13.*;

/**
 * the LOD frontend's passes in the frame graph. Pure declaration; the
 * Vulkan bodies come from {@link LodLaneVk#attach}.
 * <p>
 * Two halves so a frame can put its own passes between them (the terrain retest):
 * <ol>
 *   <li>{@link #phaseA}, after near opaque terrain: {@code lod.cullA} (last frame's visible sections, into the region
 *       lists), {@code lod.compactA} (region lists -> one list per pipeline, front-to-back kept, counters reset),
 *       {@code lod.drawA} (two indirect-count draws), then the ONE {@link SharedHiZ} (declared here if the frame has none
 *       yet; it then sees near terrain + draw A).</li>
 *   <li>{@link #phaseB}: {@code lod.cullB} (every other candidate against the shared pyramid; next frame's visible set;
 *       the water list), {@code lod.sort} (water back to front), {@code lod.compactB}, {@code lod.drawB} (two indirect-count
 *       draws + water), and in PRIVATE mode {@code lod.composite}.</li>
 * </ol>
 * Declared resources are only what the frame itself writes: the section table (visibility bits), the region scratch lists
 * and the water lists (imported, persistent: the compaction resets their counters, so no clear pass), the compacted lists
 * (transient: A's and B's alias one memory slot), and in PRIVATE mode the LOD's private colour + reversed depth (transient).
 * Static data (page table, quads, materials, coverage, index) is written by the streaming batch before the frame and is
 * bound through the passes' descriptor sets only.
 */
public final class LodLaneGraph {
    /** byte sizes of the frame-written LOD buffers (from the memory rung) */
    public record Sizes(long sections, long scratch, long list, long trans, long keys, long sorted, long pages, long quads, long ring,
                        long meshScratch, long counts, long loaded, long fade) {}

    public static final long COMPUTE_RW = VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;

    public final LodDepthContract contract;
    public final Resource color, depth;
    /** where the LOD draws go: world targets (SHARED) or the private ones (PRIVATE) */
    public final Resource drawColor, drawDepth;
    public final Resource lodColor, lodDepth;
    public final Resource sections, scratchOpaque, scratchDiscard, trans, keys, sorted;
    public final Resource earlyA, discardA, earlyB, discardB;
    /** what the streaming passes write and the draws read (cross-queue: the graph orders async -> graphics) */
    public final Resource pages, quads, ring, meshScratch, counts, loaded, fade;
    public Pass scatter, mesh, alloc, copy;
    public final int width, height, skipGroup;
    public Pass cullA, compactA, drawA, cullB, sort, compactB, drawB, composite;
    /** the No-RT shadow hook (one cascade: the farthest) */
    public Pass shadowCull, shadowCompact, shadowDraw;
    public Resource shadowEarly, shadowDiscard, shadowMap;
    /** set before {@link LodLaneVk} is built when a consumer may declare a {@link CrossShadow} (its cascade format; 0 = none) */
    public int crossShadowFormat;
    public SharedHiZ hiz;
    private final RenderGraph g;
    private final List<Pass> passes = new ArrayList<>();

    private LodLaneGraph(RenderGraph g, LodDepthContract c, Resource color, Resource depth, Sizes s, int width, int height, int skipGroup) {
        this.g = g;
        this.contract = c;
        this.color = color;
        this.depth = depth;
        this.width = width;
        this.height = height;
        // PRIVATE: the private targets are read by the shared pyramid (outside any skip group), so nothing may be skipped
        this.skipGroup = c.shared() ? skipGroup : -1; // PACK: the pack's passes read the lists (outside the group)
        sections = g.importBuffer("lod.sections", s.sections(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        scratchOpaque = g.importBuffer("lod.scratchOpaque", s.scratch(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        scratchDiscard = g.importBuffer("lod.scratchDiscard", s.scratch(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        trans = g.importBuffer("lod.trans", s.trans(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        keys = g.importBuffer("lod.transKeys", s.keys(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, false);
        sorted = g.importBuffer("lod.transSorted", s.sorted(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, false);
        pages = g.importBuffer("lod.pageTable", s.pages(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        quads = g.importBuffer("lod.quads", s.quads(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        ring = g.importBuffer("lod.freeRing", s.ring(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        meshScratch = g.importBuffer("lod.meshScratch", s.meshScratch(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, false);
        counts = g.importBuffer("lod.counts", s.counts(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, false);
        loaded = g.importBuffer("lod.loaded", s.loaded(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        fade = g.importBuffer("lod.fade", s.fade(), 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        earlyA = g.transientBuffer("lod.earlyA", s.list());
        discardA = g.transientBuffer("lod.discardA", s.list());
        earlyB = g.transientBuffer("lod.earlyB", s.list());
        discardB = g.transientBuffer("lod.discardB", s.list());
        if (!c.draws()) { // PACK: the pack's dh_* programs draw the lists into its own targets
            lodColor = lodDepth = null;
            drawColor = drawDepth = null;
        } else if (c.shared()) {
            lodColor = lodDepth = null;
            drawColor = color;
            drawDepth = depth;
        } else {
            lodColor = g.transientImage("lod.color", VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL);
            lodDepth = g.transientImage("lod.depth", VK_FORMAT_D32_SFLOAT, Resource.Size.FULL);
            drawColor = lodColor;
            drawDepth = lodDepth;
        }
    }

    /** starts the LOD frontend in {@code g}; call {@link #phaseA} and {@link #phaseB} at their slots */
    public static LodLaneGraph begin(RenderGraph g, LodDepthContract c, Resource color, Resource depth, Sizes s, int width, int height, int skipGroup) {
        if (c.draws() ? depth.format != VK_FORMAT_D32_SFLOAT : !depth.depthFormat())
            throw new IllegalArgumentException("LOD: world depth must be D32F (REWRITE.md 2.3; PACK: any depth), got " + depth.format);
        return new LodLaneGraph(g, c, color, depth, s, width, height, skipGroup);
    }

    /** both halves back to back (a frame with nothing between them) */
    public static LodLaneGraph declare(RenderGraph g, LodDepthContract c, Resource color, Resource depth, Sizes s, int width, int height, int skipGroup) {
        LodLaneGraph l = begin(g, c, color, depth, s, width, height, skipGroup);
        l.phaseA();
        l.phaseB();
        return l;
    }

    private Pass add(Pass p) {
        if (skipGroup >= 0) p.skippable(skipGroup);
        passes.add(p);
        return p;
    }

    /**
     * the streaming GPU work on the ASYNC queue, declared
     * before {@link #phaseA}: {@code lod.scatter} (section-table writes), {@code lod.mesh}, {@code lod.alloc} (pages),
     * {@code lod.copy} (quads into their pages). Where the device has an async compute family (RADV) it overlaps the
     * graphics work of the frame; on one family (lavapipe) it runs in place first. The render thread only hands the
     * frame's job lists over ({@link LodLaneVk#prepareFrame}); the amount is bounded by the stream budget.
     */
    public LodLaneGraph stream() {
        // section-table writes + the coverage writes (loaded-chunk mask / columns, section fade): three targets, one pass
        scatter = stream(g.compute("lod.scatter").queue(Pass.Queue.ASYNC).use(sections, Access.BUFFER_RW_COMPUTE).use(loaded, Access.BUFFER_RW_COMPUTE)
                .use(fade, Access.BUFFER_RW_COMPUTE));
        mesh = stream(g.compute("lod.mesh").queue(Pass.Queue.ASYNC).use(sections, Access.BUFFER_READ_COMPUTE)
                .use(meshScratch, Access.BUFFER_WRITE_COMPUTE).use(counts, Access.BUFFER_RW_COMPUTE));
        alloc = stream(g.compute("lod.alloc").queue(Pass.Queue.ASYNC).use(sections, Access.BUFFER_RW_COMPUTE).use(pages, Access.BUFFER_RW_COMPUTE)
                .use(ring, Access.BUFFER_RW_COMPUTE).use(counts, Access.BUFFER_RW_COMPUTE));
        copy = stream(g.compute("lod.copy").queue(Pass.Queue.ASYNC).use(sections, Access.BUFFER_READ_COMPUTE).use(pages, Access.BUFFER_READ_COMPUTE)
                .use(quads, Access.BUFFER_RW_COMPUTE).use(meshScratch, Access.BUFFER_READ_COMPUTE).use(counts, Access.BUFFER_READ_COMPUTE));
        return this;
    }

    /** streaming passes are never in the draw skip group: they are what makes sections resident */
    private Pass stream(Pass p) {
        passes.add(p);
        return p;
    }

    public LodLaneGraph phaseA() {
        cullA = add(g.compute("lod.cullA").use(sections, Access.BUFFER_RW_COMPUTE).use(loaded, Access.BUFFER_READ_COMPUTE).use(fade, Access.BUFFER_READ_COMPUTE).use(scratchOpaque, Access.BUFFER_RW_COMPUTE)
                .use(scratchDiscard, Access.BUFFER_RW_COMPUTE));
        compactA = add(g.compute("lod.compactA").use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                .use(trans, Access.BUFFER_RW_COMPUTE).use(earlyA, Access.BUFFER_WRITE_COMPUTE).use(discardA, Access.BUFFER_WRITE_COMPUTE));
        if (!contract.draws()) return this; // PACK: the pack's dh pass A comes next, then pyramid()
        drawA = add(draw("lod.drawA", true).use(earlyA, Access.BUFFER_INDIRECT).use(discardA, Access.BUFFER_INDIRECT));
        return pyramid();
    }

    /** the shared pyramid at this point of the frame (after draw A; PACK: after the pack's dh pass A) */
    public LodLaneGraph pyramid() {
        if (hiz == null) hiz = SharedHiZ.declare(g, contract, depth, lodDepth, width, height);
        return this;
    }

    public LodLaneGraph phaseB() {
        if (cullA == null) throw new IllegalStateException("LOD: phaseB before phaseA");
        pyramid();
        cullB = add(g.compute("lod.cullB").use(sections, Access.BUFFER_RW_COMPUTE).use(loaded, Access.BUFFER_READ_COMPUTE).use(fade, Access.BUFFER_READ_COMPUTE).use(hiz.pyramid, Access.BUFFER_READ_COMPUTE)
                .use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE).use(trans, Access.BUFFER_RW_COMPUTE)
                .use(keys, Access.BUFFER_WRITE_COMPUTE));
        sort = add(g.compute("lod.sort").use(trans, Access.BUFFER_READ_COMPUTE).use(keys, Access.BUFFER_READ_COMPUTE)
                .use(sorted, Access.BUFFER_WRITE_COMPUTE));
        compactB = add(g.compute("lod.compactB").use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                .use(trans, Access.BUFFER_RW_COMPUTE).use(earlyB, Access.BUFFER_WRITE_COMPUTE).use(discardB, Access.BUFFER_WRITE_COMPUTE));
        if (!contract.draws()) return this; // PACK: the pack's dh pass B / water read earlyB, discardB, sorted
        drawB = add(draw("lod.drawB", false).use(earlyB, Access.BUFFER_INDIRECT).use(discardB, Access.BUFFER_INDIRECT)
                .use(sorted, Access.BUFFER_INDIRECT));
        if (!contract.shared()) {
            composite = g.raster("lod.composite").use(color, Access.COLOR_LOAD).use(depth, Access.DEPTH_LOAD)
                    .use(lodColor, Access.SAMPLED_FRAGMENT).use(lodDepth, Access.SAMPLED_DEPTH_FRAGMENT);
            passes.add(composite);
        }
        return this;
    }

    /**
     * the LOD's casters in ONE shadow cascade (the No-RT frontend
     * passes its farthest), depth only, standard depth (LESS; the cascade's owner cleared it): {@code lod.shadowCull}
     * (the cascade's side planes, no Hi-Z: cull.comp phase 2), {@code lod.shadowCompact}, {@code lod.shadowDraw} (two
     * indirect-count draws). Declare it at the cascade's slot (before {@link #phaseA}: the shadow segment comes first).
     */
    public LodLaneGraph shadow(Resource cascade) {
        if (!cascade.depthFormat()) throw new IllegalArgumentException("LOD shadow: " + cascade.name + " is not a depth image");
        shadowMap = cascade;
        shadowEarly = g.transientBuffer("lod.shadowEarly", earlyA.bufferBytes);
        shadowDiscard = g.transientBuffer("lod.shadowDiscard", earlyA.bufferBytes);
        shadowCull = stream(g.compute("lod.shadowCull").use(sections, Access.BUFFER_RW_COMPUTE).use(loaded, Access.BUFFER_READ_COMPUTE)
                .use(fade, Access.BUFFER_READ_COMPUTE).use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                .use(trans, Access.BUFFER_RW_COMPUTE).use(keys, Access.BUFFER_WRITE_COMPUTE));
        shadowCompact = stream(g.compute("lod.shadowCompact").use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                .use(trans, Access.BUFFER_RW_COMPUTE).use(shadowEarly, Access.BUFFER_WRITE_COMPUTE).use(shadowDiscard, Access.BUFFER_WRITE_COMPUTE));
        shadowDraw = stream(g.raster("lod.shadowDraw").use(cascade, Access.DEPTH_LOAD).use(shadowEarly, Access.BUFFER_INDIRECT)
                .use(shadowDiscard, Access.BUFFER_INDIRECT).use(sections, Access.BUFFER_READ_VERTEX).use(sections, Access.BUFFER_READ_FRAGMENT)
                .use(pages, Access.BUFFER_READ_VERTEX).use(quads, Access.BUFFER_READ_VERTEX).use(loaded, Access.BUFFER_READ_FRAGMENT)
                .use(fade, Access.BUFFER_READ_FRAGMENT).use(loaded, Access.BUFFER_READ_VERTEX).use(fade, Access.BUFFER_READ_VERTEX));
        return this;
    }

    /**
     * the LOD's shadow casters declared in ANOTHER graph (the consumer's: the main plan's graph cascade), the
     * cross-plan form of {@link #shadow}. The lane is a sub-plan recorded earlier in the same command buffer (its two global
     * barriers order its writes before these passes and these passes before next frame's stream work), so the data buffers
     * are imported again by the same names and sizes (the same VkBuffers, bound through the consumer's binder) and the two
     * compacted lists are persistent buffers owned by {@link LodLaneVk} (imported, so the compaction's descriptor set never
     * depends on the consumer's transients). Same passes, same uses, same bodies as {@link #shadow}.
     */
    public static final class CrossShadow {
        public final Resource sections, scratchOpaque, scratchDiscard, trans, keys, pages, quads, loaded, fade, early, discard, map;
        public final Pass cull, compact, draw;

        private CrossShadow(RenderGraph g, Sizes s, Resource cascade) {
            if (!cascade.depthFormat()) throw new IllegalArgumentException("LOD shadow: " + cascade.name + " is not a depth image");
            map = cascade;
            sections = data(g, "lod.sections", s.sections());
            scratchOpaque = data(g, "lod.scratchOpaque", s.scratch());
            scratchDiscard = data(g, "lod.scratchDiscard", s.scratch());
            trans = data(g, "lod.trans", s.trans());
            keys = data(g, "lod.transKeys", s.keys());
            pages = data(g, "lod.pageTable", s.pages());
            quads = data(g, "lod.quads", s.quads());
            loaded = data(g, "lod.loaded", s.loaded());
            fade = data(g, "lod.fade", s.fade());
            // last frame's indirect reads of the lists come before this frame's compaction writes (WAR: execution only)
            early = g.importBuffer("lod.shadowEarly", s.list(), VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, 0, VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT, false);
            discard = g.importBuffer("lod.shadowDiscard", s.list(), VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, 0, VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                    VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT, false);
            cull = g.compute("lod.shadowCull").use(sections, Access.BUFFER_RW_COMPUTE).use(loaded, Access.BUFFER_READ_COMPUTE)
                    .use(fade, Access.BUFFER_READ_COMPUTE).use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                    .use(trans, Access.BUFFER_RW_COMPUTE).use(keys, Access.BUFFER_WRITE_COMPUTE);
            compact = g.compute("lod.shadowCompact").use(scratchOpaque, Access.BUFFER_RW_COMPUTE).use(scratchDiscard, Access.BUFFER_RW_COMPUTE)
                    .use(trans, Access.BUFFER_RW_COMPUTE).use(early, Access.BUFFER_WRITE_COMPUTE).use(discard, Access.BUFFER_WRITE_COMPUTE);
            draw = g.raster("lod.shadowDraw").use(cascade, Access.DEPTH_LOAD).use(early, Access.BUFFER_INDIRECT)
                    .use(discard, Access.BUFFER_INDIRECT).use(sections, Access.BUFFER_READ_VERTEX).use(sections, Access.BUFFER_READ_FRAGMENT)
                    .use(pages, Access.BUFFER_READ_VERTEX).use(quads, Access.BUFFER_READ_VERTEX).use(loaded, Access.BUFFER_READ_FRAGMENT)
                    .use(fade, Access.BUFFER_READ_FRAGMENT).use(loaded, Access.BUFFER_READ_VERTEX).use(fade, Access.BUFFER_READ_VERTEX);
        }

        private static Resource data(RenderGraph g, String name, long bytes) {
            return g.importBuffer(name, bytes, 0, 0, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, COMPUTE_RW, true);
        }

        public List<Pass> passes() {
            return List.of(cull, compact, draw);
        }
    }

    /** {@link CrossShadow} in {@code consumer} (any graph; the lane's own uses {@link #shadow}) */
    public static CrossShadow shadowIn(RenderGraph consumer, Sizes s, Resource cascade) {
        return new CrossShadow(consumer, s, cascade);
    }

    /**
     * this lane's shadow casters as a {@link dev.elemore.vulkrow.frame.ShadowCasters.Hook}: the consumer calls
     * {@code ShadowCasters.declare(g, cascade, index)} after its own cascade pass and the lane declares {@link #shadow} for the
     * {@code farthest} cascade only. The passes live in THIS lane's graph: a consumer whose graph is another one gets null
     * (the lane's own plan is a sub-plan of the game frame; the cross-plan hook needs the lane's descriptor sets written
     * against the consumer's executor). Legacy {@code LodRenderer.renderShadow} stays until then.
     */
    public dev.elemore.vulkrow.frame.ShadowCasters.Hook shadowHook(int farthest) {
        return new dev.elemore.vulkrow.frame.ShadowCasters.Hook() {
            @Override
            public dev.elemore.vulkrow.frame.ShadowCasters.Declared declare(RenderGraph target, Resource cascade, int index) {
                if (target != g || index != farthest || shadowDraw != null) return null;
                shadow(cascade);
                List<Pass> ps = List.of(shadowCull, shadowCompact, shadowDraw);
                return new dev.elemore.vulkrow.frame.ShadowCasters.Declared() {
                    @Override public List<Pass> passes() { return ps; }
                    @Override public void bind(dev.elemore.vulkrow.frame.ShadowCasters.Binder b) { } // the lane binds its own data (LodLaneHost.bindData)
                };
            }

            @Override
            public Object layout() {
                return List.of("lod.shadow", contract.mode(), farthest);
            }
        };
    }

    private Pass draw(String name, boolean first) {
        Pass p = g.raster(name);
        boolean clear = first && !contract.shared(); // PRIVATE: draw A starts the private targets (load op CLEAR: no clear pass)
        p.use(drawColor, clear ? Access.COLOR_WRITE : Access.COLOR_LOAD).use(drawDepth, clear ? Access.DEPTH_WRITE : Access.DEPTH_LOAD);
        if (clear) p.clear(0, 0, 0, 0).clearDepth(contract.lodClearDepth());
        return p.use(sections, Access.BUFFER_READ_VERTEX).use(sections, Access.BUFFER_READ_FRAGMENT).use(pages, Access.BUFFER_READ_VERTEX)
                .use(quads, Access.BUFFER_READ_VERTEX).use(loaded, Access.BUFFER_READ_FRAGMENT).use(fade, Access.BUFFER_READ_FRAGMENT)
                .use(loaded, Access.BUFFER_READ_VERTEX).use(fade, Access.BUFFER_READ_VERTEX);
    }

    /** the LOD's own passes (the shared pyramid's are {@link SharedHiZ#passes}) */
    public List<Pass> passes() {
        return List.copyOf(passes);
    }
}
