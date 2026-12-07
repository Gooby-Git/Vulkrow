// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.frame;

import dev.elemore.vulkrow.gpu.pipe.ServicePipes;
import dev.elemore.vulkrow.gpu.pipe.PipelineKey;
import dev.elemore.vulkrow.debug.DebugSwitches;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.gpu.Glsl;
import dev.elemore.vulkrow.lod.render.LodPrograms;
import dev.elemore.vulkrow.lod.render.LodScene;
import dev.elemore.vulkrow.lod.render.LodShaderSource;
import dev.elemore.vulkrow.lod.render.LodView;
import org.joml.Matrix4f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK13.*;

/**
 * the Vulkan side of {@link LodLaneGraph}. Records straight into the frame command buffer from the
 * graph's pass bodies; nothing goes through api-4 or the old gpu layer.
 * <ul>
 *   <li>Programs: the shipped LOD shaders through {@link LodShaderSource} (cull with {@code HIZ_SHARED}, water sort, the
 *       two draw programs: the same image as the old path), plus the lane's own compaction, Hi-Z and composite shaders.
 *       Pipelines are made once here (load / tier switch), never during a frame.</li>
 *   <li>Binding: one descriptor set per pass program, written by {@link #bindSets} when the plan or a data buffer changes
 *       (not per frame), bound once per pass. Per-frame values: one std430 element per program use in a host-visible ring
 *       ({@code ring} frame slots), picked by the programs' 4-byte push constant.</li>
 *   <li>Render thread per frame: {@link #prepareFrame} (uniform writes into the ring slot) and the pass bodies (a fixed
 *       call list: 6 indirect-count draws, 5 compute dispatches + the pyramid's, no loops over regions or sections).</li>
 * </ul>
 */
public final class LodLaneVk implements AutoCloseable {
    public static final int BUCKETS = 8, REGIONS = 40, CMD_BYTES = 20, LIST_HEADER = 16;
    /** figure.vsh: six boxes x 36 vertices per figure (the old path's draw) */
    static final int FIGURE_VERTICES = 6 * 36;

    /** a sampled texture for the draw programs: view (SHADER_READ_ONLY_OPTIMAL) + sampler */
    public record Tex(long view, long sampler) {}

    private final VkDevice dev;
    private final LodLaneGraph g;
    private final LodDepthContract c;
    private final int ring, region;
    private final long nearest;
    /** descriptor pool of the current set generation (a new one when bound handles change after sets were used) */
    private long pool;
    private boolean setsUsed;
    /** frees an object once no submitted frame can use it (game: the Graveyard by frame serial; offline: after a wait) */
    public java.util.function.Consumer<Runnable> deferFree = Runnable::run;
    private final Prog cull, sort, compact, hizBase, hizDown, early, lod, water, composite;
    /**
     * LODWATER diagnosis switch vulkrow.lod.laneDiag (runtime, for the in-game vulkrowrw-lod-diag-vt scene; end-of-rewrite sweep):
     * 0 off, 1 "alpha1" = the composite writes colour alpha 1 again (the pre-LODWATER lane), 2 "nodepth" = the composite
     * writes no world depth (do the No-RT passes see the lane's LOD depth at all?).
     */
    public static volatile int DIAG;
    private Prog compositeNoDepth;
    /** depth-only shadow-cascade programs (null without LodLaneGraph.shadow) */
    private Prog shadowEarlyP, shadowLodP;
    private long compactSetS;
    /** the cross-plan shadow lists (LodLaneGraph.CrossShadow): {buffer, memory}, zero-filled on first use */
    private long[] crossEarly, crossDiscard;
    private boolean crossZeroed;
    private final long crossBytes;
    private final List<Prog> progs = new ArrayList<>();
    private long compactSetB;
    private final ByteBuffer push = MemoryUtil.memAlloc(64).order(ByteOrder.LITTLE_ENDIAN);
    private final LongBuffer setArg = MemoryUtil.memAllocLong(1);
    private final ByteBuffer[] hizPush;
    private final Matrix4f reversed = new Matrix4f();
    // per-frame values the bodies read (set by prepareFrame)
    private int slot, highSlot, regions;
    private long index, earlyAB, discardAB;
    /** handles the sets were written with (a change rewrites them) */
    private long[] boundWith = new long[0];
    private final long[] cur = new long[48];
    // streaming programs (null without LodLaneGraph.stream) and their per-slot host lists
    private final Prog scatterP, meshP, allocP, copyP;
    private final long[][] streamSets;
    private final long[] pairsHost, jobsHost, relHost; // {buffer, memory, address}
    private final long pairsStride, jobsStride, relStride;
    private int nPairs, nJobs, nRel, nMask, nFade;
    /** scatter sets per target (0 sections, 1 loaded, 2 fade) and slot */
    private long[][] scatterSets;
    public long statDraws, statDispatches, statBinds, statSetWrites;
    /**
     * the far-figure program (null in PACK: no LOD draws of our own) and the per-slot instance records
     * ({@code ring} x FigureSource.MAX x STRIDE, host-visible: slot k's records start at instance k * MAX, so one descriptor
     * set serves every slot and the draw's firstInstance picks the slot: figure.vsh reads figures[gl_InstanceIndex])
     */
    private final Prog figure;
    private final long[] figHost;
    private final ByteBuffer[] figSlot;
    private int nFigures;
    /** far figures drawn by the last prepared frame (checks, F3) */
    public int figuresDrawn;
    /**
     * the GPU-side list counts (sections the A / B indirect-count draws drew: early + discard), copied into
     * a host-visible per-slot word block by the host's {@code lod.countsA} / {@code lod.countsB} transfer passes
     * ({@link #enableCounts}) and read when the slot comes round again (its frame has finished: RING contract); -1 unknown.
     */
    public long gpuCountA = -1, gpuCountB = -1;
    private long[] countHost;
    private boolean[] countWritten;
    private VkBufferCopy.Buffer countCopy;

    /** one pipeline + its layout, set and (when it has loose uniforms) its uniform ring */
    private final class Prog {
        final String name;
        final long setLayout, layout, pipeline;
        final int pushBytes, stages;
        long set;
        final LodShaderSource.Layout uniforms;
        final int perFrame;
        long ringBuffer, ringMemory;
        ByteBuffer ringMap;
        final LodShaderSource.Writer[] writers;
        final List<String> samplers;

        Prog(String name, long setLayout, long layout, long pipeline, int pushBytes, int stages, LodShaderSource.Layout uniforms, int perFrame,
             List<String> samplers) {
            this.name = name;
            this.setLayout = setLayout;
            this.layout = layout;
            this.pipeline = pipeline;
            this.pushBytes = pushBytes;
            this.stages = stages;
            this.uniforms = uniforms;
            this.perFrame = perFrame;
            this.samplers = samplers;
            writers = new LodShaderSource.Writer[uniforms == null ? 0 : perFrame];
            for (int i = 0; i < writers.length; i++) writers[i] = uniforms.writer();
            if (uniforms != null) {
                long bytes = (long) uniforms.stride * perFrame * ring;
                long[] bm = hostBuffer(bytes);
                ringBuffer = bm[0];
                ringMemory = bm[1];
                ringMap = MemoryUtil.memByteBuffer(bm[2], (int) bytes);
            }
            progs.add(this);
        }

        int uix(int use) {
            return slot * perFrame + use;
        }

        void upload(int use) {
            ByteBuffer d = writers[use].data;
            ringMap.put(uix(use) * uniforms.stride, d, 0, uniforms.stride);
        }
    }

