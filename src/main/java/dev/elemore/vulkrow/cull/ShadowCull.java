package dev.elemore.vulkrow.cull;

import net.vulkanmod.render.chunk.buffer.TerrainCommandWriter;
import net.vulkanmod.render.chunk.cull.SectionCullData;
import net.vulkanmod.render.chunk.cull.TerrainCull;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the GPU section cull of the No-RT shadow cascades ({@code -Dvulkrow.rw.cull=graph}): one
 * {@link CullView.Kind#SHADOW} view per cascade on one {@link SectionCull} (pass 1 only: frustum = the cascade's light box, no
 * pyramid, no pass 2), replacing TerrainCull.recordShadow under the flag (the legacy shadow cull stays the oracle:
 * shadowCullReplay's twin compares the two record for record and image for image).
 *
 * <p><b>Records.</b> One record per command of the three opaque shadow writers (WorldRenderer.cullShadow: every built section
 * touching any cascade, the light-facing buckets), as {@link MainCull} (same helpers). A view's camera is the writers' frame
 * ORIGIN (camSec = origin section, camFrac = camera - origin x 16), so section_cull.comp's F_ORTHO path computes each box
 * with the legacy shader's arithmetic and the verdicts are bit-identical to terrain_cull.comp's orthoOutside.
 *
 * <p><b>Frame.</b> {@link #record} (render thread, outside any rendering scope: the legacy recordShadow's place, the
 * {@code shadow.cull} compute pass body on the No-RT graph or the legacy recorder before the rasters): records + commands
 * into the slot's host buffers, one pass-1 dispatch per cascade (each compacts its kept commands per segment and writes its
 * counts), then one barrier compute write -> indirect read. The barriers are this class's own, as the legacy recordShadow's:
 * the shadow chain's cull pass is a side-effect compute pass that declares no buffer accesses (a declared form waits for
 * the shadow chain to own the record buffers). {@link #draw} = one vkCmdDrawIndexedIndirectCount per segment (fixed-count
 * draws over zero tails without drawIndirectCount). Growth is immediate (no plan imports the outputs): new buffers, the old
 * ones through the deferred queue.
 */
public final class ShadowCull implements AutoCloseable {
    public static final int VIEWS = TerrainCull.MAX_VIEWS;
    static final int MIN_CAPACITY = 16384;

    public final SectionCull cull;
    public final CullView[] views = new CullView[VIEWS];
    public final boolean countDraws;
    private final int frames;
    private SectionCull.Buf[] rec, cin;
    private int bufCap;
    private long scratchCmd, scratchWords;
    private int scratchCap;
    private final int[] layerBase = new int[SectionCullData.OPAQUE_LAYERS];
    private final int[][] segStart = new int[SectionCullData.OPAQUE_LAYERS][64];
    private int slot = -1, count, segments, nViews;
    private long lastSerial = Long.MIN_VALUE;
    private boolean recorded;
    /** frames recorded / buffer growths / a second record in one frame (refused: the caller draws every command) */
    public long statFrames, statGrow, statTwice;

