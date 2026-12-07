package dev.elemore.vulkrow.cull;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * the section cull of ONE view declared on a frame graph. Three passes, every hazard a declared
 * access (no barrier in {@link SectionCull}):
 * <pre>
 *   cull.p1@tag   COMPUTE  records, cmdIn, params: read; hiz: sampled (GENERAL, the PREVIOUS frame's pyramid); out1: write;
 *                          vis, stats: read-write
 *   (caller)      RASTER   pass-1 draws: out1 BUFFER_INDIRECT, records BUFFER_READ_VERTEX, depth DEPTH_WRITE / DEPTH_LOAD
 *   cull.hiz@tag  COMPUTE  depth: SAMPLED_DEPTH_COMPUTE; hiz: STORAGE_RW_COMPUTE (GENERAL; HiZPyramid orders its levels)
 *   cull.p2@tag   COMPUTE  records, cmdIn, params: read; hiz: sampled (THIS frame's); vis, stats: read-write; out2: write
 *   (caller)      RASTER   pass-2 draws: out2 BUFFER_INDIRECT, depth DEPTH_LOAD
 * </pre>
 * Order of declaration is the caller's: {@link #declarePass1} before its pass-1 draw pass, {@link #declareRetest} after it
 * (the graph sorts nothing it is not told; the accesses make it correct). The pyramid is an import with a mip chain and no
 * graph-owned state (GENERAL from {@link SectionCull#beginFrame} on); it starts every frame after a COMPUTE write (last
 * frame's build) so pass 1's read and this frame's build are both ordered after it.
 * <p>
 * Interface for the later slices: a SHADOW view declares only {@code cull.p1} (frustum, no pyramid: {@code techniques =
 * T_FRUSTUM}) before its cascade's draw pass; a PACK view is a MAIN view whose depth resource is the pack's depth and whose
 * {@link CullView} carries the margins. The in-game MAIN view (slice 2) declares these passes in MainGraph's world segment
 * around the terrain draws of the immediate scope, with the scene depth import as {@code depth}.
 */
public final class CullGraph implements dev.elemore.vulkrow.frame.MainGraph.CullDecl {
    public final SectionCull cull;
    public final int view;
    public final String tag;
    public final Resource records, cmdIn, out1, out2, vis, stats, params, hiz;
    private final Resource depth;
    public Pass pass1, build, pass2;
    /** the host-side reader of {@link #hiz} (MainGraph.HiZSource) */
    public final HiZReader reader;

    private CullGraph(RenderGraph g, SectionCull cull, int view, String tag, Resource depth, long recordBytes, long cmdBytes, int pyrW, int pyrH, int pyrLevels) {
        this.cull = cull;
        this.view = view;
        this.tag = tag;
        this.depth = depth;
        this.reader = new HiZReader(cull, view);
        long hostW = VK_PIPELINE_STAGE_2_HOST_BIT, hostWA = VK_ACCESS_2_HOST_WRITE_BIT;
        this.records = g.importBuffer("cull.records@" + tag, recordBytes, hostW, hostWA, 0, 0, false);
        this.cmdIn = g.importBuffer("cull.cmdin@" + tag, cmdBytes, hostW, hostWA, 0, 0, false);
        this.params = g.importBuffer("cull.params@" + tag, cull.paramsBytes(), hostW, hostWA, 0, 0, false);
        this.out1 = g.importBuffer("cull.out1@" + tag, cull.out1Bytes(), 0, 0, 0, 0, true);
        this.out2 = g.importBuffer("cull.out2@" + tag, cull.out1Bytes(), 0, 0, 0, 0, true);
        this.vis = g.importBuffer("cull.vis@" + tag, cull.visBytes(), 0, 0, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT, true);
        this.stats = g.importBuffer("cull.stats@" + tag, cull.statsBytes(), hostW, hostWA, VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT, true);
        long cs = VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, rw = VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT | VK_ACCESS_2_SHADER_SAMPLED_READ_BIT;
        this.hiz = g.importImage("cull.hiz@" + tag, net.vulkanmod.render.chunk.cull.HiZPyramid.FORMAT, pyrW, pyrH, pyrLevels, cs, rw,
                VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, cs, rw, true);
    }

    /**
     * Declares the view's resources (imports) on {@code g}; then call {@link #declarePass1}, the caller's pass-1 draws,
     * {@link #declareRetest}, the caller's pass-2 draws. {@code depthW} x {@code depthH}: the depth's size at this plan's
     * extent (the pyramid import's size is HiZPyramid.layout of it; a resize is a new plan, as for every sized resource).
     */
    public static CullGraph of(RenderGraph g, SectionCull cull, int view, String tag, Resource depth, int depthW, int depthH, long recordBytes, long cmdBytes) {
        int[] l = net.vulkanmod.render.chunk.cull.HiZPyramid.layout(depthW, depthH);
        return new CullGraph(g, cull, view, tag, depth, recordBytes, cmdBytes, l[0], l[1], l[2]);
    }

    public Pass declarePass1(RenderGraph g) {
        this.pass1 = g.compute("cull.p1@" + this.tag)
                .use(this.records, Access.BUFFER_READ_COMPUTE).use(this.cmdIn, Access.BUFFER_READ_COMPUTE).use(this.params, Access.BUFFER_UNIFORM)
                .use(this.hiz, Access.SAMPLED_GENERAL_COMPUTE).use(this.out1, Access.BUFFER_WRITE_COMPUTE)
                .use(this.vis, Access.BUFFER_RW_COMPUTE).use(this.stats, Access.BUFFER_RW_COMPUTE)
                .skippable(dev.elemore.vulkrow.frame.MainGraph.CULL_GROUP)
                .body(c -> {
                    // slice 2: the count lives in SectionCull (a cached plan's bodies outlive this object); 0 = not culling this frame
                    if (this.cull.frameCount(this.view) == 0) return;
                    GraphExecutor.PassContext pc = (GraphExecutor.PassContext) c;
                    this.cull.recordPass1(pc.cb, pc.frameSlot, this.view, this.cull.frameSegments(this.view)); // slice 3: a workgroup per segment
                });
        return this.pass1;
    }

    /** MainGraph.CullDecl (slice 2): {@link #declarePass1}; the BEFORE_TERRAIN segment reads {@link #out1} indirectly */
    @Override
    public Resource pass1(RenderGraph g) {
        declarePass1(g);
        return this.out1;
    }

    /** MainGraph.CullDecl (slice 2): {@link #declareRetest}; the AFTER_OPAQUE_LAYERS segment reads {@link #out2} indirectly */
    @Override
    public Resource retest(RenderGraph g) {
        declareRetest(g);
        return this.out2;
    }

    /** MainGraph.CullDecl: the pyramid import ({@link #hiz}) */
    @Override
    public Resource pyramid() {
        return this.hiz;
    }

    /** MainGraph.CullDecl: {@link #reader} */
    @Override
    public HiZReader hizSource() {
        return this.reader;
    }

    /** the Hi-Z build and the retest; declare after the pass-1 draw pass */
    public Pass declareRetest(RenderGraph g) {
        int grp = dev.elemore.vulkrow.frame.MainGraph.CULL_RETEST_GROUP;
        this.build = g.compute("cull.hiz@" + this.tag).use(this.depth, Access.SAMPLED_DEPTH_COMPUTE).use(this.hiz, Access.STORAGE_RW_COMPUTE)
                .skippable(grp)
                .body(c -> {
                    if (this.cull.frameCount(this.view) == 0) return; // not culling this frame: the pyramid keeps its last build
                    GraphExecutor.PassContext pc = (GraphExecutor.PassContext) c;
                    GraphExecutor.Img d = pc.image(this.depth);
                    // slice 2: a depth-only view (a game depth import may carry stencil; sampling needs the depth aspect alone)
                    long dv = this.cull.hiz(this.view).depthView(d, d.image, d.format);
                    this.cull.recordBuild(pc.cb, pc.frameSlot, this.view, this.cull.frameSerial(this.view), dv, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL, d.width, d.height);
                });
        this.pass2 = g.compute("cull.p2@" + this.tag)
                .use(this.records, Access.BUFFER_READ_COMPUTE).use(this.cmdIn, Access.BUFFER_READ_COMPUTE).use(this.params, Access.BUFFER_UNIFORM)
                .use(this.hiz, Access.SAMPLED_GENERAL_COMPUTE).use(this.vis, Access.BUFFER_RW_COMPUTE).use(this.stats, Access.BUFFER_RW_COMPUTE)
                .use(this.out2, Access.BUFFER_WRITE_COMPUTE)
                .skippable(grp)
                .body(c -> {
                    if (this.cull.frameCount(this.view) == 0) return;
                    GraphExecutor.PassContext pc = (GraphExecutor.PassContext) c;
                    this.cull.recordPass2(pc.cb, pc.frameSlot, this.view, this.cull.frameSegments(this.view));
                });
        return this.pass2;
    }

    /**
     * This frame's handles on the executor (after {@code ex.build}, after {@link SectionCull#beginFrame}, before
     * {@code ex.begin}). {@code serial}: a number that grows every frame (the pyramid's per-slot descriptor rule).
     */
    public void bind(GraphExecutor ex, long recordsBuf, long cmdInBuf, int count, int segments, long serial) {
        this.cull.setFrame(this.view, count, segments, serial);
        bindHandles(ex, this.cull, this.view, this.records, this.cmdIn, this.params, this.out1, this.out2, this.vis, this.stats, this.hiz, recordsBuf, cmdInBuf);
    }

    private static final String[] NAMES = {"cull.records@", "cull.cmdin@", "cull.params@", "cull.out1@", "cull.out2@", "cull.vis@", "cull.stats@", "cull.hiz@"};

    /**
     * the view's imports in a COMPILED plan, found by name (a cached plan was declared by another CullGraph
     * object), in {@link #bindPlan}'s order; null when the plan has no cull passes of {@code tag}. Cache it per plan.
     */
    public static Resource[] find(dev.elemore.vulkrow.frame.CompiledGraph plan, String tag) {
        Resource[] r = new Resource[NAMES.length];
        for (Resource x : plan.resources)
            for (int i = 0; i < NAMES.length; i++)
                if (r[i] == null && x.name.length() == NAMES[i].length() + tag.length() && x.name.startsWith(NAMES[i]) && x.name.endsWith(tag)) r[i] = x;
        for (Resource x : r) if (x == null) return null;
        return r;
    }

    /** binds the imports {@link #find} returned on {@code ex}: before {@code ex.begin}, after {@link SectionCull#prepare} */
    public static void bindPlan(GraphExecutor ex, Resource[] r, SectionCull cull, int view, long recordsBuf, long cmdInBuf) {
        bindHandles(ex, cull, view, r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7], recordsBuf, cmdInBuf);
    }

    private static void bindHandles(GraphExecutor ex, SectionCull cull, int view, Resource records, Resource cmdIn, Resource params, Resource out1, Resource out2,
                                    Resource vis, Resource stats, Resource hiz, long recordsBuf, long cmdInBuf) {
        ex.bindBuffer(records, recordsBuf);
        ex.bindBuffer(cmdIn, cmdInBuf);
        ex.bindBuffer(params, cull.paramsBuffer());
        ex.bindBuffer(out1, cull.out1Buffer());
        ex.bindBuffer(out2, cull.out2Buffer());
        ex.bindBuffer(vis, cull.visBuffer());
        ex.bindBuffer(stats, cull.statsBuffer());
        net.vulkanmod.render.chunk.cull.HiZPyramid p = cull.hiz(view);
        ex.bindImport(hiz, p.image(), p.fullView(), p.width0(), p.height0());
    }
}