    /**
     * @param colorFormat the format the LOD draws write: world colour (SHARED) / RGBA8 (PRIVATE)
     * @param worldColorFormat world colour (PRIVATE composite target)
     * @param ring        frame slots of the uniform ring (the frame clock's RING / the executor's frames in flight)
     */
    public LodLaneVk(VkDevice dev, LodLaneGraph g, int worldColorFormat, int ring, int region) {
        this(dev, g, worldColorFormat, ring, region, 0, 0, 0, 0);
    }

    /** @param maxJobs / maxReleases / maxPairs per-frame streaming limits (LodLaneSource jobsMax / releasesMax / pairsMax) */
    public LodLaneVk(VkDevice dev, LodLaneGraph g, int worldColorFormat, int ring, int region, int maxJobs, int maxReleases, int maxPairs,
                     int maxCoveragePairs) {
        this.dev = dev;
        this.g = g;
        this.c = g.contract;
        this.ring = ring;
        this.region = region;
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lp = s.mallocLong(1);
            check(vkCreateSampler(dev, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lp), "sampler");
            nearest = lp.get(0);
        }
        pool = newPool();
        String reg = region + "u";
        int colour = c.shared() ? worldColorFormat : VK_FORMAT_R8G8B8A8_UNORM;
        int depthFmt = VK_FORMAT_D32_SFLOAT;
        // cull uniform elements: 0 phase A, 1 phase B, 2 the shadow cascade
        cull = fromProgram(LodShaderSource.compute("laneCull", "cull.comp", LodPrograms.CULL, Map.of("REGION", reg, "HIZ_SHARED", "")), 3, 0, 0, 0, false, 0);
        sort = fromProgram(LodShaderSource.compute("laneSort", "tsort.comp", LodPrograms.TSORT, Map.of()), 1, 0, 0, 0, false, 0);
        if (c.draws()) {
            early = fromProgram(LodShaderSource.graphics("laneEarly", "lod.vsh", "lod.fsh", LodPrograms.LOD, Map.of("EARLY_Z", "")), 1, colour, depthFmt,
                    c.drawCompareOp(), true, 0);
            LodShaderSource.Program lodP = LodShaderSource.graphics("laneLod", "lod.vsh", "lod.fsh", LodPrograms.LOD, Map.of());
            lod = fromProgram(lodP, 2, colour, depthFmt, c.drawCompareOp(), true, 0);
            water = fromProgram(lodP, 0, colour, depthFmt, c.drawCompareOp(), false, 1);
            // the old path's figure pipeline: LOD colour + depth, the draw's compare op, depth write, no blend (LodRenderer "figure")
            figure = fromProgram(LodShaderSource.graphics("laneFigure", "figure.vsh", "figure.fsh", LodPrograms.FIGURE, Map.of()), 1, colour, depthFmt,
                    c.drawCompareOp(), true, 0);
        } else { // PACK: the pack's dh_* programs draw (the old path's depth-only figures land in its private LOD depth after the
            // Hi-Z build, read by nothing: no figure draw here; the records are still built every frame for the name tags)
            early = lod = water = figure = null;
        }
        long figBytes = (long) LodScene.FigureSource.MAX * LodScene.FigureSource.STRIDE;
        figHost = hostBuffer(figBytes * ring);
        figSlot = new ByteBuffer[ring];
        for (int r = 0; r < ring; r++) figSlot[r] = MemoryUtil.memByteBuffer(figHost[2] + r * figBytes, (int) figBytes).order(ByteOrder.LITTLE_ENDIAN);
        int shadowFormat = g.shadowDraw != null ? g.shadowMap.format : g.crossShadowFormat; // or the cross-plan consumer's
        if (shadowFormat != 0) { // the old renderShadow's programs: depth only, standard depth, LESS
            shadowEarlyP = fromProgram(LodShaderSource.graphics("laneShadowEarly", "lod.vsh", "lod.fsh", LodPrograms.LOD, Map.of("EARLY_Z", "", "DEPTH_ONLY", "")),
                    1, 0, shadowFormat, VK_COMPARE_OP_LESS, true, 0);
            shadowLodP = fromProgram(LodShaderSource.graphics("laneShadowLod", "lod.vsh", "lod.fsh", LodPrograms.LOD, Map.of("DEPTH_ONLY", "")),
                    1, 0, shadowFormat, VK_COMPARE_OP_LESS, true, 0);
        }
        crossBytes = g.earlyA.bufferBytes;
        if (g.shadowDraw == null && shadowFormat != 0) {
            crossEarly = deviceBuffer(crossBytes);
            crossDiscard = deviceBuffer(crossBytes);
        }
        compact = raw("laneCompact", "vk/lane_compact.comp", null, "#define REGIONS " + REGIONS + "u\n", new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, 12,
                0, 0, 0, false);
        hizBase = raw("laneHizBase", "vk/lane_hiz_base.comp", null, "", new int[]{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, 36, 0, 0, 0, false);
        hizDown = raw("laneHizDown", "vk/lane_hiz_down.comp", null, "", new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, 24, 0, 0, 0, false);
        composite = g.lodColor == null ? null : raw("laneComposite", "vk/lane_composite.vert", "vk/lane_composite.frag", "",
                new int[]{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER}, 20, worldColorFormat, depthFmt,
                c.compositeCompareOp(), true);
        if (composite != null) {
            compositeNoDepth = new Prog("laneCompositeNoDepth", 0, composite.layout, graphics(composite.layout, load("vk/lane_composite.vert"),
                    load("vk/lane_composite.frag"), worldColorFormat, depthFmt, c.compositeCompareOp(), false, false), 20, composite.stages, null, 0, List.of());
            compositeNoDepth.set = composite.set;
            DebugSwitches.register(new DebugSwitches.Switch("vulkrow.lod.laneDiag", "off",
                    "LODWATER diagnosis: off | alpha1 (lane composite writes colour alpha 1, the pre-LODWATER lane) | nodepth (lane composite writes no world depth)",
                    DebugSwitches.oneOf("off", "alpha1", "nodepth"), v -> {
                        DIAG = diagCode(v);
                        return "ok";
                    }));
            DIAG = diagCode(DebugSwitches.get("vulkrow.lod.laneDiag")); // a -D launch value
        }
        // water shares the lod program's set and uniform ring (use 1 of 2)
        compactSetB = allocSet(compact.setLayout);
        if (shadowEarlyP != null) compactSetS = allocSet(compact.setLayout);
        if (g.scatter != null) {
            scatterP = fromProgram(LodShaderSource.compute("laneScatter", "scatter.comp", LodPrograms.SCATTER, Map.of()), 3, 0, 0, 0, false, 0);
            meshP = fromProgram(LodShaderSource.compute("laneMesh", "mesh.comp", LodPrograms.MESH, Map.of()), 1, 0, 0, 0, false, 0);
            allocP = fromProgram(LodShaderSource.compute("laneAlloc", "alloc.comp", LodPrograms.ALLOC, Map.of()), 1, 0, 0, 0, false, 0);
            copyP = fromProgram(LodShaderSource.compute("laneCopy", "copy.comp", LodPrograms.COPY, Map.of()), 1, 0, 0, 0, false, 0);
            Prog[] sp = {scatterP, meshP, allocP, copyP};
            streamSets = new long[4][ring];
            for (int k = 0; k < 4; k++) {
                streamSets[k][0] = sp[k].set;
                for (int r = 1; r < ring; r++) streamSets[k][r] = allocSet(sp[k].setLayout);
            }
            scatterSets = new long[3][ring];
            for (int t = 0; t < 3; t++)
                for (int r = 0; r < ring; r++) scatterSets[t][r] = t == 0 ? streamSets[0][r] : allocSet(scatterP.setLayout);
            pairsStride = align(8L * (maxPairs + 2L * maxCoveragePairs));
            jobsStride = align(4L + 4L * maxJobs);
            relStride = align(4L + 4L * maxReleases);
            pairsHost = hostBuffer(pairsStride * ring);
            jobsHost = hostBuffer(jobsStride * ring);
            relHost = hostBuffer(relStride * ring);
        } else {
            scatterP = meshP = allocP = copyP = null;
            streamSets = null;
            pairsHost = jobsHost = relHost = null;
            pairsStride = jobsStride = relStride = 0;
        }
        int[][] d = g.hiz.dims;
        hizPush = new ByteBuffer[d.length];
        for (int l = 1; l < d.length; l++)
            hizPush[l] = MemoryUtil.memAlloc(24).order(ByteOrder.LITTLE_ENDIAN).putInt(d[l - 1][0]).putInt(d[l - 1][1]).putInt(d[l][0]).putInt(d[l][1])
                    .putInt(d[l - 1][2]).putInt(d[l][2]).flip();
        attach();
    }

