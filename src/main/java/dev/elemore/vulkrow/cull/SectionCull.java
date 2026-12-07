package dev.elemore.vulkrow.cull;

import net.vulkanmod.render.chunk.cull.HiZPyramid;
import net.vulkanmod.render.chunk.cull.TerrainCull;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;

import static org.lwjgl.vulkan.VK10.*;

/**
 * GPU culling of terrain section records as three frame-graph passes per view
 * ({@code assets/vulkrow/shaders/terrain/section_cull.comp}; the graph declaration is {@link CullGraph}, the CPU oracle
 * {@link SectionCullRef}, the switch {@code -Dvulkrow.rw.cull=graph}). The legacy {@code TerrainCull} keeps its own barriers
 * and stays the oracle; this class records NO barrier of its own: every hazard is a declared access of a graph
 * pass (the Hi-Z build inside {@link HiZPyramid} orders its own mip levels, as {@code Access.MIPS_GENERAL} allows).
 *
 * <p><b>Frame flow per view</b> (graph order: {@code cull.p1} -> the caller's pass-1 draws -> {@code cull.hiz} ->
 * {@code cull.p2} -> the caller's pass-2 draws):
 * <ol>
 *   <li>{@link #beginFrame} (host + one prepare barrier on a NEW pyramid, before the graph records): reads the slot's
 *       statistics of its last frame (that frame's fence has passed: the frame-slot rule), zeroes them, writes the view's
 *       parameters, (re)creates the pyramid on a size change (then pass 1 runs without Hi-Z for this frame), rewrites the
 *       slot's descriptor sets only when a bound handle changed.</li>
 *   <li>pass 1: frustum + Hi-Z against the previous pyramid; writes the pass-1 commands (culled = instanceCount 0, in place),
 *       the verdicts, the statistics.</li>
 *   <li>Hi-Z build from the depth the pass-1 draws wrote (the caller's main depth; reversed or standard per the view).</li>
 *   <li>pass 2: the flagged records against the new pyramid; writes the pass-2 commands.</li>
 * </ol>
 * Slice 3 (compaction): the passes run one workgroup per SEGMENT of the caller's segment table (records [capacity, 2 x capacity)
 * of the record buffer, {@link SectionRecords#putSegment}); each writes the segment's kept commands of every layer, in record
 * order, to the segment's own range of {@link #out1Buffer} / {@link #out2Buffer} and its draw count at
 * {@link #countOffset} + 4 x segment. The caller draws each segment and layer with vkCmdDrawIndexedIndirectCount(commands at
 * {@link #outOffset} + first x 20, count at countOffset + 4 x segment, maxDrawCount = the segment's record count, never the
 * capacity: commands past this frame's are stale). {@link #fixedCount} (no drawIndirectCount on the device): the passes also
 * write zero commands after each segment's count, so a plain vkCmdDrawIndexedIndirect of the segment draws the same. No Java
 * allocation per frame: parameters go to mapped memory, the descriptor-set bind uses preallocated native memory, the
 * statistics are read from mapped memory.
 *
 * <p>Statistics ({@link #stat}): read 1..frames frames late, like the legacy cull's COUNT counters; {@link #statsLine} prints
 * them in the legacy arena line's grammar ("gpu cull tech T kept K/C hiz shader culled N retest drew M") so
 * the test harness's cull check.py reads both paths.
 */
public final class SectionCull implements AutoCloseable {
    public static final String SHADER = "/assets/vulkrow/shaders/terrain/section_cull.comp";
    public static final int PARAMS_BYTES = 256, STATS = 10, STATS_BYTES = 256; // 256: any minStorageBufferOffsetAlignment
    /** statistics; index 7 is the host's "slot recorded" word (never written by the shader) */
    public static final int S_CANDIDATES = 0, S_FRUSTUM = 1, S_DRAWN1 = 2, S_FLAGGED = 3, S_DRAWN2 = 4, S_HIZ = 5, S_FACING = 6, S_SCREEN = 8, S_HORIZON = 9;
    /** shader flag bits (section_cull.comp F_*) */
    static final int F_PREV = 1, F_REVERSED = 2, F_HIZ = 4, F_FRUSTUM = 8, F_CENTER = 16, F_NOPYR = 32, F_NOKEEP = 64, F_BOXRAW = 128,
            F_SCREEN = 256, F_FACING = 512, F_TAIL = 1024, F_M_ORDER = 2048, F_M_COUNT = 4096, F_M_FACING = 8192, F_M_SCREEN = 16384,
            F_HORIZON = 32768, F_ORTHO = 65536, F_M_HORIZON = 131072, F_M_ORTHO = 262144;
    /** slice 3: records per segment (one workgroup) */
    public static final int SEG = SectionRecords.SEG;
    /** maxComputeWorkGroupCount[0] every device offers (one workgroup per segment) */
    static final int MAX_DISPATCH = 65535;

    /** instances made in this process (integrationInertTest: none without the switch) */
    private static volatile int made;

    public static int instancesMade() {
        return made;
    }

