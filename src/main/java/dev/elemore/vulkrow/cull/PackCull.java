package dev.elemore.vulkrow.cull;

import net.vulkanmod.render.chunk.cull.TerrainCull;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the GPU section cull of a GLSL shader pack's FULL-mode main view ({@code -Dvulkrow.rw.cull=graph} with
 * PackCullPolicy's opt-in): one {@link CullView.Kind#PACK_MAIN} view on one {@link SectionCull}, pass 1 only, fixed-count
 * outputs (each segment's kept commands compacted in order, then zero commands), so the pack executors (legacy and graph) draw a
 * batch with the same plain vkCmdDrawIndexedIndirect over a different buffer range: no executor change, no count draw (the
 * lavapipe stale-count trap cannot reach the pack's later plain indirect draws).
 *
 * <p><b>Techniques.</b> What PackCullPolicy allows under FULL: frustum and screen size on boxes widened by the pack's displacement
 * margin ({@link CullView#marginBlocks}) with a pixel margin for its TAA jitter ({@link CullView#marginPx}); facing and the
 * horizon are off under a margin (SectionCull.writeParams). Hi-Z is OFF: a sound pyramid from the pack's own depth needs the
 * flagged records drawn after it (a pass split inside the pack's gbuffer programs, both executors): not in this slice. The
 * stats line says so ({@code hiz off (pack depth: no pass split)}).
 *
 * <p><b>Records.</b> One per pack command (section x facing bucket), box = the section layer's geometry box of its last
 * per-area upload (DrawBuffers.packBox, CullBounds of the 16- or 36-byte vertex; absent or overflowing = KEEP: never culled).
 * Batches (one per pack Geometry: an area and a layer) are added in the executor's order; each batch is cut into segments of
 * at most {@link SectionRecords#SEG} records.
 *
 * <p><b>Frame.</b> {@link #begin}, {@link #add} per batch (host staging, render thread), then {@link #record} outside any rendering
 * scope before the pack frame records its draws (the PackSlots work, before the executor): records + commands into the
 * slot's host buffers, barrier, one pass-1 dispatch, barrier compute write -> indirect read. Only after record returned true
 * may the caller point the batches at {@link #out1Buffer} / {@link #batchOffset}; otherwise the original commands stay (every
 * command drawn). Growth is immediate (new buffers; the old ones through the deferred queue).
 */
public final class PackCull implements AutoCloseable {
    static final int MIN_CAPACITY = 16384;
    public static final int VIEW = 0;

    public final SectionCull cull;
    public final CullView view = new CullView(CullView.Kind.PACK_MAIN, "pack.main");
    private final int frames;
    private SectionCull.Buf[] rec, cin;
    private int bufCap;
    // host staging of this frame (records ivec4 + commands 20 bytes), filled by add
    private long stRec, stCmd;
    private int stCap;
    private int count, segments, batches;
    private int[] batchFirst = new int[256], batchN = new int[256];
    private int slot = -1;
    private long lastSerial = Long.MIN_VALUE;
    private boolean recorded;
    /** frames recorded / buffer growths / a second record in one frame (refused) / adds refused (over capacity limits) */
    public long statFrames, statGrow, statTwice, statRefused;

    public PackCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, TerrainCull.Deferred deferred) {
        this(device, memProps, frames, MIN_CAPACITY, false, deferred);
    }

    /** @param hostOut verdicts and outputs host-visible (tests read them back) */
    public PackCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, int capacity, boolean hostOut, TerrainCull.Deferred deferred) {
        this.frames = frames;
        this.cull = new SectionCull(device, memProps, frames, 1, capacity, 1, hostOut, false, false, true, deferred); // pass 1 only
        this.cull.fixedCount = true; // zero tails: the executors' plain indirect draws
        this.view.techniques = CullView.T_FRUSTUM;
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

    /** starts this frame's batches (render thread, before the pack's terrain is collected) */
    public void begin() {
        this.count = 0;
        this.segments = 0;
        this.batches = 0;
        this.recorded = false;
    }

    private void ensureStage(int n) {
        if (n <= this.stCap) return;
        int c = Math.max(n, Math.max(4096, this.stCap * 2));
        long r = this.stRec == 0 ? MemoryUtil.nmemAlloc((long) c * SectionRecords.RECORD_BYTES) : MemoryUtil.nmemRealloc(this.stRec, (long) c * SectionRecords.RECORD_BYTES);
        if (r == 0) throw new OutOfMemoryError("pack cull staging " + c);
        this.stRec = r;
        long m = this.stCmd == 0 ? MemoryUtil.nmemAlloc((long) c * SectionRecords.CMD_BYTES) : MemoryUtil.nmemRealloc(this.stCmd, (long) c * SectionRecords.CMD_BYTES);
        if (m == 0) throw new OutOfMemoryError("pack cull staging " + c);
        this.stCmd = m;
        this.stCap = c;
    }

    /**
     * One batch of {@code n} commands at {@code cmds} (VkDrawIndexedIndirectCommand, {@code stride} bytes apart; the first 20 bytes
     * are copied); command k belongs to section {@code cmdSection[k]} of the caller's arrays: absolute section {@code sx/sy/sz[j]},
     * geometry box {@code box[j]} (CullBounds word, 0 = none: KEEP). Returns the batch index, or -1 (no record this frame for it:
     * the caller keeps its own commands for that batch).
     */
    public int add(long cmds, int stride, int n, int[] cmdSection, int[] sx, int[] sy, int[] sz, int[] box) {
        if (n <= 0 || this.recorded) return -1;
        int need = this.count + n, segs = this.segments + (n + SectionRecords.SEG - 1) / SectionRecords.SEG;
        if (segs > SectionCull.MAX_DISPATCH) {
            this.statRefused++;
            return -1;
        }
        ensureStage(need);
        int first = this.count;
        for (int k = 0; k < n; k++) {
            int j = cmdSection[k];
            SectionRecords.put(this.stRec, first + k, sx[j], sy[j], sz[j], SectionRecords.fromCullBounds(box[j]), SectionRecords.NO_FACING);
            MemoryUtil.memCopy(cmds + (long) k * stride, this.stCmd + (long) (first + k) * SectionRecords.CMD_BYTES, SectionRecords.CMD_BYTES);
        }
        if (this.batches == this.batchFirst.length) {
            this.batchFirst = java.util.Arrays.copyOf(this.batchFirst, this.batches * 2);
            this.batchN = java.util.Arrays.copyOf(this.batchN, this.batches * 2);
        }
        this.batchFirst[this.batches] = first;
        this.batchN[this.batches] = n;
        this.count = need;
        this.segments = segs;
        return this.batches++;
    }

    /**
     * Records this frame's cull ({@code cb} outside any rendering scope, before the pack's draws): {@code mvp} = the pack's gbuffer
     * projection x model-view (camera-relative positions, column-major, unjittered), {@code vpW x vpH} = the pack's view size
     * (jitter pixels are of that size), techniques CullView.T_FRUSTUM | T_SCREEN, margins in blocks / pixels. Returns false
     * when nothing was recorded (no batch, a second call this frame): the caller then keeps every original command.
     */
    public boolean record(VkCommandBuffer cb, int frameSlot, long serial, float[] mvp, double camX, double camY, double camZ,
                          int vpW, int vpH, int techniques, float marginBlocks, float marginPx) {
        this.recorded = false;
        if (this.count == 0 || vpW <= 0 || vpH <= 0) return false;
        if (serial == this.lastSerial) {
            this.statTwice++;
            return false;
        }
        int segNeed = this.segments;
        if (this.count > this.bufCap || segNeed > this.bufCap) grow(Math.max(this.count, segNeed));
        this.lastSerial = serial;
        this.slot = Math.floorMod(frameSlot, this.frames);
        long recs = this.rec[this.slot].ptr();
        MemoryUtil.memCopy(this.stRec, recs, (long) this.count * SectionRecords.RECORD_BYTES);
        MemoryUtil.memCopy(this.stCmd, this.cin[this.slot].ptr(), (long) this.count * SectionRecords.CMD_BYTES);
        int sg = 0;
        for (int b = 0; b < this.batches; b++)
            for (int o = 0, n = this.batchN[b]; o < n; o += SectionRecords.SEG)
                SectionRecords.putSegment(recs, this.bufCap, sg++, this.batchFirst[b] + o, Math.min(SectionRecords.SEG, n - o));
        if (sg != segNeed) throw new IllegalStateException("pack cull: " + sg + " segments, counted " + segNeed);
        CullView v = this.view;
        System.arraycopy(mvp, 0, v.mvp, 0, 16);
        v.camera(camX, camY, camZ);
        v.target(vpW, vpH, 0);
        v.prevValid = false;
        v.techniques = techniques & (CullView.T_FRUSTUM | CullView.T_SCREEN);
        v.marginBlocks = Math.max(0f, marginBlocks);
        v.marginPx = Math.max(0f, marginPx);
        this.cull.prepare(cb, this.slot, VIEW, 1, 1); // statistics; a 1 x 1 pyramid only to keep binding 6 valid (never read: no Hi-Z)
        this.cull.writeFrame(this.slot, VIEW, v, this.rec[this.slot].buffer(), this.cin[this.slot].buffer(), 0L, this.count, sg, serial);
        try (MemoryStack s = MemoryStack.stackPush()) {
            // the previous use of these outputs (indirect reads of this slot's last frame) before the writes
            barrier(s, cb, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT);
            this.cull.recordPass1(cb, this.slot, VIEW, sg);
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

    /** room for {@code records} records (and as many segments) now: new record / command buffers and cull outputs (all or none) */
    private void grow(int records) {
        int cap = Math.max(records + (records >> 2), this.bufCap * 2);
        SectionCull.Buf[][] nb = newBuffers(cap);
        try {
            this.cull.grow(cap);
        } catch (RuntimeException e) {
            for (SectionCull.Buf[] a : nb) for (SectionCull.Buf b : a) this.cull.freeLater(b);
            throw e;
        }
        if (this.cull.capacity != cap) throw new IllegalStateException("pack cull: grew to " + this.cull.capacity + ", buffers for " + cap);
        swap(nb, cap);
        this.statGrow++;
    }

    /** this frame's {@link #record} ran: the batches may draw from {@link #out1Buffer} */
    public boolean recorded() {
        return this.recorded;
    }

    public long out1Buffer() {
        return this.cull.out1Buffer();
    }

    /** byte offset of batch {@code b}'s commands in {@link #out1Buffer} (stride CMD_BYTES; a fixed-count draw of its n commands) */
    public long batchOffset(int b) {
        return this.cull.outOffset(this.slot, VIEW, 0) + (long) this.batchFirst[b] * SectionRecords.CMD_BYTES;
    }

    public int batchCount(int b) {
        return this.batchN[b];
    }

    public int batches() { return this.batches; }
    public int count() { return this.count; }
    public int slot() { return this.slot; }
    public int capacity() { return this.bufCap; }
    public int batchFirst(int b) { return this.batchFirst[b]; }
    /** this frame's host record buffer (SectionRecords layout; tests) */
    public long recordsPtr() { return this.rec[this.slot].ptr(); }

    /** the memStats words: frames, kept / candidates of the last finished frame, frustum / screen culled, Hi-Z state */
    public String statsLine() {
        return "pack graph cull frames " + this.statFrames + " kept " + this.cull.stat(VIEW, SectionCull.S_DRAWN1) + "/" + this.cull.stat(VIEW, SectionCull.S_CANDIDATES)
                + " frustum " + this.cull.stat(VIEW, SectionCull.S_FRUSTUM) + " screen " + this.cull.stat(VIEW, SectionCull.S_SCREEN)
                + " hiz off (pack depth: no pass split) margin " + this.view.marginBlocks + " b " + this.view.marginPx + " px grown " + this.statGrow
                + " cap " + this.bufCap + (this.statRefused > 0 ? " refused " + this.statRefused : "");
    }

    /** the GPU no longer uses this instance (a frame op / device idle) */
    @Override
    public void close() {
        this.cull.close();
        for (SectionCull.Buf b : this.rec) this.cull.freeLater(b);
        for (SectionCull.Buf b : this.cin) this.cull.freeLater(b);
        if (this.stRec != 0) MemoryUtil.nmemFree(this.stRec);
        if (this.stCmd != 0) MemoryUtil.nmemFree(this.stCmd);
        this.stRec = this.stCmd = 0;
    }
}