    // ------------------------------------------------------------------------------------------------ bodies

    private static long align(long b) {
        return (b + 255) & ~255L;
    }

    private void attach() {
        if (g.scatter != null) {
            g.scatter.body(ctx -> scatter((GraphExecutor.PassContext) ctx));
            g.mesh.body(ctx -> meshOrCopy((GraphExecutor.PassContext) ctx, meshP, 1));
            g.alloc.body(ctx -> allocate((GraphExecutor.PassContext) ctx));
            g.copy.body(ctx -> meshOrCopy((GraphExecutor.PassContext) ctx, copyP, 3));
        }
        g.cullA.body(ctx -> cull((GraphExecutor.PassContext) ctx, 0));
        g.compactA.body(ctx -> compact((GraphExecutor.PassContext) ctx, false));
        if (g.drawA != null) g.drawA.body(ctx -> draw((GraphExecutor.PassContext) ctx, false));
        g.cullB.body(ctx -> cull((GraphExecutor.PassContext) ctx, 1));
        g.sort.body(ctx -> sort((GraphExecutor.PassContext) ctx));
        g.compactB.body(ctx -> compact((GraphExecutor.PassContext) ctx, true));
        if (g.drawB != null) g.drawB.body(ctx -> draw((GraphExecutor.PassContext) ctx, true));
        if (g.shadowDraw != null) {
            g.shadowCull.body(ctx -> cull((GraphExecutor.PassContext) ctx, 2));
            g.shadowCompact.body(ctx -> compactShadow((GraphExecutor.PassContext) ctx));
            g.shadowDraw.body(ctx -> shadowDraw((GraphExecutor.PassContext) ctx));
        }
        if (g.composite != null) g.composite.body(ctx -> composite((GraphExecutor.PassContext) ctx));
        g.hiz.passes.get(0).body(ctx -> hizBase((GraphExecutor.PassContext) ctx));
        for (int l = 1; l < g.hiz.passes.size(); l++) {
            int level = l;
            g.hiz.passes.get(l).body(ctx -> hizLevel((GraphExecutor.PassContext) ctx, level));
        }
    }

    private void bind(VkCommandBuffer cb, Prog p, int bindPoint, long set) {
        vkCmdBindPipeline(cb, bindPoint, p.pipeline);
        setArg.put(0, set);
        vkCmdBindDescriptorSets(cb, bindPoint, p.layout, 0, setArg, null);
        statBinds++;
    }

    private void pushUix(VkCommandBuffer cb, Prog p, int use) {
        push.clear().putInt(0, p.uix(use)).limit(4);
        vkCmdPushConstants(cb, p.layout, p.stages, 0, push);
    }

    /** up to three scatters into three different buffers (no hazard between them: one pass, no barrier) */
    private void scatter(GraphExecutor.PassContext ctx) {
        for (int t = 0; t < 3; t++) {
            int nt = t == 0 ? nPairs : t == 1 ? nMask : nFade;
            if (nt == 0) continue;
            bind(ctx.cb, scatterP, VK_PIPELINE_BIND_POINT_COMPUTE, scatterSets[t][slot]);
            pushUix(ctx.cb, scatterP, t);
            vkCmdDispatch(ctx.cb, (nt + 63) / 64, 1, 1);
            statDispatches++;
        }
    }

    /** mesh / copy: 6 workgroups per job (one per face direction), as the old prepare */
    private void meshOrCopy(GraphExecutor.PassContext ctx, Prog p, int k) {
        if (nJobs == 0) return;
        bind(ctx.cb, p, VK_PIPELINE_BIND_POINT_COMPUTE, streamSets[k][slot]);
        if (p.pushBytes > 0) pushUix(ctx.cb, p, 0);
        vkCmdDispatch(ctx.cb, nJobs * 6, 1, 1);
        statDispatches++;
    }

    private void allocate(GraphExecutor.PassContext ctx) {
        if (nJobs == 0 && nRel == 0) return;
        bind(ctx.cb, allocP, VK_PIPELINE_BIND_POINT_COMPUTE, streamSets[2][slot]);
        if (allocP.pushBytes > 0) pushUix(ctx.cb, allocP, 0);
        vkCmdDispatch(ctx.cb, 1, 1, 1);
        statDispatches++;
    }

    private void cull(GraphExecutor.PassContext ctx, int phase) {
        bind(ctx.cb, cull, VK_PIPELINE_BIND_POINT_COMPUTE, cull.set);
        pushUix(ctx.cb, cull, phase);
        vkCmdDispatch(ctx.cb, Math.max(1, (highSlot + 63) / 64), 1, 1);
        statDispatches++;
    }

    private void compact(GraphExecutor.PassContext ctx, boolean b) {
        bind(ctx.cb, compact, VK_PIPELINE_BIND_POINT_COMPUTE, b ? compactSetB : compact.set);
        // BOTH compactions zero the water list's counter. B's reset leaves 0 for the next frame, but the legacy
        // renderShadow (LodHost.drawShadow, No-RT cascade 3) runs its phase-2 cull after the lane and APPENDS the light
        // frustum's water to this shared list; A's reset (cull A pushes no water) drops that before cull B, so the lane draws
        // its own water once, as the oracle (cull B's clear) does
        push.clear().putInt(0, regions).putInt(4, region).putInt(8, 1).limit(12);
        vkCmdPushConstants(ctx.cb, compact.layout, compact.stages, 0, push);
        vkCmdDispatch(ctx.cb, regions, 2, 1);
        statDispatches++;
    }

    private void compactShadow(GraphExecutor.PassContext ctx) {
        bind(ctx.cb, compact, VK_PIPELINE_BIND_POINT_COMPUTE, compactSetS);
        push.clear().putInt(0, regions).putInt(4, region).putInt(8, 1).limit(12); // phase 2 appends water too: reset it
        vkCmdPushConstants(ctx.cb, compact.layout, compact.stages, 0, push);
        vkCmdDispatch(ctx.cb, regions, 2, 1);
        statDispatches++;
    }

    private void shadowDraw(GraphExecutor.PassContext ctx) {
        shadowDraw(ctx.cb, ctx.buffer(g.shadowEarly), ctx.buffer(g.shadowDiscard));
    }

