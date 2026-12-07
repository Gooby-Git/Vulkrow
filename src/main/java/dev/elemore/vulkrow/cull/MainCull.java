package dev.elemore.vulkrow.cull;

import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.DepthConvention;
import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.MainFrame;
import net.vulkanmod.render.chunk.buffer.TerrainCommandWriter;
import net.vulkanmod.render.chunk.cull.SectionCullData;
import net.vulkanmod.render.chunk.cull.TerrainCull;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the GPU section cull of the MAIN view in the game frame ({@code -Dvulkrow.rw.cull=graph}), the owner of
 * the {@link MainGraph.Key#cull} passes ({@link MainFrame.CullOwner}). Shared by WorldRenderer and cullSlotsReplay's
 * {@code cull=graph} twin (no Minecraft or VulkanMod device classes here).
 *
 * <p><b>Records.</b> One record per opaque terrain COMMAND of the arena's writers (TerrainCommandWriter final layouts, the three
 * opaque layers one after another): the command's section from its firstInstance (origin + 8-bit offsets), its box from
 * SectionCullData's layer box of the command's grid slot ({@link SectionRecords#fromCullBounds}: absent / overflow = KEEP). The
 * arena still keeps a section's facing buckets as separate commands (and the vertex pages split the draws), so slice 2 uses
 * {@code layers = 1} and a record per command: the commands keep the legacy firstInstance packing and terrain_world.vsh is
 * unchanged. The streams step (P/S/X, one command per section and layer) turns this into one record per section.
 *
 * <p><b>Frame</b> (game order; the graph passes are MainGraph's {@code cull.p1} / {@code cull.hiz} / {@code cull.p2}):
 * <ol>
 *   <li>{@link #layout} at MainFrame.begin (grows the buffers when the last frame did not fit: a new layout = a new plan);</li>
 *   <li>{@link #bind} (plan culls): SectionCull.prepare (statistics, pyramid at the plan's depth size), the imports bound;
 *       this frame does not cull until {@link #arm};</li>
 *   <li>first opaque layer: {@link #fill} (records + commands into this slot's host buffers), {@link #setView}, {@link #arm},
 *       then the caller enters BEFORE_TERRAIN (MainSlots.enterPasses: the executor steps cull.p1) and draws each opaque layer
 *       from {@link #P1};</li>
 *   <li>end of the opaque layers: the caller enters AFTER_OPAQUE_LAYERS (cull.hiz + cull.p2) and draws {@link #P2}, then
 *       {@link #retested}. When the retest cannot run, {@link #KEEP_ALL} draws every command again (opaque: same depth, same
 *       colour; never a missing pixel).</li>
 * </ol>
 * Counters: {@link #statsLine} = SectionCull's legacy-grammar line + {@code cuts N}.
 *
 * <p><b>Slice 3.</b> Segments = the writers' draws (a draw = one vertex page of one layer) cut into runs of at most
 * {@link SectionRecords#SEG} commands; pass 1 / pass 2 compact each segment's kept commands and write its count, and
 * {@link #draw} issues one vkCmdDrawIndexedIndirectCount per segment (maxDrawCount = the segment's commands; a device without
 * drawIndirectCount: SectionCull.fixedCount, a fixed-count draw over the zero-tailed segment). Each record carries its command's
 * facing bucket (the cull word's facing), so the facing technique culls back-facing buckets on the GPU (the writers then
 * write every bucket: {@code allFacings}); screen size judges this frame's MVP against the plan's world depth size.
 *
 * <p><b>Slice 4.</b> The horizon: {@link #setView} with CullView.T_HORIZON builds this frame's {@link HorizonTable} from the
 * SectionCullData {@link #fill} read (the camera of this frame) into the slot's host-visible table (binding 7); the passes test
 * it after screen size (TerrainCull's order). The statistics line then says {@code tech 31 (graph)} as the legacy cull.
 */
public final class MainCull implements MainFrame.CullOwner {
    public static final String TAG = "main";
    /** {@link #draw} sources */
    public static final int P1 = 0, P2 = 1, KEEP_ALL = 2;
    static final int MIN_CAPACITY = 16384;

    private final VkDevice device;
    private final TerrainCull.Deferred deferred;
    public final SectionCull cull;
    public final CullView view = new CullView(CullView.Kind.MAIN, TAG);
    private final int frames;
    private SectionCull.Buf[] rec, cin;
    /** slice 4: per frame slot, the horizon table the passes read (host-visible, zero-filled, HorizonTable.BYTES) */
    private final SectionCull.Buf[] hzBuf;
    public final HorizonTable horizon = new HorizonTable();
    private SectionCullData fillData;
    private boolean horizonFrame;
    /** slice 4: frames with a horizon table built / the last build's host time (ns) */
    public long statHorizon, horizonNanosLast;
    private int bufCap, wantCap;
    private Layout layout;
    private long scratchCmd, scratchWords;
    private int scratchCap;
    private Resource[] res;
    private CompiledGraph resPlan;
    /** the plan's world depth import (bound by MainFrame after {@link #bind}: compare its image with the target pass 1 draws into) */
    private Resource depthRes;
    /** per frame */
    private int slot = -1, count, segments;
    /** slice 3: per opaque layer, the first segment of each writer draw (grown, never shrunk: no per-frame allocation) */
    private final int[][] segStart = new int[SectionCullData.OPAQUE_LAYERS][64];
    public final boolean countDraws;
    private final int[] layerBase = new int[SectionCullData.OPAQUE_LAYERS];
    private boolean armed, hizFrame;
    /** frames culled / retested / retests replaced by keep-all / frames with a camera cut (pass 1 frustum only) / CPU-path frames */
    public long statArmed, statRetested, statKeepAll, cuts, statCpu, statGrow;
    /** frames whose Hi-Z the options asked for but {@link #select} refused (the last reason: {@link #hizOffLast}) */
    public long statHizOff;
    private String hizOffLast = "";
    private int techLast;
    /** MainFrame removed this owner (its declarations or bind threw): the caller must not install it again */
    public volatile boolean ownerFailed;

    @Override
    public void failed(Throwable t) {
        this.ownerFailed = true;
        this.armed = false;
    }

    /** the plan layout: owner identity + capacity (equals-compared by MainFrame) */
    public record Layout(MainCull owner, int capacity) implements MainGraph.CullPasses {
        @Override
        public MainGraph.CullDecl declare(RenderGraph g, Resource depth, int depthW, int depthH) {
            return CullGraph.of(g, owner.cull, 0, TAG, depth, depthW, depthH, SectionRecords.recordBufferBytes(capacity),
                    (long) capacity * SectionRecords.CMD_BYTES);
        }
    }

    /**
     * @param reversed the launch's depth convention (the pyramid's; a frame whose world depth differs culls without Hi-Z)
     * @param minmax   IndirectDrawCaps.hiZPath() == MINMAX
     */
    public MainCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, boolean minmax, boolean reversed, TerrainCull.Deferred deferred) {
        this(device, memProps, frames, minmax, reversed, true, deferred);
    }

    /** @param countDraws vkCmdDrawIndexedIndirectCount usable (drawIndirectCount enabled); false = fixed-count draws over zero tails */
    public MainCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, boolean minmax, boolean reversed, boolean countDraws,
                    TerrainCull.Deferred deferred) {
        this(device, memProps, frames, minmax, reversed, countDraws, MIN_CAPACITY, deferred);
    }

    /** @param capacity the first capacity in commands (tests start small to exercise the growth: fill -1, then a new layout) */
    public MainCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, boolean minmax, boolean reversed, boolean countDraws,
                    int capacity, TerrainCull.Deferred deferred) {
        this.device = device;
        this.deferred = deferred;
        this.frames = frames;
        this.countDraws = countDraws;
        this.cull = new SectionCull(device, memProps, frames, 1, capacity, 1, false, minmax, reversed, deferred);
        this.cull.fixedCount = !countDraws;
        this.view.convention = reversed ? DepthConvention.REVERSED : DepthConvention.STANDARD;
        this.hzBuf = new SectionCull.Buf[frames];
        try {
            for (int f = 0; f < frames; f++) this.hzBuf[f] = this.cull.hostBuffer(HorizonTable.BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
            buffers(capacity);
        } catch (RuntimeException e) {
            for (SectionCull.Buf b : this.hzBuf) if (b != null) this.cull.freeLater(b);
            this.cull.close();
            throw e;
        }
        this.layout = new Layout(this, capacity);
        this.reader = new HiZReader(this.cull, 0);
    }

    private void buffers(int cap) {
        swapBuffers(newBuffers(cap), cap);
    }

    /** {records + segment table, commands} per frame slot for {@code cap} commands; all or none (a failure frees the made ones) */
    private SectionCull.Buf[][] newBuffers(int cap) {
        SectionCull.Buf[] r = new SectionCull.Buf[this.frames], c = new SectionCull.Buf[this.frames];
        try {
            for (int f = 0; f < this.frames; f++) {
            // records + segment table; INDIRECT: KEEP_ALL reads each segment's record count as its draw count (count draws)
                r[f] = this.cull.hostBuffer(SectionRecords.recordBufferBytes(cap), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
                c[f] = this.cull.hostBuffer((long) cap * SectionRecords.CMD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
            }
        } catch (RuntimeException e) {
            for (SectionCull.Buf b : r) if (b != null) this.cull.freeLater(b);
            for (SectionCull.Buf b : c) if (b != null) this.cull.freeLater(b);
            throw e;
        }
        return new SectionCull.Buf[][]{r, c};
    }

    private void swapBuffers(SectionCull.Buf[][] nb, int cap) {
        SectionCull.Buf[] r = nb[0], c = nb[1];
        SectionCull.Buf[] or = this.rec, oc = this.cin;
        this.rec = r;
        this.cin = c;
        this.bufCap = cap;
        if (or != null) {
            for (SectionCull.Buf b : or) this.cull.freeLater(b);
            for (SectionCull.Buf b : oc) this.cull.freeLater(b);
        }
    }

    // ------------------------------------------------------------------------------------------------ MainFrame.CullOwner

    /** frame start: this frame's layout (the buffers grow here when the last frame asked for more: a new plan) */
    @Override
    public MainGraph.CullPasses layout() {
        if (!dev.elemore.vulkrow.frame.Rw.CULL) return null; // the switch flipped off: the next plan has no cull passes
        if (this.wantCap > this.bufCap) {
            int cap = Math.max(this.wantCap + (this.wantCap >> 2), this.bufCap * 2); // >= 1.5 x: SectionCull.grow takes it as is
            // review (slice 3): the shader reads the segment table at record index cull.capacity, so the record buffers and the
            // cull's capacity change together or not at all: new records + commands first, then the cull's outputs, else roll back
            SectionCull.Buf[][] nb = newBuffers(cap);
            try {
                this.cull.grow(cap);
            } catch (RuntimeException e) {
                for (SectionCull.Buf[] a : nb) for (SectionCull.Buf b : a) this.cull.freeLater(b);
                throw e;
            }
            if (this.cull.capacity != cap) throw new IllegalStateException("main cull: grew to " + this.cull.capacity + ", buffers for " + cap);
            swapBuffers(nb, cap);
            this.layout = new Layout(this, cap);
            this.statGrow++;
        }
        return this.layout;
    }

    @Override
    public void bind(GraphExecutor exec, CompiledGraph plan, VkCommandBuffer cb, int frameSlot) {
        this.slot = Math.floorMod(frameSlot, this.frames);
        this.armed = false;
        this.count = 0;
        this.segments = 0;
        this.fillData = null; // review: a table is only built from THIS frame's fill
        if (plan != this.resPlan) {
            this.res = CullGraph.find(plan, TAG);
            this.resPlan = plan;
        }
        if (this.res == null) throw new IllegalStateException("main cull: the plan has no cull passes");
        Resource depth = planDepth(plan);
        if (depth == null) throw new IllegalStateException("main cull: no world depth in the plan");
        this.cull.prepare(cb, this.slot, 0, depth.width, depth.height);
        this.view.depthW = depth.width;
        this.view.depthH = depth.height;
        this.view.depthFormat = depth.format;
        this.depthRes = depth;
        CullGraph.bindPlan(exec, this.res, this.cull, 0, this.rec[this.slot].buffer(), this.cin[this.slot].buffer());
    }

    // ------------------------------------------------------------------------------------------------ the frame

    /**
     * This frame's records and commands from the three opaque writers (finished, cull words on: beginCull), origin section
     * {@code ox, oy, oz} (their firstInstance origin). Returns the record count, or -1 when it does not fit (the next frame's
     * layout grows; this frame draws through the CPU path). Host only; after {@link #bind}.
     */
    public int fill(TerrainCommandWriter[] ws, SectionCullData data, int ox, int oy, int oz) {
        int total = 0;
        for (int l = 0; l < SectionCullData.OPAQUE_LAYERS; l++) total += ws[l].totalCommands();
        if (total > this.bufCap) {
            this.wantCap = Math.max(this.wantCap, total);
            return -1;
        }
        if (total > this.scratchCap) {
            int c = Math.max(total, this.scratchCap * 2);
            this.scratchCmd = this.scratchCmd == 0 ? MemoryUtil.nmemAlloc((long) c * SectionRecords.CMD_BYTES) : MemoryUtil.nmemRealloc(this.scratchCmd, (long) c * SectionRecords.CMD_BYTES);
            this.scratchWords = this.scratchWords == 0 ? MemoryUtil.nmemAlloc((long) c * 4) : MemoryUtil.nmemRealloc(this.scratchWords, (long) c * 4);
            if (this.scratchCmd == 0 || this.scratchWords == 0) throw new OutOfMemoryError("main cull scratch " + c);
            this.scratchCap = c;
        }
        long cmd = this.scratchCmd, words = this.scratchWords, recs = this.rec[this.slot].ptr();
        writeRecords(ws, data, ox, oy, oz, cmd, words, recs, this.layerBase);
        int sg = writeSegments(ws, recs, this.bufCap, this.layerBase, this.segStart);
        if (total > 0) MemoryUtil.memCopy(cmd, this.cin[this.slot].ptr(), (long) total * SectionRecords.CMD_BYTES);
        this.fillData = data;
        this.count = total;
        this.segments = sg;
        return total;
    }

    /**
     * slice 4 (shared with ShadowCull): one record per command of the three opaque writers, layers one after another
     * ({@code layerBase[l]} = layer l's first record): commands into {@code cmd}, cull words into {@code words} (scratch of
     * the total), records into {@code recs} (section from the command's firstInstance + origin, box from {@code data}'s layer box
     * of the command's grid slot, facing from its word). Returns the total.
     */
    static int writeRecords(TerrainCommandWriter[] ws, SectionCullData data, int ox, int oy, int oz, long cmd, long words, long recs, int[] layerBase) {
        int k = 0;
        for (int l = 0; l < SectionCullData.OPAQUE_LAYERS; l++) {
            TerrainCommandWriter w = ws[l];
            layerBase[l] = k;
            int n = w.totalCommands();
            if (n == 0) continue;
            if (!w.cullWords()) throw new IllegalStateException("section cull: layer " + l + " written without cull words");
            w.copyTo(cmd + (long) k * SectionRecords.CMD_BYTES);
            w.copyWordsTo(words + (long) k * 4);
            for (int e = k + n; k < e; k++) {
                int fi = MemoryUtil.memGetInt(cmd + (long) k * SectionRecords.CMD_BYTES + 16); // TerrainCommandWriter.encode
                int word = MemoryUtil.memGetInt(words + (long) k * 4);
                int slotIdx = word & TerrainCommandWriter.WORD_SLOT_MASK;
                SectionRecords.put(recs, k, ox + (byte) fi, oy + (byte) (fi >> 16), oz + (byte) (fi >> 8),
                        SectionRecords.fromCullBounds(data.layerBox(slotIdx, l)), SectionRecords.facingCode(word >>> TerrainCommandWriter.WORD_FACING_SHIFT));
            }
        }
        return k;
    }

    /**
     * slice 3 (shared with ShadowCull since slice 4): the segment table (records [cap, 2 cap) of the record buffer): each writer
     * draw in runs of <= SEG commands, {@code segStart[l][d]} = the first segment of layer l's draw d (grown, never shrunk);
     * counted before anything is written (review: never a host write past the table). Returns the segment count.
     */
    static int writeSegments(TerrainCommandWriter[] ws, long recs, int cap, int[] layerBase, int[][] segStart) {
        int need = 0;
        for (int l = 0; l < SectionCullData.OPAQUE_LAYERS; l++)
            for (int d = 0, dn = ws[l].draws(); d < dn; d++) need += (ws[l].drawCount(d) + SectionRecords.SEG - 1) / SectionRecords.SEG;
        if (need > cap) throw new IllegalStateException("section cull: " + need + " segments > capacity " + cap);
        int sg = 0;
        for (int l = 0; l < SectionCullData.OPAQUE_LAYERS; l++) {
            TerrainCommandWriter w = ws[l];
            int dn = w.draws();
            if (segStart[l].length < dn) segStart[l] = new int[Math.max(dn, segStart[l].length * 2)];
            for (int d = 0; d < dn; d++) {
                segStart[l][d] = sg;
                int first = layerBase[l] + w.drawFirst(d), c = w.drawCount(d);
                for (int o = 0; o < c; o += SectionRecords.SEG) SectionRecords.putSegment(recs, cap, sg++, first + o, Math.min(SectionRecords.SEG, c - o));
            }
        }
        return sg;
    }

    /**
     * This frame's camera on {@link #view}: {@code mvp} (camera-relative), the camera, the world depth convention and the
     * techniques (CullView.T_*; without T_HIZ the caller skips {@link MainGraph#CULL_RETEST_GROUP}). {@code cut}: the
     * caller's camera-cut rule (HiZCut.pass1Cut in game) on (last pyramid's MVP, this MVP, shift): pass 1 frustum only.
     * Slice 4: with T_HORIZON this frame's horizon table is built from the data of {@link #fill} (call fill first).
     */
    public void setView(float[] mvp, double camX, double camY, double camZ, boolean reversedWorld, int techniques, CutRule cut) {
        setView(mvp, camX, camY, camZ, reversedWorld, techniques, 0, 0, cut);
    }

    /**
     * with the viewport pass 1 draws into ({@code vpW} x {@code vpH}, {@link Select}; 0 = the plan's depth size). Hi-Z
     * is granted only where they are equal ({@link #select}); screen size alone may judge another size (the legacy world image
     * set of a render scale outside the plan).
     */
    public void setView(float[] mvp, double camX, double camY, double camZ, boolean reversedWorld, int techniques, int vpW, int vpH, CutRule cut) {
        CullView v = this.view;
        System.arraycopy(mvp, 0, v.mvp, 0, 16);
        v.camera(camX, camY, camZ);
        v.shiftFromPrevious();
        v.target(v.depthW, v.depthH, v.depthFormat);
        if (vpW > 0 && vpH > 0) {
            v.vpW = vpW;
            v.vpH = vpH;
        }
        v.convention = reversedWorld ? DepthConvention.REVERSED : DepthConvention.STANDARD;
        v.techniques = techniques & (CullView.T_FRUSTUM | CullView.T_HIZ | CullView.T_SCREEN | CullView.T_FACING | CullView.T_HORIZON);
        this.horizonFrame = false;
        if ((v.techniques & CullView.T_HORIZON) != 0 && v.marginBlocks <= 0f && this.fillData != null && this.slot >= 0 && this.count > 0) {
            long t0 = System.nanoTime();
            this.horizon.build(this.fillData, v);
            this.horizon.store(this.hzBuf[this.slot].ptr());
            this.horizonNanosLast = System.nanoTime() - t0;
            this.horizonFrame = true;
            this.statHorizon++;
        } else v.techniques &= ~CullView.T_HORIZON; // no table this frame: the line says so (tech without 2)
        boolean hiz = (v.techniques & CullView.T_HIZ) != 0;
        this.hizFrame = hiz;
        if (hiz && v.prevValid && cut.cut(v.prevMvp, v.mvp, v.prevShiftX, v.prevShiftY, v.prevShiftZ)) {
            v.prevValid = false;
            this.cuts++;
        }
    }

    public interface CutRule {
        boolean cut(float[] prevMvp, float[] mvp, double shiftX, double shiftY, double shiftZ);
    }

    /** the result of {@link #select} (reused, no allocation per frame) */
    public static final class Select {
        /** CullView technique bits granted this frame */
        public int techniques;
        /** the viewport pass 1 draws into (screen size, Hi-Z rectangles): the bound target's size */
        public int vpW, vpH;
        /** null: Hi-Z granted or not asked for; else why it is off this frame (one log line per new reason) */
        public String hizOff;
        private String outside;
        private int oW, oH, pW, pH;
        private String pName;

        /** the "depth outside the plan" reason, built only when its sizes change (no string per frame) */
        String outside(int w, int h, String plan, int pw, int ph) {
            if (this.outside == null || w != this.oW || h != this.oH || pw != this.pW || ph != this.pH || !plan.equals(this.pName)) {
                this.oW = w; this.oH = h; this.pW = pw; this.pH = ph; this.pName = plan;
                this.outside = "the world draws into a depth outside the plan (" + w + "x" + h + "; plan " + plan + " " + pw + "x" + ph
                        + ": a render scale on the legacy world image set; -Dvulkrow.rw.scale=graph imports it as world.depth)";
            }
            return this.outside;
        }
    }

    /**
     * the in-game technique selection of a frame's pass 1 (WorldRenderer.drawWorldLayerGraph; cullSlotsReplay's twin
     * runs the same method on its own state, so the twin's techniques are the game's). {@code tech}: TerrainCull bits the options
     * ask for; {@code sceneTarget}: pass 1 draws into the main scene target ({@code fbW} x {@code fbH}, its depth attachment
     * {@code fbDepth} {@code fbDepthW} x {@code fbDepthH}); {@code planDepth} / {@code planImg}: this plan's world depth import
     * ({@link #depthResource}) and the executor's image bound to it (null before a bind); {@code conventionMismatch}: the frame's
     * world depth convention is not the launch's (the pyramid's MIN/MAX).
     */
    public static Select select(Select out, int tech, boolean sceneTarget, int fbW, int fbH, long fbDepth, int fbDepthW, int fbDepthH,
                                Resource planDepth, GraphExecutor.Img planImg, boolean conventionMismatch) {
        // Hi-Z: its pyramid is built (cull.hiz) from the plan's world depth import, so only when pass 1 draws into exactly that image
        // at the bound target's size (the legacy hizFrame rule: the screen mapping addresses the depth's pixels)
        String why = null;
        if ((tech & TerrainCull.T_HIZ) != 0) {
            if (!sceneTarget) why = "pass 1 draws into another framebuffer than the main scene target";
            else if (conventionMismatch) why = "the world depth convention of this frame is not the launch's (the pyramid's)";
            else if (planDepth == null || planImg == null) why = "the plan has no world depth import";
            else if (fbDepth == 0L || fbDepthW != fbW || fbDepthH != fbH) why = "the scene target's depth does not cover the target";
            else if (fbDepth != planImg.image || fbDepthW != planImg.width || fbDepthH != planImg.height)
                why = out.outside(fbDepthW, fbDepthH, planDepth.name, planImg.width, planImg.height);
        }
        boolean hiz = (tech & TerrainCull.T_HIZ) != 0 && why == null;
        // screen size: the main scene target at its own size (its world viewport is the whole target), as the legacy cull
        boolean screen = (tech & TerrainCull.T_SCREEN) != 0 && sceneTarget && fbW > 0 && fbH > 0;
        out.techniques = ((tech & TerrainCull.T_FRUSTUM) != 0 ? CullView.T_FRUSTUM : 0) | (hiz ? CullView.T_HIZ : 0) | (screen ? CullView.T_SCREEN : 0)
                | ((tech & TerrainCull.T_FACING) != 0 ? CullView.T_FACING : 0) | ((tech & TerrainCull.T_HORIZON) != 0 ? CullView.T_HORIZON : 0);
        out.vpW = sceneTarget ? fbW : 0; // 0: setView keeps the plan's depth size (no screen size, no Hi-Z there)
        out.vpH = sceneTarget ? fbH : 0;
        out.hizOff = why;
        return out;
    }

    /** the plan's world depth import: {@code world.depth} (a scaled plan: render size) else {@code scene.depth}; null if none */
    public static Resource planDepth(CompiledGraph plan) {
        Resource depth = null;
        for (Resource r : plan.resources) {
            if (r.name.equals("world.depth")) return r;
            if (r.name.equals("scene.depth")) depth = r;
        }
        return depth;
    }

    /** the frame's parameters: the passes record when the slot is entered; {@code serial} grows every frame */
    public void arm(long serial) {
        this.armed = false;
        if (this.cull.capacity != this.bufCap) // review: the shader reads the segment table at the cull's capacity
            throw new IllegalStateException("main cull: capacity " + this.cull.capacity + " != record buffers " + this.bufCap);
        this.cull.writeFrame(this.slot, 0, this.view, this.rec[this.slot].buffer(), this.cin[this.slot].buffer(),
                this.horizonFrame ? this.hzBuf[this.slot].buffer() : 0L, this.count, this.segments, serial);
        this.armed = this.count > 0;
        this.techLast = this.view.techniques;
        if (this.armed) this.statArmed++;
    }

    /** counts a frame whose Hi-Z {@link #select} refused ({@code why} non-null) */
    public void noteHizOff(String why) {
        if (why == null) return;
        this.statHizOff++;
        this.hizOffLast = why;
    }

    public String hizOffLast() {
        return this.hizOffLast;
    }

    /** the frame armed with Hi-Z: the caller must run the AFTER_OPAQUE_LAYERS retest (or {@link #KEEP_ALL}) */
    public boolean retestPending() {
        return this.armed && this.hizFrame;
    }

    public boolean armed() {
        return this.armed;
    }

    /** the retest ran (cull.hiz + cull.p2 stepped): the pyramid now holds this frame's depth for the next pass 1 */
    public void retested() {
        this.armed = false;
        this.statRetested++;
        this.view.endFrame();
    }

    /** the retest could not run: the caller drew {@link #KEEP_ALL}; the pyramid keeps its last frame (and its MVP) */
    public void keptAll() {
        this.armed = false;
        this.statKeepAll++;
    }

    /** the frame ends without a retest (frustum-only frames) */
    public void disarm() {
        this.armed = false;
    }

    /**
     * Draw {@code d} of opaque layer {@code layer}'s writer from {@code src} ({@link #P1}, {@link #P2}, {@link #KEEP_ALL}).
     * KEEP_ALL: one vkCmdDrawIndexedIndirect over the draw's commands as written (drawCount = the writer's count for it).
     * P1 / P2 (slice 3): one vkCmdDrawIndexedIndirectCount per segment of the draw (the pass's compacted commands, the count
     * the pass wrote, maxDrawCount = the segment's commands, never the capacity); without drawIndirectCount a fixed-count draw
     * of the segment (its tail is zero commands). Returns the draw calls recorded. The caller has bound the pipeline, push
     * constants, UBOs, the quad indices and the draw's vertex page.
     */
    public int draw(VkCommandBuffer cmd, int src, int layer, TerrainCommandWriter w, int d) {
        int first = this.layerBase[layer] + w.drawFirst(d), n = w.drawCount(d);
        if (n == 0) return 0;
        if (src == KEEP_ALL && !this.countDraws) {
            vkCmdDrawIndexedIndirect(cmd, this.cin[this.slot].buffer(), (long) first * SectionRecords.CMD_BYTES, n, SectionRecords.CMD_BYTES);
            return 1;
        }
        // KEEP_ALL with count draws: every command as written, each segment's count = its record count from the segment table (host
        // memory). Exact like the plain draw, and it keeps lavapipe from carrying pass 1's count buffer into a plain indirect draw
        // (Mesa 26.2.5 does: lessons "lavapipe ... stale count")
        boolean all = src == KEEP_ALL;
        long buf = all ? this.cin[this.slot].buffer() : src == P1 ? this.cull.out1Buffer() : this.cull.out2Buffer();
        long cbuf = all ? this.rec[this.slot].buffer() : buf;
        long off = all ? 0 : this.cull.outOffset(this.slot, 0, 0);
        long cnt = all ? (long) this.bufCap * SectionRecords.RECORD_BYTES + 4 : this.cull.countOffset(this.slot, 0);
        int stride = all ? SectionRecords.RECORD_BYTES : 4;
        int seg = this.segStart[layer][d], calls = 0;
        for (int o = 0; o < n; o += SectionRecords.SEG, seg++, calls++) {
            int m = Math.min(SectionRecords.SEG, n - o);
            long at = off + (long) (first + o) * SectionRecords.CMD_BYTES;
            if (this.countDraws) org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount(cmd, buf, at, cbuf, cnt + (long) seg * stride, m, SectionRecords.CMD_BYTES);
            else vkCmdDrawIndexedIndirect(cmd, buf, at, m, SectionRecords.CMD_BYTES);
        }
        return calls;
    }

    /** slice 3: this frame's segment count and segment {@code s}'s first record / record count (host copy of the table) */
    public int segments() {
        return this.segments;
    }

    public int segmentFirst(int s) {
        return MemoryUtil.memGetInt(this.rec[this.slot].ptr() + ((long) this.bufCap + s) * SectionRecords.RECORD_BYTES);
    }

    public int segmentCount(int s) {
        return MemoryUtil.memGetInt(this.rec[this.slot].ptr() + ((long) this.bufCap + s) * SectionRecords.RECORD_BYTES + 4);
    }

    /** this frame's host copy of the commands as written (tests: compaction is checked against it) */
    public long cmdInPtr() {
        return this.cin[this.slot].ptr();
    }

    /** byte offset of this frame's segment-0 count in {@link SectionCull#out1Buffer} / out2 */
    public long countOffset() {
        return this.cull.countOffset(this.slot, 0);
    }

    /** the legacy arena grammar + the camera cuts; the statistics are frames late */
    public String statsLine() {
        return this.cull.statsLine(0, this.techLast) + ", cuts " + this.cuts;
    }

    /** the main view's pyramid reader (MainGraph.HiZSource; the same object every CullGraph of this owner hands out) */
    public HiZReader reader() {
        return this.reader;
    }

    private final HiZReader reader;

    /** the plan's world depth import (null before the first {@link #bind}) */
    public Resource depthResource() {
        return this.depthRes;
    }

    /** this frame's first record of opaque layer {@code l} (the layers follow one another) */
    public int layerBase(int l) {
        return this.layerBase[l];
    }

    /** byte offset of this frame's pass-1 / pass-2 commands in {@link SectionCull#out1Buffer} / out2 (record 0) */
    public long outOffset() {
        return this.cull.outOffset(this.slot, 0, 0);
    }

    public int count() {
        return this.count;
    }

    public int capacity() {
        return this.bufCap;
    }

    /** the GPU no longer uses this instance (a frame op / device idle): everything now or through the deferred queue */
    public void close() {
        this.cull.close();
        for (SectionCull.Buf b : this.rec) this.cull.freeLater(b);
        for (SectionCull.Buf b : this.cin) this.cull.freeLater(b);
        for (SectionCull.Buf b : this.hzBuf) this.cull.freeLater(b);
        this.fillData = null;
        if (this.scratchCmd != 0) MemoryUtil.nmemFree(this.scratchCmd);
        if (this.scratchWords != 0) MemoryUtil.nmemFree(this.scratchWords);
        this.scratchCmd = 0;
        this.scratchWords = 0;
    }
}