    private final VkDevice device;
    private final VkPhysicalDeviceMemoryProperties memProps;
    private final TerrainCull.Deferred deferred;
    public final int frames, views, layers;
    /** records per view (slice 2: grows, {@link #grow}) */
    public int capacity;
    private final long setLayout, pipelineLayout, pool, p1, p2;
    /** [slot][view][pass] */
    private final long[][][] sets;
    private final Buf params, stats;
    private Buf out1, out2, vis;
    /** slice 4: out2 == out1 (no pass 2) */
    private final boolean pass1Only;
    private final boolean hostOut;
    /** per view: this frame's record count, segment count and serial (0 = the view does not cull this frame: the pass bodies record nothing) */
    private final int[] frameCount, frameSegments;
    private final long[] frameSerial;
    private final boolean[] fresh;
    private final HiZPyramid[] hiz;
    /** per [slot][view]: the handles the sets were written with (rewrite only on change); setHorizon: slice 4, binding 7 */
    private final long[][] setRecords, setCmdIn, setHizView, setHizGen, setHorizon;
    /** per view: the last build did not run (HiZPyramid.build refused): the next frame's pass 1 must not trust the pyramid */
    private final boolean[] pyrBad;
    /** per view, this frame's pass 1 judges with last frame's pyramid (F_PREV as written to the params) */
    private final boolean[] framePrev;
    /** last frame's statistics per view, read at that slot's next beginFrame */
    private final long[][] last;
    private final long setArg = MemoryUtil.nmemAlloc(8);
    private final boolean minmax;
    private boolean closed;

    record Buf(long buffer, long memory, long ptr, long size, long memBytes) {}