    private void shadowDraw(VkCommandBuffer cb, long el, long dl) {
        int max = REGIONS * region;
        vkCmdBindIndexBuffer(cb, index, 0, VK_INDEX_TYPE_UINT32);
        bind(cb, shadowEarlyP, VK_PIPELINE_BIND_POINT_GRAPHICS, shadowEarlyP.set);
        pushUix(cb, shadowEarlyP, 0);
        vkCmdDrawIndexedIndirectCount(cb, el, LIST_HEADER, el, 0, max, CMD_BYTES);
        bind(cb, shadowLodP, VK_PIPELINE_BIND_POINT_GRAPHICS, shadowLodP.set);
        pushUix(cb, shadowLodP, 0);
        vkCmdDrawIndexedIndirectCount(cb, dl, LIST_HEADER, dl, 0, max, CMD_BYTES);
        statDraws += 2;
    }

    // ------------------------------------------------------------------------------------------------ cross-plan shadow

    /** true when this lane can record a {@link LodLaneGraph.CrossShadow} (built with {@code crossShadowFormat}) */
    public boolean crossShadow() {
        return crossEarly != null;
    }

    /**
     * The cross-plan shadow's imports onto the CONSUMER's executor ({@code b} = its {@code bindBuffer}): the data buffers
     * (the lane's VkBuffers: the same in both plans) and this path's two persistent lists. Per frame, no allocation.
     */
    public void bindShadow(dev.elemore.vulkrow.frame.ShadowCasters.Binder b, LodLaneGraph.CrossShadow x, LodLaneSource src) {
        b.buffer(x.sections, src.buffer(LodLaneSource.SECTIONS));
        b.buffer(x.scratchOpaque, src.buffer(LodLaneSource.SCRATCH_OPAQUE));
        b.buffer(x.scratchDiscard, src.buffer(LodLaneSource.SCRATCH_DISCARD));
        b.buffer(x.trans, src.buffer(LodLaneSource.TRANS));
        b.buffer(x.keys, src.buffer(LodLaneSource.KEYS));
        b.buffer(x.pages, src.buffer(LodLaneSource.PAGES));
        b.buffer(x.quads, src.buffer(LodLaneSource.QUADS));
        b.buffer(x.loaded, src.buffer(LodLaneSource.LOADED));
        b.buffer(x.fade, src.buffer(LodLaneSource.FADE));
        b.buffer(x.early, crossEarly[0]);
        b.buffer(x.discard, crossDiscard[0]);
    }

    /** the cross-plan bodies (the consumer's pass context; the lane's sets and this frame's ring slot) */
    public void crossCull(GraphExecutor.PassContext ctx) {
        cull(ctx, 2);
    }

