package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.shaderpack.graph.PassGraph;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;

/**
 * executor switch ({@code -Dvulkrow.rw.packexec=graph}, default legacy): one SEGMENT of the pack frame (the passes
 * of one runStages range: in the replay the whole frame, in game each range the world pass asks for between its own
 * draws) as ONE plan recorded by the frame graph executor ({@code dev.elemore.vulkrow.frame}).
 * <p>
 * NATIVE steps (fullscreen and compute passes of the composite-style stages and shadowcomp, in their steady state): a RASTER
 * pass whose scope the graph opens over the draw buffers (COLOR_LOAD_GENERAL), or a COMPUTE pass; sampled pack images
 * SAMPLED_*_GENERAL, image units STORAGE_RW_*, SSBOs BUFFER_RW_*; per mip chain a TRANSFER pass (MIPS_GENERAL); a draw the
 * graph cannot scope (no / mixed-extent attachments, an attachment it also samples) opens its own scope in a COMPUTE step
 * with ANY_RW attachments. Each native pass is framed by t0 (its preamble + GPU time start) and, when scoped, t1 (time end),
 * so its GPU time covers its barriers, mips and scope. SyncPlan keeps its bookkeeping for native sites but records none of
 * their barriers ({@link SyncPlan#graphOrders}).
 * <p>
 * OPAQUE steps (geometry, captures, flips, skipped passes): a COMPUTE step with no scope whose body is the legacy recording
 * (its own SyncPlan barriers, ordered after every earlier site), declared as ANY_RW of every image / buffer the native steps
 * use, so every later native step waits for it.
 * <p>
 * Boundaries: every pack image is an import that starts after "any earlier write" (ALL_COMMANDS / MEMORY_WRITE) and ends
 * without a final barrier (the next SyncPlan site barriers against the declared accesses). Images the pack does not own
 * (atlas, the renderer's targets) are neither declared nor tracked, exactly as in the legacy schedule. Built once from the
 * steady-state PassCache objects; rebuilt when one of them is replaced (resize, reload) or a member changes kind.
 */
final class PackChainGraph {
    /** the plan passes of the chain (fullscreen, with a pipeline), in order */
    final List<PassGraph.Pass> passes;
    /** the PassCache objects the graph was built from (identity check per frame) */
    final Object[] caches;
    final String why;
    GraphExecutor exec;
    private final List<Resource> imports = new ArrayList<>();
    private final List<long[]> importHandles = new ArrayList<>();
    /** statistics: frames recorded through the graph */
    long frames;

    private PackChainGraph(List<PassGraph.Pass> passes, Object[] caches, String why) {
        this.passes = passes;
        this.caches = caches;
        this.why = why;
    }

    /** the frame executor's side of a segment step */
    interface Recorder {
        /** a native pass's preamble (stage-change hooks, outside every scope) and the start of its GPU time */
        void pre(PassGraph.Pass p, int index);

        void mip(PassGraph.Pass p, int k);

        /** {@code inScope}: the graph opened the pass's scope (else the draw opens its own: an OPAQUE raster pass) */
        void draw(PassGraph.Pass p, boolean inScope);

        void dispatch(PassGraph.Pass p);

        void timeEnd(PassGraph.Pass p);

        /** a pass the graph does not model (geometry, capture, flip, skipped): its legacy recording, own barriers included */
        void opaque(PassGraph.Pass p, int index);
    }

    /**
     * one pass of the segment: a native draw (fullscreen) or dispatch (compute) in its steady state with the mips it builds
     * first, or an opaque pass (draw and dispatch null)
     */
    record Member(PassGraph.Pass pass, int index, GpuBackend.Draw draw, GpuBackend.Dispatch dispatch, int[] mips) {
        boolean opaque() {
            return draw == null && dispatch == null;
        }

        /** a gap of the frame plan (the world pass's own draws between two runStages ranges) */
        boolean gap() {
            return pass == null;
        }

        static Member gap(int n) {
            return new Member(null, n, null, null, null);
        }
    }

    static PackChainGraph ineligible(List<PassGraph.Pass> passes, Object[] caches, String why) {
        return new PackChainGraph(passes, caches, why);
    }