    /**
     * @param frames     frames in flight (descriptor sets, parameters and outputs per slot)
     * @param views      views this instance culls (slice 1: 1 = the main camera; the shadow cascades take more later)
     * @param capacity   records per view (the command arrays are layers x capacity)
     * @param layers     draw layers per record (opaque terrain: solid, cutout mipped, cutout)
     * @param hostOut    verdicts and commands in host-visible memory (tests read them back); false = device local
     * @param minmax     the pyramid's reduction-sampler path (IndirectDrawCaps.hiZPath; offline: what the device offers)
     * @param reversed   the depth convention every view of this instance uses (the pyramid's farthest = MIN when true)
     */
    public SectionCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, int views, int capacity, int layers,
                       boolean hostOut, boolean minmax, boolean reversed, TerrainCull.Deferred deferred) {
        this(device, memProps, frames, views, capacity, layers, hostOut, minmax, reversed, false, deferred);
    }

    /**
     * slice 4: {@code pass1Only} (SHADOW views: no pass 2 ever dispatched): no second output buffer (out2 aliases out1, the
     * pass-2 sets point at it but never run)
     */
    public SectionCull(VkDevice device, VkPhysicalDeviceMemoryProperties memProps, int frames, int views, int capacity, int layers,
                       boolean hostOut, boolean minmax, boolean reversed, boolean pass1Only, TerrainCull.Deferred deferred) {
        this.pass1Only = pass1Only;
        if (layers < 1 || layers > SectionRecords.MAX_LAYERS) throw new IllegalArgumentException("layers " + layers);
        made++;
        this.device = device;
        this.memProps = memProps;
        this.deferred = deferred;
        this.frames = frames;
        this.views = views;
        this.capacity = capacity;
        this.layers = layers;
        this.minmax = minmax;
        this.hostOut = hostOut;
        this.frameCount = new int[views];
        this.frameSegments = new int[views];
        this.frameSerial = new long[views];
        this.fresh = new boolean[views];
        int sv = frames * views;
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(8, s);
            b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            for (int i = 1; i <= 5; i++)
                b.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            b.get(6).binding(6).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            b.get(7).binding(7).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT); // slice 4: horizon
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lb), "section cull set layout");
            this.setLayout = lb.get(0);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(this.setLayout)), null, lb), "section cull layout");
            this.pipelineLayout = lb.get(0);
            int nSets = sv * 2;
            VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(3, s);
            ps.get(0).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(nSets);
            ps.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(nSets * 6);
            ps.get(2).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(nSets);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(nSets).pPoolSizes(ps), null, lb), "section cull pool");
            this.pool = lb.get(0);
            String src = source();
            this.p1 = pipeline(s, "section_cull_p1", src, "PASS1");
            this.p2 = pipeline(s, "section_cull_p2", src, "PASS2");
            int ind = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
            this.params = buffer(s, (long) sv * PARAMS_BYTES, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
            this.out1 = buffer(s, outStride(layers, capacity) * sv, ind, hostOut);
            this.out2 = pass1Only ? this.out1 : buffer(s, outStride(layers, capacity) * sv, ind, hostOut);
            this.vis = buffer(s, align((long) capacity * 4) * sv, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, hostOut);
            this.stats = buffer(s, (long) sv * STATS_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
            MemoryUtil.memSet(this.stats.ptr, 0, this.stats.size);
            for (Buf b0 : new Buf[]{this.out1, this.out2, this.vis}) if (b0.ptr != 0) MemoryUtil.memSet(b0.ptr, 0, b0.size); // device-local: never read past count (drawCount = count)
            this.sets = new long[frames][views][2];
            LongBuffer layoutsArg = s.mallocLong(1).put(0, this.setLayout);
            for (int f = 0; f < frames; f++)
                for (int v = 0; v < views; v++)
                    for (int p = 0; p < 2; p++) {
                        check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(this.pool).pSetLayouts(layoutsArg), lb), "section cull set");
                        this.sets[f][v][p] = lb.get(0);
                    }
        }
        this.hiz = new HiZPyramid[views];
        for (int v = 0; v < views; v++) this.hiz[v] = new HiZPyramid(device, memProps, frames, minmax, reversed, deferred);
        this.setRecords = new long[frames][views];
        this.setCmdIn = new long[frames][views];
        this.setHizView = new long[frames][views];
        this.setHizGen = new long[frames][views];
        this.setHorizon = new long[frames][views];
        this.pyrBad = new boolean[views];
        this.framePrev = new boolean[views];
        this.last = new long[views][STATS];
        for (long[] l : this.last) java.util.Arrays.fill(l, -1);
    }

    static String source() {
        try (InputStream in = SectionCull.class.getResourceAsStream(SHADER)) {
            if (in == null) throw new IllegalStateException("missing " + SHADER);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private long pipeline(MemoryStack outer, String name, String src, String define) {
        try (MemoryStack s = outer.push()) {
            String code = src.replaceFirst("#version 450\n", "#version 450\n#define " + define + " 1\n");
            SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShader(name, code, SPIRVUtils.ShaderKind.COMPUTE_SHADER);
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateShaderModule(this.device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(spirv.bytecode()), null, lb), "shader module " + name);
            long module = lb.get(0);
            try {
                VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s);
                ci.get(0).sType$Default().layout(this.pipelineLayout).stage(VkPipelineShaderStageCreateInfo.calloc(s).sType$Default()
                        .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(s.UTF8("main")));
                check(dev.elemore.vulkrow.gpu.pipe.ServicePipes.compute(this.device, ci, lb,
                        dev.elemore.vulkrow.gpu.pipe.PipelineKey.Stage.contentId("sectioncull:" + name, spirv.bytecode())), "compute pipeline " + name);
                return lb.get(0);
            } finally {
                vkDestroyShaderModule(this.device, module, null);
                spirv.free();
            }
        }
    }

    private int memoryType(int bits, int want) {
        for (int i = 0; i < this.memProps.memoryTypeCount(); i++)
            if ((bits & 1 << i) != 0 && (this.memProps.memoryTypes(i).propertyFlags() & want) == want) return i;
        if ((want & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) == 0) // device-local preferred, any type will do
            for (int i = 0; i < this.memProps.memoryTypeCount(); i++) if ((bits & 1 << i) != 0) return i;
        throw new IllegalStateException("section cull: no memory type for " + want);
    }

    private Buf buffer(MemoryStack outer, long size, int usage, boolean hostVisible) {
        try (MemoryStack s = outer.push()) {
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateBuffer(this.device, VkBufferCreateInfo.calloc(s).sType$Default().size(size).usage(usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, lb), "section cull buffer");
            long buf = lb.get(0);
            VkMemoryRequirements mr = VkMemoryRequirements.calloc(s);
            vkGetBufferMemoryRequirements(this.device, buf, mr);
            int hv = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            int type = memoryType(mr.memoryTypeBits(), hostVisible ? hv : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            int r = vkAllocateMemory(this.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(mr.size()).memoryTypeIndex(type), null, lb);
            if (r != VK_SUCCESS) {
                vkDestroyBuffer(this.device, buf, null);
                check(r, "section cull memory " + size);
            }
            long mem = lb.get(0);
            check(vkBindBufferMemory(this.device, buf, mem, 0), "section cull bind");
            long ptr = 0;
            if (hostVisible) {
                PointerBuffer pp = s.mallocPointer(1);
                check(vkMapMemory(this.device, mem, 0, VK_WHOLE_SIZE, 0, pp), "section cull map");
                ptr = pp.get(0);
            }
            TerrainCull.EXTERNAL.accept(mr.size());
            return new Buf(buf, mem, ptr, size, mr.size());
        }
    }

    /**
     * room for {@code records} per view (no-op when it fits). The command outputs and verdicts are
     * replaced (the old ones go through the deferred queue: frames in flight may still read them), zero-filled like new ones,
     * and every descriptor set is rewritten at its slot's next frame. Between frames, outside any graph frame of this
     * instance (the plan imports the output sizes: a new layout).
     */
    public void grow(int records) {
        if (records <= this.capacity) return;
        int cap = Math.max(records, this.capacity + (this.capacity >> 1));
        int ind = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        int sv = this.frames * this.views;
        Buf[] old = this.pass1Only ? new Buf[]{this.out1, this.vis} : new Buf[]{this.out1, this.out2, this.vis};
        Buf[] nu = new Buf[3];
        try (MemoryStack s = MemoryStack.stackPush()) { // review: all three or none (an OOM leaves the old ones in place)
            nu[0] = buffer(s, outStride(this.layers, cap) * sv, ind, this.hostOut);
            nu[1] = this.pass1Only ? null : buffer(s, outStride(this.layers, cap) * sv, ind, this.hostOut);
            nu[2] = buffer(s, align((long) cap * 4) * sv, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, this.hostOut);
        } catch (RuntimeException e) {
            for (Buf b : nu) if (b != null) freeLater(b);
            throw e;
        }
        this.out1 = nu[0];
        this.out2 = this.pass1Only ? nu[0] : nu[1];
        this.vis = nu[2];
        for (Buf b0 : new Buf[]{this.out1, this.out2, this.vis}) if (b0.ptr != 0) MemoryUtil.memSet(b0.ptr, 0, b0.size);
        this.zeroed = false; // device-local ones: filled before the next graph frame (rule)
        this.capacity = cap;
        for (long[] a : this.setRecords) java.util.Arrays.fill(a, -1L); // every set points at the old outputs
        VkDevice d = this.device;
        this.deferred.later(() -> {
            for (Buf x : old) {
                vkDestroyBuffer(d, x.buffer, null);
                vkFreeMemory(d, x.memory, null);
                TerrainCull.EXTERNAL.accept(-x.memBytes);
            }
        });
    }

    /** slice 2 (MainCull): a host-visible, coherent, mapped buffer, zero-filled (nothing reads unwritten bytes) */
    Buf hostBuffer(long size, int usage) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            Buf b = buffer(s, size, usage, true);
            MemoryUtil.memSet(b.ptr, 0, b.size);
            return b;
        }
    }

    /** slice 2: {@code b} goes through the deferred queue (frames in flight may still read it) */
    void freeLater(Buf b) {
        VkDevice d = this.device;
        this.deferred.later(() -> {
            vkDestroyBuffer(d, b.buffer, null);
            vkFreeMemory(d, b.memory, null);
            TerrainCull.EXTERNAL.accept(-b.memBytes);
        });
    }

    private static long align(long v) {
        return (v + 255) & ~255L;
    }

    private static void check(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException("section cull: " + what + " failed: " + r);
    }

    // ------------------------------------------------------------------------------------------------ layout queries

    private int sv(int slot, int view) {
        return slot * this.views + view;
    }

    public long out1Buffer() { return this.out1.buffer; }
    public long out2Buffer() { return this.out2.buffer; }
    public long visBuffer() { return this.vis.buffer; }
    public long statsBuffer() { return this.stats.buffer; }
    public long paramsBuffer() { return this.params.buffer; }
    public long out1Bytes() { return this.out1.size; }
    public long visBytes() { return this.vis.size; }
    public long statsBytes() { return this.stats.size; }
    public long paramsBytes() { return this.params.size; }

    /** slice 3: bytes of one (slot, view) region of out1 / out2: every layer's commands, then one count per segment */
    static long outStride(int layers, int capacity) {
        return align((long) layers * capacity * SectionRecords.CMD_BYTES) + align((long) capacity * 4);
    }

    /** byte offset of (slot, view, layer)'s record-0 command in out1 / out2 (a segment's commands start at + first x 20) */
    public long outOffset(int slot, int view, int layer) {
        return outStride(this.layers, this.capacity) * sv(slot, view) + (long) layer * this.capacity * SectionRecords.CMD_BYTES;
    }

    /** slice 3: byte offset of (slot, view)'s segment-0 draw count in out1 / out2 (the same counts serve every layer) */
    public long countOffset(int slot, int view) {
        return outStride(this.layers, this.capacity) * sv(slot, view) + align((long) this.layers * this.capacity * SectionRecords.CMD_BYTES);
    }

    public long visOffset(int slot, int view) {
        return align((long) this.capacity * 4) * sv(slot, view);
    }

    /** host pointers (hostOut instances only; tests); counts: slice 3, segment 0's count */
    public long count1Ptr(int slot, int view) { return this.out1.ptr == 0 ? 0 : this.out1.ptr + countOffset(slot, view); }
    public long count2Ptr(int slot, int view) { return this.out2.ptr == 0 ? 0 : this.out2.ptr + countOffset(slot, view); }
    public long visPtr(int slot, int view) { return this.vis.ptr == 0 ? 0 : this.vis.ptr + visOffset(slot, view); }
    public long out1Ptr(int slot, int view) { return this.out1.ptr == 0 ? 0 : this.out1.ptr + outOffset(slot, view, 0); }
    public long out2Ptr(int slot, int view) { return this.out2.ptr == 0 ? 0 : this.out2.ptr + outOffset(slot, view, 0); }
    /** this slot's live statistics (valid after the slot's frame finished, before its next beginFrame) */
    public int statNow(int slot, int view, int i) { return MemoryUtil.memGetInt(this.stats.ptr + (long) sv(slot, view) * STATS_BYTES + i * 4L); }

    public HiZPyramid hiz(int view) {
        return this.hiz[view];
    }

    /** statistic {@code i} (S_*) of the view's last finished frame; -1 before the first */
    public long stat(int view, int i) {
        return this.last[view][i];
    }

    /** TerrainCull's technique bits of CullView techniques (frustum 1, horizon 2 (slice 4), screen 4, facing 8, Hi-Z 16) */
    public static int legacyTech(int techniques) {
        return ((techniques & CullView.T_FRUSTUM) != 0 ? TerrainCull.T_FRUSTUM : 0) | ((techniques & CullView.T_HORIZON) != 0 ? TerrainCull.T_HORIZON : 0)
                | ((techniques & CullView.T_SCREEN) != 0 ? TerrainCull.T_SCREEN : 0)
                | ((techniques & CullView.T_FACING) != 0 ? TerrainCull.T_FACING : 0) | ((techniques & CullView.T_HIZ) != 0 ? TerrainCull.T_HIZ : 0);
    }

    /** the legacy arena-line grammar: tech = TerrainCull bits ({@link #legacyTech}) */
    public String statsLine(int view, int techniques) {
        long[] l = this.last[view];
        long kept = l[S_DRAWN1] < 0 ? -1 : l[S_DRAWN1] + l[S_DRAWN2];
        return "gpu cull tech " + legacyTech(techniques) + " (graph) kept " + kept + "/" + l[S_CANDIDATES] + " frustum " + l[S_FRUSTUM]
                + " horizon " + l[S_HORIZON] + " facing " + l[S_FACING] + " screen " + l[S_SCREEN]
                + " hiz " + (this.minmax ? "minmax" : "shader") + " culled " + l[S_HIZ] + " retest drew " + l[S_DRAWN2] + " flagged " + l[S_FLAGGED];
    }

    // ------------------------------------------------------------------------------------------------ per frame

    /**
     * Host side of a frame of {@code v} on {@code slot}, before the graph records (the slot's last frame has finished).
     * {@code records} / {@code cmdIn}: the caller's record buffer and per-layer command buffer (bindings 1, 2); {@code count}
     * records are tested. Returns false when the pyramid was (re)made this frame (pass 1 ran without Hi-Z; its contents
     * are undefined until the build): the owner then keeps {@code v.prevValid} false for this frame.
     */
    public boolean beginFrame(VkCommandBuffer cb, int slot, int view, CullView v, long records, long cmdIn, int count, int segments) {
        return beginFrame(cb, slot, view, v, records, cmdIn, 0L, count, segments);
    }

    /** slice 4: with this frame's horizon table ({@code horizon}: a buffer of HorizonTable.BYTES; 0 = none) */
    public boolean beginFrame(VkCommandBuffer cb, int slot, int view, CullView v, long records, long cmdIn, long horizon, int count, int segments) {
        boolean fresh = prepare(cb, slot, view, v.depthW, v.depthH);
        writeFrame(slot, view, v, records, cmdIn, horizon, count, segments, this.frameSerial[view]);
        return !fresh;
    }

    /**
     * , first half of {@link #beginFrame} (the game: frame start, before the graph executor begins, the
     * slot's last frame finished): reads + zeroes the slot's statistics, (re)creates the pyramid for a {@code depthW} x
     * {@code depthH} depth (one prepare barrier on a new one), zero-fills new device-local outputs; the view does not cull
     * until {@link #writeFrame}. Returns true when the pyramid is new (contents undefined: pass 1 without Hi-Z).
     */
    public boolean prepare(VkCommandBuffer cb, int slot, int view, int depthW, int depthH) {
        int k = sv(slot, view);
        long sp = this.stats.ptr + (long) k * STATS_BYTES;
        long[] l = this.last[view];
        if (MemoryUtil.memGetInt(sp + 28) != 0) // the slot ran a frame: its statistics are final now
            for (int i = 0; i < STATS; i++) l[i] = MemoryUtil.memGetInt(sp + i * 4L) & 0xFFFFFFFFL;
        MemoryUtil.memSet(sp, 0, STATS_BYTES);
        if (!this.zeroed) zeroDeviceLocal(cb);
        HiZPyramid p = this.hiz[view];
        boolean fr = p.ensure(depthW, depthH);
        if (fr) p.prepare(cb);
        this.fresh[view] |= fr;
        this.frameCount[view] = 0;
        this.frameSegments[view] = 0;
        this.framePrev[view] = false;
        return fr;
    }

    /**
     * , second half of {@link #beginFrame} (host only; the game: at BEFORE_TERRAIN, before the slot's
     * graph passes record): the view's parameters for {@code count} records in {@code segments} segments (> 0: the passes record;
     * the params are host memory read at execution; the segment table is in {@code records} at index capacity) and the slot's
     * sets when a bound handle changed. Clears {@code v.prevValid} after a pyramid (re)creation or a refused build.
     */
    public void writeFrame(int slot, int view, CullView v, long records, long cmdIn, int count, int segments, long serial) {
        writeFrame(slot, view, v, records, cmdIn, 0L, count, segments, serial);
    }

    /**
     * slice 4: {@code horizon} = this frame's horizon table (a buffer of HorizonTable.BYTES the caller wrote before the submit;
     * 0 = none: the horizon test stays off even when {@code v} asks for it, binding 7 then points at {@code records})
     */
    public void writeFrame(int slot, int view, CullView v, long records, long cmdIn, long horizon, int count, int segments, long serial) {
        if (count > this.capacity) throw new IllegalArgumentException("section cull: " + count + " records > capacity " + this.capacity);
        if (segments < 0 || segments > this.capacity || segments > MAX_DISPATCH || (count > 0) != (segments > 0))
            throw new IllegalArgumentException("section cull: " + segments + " segments for " + count + " records");
        int k = sv(slot, view);
        MemoryUtil.memPutInt(this.stats.ptr + (long) k * STATS_BYTES + 28, 1); // stats[7]: "this slot recorded a frame" (the shader never touches it)
        HiZPyramid p = this.hiz[view];
        if (this.fresh[view] || this.pyrBad[view]) v.prevValid = false;
        this.fresh[view] = false;
        this.pyrBad[view] = false;
        this.frameCount[view] = count;
        this.frameSegments[view] = segments;
        this.frameSerial[view] = serial;
        writeParams(this.params.ptr + (long) k * PARAMS_BYTES, v, p, count, segments, horizon != 0L);
        this.framePrev[view] = this.framePrevNext && v.kind != CullView.Kind.SHADOW;
        long hv = p.fullView(), hb = horizon != 0L ? horizon : records;
        if (this.setRecords[slot][view] != records || this.setCmdIn[slot][view] != cmdIn || this.setHizView[slot][view] != hv || this.setHizGen[slot][view] != p.generation()
                || this.setHorizon[slot][view] != hb) {
            writeSets(slot, view, records, cmdIn, hb, p);
            this.setHorizon[slot][view] = hb;
            this.setRecords[slot][view] = records;
            this.setCmdIn[slot][view] = cmdIn;
            this.setHizView[slot][view] = hv;
            this.setHizGen[slot][view] = p.generation();
        }
    }

    /** this frame's record count of {@code view} (0: not culling this frame; the graph pass bodies record nothing) */
    public int frameCount(int view) {
        return this.frameCount[view];
    }

    /** slice 3: this frame's segment count of {@code view} (the passes dispatch one workgroup per segment) */
    public int frameSegments(int view) {
        return this.frameSegments[view];
    }

    public long frameSerial(int view) {
        return this.frameSerial[view];
    }

    /**
     * THIS frame's pyramid of {@code view} is built: the view culls this frame and cull.hiz recorded a build with this
     * frame's serial (not refused, not skipped as a frustum-only frame). Record time: true only after cull.hiz's body ran (a
     * consumer asks inside a pass body declared after it, MainGraph.HookPoint.AFTER_HIZ). False = treat everything as unoccluded.
     */
    public boolean builtThisFrame(int view) {
        return this.frameCount[view] > 0 && (mutateBuilt || this.hiz[view].builtSerial == this.frameSerial[view]);
    }

    /**
     * this frame's pass 1 of {@code view} judges with LAST frame's pyramid (the F_PREV flag its params carry): false on
     * the first culled frame, after a camera cut (the owner cleared CullView.prevValid), after a refused build or a pyramid
     * (re)creation, on a pyramid of the other convention, and on a frame that does not cull. Host, after {@link #writeFrame}.
     */
    public boolean previousValid(int view) {
        return this.frameCount[view] > 0 && this.framePrev[view];
    }

    /** tests (CullGraph.bind): this frame's count, segments and serial without {@link #writeFrame} */
    void setFrame(int view, int count, int segments, long serial) {
        this.frameCount[view] = count;
        this.frameSegments[view] = segments;
        this.frameSerial[view] = serial;
    }

    private boolean zeroed;

    /**
     * Once per instance (rule: a new GPU buffer is zero-filled before anything reads it): device-local outputs get a
     * fill + one barrier before the first graph frame; host-visible ones were memset at creation.
     */
    private void zeroDeviceLocal(VkCommandBuffer cb) {
        this.zeroed = true;
        boolean any = false;
        for (Buf b : new Buf[]{this.out1, this.out2, this.vis})
            if (b.ptr == 0 && !(this.pass1Only && b == this.out2)) { // slice 4: out2 aliases out1 (one fill: no WAW)
                vkCmdFillBuffer(cb, b.buffer, 0, VK_WHOLE_SIZE, 0);
                any = true;
            }
        if (!any) return;
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, 0, mb, null, null);
        }
    }

    private boolean framePrevNext;

    private void writeParams(long a, CullView v, HiZPyramid p, int count, int segments, boolean horizon) {
        for (int i = 0; i < 16; i++) MemoryUtil.memPutFloat(a + i * 4L, v.mvp[i]);
        for (int i = 0; i < 16; i++) MemoryUtil.memPutFloat(a + 64 + i * 4L, v.prevMvp[i]);
        putF(a + 128, v.prevShiftX, v.prevShiftY, v.prevShiftZ, 0);
        putF(a + 144, v.camFracX, v.camFracY, v.camFracZ, 0);
        putI(a + 160, v.camSecX, v.camSecY, v.camSecZ, 0);
        putF(a + 176, v.vpX, v.vpY, v.vpW, v.vpH);
        int flags = (v.prevValid ? F_PREV : 0) | (v.reversed() ? F_REVERSED : 0) | ((v.techniques & CullView.T_HIZ) != 0 ? F_HIZ : 0)
                | ((v.techniques & CullView.T_FRUSTUM) != 0 ? F_FRUSTUM : 0) | (v.mutateCenter ? F_CENTER : 0);
        if (!mutateConvention && v.reversed() != p.reversed()) flags &= ~(F_HIZ | F_PREV); // a pyramid of the other convention: no Hi-Z (never a wrong cull)
        this.framePrevNext = (flags & F_PREV) != 0 && (flags & F_HIZ) != 0; // previousValid (no Hi-Z: nothing judged with it)
        if (mutateKeep) flags |= F_NOKEEP;
        if (mutateBoxRaw) flags |= F_BOXRAW;
        // slice 3: screen size and facing judge THIS frame's view only; facing is off under a displacement margin (TerrainCull.displaced:
        // displaced geometry leaves its facing planes)
        if ((v.techniques & CullView.T_SCREEN) != 0) flags |= F_SCREEN;
        if ((v.techniques & CullView.T_FACING) != 0 && v.marginBlocks <= 0f) flags |= F_FACING;
        if (this.fixedCount) flags |= F_TAIL;
        if (mutateOrder) flags |= F_M_ORDER;
        if (mutateCount) flags |= F_M_COUNT;
        if (mutateFacing) flags |= F_M_FACING;
        if (mutateScreen) flags |= F_M_SCREEN;
        // slice 4: the horizon judges THIS frame's camera against the table the caller built for it; off under a displacement margin
        // (TerrainCull.displaced: displaced geometry leaves its box's elevation range)
        if (horizon && (v.techniques & CullView.T_HORIZON) != 0 && v.marginBlocks <= 0f) flags |= F_HORIZON;
        if (mutateHorizon) flags |= F_M_HORIZON;
        if (v.kind == CullView.Kind.SHADOW) { // slice 4: the legacy light-box test and nothing else (no pyramid, no camera-based test)
            flags = (flags & (F_FRUSTUM | F_TAIL | F_NOKEEP | F_BOXRAW | F_M_ORDER | F_M_COUNT)) | F_ORTHO;
            if (mutateOrtho) flags |= F_M_ORTHO;
        }
        putI(a + 192, p.width0(), p.height0(), p.levels(), flags);
        putF(a + 208, v.depthW, v.depthH, v.slackAbs(), CullView.HIZ_MARGIN_PX + v.marginPx);
        putF(a + 224, v.slackRel(), CullView.BOX_PAD + v.marginBlocks, v.marginPx, v.marginBlocks);
        putI(a + 240, count, this.layers, this.capacity, segments);
    }

    /** test mutation (sectionCullReplay -Psc.mutate=convention): drop the convention guard of writeParams */
    public static volatile boolean mutateConvention;
    /** test mutations (sectionCullReplay -Psc.mutate=keep|boxraw, slice 2): KEEP records tested; box fields without offsets */
    public static volatile boolean mutateKeep, mutateBoxRaw;
    /** test mutations (slice 3, -Psc.mutate=order|count|facing|screen): compaction reversed / count one short / facing sides swapped / screen rectangle shrunk */
    public static volatile boolean mutateOrder, mutateCount, mutateFacing, mutateScreen;
    /** test mutations (slice 4): the horizon ignores the occluder's top (-Psc.mutate=horizon); the light-box test on the box centre (-Pshc.mutate=ortho) */
    public static volatile boolean mutateHorizon, mutateOrtho;
    /** test mutation (cullHookReplay -Pch.mutate=built): builtThisFrame ignores the build's serial */
    public static volatile boolean mutateBuilt;
    /**
     * slice 3: the device has no drawIndirectCount: the passes zero each segment's tail so a fixed-count vkCmdDrawIndexedIndirect
     * of the segment draws exactly the kept commands (set once, before the first frame).
     */
    public boolean fixedCount;

    private static void putF(long a, float x, float y, float z, float w) {
        MemoryUtil.memPutFloat(a, x);
        MemoryUtil.memPutFloat(a + 4, y);
        MemoryUtil.memPutFloat(a + 8, z);
        MemoryUtil.memPutFloat(a + 12, w);
    }

    private static void putI(long a, int x, int y, int z, int w) {
        MemoryUtil.memPutInt(a, x);
        MemoryUtil.memPutInt(a + 4, y);
        MemoryUtil.memPutInt(a + 8, z);
        MemoryUtil.memPutInt(a + 12, w);
    }

    /** rewrites both sets of (slot, view); only when a bound handle changed (a grown arena, a new pyramid) */
    private void writeSets(int slot, int view, long records, long cmdIn, long horizon, HiZPyramid p) {
        int k = sv(slot, view);
        long outBytes = outStride(this.layers, this.capacity); // commands + counts (slice 3)
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(16, s);
            for (int pass = 0; pass < 2; pass++) {
                long set = this.sets[slot][view][pass];
                int o = pass * 8;
                wr.get(o).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                        .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(this.params.buffer).offset((long) k * PARAMS_BYTES).range(PARAMS_BYTES));
                storage(s, wr.get(o + 1), set, 1, records, 0, VK_WHOLE_SIZE);
                storage(s, wr.get(o + 2), set, 2, cmdIn, 0, VK_WHOLE_SIZE);
                Buf out = pass == 0 ? this.out1 : this.out2;
                storage(s, wr.get(o + 3), set, 3, out.buffer, outOffset(slot, view, 0), outBytes);
                storage(s, wr.get(o + 4), set, 4, this.vis.buffer, visOffset(slot, view), (long) this.capacity * 4);
                storage(s, wr.get(o + 5), set, 5, this.stats.buffer, (long) k * STATS_BYTES, STATS_BYTES);
                wr.get(o + 6).sType$Default().dstSet(set).dstBinding(6).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(p.sampler()).imageView(p.fullView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                storage(s, wr.get(o + 7), set, 7, horizon, 0, VK_WHOLE_SIZE); // slice 4: the table, or the records (never read: F_HORIZON off)
            }
            vkUpdateDescriptorSets(this.device, wr, null);
        }
    }

    private static void storage(MemoryStack s, VkWriteDescriptorSet w, long set, int binding, long buffer, long off, long range) {
        w.sType$Default().dstSet(set).dstBinding(binding).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(buffer).offset(off).range(range));
    }

    /** graph pass {@code cull.p1}: no barriers (declared accesses); one workgroup per segment */
    public void recordPass1(VkCommandBuffer cb, int slot, int view, int segments) {
        dispatch(cb, this.p1, this.sets[slot][view][0], segments);
    }

    /** graph pass {@code cull.hiz}: the pyramid from the depth the pass-1 draws wrote ({@code depthLayout}: as the graph left it) */
    public void recordBuild(VkCommandBuffer cb, int slot, int view, long serial, long depthView, int depthLayout, int w, int h) {
        if (!testRefuseBuild && this.hiz[view].build(cb, slot, serial, depthView, depthLayout, w, h)) return;
        // review: a refused build (size / view / layout mismatch) leaves last frame's pyramid: pass 2 must not judge with it, so
        // it draws every flagged record (the params are host memory read at execution: written here, before the submit)
        long a = this.params.ptr + (long) sv(slot, view) * PARAMS_BYTES + 204;
        MemoryUtil.memPutInt(a, MemoryUtil.memGetInt(a) | F_NOPYR);
        this.pyrBad[view] = true;
        this.buildRefused++;
    }

    /** builds HiZPyramid refused (tests; 0 in a correct frame flow) */
    public long buildRefused;
    /** test switch (cullHookReplay): every build is refused as HiZPyramid.build refuses one (size / view / layout mismatch) */
    public static volatile boolean testRefuseBuild;

    /** graph pass {@code cull.p2}; one workgroup per segment */
    public void recordPass2(VkCommandBuffer cb, int slot, int view, int segments) {
        dispatch(cb, this.p2, this.sets[slot][view][1], segments);
    }

    private void dispatch(VkCommandBuffer cb, long pipe, long set, int segments) {
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
        MemoryUtil.memPutLong(this.setArg, set);
        nvkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipelineLayout, 0, 1, this.setArg, 0, 0L);
        if (segments > 0) vkCmdDispatch(cb, segments, 1, 1);
    }

    /** the GPU must be idle for this view's pyramid (destroyed now); the rest goes through the deferred queue */
    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        VkDevice d = this.device;
        for (HiZPyramid p : this.hiz) p.destroyNow();
        long l = this.setLayout, pl = this.pipelineLayout, po = this.pool, a = this.p1, b = this.p2;
        Buf[] bufs = this.pass1Only ? new Buf[]{this.params, this.out1, this.vis, this.stats} : new Buf[]{this.params, this.out1, this.out2, this.vis, this.stats};
        long arg = this.setArg;
        this.deferred.later(() -> {
            dev.elemore.vulkrow.gpu.pipe.ServicePipes.destroy(d, a); // shared service handles under rw pipes=graph (review)
            dev.elemore.vulkrow.gpu.pipe.ServicePipes.destroy(d, b);
            vkDestroyDescriptorPool(d, po, null);
            vkDestroyPipelineLayout(d, pl, null);
            vkDestroyDescriptorSetLayout(d, l, null);
            for (Buf x : bufs) {
                vkDestroyBuffer(d, x.buffer, null);
                vkFreeMemory(d, x.memory, null);
                TerrainCull.EXTERNAL.accept(-x.memBytes);
            }
            MemoryUtil.nmemFree(arg);
        });
    }
}