    public void crossCompact(GraphExecutor.PassContext ctx) {
        if (!crossZeroed) { // the lists are zero before their first use (new GPU buffers are zero-filled: rule)
            crossZeroed = true;
            vkCmdFillBuffer(ctx.cb, crossEarly[0], 0, VK_WHOLE_SIZE, 0);
            vkCmdFillBuffer(ctx.cb, crossDiscard[0], 0, VK_WHOLE_SIZE, 0);
            try (MemoryStack s = MemoryStack.stackPush()) {
                VkMemoryBarrier2.Buffer mb = VkMemoryBarrier2.calloc(1, s).sType$Default().srcStageMask(VK_PIPELINE_STAGE_2_CLEAR_BIT)
                        .srcAccessMask(VK_ACCESS_2_TRANSFER_WRITE_BIT).dstStageMask(VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
                vkCmdPipelineBarrier2(ctx.cb, VkDependencyInfo.calloc(s).sType$Default().pMemoryBarriers(mb));
            }
        }
        compactShadow(ctx);
    }

    public void crossDraw(GraphExecutor.PassContext ctx, LodLaneGraph.CrossShadow x) {
        shadowDraw(ctx.cb, ctx.buffer(x.early), ctx.buffer(x.discard));
    }

    /** this frame's shadow-cascade uniforms (after {@link #prepareFrame}, same slot) */
    public void prepareShadow(LodLaneSource src, LodView v, Matrix4f lightViewProj) {
        if (shadowEarlyP == null) return;
        src.shadowCullUniforms(cull.writers[2], v, lightViewProj);
        cull.upload(2);
        src.shadowDrawUniforms(shadowEarlyP.writers[0], v, lightViewProj);
        shadowEarlyP.upload(0);
        src.shadowDrawUniforms(shadowLodP.writers[0], v, lightViewProj);
        shadowLodP.upload(0);
    }

    private void sort(GraphExecutor.PassContext ctx) {
        bind(ctx.cb, sort, VK_PIPELINE_BIND_POINT_COMPUTE, sort.set);
        vkCmdDispatch(ctx.cb, 1, 1, 1);
        statDispatches++;
    }

    private void draw(GraphExecutor.PassContext ctx, boolean b) {
        VkCommandBuffer cb = ctx.cb;
        long el = ctx.buffer(b ? g.earlyB : g.earlyA), dl = ctx.buffer(b ? g.discardB : g.discardA);
        int max = REGIONS * region;
        vkCmdBindIndexBuffer(cb, index, 0, VK_INDEX_TYPE_UINT32);
        bind(cb, early, VK_PIPELINE_BIND_POINT_GRAPHICS, early.set);
        pushUix(cb, early, 0);
        vkCmdDrawIndexedIndirectCount(cb, el, LIST_HEADER, el, 0, max, CMD_BYTES);
        bind(cb, lod, VK_PIPELINE_BIND_POINT_GRAPHICS, lod.set);
        pushUix(cb, lod, 0);
        vkCmdDrawIndexedIndirectCount(cb, dl, LIST_HEADER, dl, 0, max, CMD_BYTES);
        statDraws += 2;
        if (b && nFigures > 0) { // far players: one instanced draw after the opaque lists, before the water blends over them (old draw B)
            bind(cb, figure, VK_PIPELINE_BIND_POINT_GRAPHICS, figure.set);
            pushUix(cb, figure, 0);
            vkCmdDraw(cb, FIGURE_VERTICES, nFigures, 0, slot * LodScene.FigureSource.MAX);
            statDraws++;
        }
        if (b) {
            long sl = ctx.buffer(g.sorted);
            bind(cb, water, VK_PIPELINE_BIND_POINT_GRAPHICS, lod.set);
            pushUix(cb, lod, 1);
            vkCmdDrawIndexedIndirectCount(cb, sl, LIST_HEADER, sl, 0, slotsCap, CMD_BYTES);
            statDraws++;
        }
    }

    private int slotsCap;

    private void hizBase(GraphExecutor.PassContext ctx) {
        int[] d0 = g.hiz.dims[0];
        bind(ctx.cb, hizBase, VK_PIPELINE_BIND_POINT_COMPUTE, hizBase.set);
        GraphExecutor.Img wd = ctx.image(g.depth);
        push.clear().putInt(0, wd.width).putInt(4, wd.height).putInt(8, d0[0]).putInt(12, d0[1]).putInt(16, c.worldReversed() ? 1 : 0)
                .putFloat(20, c.worldNear()).putInt(24, g.lodDepth != null ? 1 : 0).putFloat(28, LodDepthContract.LOD_NEAR).putFloat(32, c.worldFar()).limit(36);
        vkCmdPushConstants(ctx.cb, hizBase.layout, hizBase.stages, 0, push);
        vkCmdDispatch(ctx.cb, (d0[0] + 7) / 8, (d0[1] + 7) / 8, 1);
        statDispatches++;
    }

    private void hizLevel(GraphExecutor.PassContext ctx, int l) {
        int[] d = g.hiz.dims[l];
        bind(ctx.cb, hizDown, VK_PIPELINE_BIND_POINT_COMPUTE, hizDown.set);
        vkCmdPushConstants(ctx.cb, hizDown.layout, hizDown.stages, 0, hizPush[l]);
        vkCmdDispatch(ctx.cb, (d[0] + 7) / 8, (d[1] + 7) / 8, 1);
        statDispatches++;
    }

    /** the count read-back's host words (call once, before the first frame; the host declares the passes) */
    public void enableCounts() {
        if (countHost != null) return;
        countHost = hostBuffer(16L * ring, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        countWritten = new boolean[ring];
        countCopy = VkBufferCopy.calloc(1);
    }

    /** a transfer pass body: the count words (offset 0) of {@code early} and {@code discard} into this slot's block at {@code at} (0 A, 8 B) */
    public void copyCounts(GraphExecutor.PassContext ctx, Resource early, Resource discard, int at) {
        if (countHost == null) return;
        long base = (long) slot * 16 + at;
        vkCmdCopyBuffer(ctx.cb, ctx.buffer(early), countHost[0], countCopy.srcOffset(0).dstOffset(base).size(4));
        vkCmdCopyBuffer(ctx.cb, ctx.buffer(discard), countHost[0], countCopy.srcOffset(0).dstOffset(base + 4).size(4));
        countWritten[slot] = true;
    }

    private void readCounts() {
        if (countHost == null || !countWritten[slot]) return;
        long a = countHost[2] + (long) slot * 16;
        gpuCountA = (MemoryUtil.memGetInt(a) & 0xFFFFFFFFL) + (MemoryUtil.memGetInt(a + 4) & 0xFFFFFFFFL);
        gpuCountB = (MemoryUtil.memGetInt(a + 8) & 0xFFFFFFFFL) + (MemoryUtil.memGetInt(a + 12) & 0xFFFFFFFFL);
        countWritten[slot] = false;
    }

    private static int diagCode(String v) {
        return "alpha1".equals(v) ? 1 : "nodepth".equals(v) ? 2 : 0;
    }

    private void composite(GraphExecutor.PassContext ctx) {
        int diag = DIAG;
        bind(ctx.cb, diag == 2 ? compositeNoDepth : composite, VK_PIPELINE_BIND_POINT_GRAPHICS, composite.set);
        push.clear().putFloat(0, LodDepthContract.LOD_NEAR).putFloat(4, c.worldNear()).putInt(8, c.worldReversed() ? 1 : 0).putInt(12, diag == 1 ? 1 : 0)
                .putFloat(16, LodDepthContract.LEGACY_GL_FAR).limit(20); // LODWATER: 1 = alpha 1 (diagnosis); legacy far
        vkCmdPushConstants(ctx.cb, composite.layout, composite.stages, 0, push);
        vkCmdDraw(ctx.cb, 3, 1, 0, 0);
        statDraws++;
    }

    // ------------------------------------------------------------------------------------------------ per frame

    /**
     * Render thread, before the graph records: this frame's uniform elements into ring slot {@code frameSlot} (the slot the
     * frame clock gives the frame being recorded; the frame that used it last has finished).
     */
    public void prepareFrame(int frameSlot, LodLaneSource src, LodView v, int width, int height) {
        prepareFrame(frameSlot, src, v, width, height, null);
    }

    /** ... and this frame's streaming work into the slot's host lists (O(work), bounded by the stream budget) */
    public void prepareFrame(int frameSlot, LodLaneSource src, LodView v, int width, int height, LodLaneSource.StreamWork work) {
        setsUsed = true;
        slot = Math.floorMod(frameSlot, ring);
        readCounts(); // this slot's previous lane frame has finished
        if (scatterP != null) {
            LodLaneSource.StreamWork w = work == null ? LodLaneSource.StreamWork.NONE : work;
            nPairs = w.pairs().length / 2;
            nJobs = w.jobs()[0];
            nRel = w.releases()[0];
            nMask = w.maskPairs().length / 2;
            nFade = w.fadePairs().length / 2;
            if (8L * (nPairs + nMask + nFade) > pairsStride || 4L + 4L * nJobs > jobsStride || 4L + 4L * nRel > relStride)
                throw new IllegalStateException("LOD lane: stream work over the per-frame limits (" + nPairs + " pairs, " + nJobs + " jobs, " + nRel + " releases)");
            long pa = pairsHost[2] + slot * pairsStride, ja = jobsHost[2] + slot * jobsStride, ra = relHost[2] + slot * relStride;
            for (int i = 0; i < w.pairs().length; i++) MemoryUtil.memPutInt(pa + 4L * i, w.pairs()[i]);
            long ma = pa + 8L * nPairs, fa = ma + 8L * nMask;
            for (int i = 0; i < w.maskPairs().length; i++) MemoryUtil.memPutInt(ma + 4L * i, w.maskPairs()[i]);
            for (int i = 0; i < w.fadePairs().length; i++) MemoryUtil.memPutInt(fa + 4L * i, w.fadePairs()[i]);
            for (int i = 0; i <= nJobs; i++) MemoryUtil.memPutInt(ja + 4L * i, w.jobs()[i]);
            for (int i = 0; i <= nRel; i++) MemoryUtil.memPutInt(ra + 4L * i, w.releases()[i]);
            scatterP.writers[0].i("base", 0).i("count", nPairs);
            scatterP.writers[1].i("base", nPairs * 2).i("count", nMask);
            scatterP.writers[2].i("base", (nPairs + nMask) * 2).i("count", nFade);
            for (int t = 0; t < 3; t++) scatterP.upload(t);
        }
        highSlot = src.highSlot();
        regions = Math.max(1, Math.min(REGIONS, src.regionsInUse(v)));
        slotsCap = src.slots();
        int[][] d = g.hiz.dims;
        for (int ph = 0; ph < 2; ph++) {
            src.cullUniforms(cull.writers[ph], v, ph, g.hiz.cullLevels(), width, height, d);
            cull.upload(ph);
        }
        // far figures: built every frame (the name tags read what was built), into this slot's records (the frame that used
        // the slot last has finished: RING contract); PACK builds and draws nothing (see the constructor)
        ByteBuffer fb = figSlot[slot];
        fb.clear();
        int nf = src.figures(fb, v, height);
        nFigures = early == null ? 0 : Math.max(0, Math.min(nf, LodScene.FigureSource.MAX));
        figuresDrawn = nFigures;
        if (early == null) return; // PACK: no LOD draws of our own
        c.reverse(reversed.set(v.projection()));
        if (nFigures > 0) {
            src.figureUniforms(figure.writers[0], v, reversed);
            figure.upload(0);
        }
        src.drawUniforms(early.writers[0], v, reversed, 1f);
        early.upload(0);
        src.drawUniforms(lod.writers[0], v, reversed, 1f);
        lod.upload(0);
        src.drawUniforms(lod.writers[1], v, reversed, 0.78f);
        lod.upload(1);
    }

    /**
     * the sampled textures handed to {@link #bindSets} changed (a game texture was re-created): the next call
     * writes a new set generation even when no buffer changed.
     */
    public void texturesChanged() {
        boundWith = new long[0];
    }

    /**
     * Writes the descriptor sets when the plan (transient buffers / images) or a data buffer changed since the last call;
     * call after {@link GraphExecutor#build} and after the frame's imports are bound. O(1) when nothing changed.
     */
    public boolean bindSets(GraphExecutor exec, LodLaneSource src, Map<String, Tex> textures) {
        long[] h = cur;
        int n = 0;
        h[n++] = src.buffer(LodLaneSource.SECTIONS);
        h[n++] = src.buffer(LodLaneSource.PAGES);
        h[n++] = src.buffer(LodLaneSource.QUADS);
        h[n++] = src.buffer(LodLaneSource.MATERIALS);
        h[n++] = src.buffer(LodLaneSource.BIOMES);
        h[n++] = src.buffer(LodLaneSource.FACES);
        h[n++] = src.buffer(LodLaneSource.LOADED);
        h[n++] = src.buffer(LodLaneSource.FADE);
        h[n++] = src.buffer(LodLaneSource.INDEX);
        h[n++] = exec.buffer(g.sections);
        h[n++] = exec.buffer(g.scratchOpaque);
        h[n++] = exec.buffer(g.scratchDiscard);
        h[n++] = exec.buffer(g.trans);
        h[n++] = exec.buffer(g.keys);
        h[n++] = exec.buffer(g.sorted);
        h[n++] = exec.buffer(g.earlyA);
        h[n++] = exec.buffer(g.discardA);
        h[n++] = exec.buffer(g.earlyB);
        h[n++] = exec.buffer(g.discardB);
        h[n++] = exec.buffer(g.hiz.pyramid);
        h[n++] = exec.image(g.depth).view;
        h[n++] = g.lodColor == null ? 0 : exec.image(g.lodColor).view;
        h[n++] = g.lodDepth == null ? 0 : exec.image(g.lodDepth).view;
        h[n++] = g.shadowEarly == null ? 0 : exec.buffer(g.shadowEarly);
        h[n++] = g.shadowDiscard == null ? 0 : exec.buffer(g.shadowDiscard);
        if (scatterP != null) { // 25..: the streaming buffers (the voxel chunks come and go with the elastic heap)
            h[n++] = src.buffer(LodLaneSource.MESH_SCRATCH);
            h[n++] = src.buffer(LodLaneSource.COUNTS);
            h[n++] = src.buffer(LodLaneSource.RING);
            for (int i = 0; i < LodLaneSource.VOXEL_CHUNKS; i++) h[n++] = src.buffer(VOXEL_NAMES[i]);
        }
        if (n == boundWith.length && java.util.Arrays.equals(h, 0, n, boundWith, 0, n)) return false;
        if (setsUsed) newGeneration(); // frames in flight may still read the current sets
        setsUsed = false;
        boundWith = java.util.Arrays.copyOf(h, n);
        index = h[8];
        long sections = h[9], so = h[10], sd = h[11], trans = h[12], keys = h[13], sorted = h[14];
        long ea = h[15], da = h[16], eb = h[17], db = h[18], pyr = h[19], wdepth = h[20];
        // CULL = {SECTIONS, OPAQUE, TRANS, KEYS, DISCARD, LOADED, FADE, HIZ} + uniforms
        write(cull, cull.set, new long[]{sections, so, trans, keys, sd, h[6], h[7], pyr, cull.ringBuffer}, null, null);
        write(sort, sort.set, new long[]{trans, keys, sorted}, null, null);
        // LOD = {SECTIONS, PAGES, QUADS, MATERIALS, BIOMES, FACES, LOADED, FADE} + uniforms + samplers by name
        long[] lodBufs = {sections, h[1], h[2], h[3], h[4], h[5], h[6], h[7]};
        for (Prog p : new Prog[]{early, lod, shadowEarlyP, shadowLodP}) {
            if (p == null) continue;
            long[] b = java.util.Arrays.copyOf(lodBufs, 9);
            b[8] = p.ringBuffer;
            long[][] tex = new long[p.samplers.size()][];
            for (int i = 0; i < tex.length; i++) {
                Tex t = textures.get(p.samplers.get(i));
                if (t == null) throw new IllegalArgumentException("LOD lane: no texture for sampler " + p.samplers.get(i));
                tex[i] = new long[]{t.view(), t.sampler(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            }
            write(p, p.set, b, tex, null);
        }
        if (figure != null) { // FIGURE = {FIGURES (every slot's records)} + uniforms + samplers (tempest maps, lightmap) by name
            long[][] tex = new long[figure.samplers.size()][];
            for (int i = 0; i < tex.length; i++) {
                Tex t = textures.get(figure.samplers.get(i));
                if (t == null) throw new IllegalArgumentException("LOD lane: no texture for sampler " + figure.samplers.get(i));
                tex[i] = new long[]{t.view(), t.sampler(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            }
            write(figure, figure.set, new long[]{figHost[0], figure.ringBuffer}, tex, null);
        }
        write(compact, compact.set, new long[]{so, sd, ea, da, trans}, null, null);
        write(compact, compactSetB, new long[]{so, sd, eb, db, trans}, null, null);
        if (g.shadowDraw != null) write(compact, compactSetS, new long[]{so, sd, h[23], h[24], trans}, null, null);
        else if (crossEarly != null) write(compact, compactSetS, new long[]{so, sd, crossEarly[0], crossDiscard[0], trans}, null, null);
        long ld = g.lodDepth == null ? wdepth : h[22];
        write(hizBase, hizBase.set, new long[]{pyr}, new long[][]{{wdepth, nearest, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL},
                {ld, nearest, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL}}, new int[]{2});
        write(hizDown, hizDown.set, new long[]{pyr}, null, null);
        if (composite != null)
            write(composite, composite.set, new long[0], new long[][]{{h[21], nearest, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL},
                    {h[22], nearest, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL}}, null);
        if (scatterP != null) {
            long scratch = h[25], counts = h[26], freeRing = h[27];
            long[] vox = java.util.Arrays.copyOfRange(h, 28, 36);
            for (int r = 0; r < ring; r++) {
                long[] pairs = {pairsHost[0], r * pairsStride, pairsStride}, jobs = {jobsHost[0], r * jobsStride, jobsStride},
                        rel = {relHost[0], r * relStride, relStride};
                // SCATTER = {SECTIONS, pairs} + uniforms
                writeRanges(scatterSets[0][r], new long[][]{whole(sections), pairs, whole(scatterP.ringBuffer)});
                writeRanges(scatterSets[1][r], new long[][]{whole(h[6]), pairs, whole(scatterP.ringBuffer)}); // loaded
                writeRanges(scatterSets[2][r], new long[][]{whole(h[7]), pairs, whole(scatterP.ringBuffer)}); // fade
                // MESH = {VOXELS, SECTIONS, JOBS, SCRATCH, COUNTS, MATERIALS, chunks 1..7}
                long[][] m = new long[6 + 7][];
                m[0] = whole(vox[0]);
                m[1] = whole(sections);
                m[2] = jobs;
                m[3] = whole(scratch);
                m[4] = whole(counts);
                m[5] = whole(h[3]);
                for (int c = 1; c < 8; c++) m[5 + c] = whole(vox[c]);
                writeRanges(streamSets[1][r], m);
                // ALLOC = {SECTIONS, PAGES, RING, JOBS, COUNTS, RELEASES}
                writeRanges(streamSets[2][r], new long[][]{whole(sections), whole(h[1]), whole(freeRing), jobs, whole(counts), rel});
                // COPY = {SECTIONS, PAGES, QUADS, JOBS, SCRATCH, COUNTS}
                writeRanges(streamSets[3][r], new long[][]{whole(sections), whole(h[1]), whole(h[2]), jobs, whole(scratch), whole(counts)});
            }
        }
        return true;
    }

    static final String[] VOXEL_NAMES = new String[LodLaneSource.VOXEL_CHUNKS];

    static {
        for (int i = 0; i < VOXEL_NAMES.length; i++) VOXEL_NAMES[i] = LodLaneSource.VOXEL + i;
    }

    private static long[] whole(long buffer) {
        return new long[]{buffer, 0, VK_WHOLE_SIZE};
    }

    /** storage buffers {buffer, offset, range} at bindings 0.. */
    private void writeRanges(long set, long[][] b) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(b.length, s);
            for (int i = 0; i < b.length; i++) {
                VkDescriptorBufferInfo.Buffer bi = VkDescriptorBufferInfo.calloc(1, s).buffer(b[i][0]).offset(b[i][1]).range(b[i][2]);
                w.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bi);
            }
            vkUpdateDescriptorSets(dev, w, null);
            statSetWrites++;
        }
    }

    /**
     * Buffers at bindings 0.. (or at {@code bufferBindings}), then images at the following bindings (images first when
     * bufferBindings is given: the Hi-Z base's two depths at 0 and 1, the pyramid at 2).
     */
    private void write(Prog p, long set, long[] buffers, long[][] images, int[] bufferBindings) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            int n = buffers.length + (images == null ? 0 : images.length);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(n, s);
            int k = 0;
            int imgBase = bufferBindings == null ? buffers.length : 0;
            for (int i = 0; i < buffers.length; i++, k++) {
                VkDescriptorBufferInfo.Buffer bi = VkDescriptorBufferInfo.calloc(1, s).buffer(buffers[i]).offset(0).range(VK_WHOLE_SIZE);
                w.get(k).sType$Default().dstSet(set).dstBinding(bufferBindings == null ? i : bufferBindings[i]).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bi);
            }
            if (images != null)
                for (int i = 0; i < images.length; i++, k++) {
                    VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, s).imageView(images[i][0]).sampler(images[i][1]).imageLayout((int) images[i][2]);
                    w.get(k).sType$Default().dstSet(set).dstBinding(imgBase + i).descriptorCount(1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(ii);
                }
            vkUpdateDescriptorSets(dev, w, null);
            statSetWrites++;
        }
    }