    /** builds the segment's graph, or an ineligible segment naming why */
    static PackChainGraph build(VkPackBackend vk, List<Member> members, Object[] caches, Recorder rec) {
        RenderGraph g = new RenderGraph().aliasing(false);
        List<PassGraph.Pass> passes = new ArrayList<>();
        for (Member m : members) if (!m.gap()) passes.add(m.pass);
        PackChainGraph c = new PackChainGraph(passes, caches, null);
        Map<Integer, Resource> res = new LinkedHashMap<>();
        java.util.function.IntFunction<Resource> imp = h -> res.computeIfAbsent(h, k -> {
            long[] gi = vk.graphImage(k);
            if (gi == null) return null;
            GpuBackend.ImageDesc d = vk.desc(k);
            Resource r = g.importImage("pack" + k, (int) gi[3], d.width(), d.height(), (int) gi[2], VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                    VK_ACCESS_2_MEMORY_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, 0, 0, true);
            c.imports.add(r);
            c.importHandles.add(new long[]{gi[0], gi[1], d.width(), d.height()});
            return r;
        });
        Map<Integer, Resource> bres = new LinkedHashMap<>();
        java.util.function.IntFunction<Resource> impBuf = h -> bres.computeIfAbsent(h, k -> {
            long[] gb = vk.graphBuffer(k);
            Resource r = g.importBuffer("packbuf" + k, gb[1], VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, 0, 0, true);
            c.bufImports.add(r);
            c.bufHandles.add(gb[0]);
            return r;
        });
        // every image / buffer a native step uses is imported first: an opaque step declares all of them
        for (Member mb : members) {
            if (mb.opaque()) continue;
            boolean compute = mb.dispatch != null;
            for (GpuBackend.Bind b : (compute ? mb.dispatch.set0() : mb.draw.set0()).values())
                if (b.image() >= 0) imp.apply(b.image());
            Map<Integer, GpuBackend.Bind> s1 = compute ? mb.dispatch.set1() : mb.draw.set1();
            if (s1 != null)
                for (GpuBackend.Bind b : s1.values())
                    if (b.buffer() >= 0) impBuf.apply(b.buffer());
            if (!compute) for (int a : mb.draw.colour()) imp.apply(a);
            for (int m : mb.mips) imp.apply(m);
        }
        List<Resource> allImages = new ArrayList<>(), allBuffers = new ArrayList<>(bres.values());
        for (Resource r : res.values()) if (r != null) allImages.add(r);
        for (Member mb : members) {
            PassGraph.Pass p = mb.pass;
            final int idx = mb.index;
            if (mb.gap()) {
                // frame plan: a span segment (no scope, no body): GraphExecutor.advance stops here and the world pass
                // draws (legacy recording, own SyncPlan barriers); declared like an opaque step so every later native step waits
                Pass sp = g.immediate("gap" + idx).span().sideEffect();
                for (Resource r : allImages) sp.use(r, Access.ANY_RW_GENERAL);
                for (Resource r : allBuffers) sp.use(r, Access.BUFFER_ANY_RW);
                c.gaps++;
                continue;
            }
            if (mb.opaque()) {
                // its own SyncPlan sites order it after everything before it; every later native step waits for it
                Pass op = g.compute("o" + idx + ":" + p.id).sideEffect().body(ctx -> rec.opaque(p, idx));
                for (Resource r : allImages) op.use(r, Access.ANY_RW_GENERAL);
                for (Resource r : allBuffers) op.use(r, Access.BUFFER_ANY_RW);
                c.bodies++;
                continue;
            }
            boolean compute = mb.dispatch != null;
            Map<Integer, GpuBackend.Bind> set0 = compute ? mb.dispatch.set0() : mb.draw.set0(), set1 = compute ? mb.dispatch.set1() : mb.draw.set1();
            int[] colour = compute ? new int[0] : mb.draw.colour();
            // the graph opens the scope over the draw buffers when they are pack images of one extent that the pass does not
            // also sample or store; else the pass is OPAQUE-RASTER: its draw opens its own scope, the attachments are ANY_RW
            boolean scoped = !compute && colour.length > 0;
            java.util.Set<Integer> drawn = new java.util.LinkedHashSet<>();
            for (int a : colour) {
                if (vk.desc(a).width() != vk.desc(colour[0]).width() || vk.desc(a).height() != vk.desc(colour[0]).height()) scoped = false;
                if (vk.graphImage(a) == null || !drawn.add(a)) scoped = false;
            }
            Map<Integer, Access> img = new LinkedHashMap<>();
            for (GpuBackend.Bind b : set0.values()) {
                if (b.image() < 0 || vk.graphImage(b.image()) == null) continue; // not owned: untracked, as in the legacy schedule
                boolean storage = "STORAGE".equals(b.sampler());
                Access a = storage ? (compute ? Access.STORAGE_RW_COMPUTE : Access.STORAGE_RW_FRAGMENT)
                        : (compute ? Access.SAMPLED_COMPUTE_GENERAL : Access.SAMPLED_FRAGMENT_GENERAL);
                Access had = img.get(b.image());
                if (had != null && had != a) a = Access.ANY_RW_GENERAL; // sampled and stored by one pass: one conservative use
                img.put(b.image(), a);
            }
            for (int a : drawn) if (img.containsKey(a)) scoped = false; // samples / stores its own attachment (feedback loop)
            int[] m = mb.mips;
            // the pass's GPU time starts in a step of its own: before the barriers of its first graph step (mips or draw)
            g.transfer("t0:" + p.id).sideEffect().body(ctx -> rec.pre(p, idx));
            for (int k = 0; k < m.length; k++) {
                Resource r = imp.apply(m[k]);
                if (r == null) return ineligible(passes, caches, p.id + ": mips of a non-pack image " + m[k]);
                final int kk = k;
                g.transfer("mips" + k + ":" + p.id).use(r, Access.MIPS_GENERAL).sideEffect().body(ctx -> rec.mip(p, kk));
            }
            Pass gp = scoped ? g.raster(p.id) : g.compute(p.id);
            if (scoped) {
                for (int a : colour) gp.use(imp.apply(a), Access.COLOR_LOAD_GENERAL);
            } else {
                for (int a : drawn) {
                    Resource r = imp.apply(a);
                    if (r != null && !img.containsKey(a)) gp.use(r, Access.ANY_RW_GENERAL); // not owned: untracked (legacy)
                }
                for (int a : drawn) if (img.containsKey(a)) img.put(a, Access.ANY_RW_GENERAL);
            }
            for (Map.Entry<Integer, Access> e : img.entrySet()) gp.use(imp.apply(e.getKey()), e.getValue());
            if (set1 != null)
                for (GpuBackend.Bind b : set1.values())
                    if (b.buffer() >= 0) // external (LOD) buffers: their owner orders them, as in the legacy schedule
                        gp.use(impBuf.apply(b.buffer()), scoped ? Access.BUFFER_RW_FRAGMENT : compute ? Access.BUFFER_RW_COMPUTE : Access.BUFFER_ANY_RW);
            if (scoped) c.scoped++;
            else if (!compute) c.opaque++;
            else c.computes++;
            if (scoped) {
                gp.sideEffect().body(ctx -> rec.draw(p, true));
                g.transfer("t1:" + p.id).sideEffect().body(ctx -> rec.timeEnd(p)); // after the scope the graph closes
            } else {
                gp.sideEffect().body(ctx -> {
                    if (compute) rec.dispatch(p);
                    else rec.draw(p, false);
                    rec.timeEnd(p);
                });
            }
        }
        CompiledGraph cg = g.compile(1, 1);
        c.exec = new GraphExecutor(vk.navDevice(), 1, delta -> {}, new dev.elemore.vulkrow.frame.vk.TimestampService(vk.navDevice(), 1, false));
        try {
            c.exec.build(cg);
        } catch (RuntimeException e) {
            c.exec.close(); // never leak a half-built executor (the caller marks the chain ineligible)
            c.exec = null;
            throw e;
        }
        c.vk = vk;
        vk.graphChains.add(c);
        return c;
    }