    public ShadowCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, boolean countDraws, TerrainCull.Deferred deferred) {
        this(device, memProps, frames, countDraws, MIN_CAPACITY, false, deferred);
    }

    /** @param hostOut verdicts and outputs host-visible (tests read them back) */
    public ShadowCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, boolean countDraws, int capacity, boolean hostOut,
                      TerrainCull.Deferred deferred) {
        this.frames = frames;
        this.countDraws = countDraws;
        this.cull = new SectionCull(device, memProps, frames, VIEWS, capacity, 1, hostOut, false, false, true, deferred); // pass 1 only: no out2
        this.cull.fixedCount = !countDraws;
        for (int v = 0; v < VIEWS; v++) {
            this.views[v] = new CullView(CullView.Kind.SHADOW, "shadow" + v);
            this.views[v].techniques = CullView.T_FRUSTUM;
        }
        try {
            swap(newBuffers(capacity), capacity);
        } catch (RuntimeException e) {
            this.cull.close();
            throw e;
        }
    }

    private SectionCull.Buf[][] newBuffers(int cap) {
        SectionCull.Buf[] r = new SectionCull.Buf[this.frames], c = new SectionCull.Buf[this.frames];
        try {
            for (int f = 0; f < this.frames; f++) {
                r[f] = this.cull.hostBuffer(SectionRecords.recordBufferBytes(cap), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                c[f] = this.cull.hostBuffer((long) cap * SectionRecords.CMD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
            }
        } catch (RuntimeException e) {
            for (SectionCull.Buf b : r) if (b != null) this.cull.freeLater(b);
            for (SectionCull.Buf b : c) if (b != null) this.cull.freeLater(b);
            throw e;
        }
        return new SectionCull.Buf[][]{r, c};
    }

    private void swap(SectionCull.Buf[][] nb, int cap) {
        SectionCull.Buf[] or = this.rec, oc = this.cin;
        this.rec = nb[0];
        this.cin = nb[1];
        this.bufCap = cap;
        if (or != null) {
            for (SectionCull.Buf b : or) this.cull.freeLater(b);
            for (SectionCull.Buf b : oc) this.cull.freeLater(b);
        }
    }

    /**
     * Records the cull of this frame's shadow commands ({@code ws}: the opaque writers, cull words on, origin section
     * {@code ox, oy, oz}) against {@code n} cascade light boxes ({@code cascades[c]}: camera-relative world -> clip, x, y -1..1,
     * z 0..1). {@code cb} is outside any rendering scope. Returns false when nothing was recorded (no commands, more cascades
     * than {@link #VIEWS}, a second call in the same frame): the caller then draws every written command into every cascade.
     */
    public boolean record(VkCommandBuffer cb, int frameSlot, long serial, float[][] cascades, int n, double camX, double camY, double camZ,
                          int ox, int oy, int oz, SectionCullData data, TerrainCommandWriter[] ws) {
        this.recorded = false;
        if (n <= 0 || n > VIEWS) return false;
        if (serial == this.lastSerial) { // the slot's host buffers already feed this frame's first dispatch
            this.statTwice++;
            return false;
        }
        int total = 0;
        for (int l = 0; l < SectionCullData.OPAQUE_LAYERS; l++) total += ws[l].totalCommands();
        if (total == 0) return false;
        if (total > this.bufCap) grow(total);
        if (total > this.scratchCap) {
            int c = Math.max(total, this.scratchCap * 2);
            this.scratchCmd = this.scratchCmd == 0 ? MemoryUtil.nmemAlloc((long) c * SectionRecords.CMD_BYTES) : MemoryUtil.nmemRealloc(this.scratchCmd, (long) c * SectionRecords.CMD_BYTES);
            this.scratchWords = this.scratchWords == 0 ? MemoryUtil.nmemAlloc((long) c * 4) : MemoryUtil.nmemRealloc(this.scratchWords, (long) c * 4);
            if (this.scratchCmd == 0 || this.scratchWords == 0) throw new OutOfMemoryError("shadow cull scratch " + c);
            this.scratchCap = c;
        }
        this.lastSerial = serial;
        this.slot = Math.floorMod(frameSlot, this.frames);
        long recs = this.rec[this.slot].ptr();
        MainCull.writeRecords(ws, data, ox, oy, oz, this.scratchCmd, this.scratchWords, recs, this.layerBase);
        int sg = MainCull.writeSegments(ws, recs, this.bufCap, this.layerBase, this.segStart);
        MemoryUtil.memCopy(this.scratchCmd, this.cin[this.slot].ptr(), (long) total * SectionRecords.CMD_BYTES);
        this.count = total;
        this.segments = sg;
        this.nViews = n;
        // the legacy box arithmetic (F_ORTHO): the view's camera = the frame origin, -camFrac = originRel exactly
        float fx = (float) (camX - ox * 16.0), fy = (float) (camY - oy * 16.0), fz = (float) (camZ - oz * 16.0);
        for (int v = 0; v < n; v++) {
            this.cull.prepare(cb, this.slot, v, 1, 1); // statistics; a 1 x 1 pyramid only to keep binding 6 valid (never read)
            CullView cv = this.views[v];
            System.arraycopy(cascades[v], 0, cv.mvp, 0, 16);
            cv.camSecX = ox;
            cv.camSecY = oy;
            cv.camSecZ = oz;
            cv.camFracX = fx;
            cv.camFracY = fy;
            cv.camFracZ = fz;
            cv.prevValid = false;
            this.cull.writeFrame(this.slot, v, cv, this.rec[this.slot].buffer(), this.cin[this.slot].buffer(), 0L, total, sg, serial);
        }
        try (MemoryStack s = MemoryStack.stackPush()) {
            // the previous use of these outputs (indirect reads of this slot's last frame) before the writes: the legacy recordShadow's rule
            barrier(s, cb, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
            for (int v = 0; v < n; v++) this.cull.recordPass1(cb, this.slot, v, sg);
            barrier(s, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
        }
        this.recorded = true;
        this.statFrames++;
        return true;
    }

    private static void barrier(MemoryStack s, VkCommandBuffer cb, int srcStage, int srcAccess, int dstStage, int dstAccess) {
        VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
        vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
    }

    /** room for {@code records} commands now: new record / command buffers and cull outputs (all or none), old ones deferred */
    private void grow(int records) {
        int cap = Math.max(records + (records >> 2), this.bufCap * 2);
        SectionCull.Buf[][] nb = newBuffers(cap);
        try {
            this.cull.grow(cap);
        } catch (RuntimeException e) {
            for (SectionCull.Buf[] a : nb) for (SectionCull.Buf b : a) this.cull.freeLater(b);
            throw e;
        }
        if (this.cull.capacity != cap) throw new IllegalStateException("shadow cull: grew to " + this.cull.capacity + ", buffers for " + cap);
        swap(nb, cap);
        this.statGrow++;
    }

    /** the last {@link #record} of this frame recorded (its draws are valid) */
    public boolean recorded() {
        return this.recorded;
    }

    /**
     * Draw {@code d} of opaque layer {@code layer}'s writer into cascade {@code view} (inside its open depth scope; the caller has
     * bound the caster pipeline, the quad indices and the draw's vertex page): one vkCmdDrawIndexedIndirectCount per segment
     * (maxDrawCount = the segment's commands), or a fixed-count draw of the zero-tailed segment. Returns the calls.
     */
    public int draw(VkCommandBuffer cmd, int view, int layer, TerrainCommandWriter w, int d) {
        if (!this.recorded || view < 0 || view >= this.nViews) return 0;
        int first = this.layerBase[layer] + w.drawFirst(d), n = w.drawCount(d);
        if (n == 0) return 0;
        long buf = this.cull.out1Buffer(), off = this.cull.outOffset(this.slot, view, 0), cnt = this.cull.countOffset(this.slot, view);
        int seg = this.segStart[layer][d], calls = 0;
        for (int o = 0; o < n; o += SectionRecords.SEG, seg++, calls++) {
            int m = Math.min(SectionRecords.SEG, n - o);
            long at = off + (long) (first + o) * SectionRecords.CMD_BYTES;
            if (this.countDraws) org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount(cmd, buf, at, buf, cnt + 4L * seg, m, SectionRecords.CMD_BYTES);
            else vkCmdDrawIndexedIndirect(cmd, buf, at, m, SectionRecords.CMD_BYTES);
        }
        return calls;
    }

    // tests (shadowCullReplay twin): this frame's layout and host pointers (hostOut instances)

    public int count() { return this.count; }
    public int segments() { return this.segments; }
    public int slot() { return this.slot; }
    public int layerBase(int l) { return this.layerBase[l]; }
    public int capacity() { return this.bufCap; }
    /** this frame's host record buffer (SectionRecords layout) */
    public long recordsPtr() { return this.rec[this.slot].ptr(); }

    public int segmentFirst(int s) {
        return MemoryUtil.memGetInt(this.rec[this.slot].ptr() + ((long) this.bufCap + s) * SectionRecords.RECORD_BYTES);
    }

    public int segmentCount(int s) {
        return MemoryUtil.memGetInt(this.rec[this.slot].ptr() + ((long) this.bufCap + s) * SectionRecords.RECORD_BYTES + 4);
    }

    /** the memStats words: frames, kept per cascade of the last finished frame / candidates */
    public String statsLine() {
        StringBuilder b = new StringBuilder("shadow graph cull frames ").append(this.statFrames).append(" kept");
        for (int v = 0; v < VIEWS; v++) b.append(v == 0 ? " " : "/").append(this.cull.stat(v, SectionCull.S_DRAWN1));
        return b.append(" of ").append(this.cull.stat(0, SectionCull.S_CANDIDATES)).append(" grown ").append(this.statGrow).append(" cap ").append(this.bufCap).toString();
    }

    /** the GPU no longer uses this instance (a frame op / device idle) */
    @Override
    public void close() {
        this.cull.close();
        for (SectionCull.Buf b : this.rec) this.cull.freeLater(b);
        for (SectionCull.Buf b : this.cin) this.cull.freeLater(b);
        if (this.scratchCmd != 0) MemoryUtil.nmemFree(this.scratchCmd);
        if (this.scratchWords != 0) MemoryUtil.nmemFree(this.scratchWords);
        this.scratchCmd = this.scratchWords = 0;
    }
}