    // ------------------------------------------------------------------------------------------------ creation

    /** a generated LOD program: storage buffers, then its uniform buffer, then samplers (LodShaderSource's set 0 order) */
    private Prog fromProgram(LodShaderSource.Program p, int perFrame, int colorFormat, int depthFormat, int compare, boolean depthWrite, int blendAlpha) {
        boolean gfx = p.stages.length == 2;
        int[] types = new int[p.storage + p.samplers.size()];
        for (int i = 0; i < types.length; i++) types[i] = i < p.storage ? VK_DESCRIPTOR_TYPE_STORAGE_BUFFER : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        int stages = gfx ? VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_COMPUTE_BIT;
        if (perFrame == 0) { // a pipeline variant of an existing program (water): its own pipeline, the lod program's layout
            Prog base = lod;
            long pipe = graphics(base.layout, p.stages[0], p.stages[1], colorFormat, depthFormat, compare, depthWrite, blendAlpha != 0);
            Prog v = new Prog(p.name + "/water", 0, base.layout, pipe, base.pushBytes, base.stages, null, 0, base.samplers);
            v.set = base.set;
            return v;
        }
        long[] sl = layouts(types, stages, p.pushBytes());
        long pipe = gfx ? graphics(sl[1], p.stages[0], p.stages[1], colorFormat, depthFormat, compare, depthWrite, blendAlpha != 0)
                : computePipe(sl[1], Glsl.compile(p.name, p.stages[0], Glsl.COMPUTE));
        Prog r = new Prog(p.name, sl[0], sl[1], pipe, p.pushBytes(), stages, p.uniforms, perFrame, p.samplers);
        r.set = allocSet(sl[0]);
        return r;
    }