    /** passes the graph opened the scope for / opaque raster passes (own scope) / compute passes / legacy bodies, for the report */
    int scoped, opaque, computes, bodies;
    /**
     * frame plan: the runStages ranges it covers, {lo, hi, hold 0/1} per range in call order (a gap
     * between two ranges), and its key (the caster split's pass window end, -1 = no split); null for a single-range segment
     */
    int[] ranges;
    int key, gaps;
    /** the command buffer the frame plan began recording into (every range of the frame must record into the same one) */
    Object beganOn;
    /** the runStages range this segment covers (pass indices [lo, hi)) and its holdDepthCaptures flag */
    int lo, hi;
    boolean hold;
    /** a member planned as native was skipped by its preamble this frame: rebuild before the next record */
    boolean stale;
    private final List<Resource> bufImports = new ArrayList<>();
    private final List<Long> bufHandles = new ArrayList<>();

    /** records the chain into the pack's command buffer (allocation free: the plan and every struct are built) */
    void record(VkPackBackend vk) {
        for (int i = 0; i < imports.size(); i++) {
            long[] h = importHandles.get(i);
            exec.bindImport(imports.get(i), h[0], h[1], (int) h[2], (int) h[3]);
        }
        for (int i = 0; i < bufImports.size(); i++)
            exec.bindBuffer(bufImports.get(i), bufHandles.get(i));
        exec.record(vk.commandBuffer(), 0);
        frames++;
    }

    /** frame plan: binds the imports and starts the frame (records the prologue, no step) */
    void begin(VkPackBackend vk) {
        for (int i = 0; i < imports.size(); i++) {
            long[] h = importHandles.get(i);
            exec.bindImport(imports.get(i), h[0], h[1], (int) h[2], (int) h[3]);
        }
        for (int i = 0; i < bufImports.size(); i++)
            exec.bindBuffer(bufImports.get(i), bufHandles.get(i));
        beganOn = vk.commandBuffer();
        exec.begin(vk.commandBuffer(), 0, 0L);
    }

    /** frame plan: records the next range; true when it stopped at a gap, false at the end of the frame's plan */
    boolean advance() {
        boolean gap = exec.advance() != null;
        if (!gap) {
            frames++;
            beganOn = null;
        }
        return gap;
    }

    /** frame plan: drops the rest of this frame's plan (the call sequence left the plan; nothing more is recorded) */
    void abandonFrame() {
        if (exec != null) exec.abandon();
        beganOn = null;
    }

    private VkPackBackend vk;

    void close() {
        if (exec != null) exec.close();
        exec = null;
        if (vk != null) vk.graphChains.remove(this);
        vk = null;
    }
}
