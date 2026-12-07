// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.render;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.GraphVerifier;
import dev.elemore.vulkrow.frame.ImageState;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.lod.debug.LodProfile;
import dev.elemore.vulkrow.lod.frame.LodDepthContract;
import dev.elemore.vulkrow.lod.frame.LodLaneGraph;
import dev.elemore.vulkrow.lod.frame.LodLanePack;
import dev.elemore.vulkrow.lod.frame.LodLaneSource;
import dev.elemore.vulkrow.lod.frame.LodLaneVk;
import dev.elemore.vulkrow.shaderpack.runtime.PackLod;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * runs the LOD lane ({@link LodLaneGraph} + {@link LodLaneVk}) inside the game frame,
 * at the AFTER_OPAQUE_TERRAIN slot, in place of LodRenderer's api-4 recording ({@code -Dvulkrow.rw.lod=graph}, part "lod" of
 * {@link dev.elemore.vulkrow.frame.Rw}; legacy = the old path, the image oracle).
 * <p>
 * The lane is a small plan of its own recorded where the old path recorded (LodRenderer.render, inside
 * {@code runOutsideMainPass}: no scope bound, the main frame's slot segment open). The world colour and depth are imported
 * with their ImageStates (VulkanImage's trackers = the main graph's), so the main plan fixes nothing up at the segment's
 * close when the lane leaves them in the attachment layouts it found. The plan is compiled once per (mode, size, formats)
 * and cached; per frame: one uniform write per program, the stream work into the slot's host lists, two global barriers and
 * the fixed call list.
 * <p>
 * Ordering with the data layer, which is NOT declared on the plan (static LOD data: voxel chunks, materials, faces, index,
 * section table writes of the api-4 side): one global barrier BEFORE the lane makes every earlier transfer / compute /
 * host write of this frame (the residency uploads of BEFORE_MAIN_PASS, in-stream copies, api-4 dispatches) visible to the
 * lane's stream passes, culls and draws; one AFTER it orders the lane's writes before any later reader or writer of the
 * frame (the legacy shadow cascade, the pack's dh_* draws of the lists, next frame's uploads: write-after-read included).
 * The async stream passes run in place on the graphics queue here (the game has no async submit yet: R-async), so this
 * barrier is all the "upload batch finishes first" guarantee needs.
 * <p>
 * Frames the lane cannot take go to the legacy path for that frame (LodRenderer decides: far figures visible, weather
 * curtains, a late composite, a debug view, a world depth that is not D32F). An exception closes the host for the session
 * (legacy from then on, logged once).
 */
final class LodLaneHost implements AutoCloseable {
    /**
     * SHARED mode on frames whose world depth is reversed (gpu.depth.DepthPhase.worldReversed); off = PRIVATE on
     * both conventions (PRIVATE follows the frame's world convention; SHARED stays opt-in until it is proven in game)
     */
    static volatile boolean sharedWorldDepth = false;

    private static final String[] TEX = {"atlas", "lightmap", "tempestGround", "tempestData"};
    /** ALL_COMMANDS: also the earlier frame's graphics READERS of these buffers (legacy shadow cascade, the pack's dh_* draws): WAR (review) */
    private static final long PRE_SRC = VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT | VK_PIPELINE_STAGE_2_HOST_BIT; // ALL_COMMANDS excludes HOST
    private static final long PRE_SRC_ACCESS = VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT;
    private static final long LANE_STAGES = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_2_VERTEX_INPUT_BIT
            | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
            | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT;
    private static final long LANE_READ = VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT
            | VK_ACCESS_2_INDEX_READ_BIT | VK_ACCESS_2_UNIFORM_READ_BIT | VK_ACCESS_2_SHADER_SAMPLED_READ_BIT;
    private static final long LANE_WRITE = VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
            | VK_ACCESS_2_TRANSFER_WRITE_BIT;
    private static final long POST_DST = LANE_STAGES | VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT;
    private static final long POST_DST_ACCESS = LANE_READ | LANE_WRITE | VK_ACCESS_2_TRANSFER_READ_BIT | VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT
            | VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT;

    /** what a compiled lane plan depends on */
    record Key(LodDepthContract.Mode mode, int width, int height, int colorFormat, int depthFormat) {}

    private final VkDevice device;
    private final NavDevice nav;
    private final int ring;
    private final Consumer<Runnable> deferFree;
    private final Consumer<String> log;
    private LodLaneSource src;
    private GraphExecutor exec;
    private LodLaneGraph lane;
    private LodLaneVk vk;
    private Resource color, depth;
    private LodDepthContract.Mode mode;
    private boolean wrev;
    private int w = -1, h, cf, df;
    private final Map<String, LodLaneVk.Tex> textures = new HashMap<>();
    private final long[] texNow = new long[TEX.length * 3], texBound = new long[TEX.length * 3];
    private PackLod packLists;
    /** frames recorded, plan builds, set generations */
    long statFrames, statBuilds;
    private final VkMemoryBarrier2.Buffer pre, post;

    // ---------------------------------------------------------------- the cross-plan shadow casters (No-RT graph cascades)
    /**
     * Bumped whenever the LOD casters a cached shadow cascade holds may be stale: a lane plan build, a frame with stream work
     * (sections meshed, released, faded), a frame the lane did not take, a cascade drawn while the lane had not recorded.
     * The No-RT caster prep folds it into the farthest cascade's caster generation (LodHost.shadowEpoch).
     */
    static volatile long shadowEpoch;
    private boolean shadowWanted;
    private Object shadowLayout;
    private LodLaneGraph.Sizes sizes;
    private LodView view;
    private long laneRecorded;
    private final org.joml.Matrix4f shadowVp = new org.joml.Matrix4f();
    private final ShadowHook hook = new ShadowHook();

    /**
     * the lane's casters as a frame.ShadowCasters hook for a consumer in ANOTHER plan (the main plan's graph cascades): the
     * farthest cascade gets {@link LodLaneGraph#shadowIn} (same passes as the old renderShadow). The caller registers it;
     * the next plan build makes the shadow programs and lists ({@link LodLaneGraph#crossShadowFormat}).
     */
    dev.elemore.vulkrow.frame.ShadowCasters.Hook shadowHook() {
        if (!shadowWanted) {
            shadowWanted = true;
            w = -1; // rebuild with the shadow programs
        }
        return hook;
    }

    private final class ShadowHook implements dev.elemore.vulkrow.frame.ShadowCasters.Hook {
        @Override
        public dev.elemore.vulkrow.frame.ShadowCasters.Declared declare(RenderGraph g, Resource cascade, int index) {
            return null; // the count is needed (the farthest cascade): consumers call the 4-argument form
        }

        @Override
        public dev.elemore.vulkrow.frame.ShadowCasters.Declared declare(RenderGraph g, Resource cascade, int index, int count) {
            if (index != count - 1 || shadowLayout == null || cascade.format != VK_FORMAT_D32_SFLOAT) return null;
            return new Cross(LodLaneGraph.shadowIn(g, sizes, cascade));
        }

        @Override
        public Object layout() {
            return shadowLayout;
        }
    }

    /** one consumer plan's declaration; the bodies go through the host's CURRENT lane (a lane rebuild keeps the consumer plan) */
    private final class Cross implements dev.elemore.vulkrow.frame.ShadowCasters.Declared {
        final LodLaneGraph.CrossShadow x;
        final List<dev.elemore.vulkrow.frame.Pass> ps;
        long seen = -1;

        Cross(LodLaneGraph.CrossShadow x) {
            this.x = x;
            ps = x.passes();
            x.cull.body(c -> { if (ran()) vk.crossCull((GraphExecutor.PassContext) c); });
            x.compact.body(c -> { if (ran()) vk.crossCompact((GraphExecutor.PassContext) c); });
            x.draw.body(c -> { if (ran()) vk.crossDraw((GraphExecutor.PassContext) c, x); });
        }

        /** the lane recorded this frame (after the consumer's frame-start bind) with the shadow programs */
        boolean ran() {
            LodLaneVk k = vk;
            return k != null && k.crossShadow() && laneRecorded != seen && view != null;
        }

        @Override
        public List<dev.elemore.vulkrow.frame.Pass> passes() {
            return ps;
        }

        @Override
        public void bind(dev.elemore.vulkrow.frame.ShadowCasters.Binder b) { // frame start, before the lane records
            seen = laneRecorded;
            LodLaneVk k = vk;
            if (k != null && k.crossShadow() && src != null) k.bindShadow(b, x, src);
        }

        @Override
        public void cascade(float[] viewProj) {
            if (!ran()) { // drawn without LOD casters: redraw once the lane is back
                shadowEpoch++;
                return;
            }
            vk.prepareShadow(src, view, shadowVp.set(viewProj));
        }
    }
    private final VkDependencyInfo preDep, postDep;

    /**
     * @param deferFree frees an object once no submitted frame can use it: the Graveyard ({@code GpuClock.graveyard()::retire})
     */
    LodLaneHost(VkDevice device, NavDevice nav, int ring, Consumer<Runnable> deferFree, Consumer<String> log) {
        this.device = device;
        this.nav = nav;
        this.ring = ring;
        this.deferFree = deferFree;
        this.log = log;
        pre = VkMemoryBarrier2.calloc(1).sType$Default().srcStageMask(PRE_SRC).srcAccessMask(PRE_SRC_ACCESS)
                .dstStageMask(LANE_STAGES).dstAccessMask(LANE_READ | (LANE_WRITE & ~VK_ACCESS_2_TRANSFER_WRITE_BIT));
        preDep = VkDependencyInfo.calloc().sType$Default().pMemoryBarriers(pre);
        post = VkMemoryBarrier2.calloc(1).sType$Default().srcStageMask(LANE_STAGES | VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT).srcAccessMask(LANE_WRITE)
                .dstStageMask(POST_DST | VK_PIPELINE_STAGE_2_HOST_BIT).dstAccessMask(POST_DST_ACCESS | VK_ACCESS_2_HOST_READ_BIT); // + the count words the host reads
        postDep = VkDependencyInfo.calloc().sType$Default().pMemoryBarriers(post);
    }

    /** the contract this frame uses (PACK: the pack's standard depth, Vulkrow's infinite-far form as the old path assumed) */
    static LodDepthContract contract(boolean pack) {
        return contract(pack, dev.elemore.vulkrow.gpu.depth.DepthPhase.worldReversed);
    }

    /**
     * the contract for a world depth of the given convention (the frame's DepthPhase.worldReversed, which MainFrame
     * also puts in MainGraph.Key.worldDepth). A pack's world is always standard (DepthPhase.wants), so PACK ignores it.
     */
    static LodDepthContract contract(boolean pack, boolean worldReversed) {
        if (pack) return C_PACK;
        return sharedWorldDepth && worldReversed ? C_SHARED : worldReversed ? C_PRIVATE_REV : C_PRIVATE;
    }

    /** per-frame contract lookups allocate nothing (the lane's 0 B/frame budget) */
    private static final LodDepthContract C_PACK = LodDepthContract.pack(LodDepthContract.GAME_NEAR, 0f), C_SHARED = LodDepthContract.sharedDepth(),
            C_PRIVATE = LodDepthContract.privateDepth(false), C_PRIVATE_REV = LodDepthContract.privateDepth(true);

    /**
     * whether a world depth of {@code format} can host the lane (REWRITE.md 2.3: D32F; the Hi-Z base pass samples it through
     * the image's own view, which must be depth-only: no packed stencil formats). Makes it D32F everywhere.
     */
    static boolean depthOk(int format) {
        return format == VK_FORMAT_D32_SFLOAT;
    }

    /**
     * This frame's values (render thread, before {@link #recordNow}): the plan for this mode / size (compiled when they
     * change), the world images with their ImageStates, the sets (rewritten only when a handle changed: {@link #texNow}
     * filled by the caller), the uniforms and the stream work into ring slot {@code frameSlot}. Records nothing: a failure
     * here leaves the frame to the legacy path.
     */
    void prepare(int frameSlot, LodLaneSource source, LodView v, boolean pack,
                 long colorImage, long colorView, int colorFormat, ImageState colorState,
                 long depthImage, long depthView, int depthFormat, ImageState depthState, int width, int height) {
        LodDepthContract c = contract(pack); // the frame's world convention (a session veto / pack load flips it: a new plan)
        LodDepthContract.Mode m = c.mode();
        if (exec == null || m != mode || c.worldReversed() != wrev || width != w || height != h || colorFormat != cf || depthFormat != df || source != src) {
            w = -1; // a failed build is retried (and fails again: the caller closes the host)
            build(source, c, width, height, colorFormat, depthFormat);
            w = width; h = height; cf = colorFormat; df = depthFormat; mode = m; wrev = c.worldReversed(); src = source;
        }
        if (color != null) exec.bindImport(color, colorImage, colorView, width, height, colorState);
        exec.bindImport(depth, depthImage, depthView, width, height, depthState);
        if (!java.util.Arrays.equals(texNow, texBound)) { // a game texture was re-created (resource reload, lightmap filter)
            System.arraycopy(texNow, 0, texBound, 0, texNow.length);
            for (int i = 0; i < TEX.length; i++) textures.put(TEX[i], new LodLaneVk.Tex(texNow[i * 3], texNow[i * 3 + 1]));
            vk.texturesChanged();
        }
        vk.bindSets(exec, src, textures);
        LodLaneSource.StreamWork work = src.streamWork(); // taken last; handed back if the frame cannot use it
        try {
            vk.prepareFrame(frameSlot, src, v, width, height, work);
        } catch (RuntimeException e) {
            src.giveBack(work);
            throw e;
        }
        packLists = null;
        view = v;
        if (work.pairs().length > 0 || work.jobs()[0] > 0 || work.releases()[0] > 0 || work.maskPairs().length > 0 || work.fadePairs().length > 0)
            shadowEpoch++; // LOD content changes this frame: cached cascades holding LOD casters redraw
    }

    /** records the prepared frame on {@code cb} (begun, no scope bound): barrier, the plan, barrier */
    void recordNow(VkCommandBuffer cb, int frameSlot) {
        vkCmdPipelineBarrier2(cb, preDep);
        exec.record(cb, frameSlot);
        vkCmdPipelineBarrier2(cb, postDep);
        statFrames++;
        laneRecorded++;
        publishTimings();
        publishCounts();
    }

    // ---------------------------------------------------------------- the lane's GPU timings in the profile line
    /** per plan step: its TimestampService scope, its coarse LodProfile pass (index into {@link #coarseKeys}) and its own key */
    private int[] stepScope = new int[0], stepCoarse = new int[0];
    private String[] stepKeys = new String[0], coarseKeys = new String[0];
    private String laneKey;
    private long[] coarseNs = new long[0];
    /** frames whose lane timings reached the profile (checks) */
    long statTimed;

    /**
     * One hook: the lane executor's step times (its TimestampService, collected by this record's
     * beginFrame: the slot's previous lane frame, finished) into GpuCore's per-pass times, so -Dvulkrow.profile's api4 tail and
     * {@code /vulkrowlod profile} show the graph lane like the old path: owner {@value LodProfile#OWNER} with the old coarse names
     * (cull / draw / composite, cut as the old brackets cut them: {@link LodProfile#laneBucket}) plus lane-only ones (stream,
     * shadow, lane = all steps), and every step under {@value LodRenderer#OWNER} by its pass name (the old path's fine
     * scopes live there too). Nothing without a GPU core or before the first results; no allocation per frame.
     */
    private void publishTimings() {
        dev.elemore.vulkrow.gpu.GpuCore core = dev.elemore.vulkrow.gpu.GpuCore.orNull();
        if (core == null || exec == null || stepScope.length == 0) return;
        if (laneKey == null) { // keys once per plan (building one allocates)
            for (int i = 0; i < coarseKeys.length; i++) coarseKeys[i] = core.profileKey(LodProfile.OWNER, LodProfile.PASSES[i]);
            for (int i = 0; i < stepKeys.length; i++) stepKeys[i] = core.profileKey(LodRenderer.OWNER, stepNames[i]);
            laneKey = core.profileKey(LodProfile.OWNER, LodProfile.LANE);
        }
        dev.elemore.vulkrow.frame.vk.TimestampService ts = exec.timestamps();
        java.util.Arrays.fill(coarseNs, 0);
        long all = 0;
        for (int i = 0; i < stepScope.length; i++) {
            long ns = ts.gpuNanos(stepScope[i]);
            if (ns <= 0) continue;
            coarseNs[stepCoarse[i]] += ns;
            all += ns;
            core.profileRecord(stepKeys[i], ns / 1e6);
        }
        if (all <= 0) return; // no results yet (the first ring frames) or no timestamps on this device
        for (int i = 0; i < coarseNs.length; i++) if (coarseNs[i] > 0) core.profileRecord(coarseKeys[i], coarseNs[i] / 1e6);
        core.profileRecord(laneKey, all / 1e6);
        statTimed++;
    }

    /** the count read-back of the slot that came round (a frame or two late) into the debug line */
    private void publishCounts() {
        LodLaneVk k = vk;
        if (k != null && k.gpuCountA >= 0) LodProfile.gpuCounts(k.gpuCountA, k.gpuCountB);
    }

    private String[] stepNames = new String[0];

    /** at a plan build: the step -> scope / coarse pass map of the new executor (its scopes are registered by build) */
    private void mapTimings(CompiledGraph cg, GraphExecutor e) {
        int n = cg.steps.size();
        stepScope = new int[n];
        stepCoarse = new int[n];
        stepNames = new String[n];
        stepKeys = new String[n];
        coarseKeys = new String[LodProfile.PASSES.length];
        coarseNs = new long[LodProfile.PASSES.length];
        laneKey = null;
        java.util.List<String> passes = java.util.Arrays.asList(LodProfile.PASSES);
        for (int i = 0; i < n; i++) {
            String name = cg.steps.get(i).pass.name;
            stepNames[i] = name;
            stepScope[i] = e.timestamps().scope(name);
            stepCoarse[i] = passes.indexOf(LodProfile.laneBucket(name));
        }
    }

    /** far figures the last prepared frame draws (0 in PACK: built for the name tags, not drawn) */
    int figuresDrawn() {
        return vk == null ? 0 : vk.figuresDrawn;
    }

    /** descriptor sets written by the lane so far (0 per steady frame: cost model) */
    long setWrites() {
        return vk == null ? 0 : vk.statSetWrites;
    }

    /** the view/sampler/layout triples the next {@link #record} binds (TEX order: atlas, lightmap, tempest ground, tempest data) */
    long[] texNow() {
        return texNow;
    }

    /** PACK mode: this frame's lists for the pack's dh_* programs (A then B opaque lists, B's water list) */
    PackLod packLists() {
        if (packLists != null) return packLists;
        PackLod a = LodLanePack.lists(exec, lane, src, false), b = LodLanePack.lists(exec, lane, src, true);
        List<PackLod.DrawList> opaque = new ArrayList<>(a.opaque());
        opaque.addAll(b.opaque());
        List<PackLod.DrawList> o = List.copyOf(opaque);
        return packLists = new PackLod() {
            @Override public Map<Integer, Long> buffers() { return b.buffers(); }
            @Override public long indexBuffer() { return b.indexBuffer(); }
            @Override public List<DrawList> opaque() { return o; }
            @Override public List<DrawList> water() { return b.water(); }
        };
    }

    private void build(LodLaneSource s, LodDepthContract c, int width, int height, int colorFormat, int depthFormat) {
        RenderGraph g = new RenderGraph();
        // the world images as VulkanMod's world pass leaves them at AFTER_OPAQUE_TERRAIN (attachments) and wants them back
        Resource rc = g.importImage("world.color", colorFormat, width, height, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT, true);
        long depthStages = VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT;
        Resource rd = g.importImage("world.depth", depthFormat, width, height, depthStages, VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, depthStages,
                VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT, true);
        g.convention(rd, c.worldConvention()); // the world depth's convention is declared, never assumed
        LodLaneGraph.Sizes sizes = new LodLaneGraph.Sizes(s.bytes(LodLaneSource.SECTIONS), s.bytes(LodLaneSource.SCRATCH_OPAQUE),
                LodLaneVk.LIST_HEADER + (long) LodLaneVk.REGIONS * s.region() * LodLaneVk.CMD_BYTES, s.bytes(LodLaneSource.TRANS),
                s.bytes(LodLaneSource.KEYS), s.bytes(LodLaneSource.SORTED), s.bytes(LodLaneSource.PAGES), s.bytes(LodLaneSource.QUADS),
                s.bytes(LodLaneSource.RING), s.bytes(LodLaneSource.MESH_SCRATCH), s.bytes(LodLaneSource.COUNTS), s.bytes(LodLaneSource.LOADED),
                s.bytes(LodLaneSource.FADE));
        LodLaneGraph l = LodLaneGraph.begin(g, c, rc, rd, sizes, width, height, -1).stream().phaseA();
        if (!c.draws()) l.pyramid(); // PACK: the pyramid from the pack's depth as it stands (the old path's order)
        // A's counts before phase B (A's lists may alias B's: B's compaction must come after this read)
        Pass countsA = g.transfer("lod.countsA").use(l.earlyA, Access.BUFFER_COPY_SRC).use(l.discardA, Access.BUFFER_COPY_SRC).sideEffect();
        l.phaseB();
        if (!c.draws()) // PACK: the pack draws the lists later this frame: keep A and B apart (no aliasing) and visible to its indirect reads
            g.compute("lod.packHandoff").use(l.earlyA, Access.BUFFER_INDIRECT).use(l.discardA, Access.BUFFER_INDIRECT)
                    .use(l.earlyB, Access.BUFFER_INDIRECT).use(l.discardB, Access.BUFFER_INDIRECT).use(l.sorted, Access.BUFFER_INDIRECT).sideEffect();
        // the GPU-side list counts (4 words) into a host block, read when the slot comes round (LodProfile.gpuCounts)
        Pass countsB = g.transfer("lod.countsB").use(l.earlyB, Access.BUFFER_COPY_SRC).use(l.discardB, Access.BUFFER_COPY_SRC).sideEffect();
        CompiledGraph cg = g.compile(width, height); // no async queue in the game yet: the stream passes run in place first
        List<String> ver = GraphVerifier.verify(cg);
        if (!ver.isEmpty()) log.accept("Distant Terrain lane plan verifier: " + ver);
        closePlan();
        GraphExecutor e = new GraphExecutor(nav, ring, null);
        e.build(cg);
        mapTimings(cg, e);
        bindData(e, l, s);
        l.crossShadowFormat = shadowWanted && c.draws() ? VK_FORMAT_D32_SFLOAT : 0;
        LodLaneVk k = new LodLaneVk(device, l, colorFormat, ring, s.region(), s.jobsMax(), s.releasesMax(), s.pairsMax(), s.coveragePairsMax());
        k.deferFree = deferFree;
        k.enableCounts();
        countsA.body(ctx -> k.copyCounts((GraphExecutor.PassContext) ctx, l.earlyA, l.discardA, 0));
        countsB.body(ctx -> k.copyCounts((GraphExecutor.PassContext) ctx, l.earlyB, l.discardB, 8));
        exec = e;
        lane = l;
        vk = k;
        this.sizes = sizes;
        shadowLayout = l.crossShadowFormat != 0 ? List.of("lod.shadow.cross", sizes) : null;
        shadowEpoch++;
        color = c.draws() ? rc : null;
        depth = rd;
        java.util.Arrays.fill(texBound, -1L); // the new sets need the textures
        statBuilds++;
        log.accept("Distant Terrain lane " + c.mode() + (c.worldReversed() ? " (reversed world depth)" : "") + " " + width + "x" + height + ": " + cg.describe().lines().findFirst().orElse(""));
    }

    static void bindData(GraphExecutor e, LodLaneGraph l, LodLaneSource s) {
        e.bindBuffer(l.sections, s.buffer(LodLaneSource.SECTIONS));
        e.bindBuffer(l.scratchOpaque, s.buffer(LodLaneSource.SCRATCH_OPAQUE));
        e.bindBuffer(l.scratchDiscard, s.buffer(LodLaneSource.SCRATCH_DISCARD));
        e.bindBuffer(l.trans, s.buffer(LodLaneSource.TRANS));
        e.bindBuffer(l.keys, s.buffer(LodLaneSource.KEYS));
        e.bindBuffer(l.sorted, s.buffer(LodLaneSource.SORTED));
        e.bindBuffer(l.pages, s.buffer(LodLaneSource.PAGES));
        e.bindBuffer(l.quads, s.buffer(LodLaneSource.QUADS));
        e.bindBuffer(l.ring, s.buffer(LodLaneSource.RING));
        e.bindBuffer(l.meshScratch, s.buffer(LodLaneSource.MESH_SCRATCH));
        e.bindBuffer(l.counts, s.buffer(LodLaneSource.COUNTS));
        e.bindBuffer(l.loaded, s.buffer(LodLaneSource.LOADED));
        e.bindBuffer(l.fade, s.buffer(LodLaneSource.FADE));
    }

    private void closePlan() {
        GraphExecutor e = exec;
        LodLaneVk k = vk;
        exec = null;
        vk = null;
        lane = null;
        if (k != null) deferFree.accept(k::close);
        if (e != null) deferFree.accept(e::close);
    }

    @Override
    public void close() {
        dev.elemore.vulkrow.frame.ShadowCasters.unregister(hook);
        shadowLayout = null;
        closePlan();
        pre.free();
        preDep.free();
        post.free();
        postDep.free();
    }
}