    /** the lane's own GLSL (Vulkan form already) */
    private Prog raw(String name, String file, String fragFile, String defines, int[] types, int pushBytes, int colorFormat, int depthFormat,
                     int compare, boolean depthWrite) {
        boolean gfx = fragFile != null;
        int stages = gfx ? VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT : VK_SHADER_STAGE_COMPUTE_BIT;
        long[] sl = layouts(types, stages, pushBytes);
        String src = withDefines(load(file), defines);
        long pipe = gfx ? graphics(sl[1], src, load(fragFile), colorFormat, depthFormat, compare, depthWrite, false)
                : computePipe(sl[1], Glsl.compile(name, src, Glsl.COMPUTE));
        Prog r = new Prog(name, sl[0], sl[1], pipe, pushBytes, stages, null, 0, List.of());
        r.set = allocSet(sl[0]);
        return r;
    }

    private static String withDefines(String s, String defines) {
        if (defines.isEmpty()) return s;
        int eol = s.indexOf('\n', s.indexOf("#version"));
        return s.substring(0, eol + 1) + defines + s.substring(eol + 1);
    }

    static String load(String file) {
        try (InputStream in = LodLaneVk.class.getResourceAsStream("/assets/vulkrow/shaders/lod/" + file)) {
            if (in == null) throw new IllegalStateException("LOD lane: missing shader " + file);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private long[] layouts(int[] types, int stages, int pushBytes) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(types.length, s);
            for (int i = 0; i < types.length; i++) b.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(stages);
            LongBuffer lp = s.mallocLong(1);
            check(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lp), "set layout");
            long set = lp.get(0);
            VkPipelineLayoutCreateInfo pci = VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(set));
            if (pushBytes > 0) pci.pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(stages).offset(0).size(pushBytes));
            check(vkCreatePipelineLayout(dev, pci, null, lp), "pipeline layout");
            return new long[]{set, lp.get(0)};
        }
    }

    private long newPool() {
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lp = s.mallocLong(1);
            VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, s);
            ps.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(128 + 16 * 6 * ring);
            ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(32);
            check(vkCreateDescriptorPool(dev, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(20 + 6 * ring).pPoolSizes(ps), null, lp), "pool");
            return lp.get(0);
        }
    }

    /**
     * A new generation of every descriptor set (review: a set a submitted frame still uses must not be
     * rewritten): new pool, every set allocated again, the old pool destroyed through {@link #deferFree}.
     */
    private void newGeneration() {
        long old = pool;
        pool = newPool();
        for (Prog p : progs) if (p.setLayout != 0) p.set = allocSet(p.setLayout);
        if (water != null) water.set = lod.set;
        compactSetB = allocSet(compact.setLayout);
        if (shadowEarlyP != null) compactSetS = allocSet(compact.setLayout);
        if (scatterP != null) {
            Prog[] sp = {scatterP, meshP, allocP, copyP};
            for (int k = 0; k < 4; k++) {
                streamSets[k][0] = sp[k].set;
                for (int r = 1; r < ring; r++) streamSets[k][r] = allocSet(sp[k].setLayout);
            }
            for (int t = 0; t < 3; t++)
                for (int r = 0; r < ring; r++) scatterSets[t][r] = t == 0 ? streamSets[0][r] : allocSet(scatterP.setLayout);
        }
        VkDevice d = dev;
        deferFree.accept(() -> vkDestroyDescriptorPool(d, old, null));
        statGenerations++;
    }

    public long statGenerations;

    private long allocSet(long layout) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lp = s.mallocLong(1);
            check(vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool).pSetLayouts(s.longs(layout)), lp), "set");
            return lp.get(0);
        }
    }

    private long module(MemoryStack s, ByteBuffer spirv) {
        LongBuffer lp = s.mallocLong(1);
        check(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(spirv), null, lp), "module");
        return lp.get(0);
    }

    private long computePipe(long layout, ByteBuffer spirv) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            long mod = module(s, spirv);
            VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(layout);
            ci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(mod).pName(s.UTF8("main"));
            LongBuffer lp = s.mallocLong(1);
            check(ServicePipes.compute(dev, ci, lp, PipelineKey.Stage.contentId("lodlane", spirv)), "compute pipeline");
            vkDestroyShaderModule(dev, mod, null);
            return lp.get(0);
        } finally {
            MemoryUtil.memFree(spirv);
        }
    }

    private long graphics(long layout, String vs, String fs, int colorFormat, int depthFormat, int compare, boolean depthWrite, boolean alpha) {
        ByteBuffer v = Glsl.compile("lane.vert", vs, Glsl.VERTEX), f = Glsl.compile("lane.frag", fs, Glsl.FRAGMENT);
        try (MemoryStack s = MemoryStack.stackPush()) {
            long vm = module(s, v), fm = module(s, f);
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
            st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vm).pName(s.UTF8("main"));
            st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fm).pName(s.UTF8("main"));
            VkPipelineColorBlendAttachmentState.Buffer cb = VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(0xF).blendEnable(alpha);
            if (alpha) // the old path's water: GL blendFuncSeparate(SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA)
                cb.get(0).srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA).dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA).colorBlendOp(VK_BLEND_OP_ADD)
                        .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA).alphaBlendOp(VK_BLEND_OP_ADD);
            VkPipelineRenderingCreateInfo ri = VkPipelineRenderingCreateInfo.calloc(s).sType$Default().depthAttachmentFormat(depthFormat);
            if (colorFormat != 0) ri.colorAttachmentCount(1).pColorAttachmentFormats(s.ints(colorFormat));
            else cb.limit(0); // depth only (shadow cascades)
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pNext(ri.address())
                    .pStages(st)
                    .pVertexInputState(VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default())
                    .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                    .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1))
                    .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                            .cullMode(VK_CULL_MODE_NONE).frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1f))
                    .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                    .pDepthStencilState(VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(true)
                            .depthWriteEnable(depthWrite).depthCompareOp(compare))
                    .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(cb))
                    .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)))
                    .layout(layout);
            LongBuffer lp = s.mallocLong(1);
            // the same state as a static key on the pipeline service under -Dvulkrow.rw.pipes=graph
            PipelineKey.Builder kb = PipelineKey.graphics().layout(layout).depth(true, depthWrite, compare).depthFormat(depthFormat, VK_FORMAT_UNDEFINED)
                    .stages(new PipelineKey.Stage(VK_SHADER_STAGE_VERTEX_BIT, PipelineKey.Stage.contentId("lodlane", v), vm),
                            new PipelineKey.Stage(VK_SHADER_STAGE_FRAGMENT_BIT, PipelineKey.Stage.contentId("lodlane", f), fm));
            if (colorFormat != 0) kb.color(colorFormat, alpha, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_OP_ADD, 0xF);
            long sp = ServicePipes.graphics(dev, kb);
            if (sp != VK_NULL_HANDLE) lp.put(0, sp);
            else check(vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, ci, null, lp), "graphics pipeline");
            vkDestroyShaderModule(dev, vm, null);
            vkDestroyShaderModule(dev, fm, null);
            return lp.get(0);
        } finally {
            MemoryUtil.memFree(v);
            MemoryUtil.memFree(f);
        }
    }

    /** host-visible coherent buffer: {buffer, memory, mapped address} */
    private long[] hostBuffer(long bytes) {
        return hostBuffer(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    }

    private long[] hostBuffer(long bytes, int usage) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lp = s.mallocLong(1);
            check(vkCreateBuffer(dev, VkBufferCreateInfo.calloc(s).sType$Default().size(bytes).usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, lp), "ring buffer");
            long buf = lp.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
            vkGetBufferMemoryRequirements(dev, buf, req);
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
            vkGetPhysicalDeviceMemoryProperties(dev.getPhysicalDevice(), mp);
            int want = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, type = -1;
            for (int i = 0; i < mp.memoryTypeCount() && type < 0; i++)
                if ((req.memoryTypeBits() & (1 << i)) != 0 && (mp.memoryTypes(i).propertyFlags() & want) == want) type = i;
            if (type < 0) throw new IllegalStateException("LOD lane: no host-visible coherent memory");
            check(vkAllocateMemory(dev, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size()).memoryTypeIndex(type), null, lp), "ring memory");
            long mem = lp.get(0);
            check(vkBindBufferMemory(dev, buf, mem, 0), "bind ring");
            PointerBuffer pp = s.mallocPointer(1);
            check(vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, pp), "map ring");
            MemoryUtil.memSet(pp.get(0), 0, bytes);
            return new long[]{buf, mem, pp.get(0)};
        }
    }

    /** device-local storage + indirect buffer (cross-plan lists): {buffer, memory} */
    private long[] deviceBuffer(long bytes) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lp = s.mallocLong(1);
            check(vkCreateBuffer(dev, VkBufferCreateInfo.calloc(s).sType$Default().size(bytes).usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                    | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, lp), "list buffer");
            long buf = lp.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
            vkGetBufferMemoryRequirements(dev, buf, req);
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
            vkGetPhysicalDeviceMemoryProperties(dev.getPhysicalDevice(), mp);
            int type = -1;
            for (int pass = 0; pass < 2 && type < 0; pass++) // device-local first, any type as the fallback
                for (int i = 0; i < mp.memoryTypeCount() && type < 0; i++)
                    if ((req.memoryTypeBits() & (1 << i)) != 0 && (pass == 1 || (mp.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0)) type = i;
            check(vkAllocateMemory(dev, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size()).memoryTypeIndex(type), null, lp), "list memory");
            long mem = lp.get(0);
            check(vkBindBufferMemory(dev, buf, mem, 0), "bind list");
            return new long[]{buf, mem};
        }
    }

    /** GPU bytes this path owns (uniform rings + streaming host lists; the lists and the pyramid belong to the graph's plan) */
    public long ownedBytes() {
        long b = 0;
        if (crossEarly != null) b += 2 * crossBytes;
        for (Prog p : progs) if (p.uniforms != null) b += (long) p.uniforms.stride * p.perFrame * ring;
        if (pairsHost != null) b += (pairsStride + jobsStride + relStride) * ring;
        b += (long) LodScene.FigureSource.MAX * LodScene.FigureSource.STRIDE * ring; // far-figure records
        return b;
    }

    /** host -> GPU bytes a steady frame writes (every uniform element; streaming work comes on top, bounded by its budget) */
    public long uniformBytesPerFrame() {
        long b = 0;
        for (Prog p : progs) if (p.uniforms != null) b += (long) p.uniforms.stride * p.perFrame;
        return b;
    }

    private static void check(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException("LOD lane: " + what + " failed: " + r);
    }

    @Override
    public void close() {
        java.util.Set<Long> layouts = new java.util.HashSet<>();
        for (Prog p : progs) {
            ServicePipes.destroy(dev, p.pipeline); // a service pipeline goes back, a legacy one is destroyed
            if (p.setLayout != 0) {
                vkDestroyPipelineLayout(dev, p.layout, null);
                vkDestroyDescriptorSetLayout(dev, p.setLayout, null);
            }
            if (p.ringBuffer != 0) {
                vkDestroyBuffer(dev, p.ringBuffer, null);
                vkFreeMemory(dev, p.ringMemory, null);
            }
        }
        for (long[] hb : new long[][]{pairsHost, jobsHost, relHost, crossEarly, crossDiscard, figHost, countHost})
            if (hb != null) {
                vkDestroyBuffer(dev, hb[0], null);
                vkFreeMemory(dev, hb[1], null);
            }
        vkDestroyDescriptorPool(dev, pool, null);
        vkDestroySampler(dev, nearest, null);
        MemoryUtil.memFree(push);
        MemoryUtil.memFree(setArg);
        if (countCopy != null) countCopy.free();
        for (ByteBuffer b : hizPush) if (b != null) MemoryUtil.memFree(b);
    }
}
