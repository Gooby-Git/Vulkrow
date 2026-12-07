package dev.elemore.vulkrow.frame.vk;

import dev.elemore.vulkrow.perf.BindStats;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * how graph shaders reach their images, behind one thin interface (nav_bind.glsl is its shader side),
 * so a later backend (VK_EXT_descriptor_heap) slots in without touching a pass:
 * <ul>
 *   <li>{@link Bindless}: ONE global set for the whole graph (binding 0: {@value #SAMPLED} sampled images, binding 1:
 *       {@value #STORAGE} storage images), update-after-bind + partially bound; an image view gets a heap index the first
 *       time it is used and keeps it until {@link #forget}; a pass passes its indices in the push block. The set is bound
 *       once per command buffer and bind point.</li>
 *   <li>{@link Classic}: one small set per pass and frame slot (2 sampled + 2 storage), from a pool reset when the frame
 *       slot comes round again; literal indices in the shader. Core Vulkan 1.0.</li>
 * </ul>
 * Both share one pipeline layout shape: set 0 + a 128-byte push range for vertex, fragment and compute.
 */
public abstract class ResourceHeap implements AutoCloseable {
    // one plan switch keeps the old transients' slots until the frames in flight are done while the new
    // plan registers its own (main plan = sky + nort + post: ~30 storage views); the descriptorIndexing minimum limits are 500k
    public static final int SAMPLED = 256, STORAGE = 128, PUSH_BYTES = 128;
    public static final int PUSH_STAGES = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_COMPUTE_BIT;

    /** one image a pass binds: view + the layout it is in while the pass runs */
    public record Img(long view, int layout) {}

    protected final NavDevice dev;
    protected long setLayout, pipelineLayout, sampler;

    protected ResourceHeap(NavDevice dev) {
        this.dev = dev;
        try (MemoryStack s = MemoryStack.stackPush()) {
            var p = s.mallocLong(1);
            check(vkCreateSampler(dev.device, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0), null, p), "nav sampler");
            sampler = p.get(0);
        }
    }

    public static ResourceHeap create(NavDevice dev, int framesInFlight) {
        ResourceHeap h = dev.bindless ? new Bindless(dev) : new Classic(dev, framesInFlight);
        h.framesInFlight = Math.max(1, framesInFlight);
        return h;
    }

    // frame API addition (proposed): the WIDE pass binding, created on first use
    private int framesInFlight = 1;
    private volatile WideBinding wide;

    /** the WIDE pass binding of this heap (created on first use; thread safe: prewarm workers build its pipelines) */
    public WideBinding wide() {
        WideBinding w = wide;
        if (w == null) synchronized (this) {
            if ((w = wide) == null) wide = w = new WideBinding(dev, sampler, framesInFlight);
        }
        return w;
    }

    /** the frame slot came round for the WIDE sets too (GraphExecutor calls it beside {@link #beginFrame}) */
    public final void beginFrameWide(int frameSlot) {
        WideBinding w = wide;
        if (w != null) w.beginFrame(frameSlot);
    }

    /** someone bound another set 0 (a WIDE pass): the next heap bind binds the heap's set again */
    public void invalidateBinding() {}

    public long pipelineLayout() {
        return pipelineLayout;
    }

    protected void makePipelineLayout(MemoryStack s) {
        var p = s.mallocLong(1);
        VkPushConstantRange.Buffer pc = VkPushConstantRange.calloc(1, s).stageFlags(PUSH_STAGES).offset(0).size(PUSH_BYTES);
        check(vkCreatePipelineLayout(dev.device, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(setLayout))
                .pPushConstantRanges(pc), null, p), "nav pipeline layout");
        pipelineLayout = p.get(0);
    }

    /**
     * Binds the pass's images for the next draw/dispatch and writes their indices into {@code push} bytes 0..15
     * (sampled 0..1, storage 2..3). {@code frameSlot}: the frame-in-flight slot whose earlier use is finished.
     */
    public abstract void bind(VkCommandBuffer cb, int bindPoint, int frameSlot, Img[] sampled, Img[] storage, ByteBuffer push);

    /** the frame slot came round: per-frame resources of that slot may be reused (classic pools) */
    public void beginFrame(int frameSlot) {}

    /** the view is about to be destroyed: its indices are free again once frames in flight are done */
    public void forget(long view) {}

    @Override
    public void close() {
        if (wide != null) wide.close();
        vkDestroyPipelineLayout(dev.device, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(dev.device, setLayout, null);
        vkDestroySampler(dev.device, sampler, null);
    }

    // ------------------------------------------------------------------------------------------------------- bindless

    public static final class Bindless extends ResourceHeap {
        private final long pool, set;
        private final Map<Img, Integer> sampledIdx = new HashMap<>(), storageIdx = new HashMap<>();
        private final java.nio.LongBuffer setArg = org.lwjgl.system.MemoryUtil.memAllocLong(1);
        private final ArrayDeque<Integer> freeSampled = new ArrayDeque<>(), freeStorage = new ArrayDeque<>();
        private VkCommandBuffer boundCb;
        private int boundPoints;

        Bindless(NavDevice dev) {
            super(dev);
            try (MemoryStack s = MemoryStack.stackPush()) {
                VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, s);
                b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SAMPLED).stageFlags(PUSH_STAGES);
                b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(STORAGE).stageFlags(PUSH_STAGES);
                int f = VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT | VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT
                        | VK_DESCRIPTOR_BINDING_UPDATE_UNUSED_WHILE_PENDING_BIT;
                VkDescriptorSetLayoutBindingFlagsCreateInfo flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(s).sType$Default()
                        .pBindingFlags(s.ints(f, f));
                var p = s.mallocLong(1);
                check(vkCreateDescriptorSetLayout(dev.device, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pNext(flags.address())
                        .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT).pBindings(b), null, p), "nav bindless layout");
                setLayout = p.get(0);
                VkDescriptorPoolSize.Buffer sz = VkDescriptorPoolSize.calloc(2, s);
                sz.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SAMPLED);
                sz.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(STORAGE);
                check(vkCreateDescriptorPool(dev.device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default()
                        .flags(VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT).maxSets(1).pPoolSizes(sz), null, p), "nav bindless pool");
                pool = p.get(0);
                check(vkAllocateDescriptorSets(dev.device, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool)
                        .pSetLayouts(s.longs(setLayout)), p), "nav bindless set");
                set = p.get(0);
                makePipelineLayout(s);
            }
            for (int i = 0; i < SAMPLED; i++) freeSampled.add(i);
            for (int i = 0; i < STORAGE; i++) freeStorage.add(i);
        }

        private int index(Img img, boolean storage) {
            Map<Img, Integer> m = storage ? storageIdx : sampledIdx;
            Integer i = m.get(img);
            if (i != null) return i;
            ArrayDeque<Integer> free = storage ? freeStorage : freeSampled;
            if (free.isEmpty()) throw new IllegalStateException("nav bindless heap full (" + (storage ? STORAGE + " storage" : SAMPLED + " sampled") + ")");
            int idx = free.poll();
            try (MemoryStack s = MemoryStack.stackPush()) { // a free slot is unused by every pending command buffer
                VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, s).imageView(img.view()).imageLayout(img.layout())
                        .sampler(storage ? VK_NULL_HANDLE : sampler);
                VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, s).sType$Default().dstSet(set).dstBinding(storage ? 1 : 0)
                        .dstArrayElement(idx).descriptorCount(1).descriptorType(storage ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(ii);
                vkUpdateDescriptorSets(dev.device, w, null);
                BindStats.inc(BindStats.NAV_BINDLESS, BindStats.UPDATES); // counters
                BindStats.inc(BindStats.NAV_BINDLESS, BindStats.WRITES);
            }
            m.put(img, idx);
            return idx;
        }

        @Override
        public void bind(VkCommandBuffer cb, int bindPoint, int frameSlot, Img[] sampled, Img[] storage, ByteBuffer push) {
            for (int i = 0; i < 2; i++) push.putInt(i * 4, sampled != null && i < sampled.length && sampled[i] != null ? index(sampled[i], false) : 0);
            for (int i = 0; i < 2; i++) push.putInt(8 + i * 4, storage != null && i < storage.length && storage[i] != null ? index(storage[i], true) : 0);
            int bit = bindPoint == VK_PIPELINE_BIND_POINT_COMPUTE ? 2 : 1;
            if (cb != boundCb) {
                boundCb = cb;
                boundPoints = 0;
            }
            if ((boundPoints & bit) == 0) { // once per pass and bind point (GraphExecutor.step invalidates: foreign set 0 binds)
                setArg.put(0, set); // no stack LongBuffer wrapper per command buffer (57 B/frame)
                vkCmdBindDescriptorSets(cb, bindPoint, pipelineLayout, 0, setArg, null);
                BindStats.inc(BindStats.NAV_BINDLESS, BindStats.BINDS);
                boundPoints |= bit;
            }
        }

        /** the next record call rebinds (someone else's pipeline layout was bound in between: game frame) */
        @Override
        public void invalidateBinding() {
            boundCb = null;
        }

        @Override
        public void forget(long view) {
            for (Map<Img, Integer> m : java.util.List.of(sampledIdx, storageIdx)) {
                boolean storage = m == storageIdx;
                m.entrySet().removeIf(e -> {
                    if (e.getKey().view() != view) return false;
                    int idx = e.getValue();
                    dev.deferFree(() -> (storage ? freeStorage : freeSampled).add(idx));
                    return true;
                });
            }
        }

        public int used() {
            return sampledIdx.size() + storageIdx.size();
        }

        @Override
        public void close() {
            vkDestroyDescriptorPool(dev.device, pool, null);
            org.lwjgl.system.MemoryUtil.memFree(setArg);
            super.close();
        }
    }

    // ------------------------------------------------------------------------------------------------------- classic

    public static final class Classic extends ResourceHeap {
        private final long[] pools;
        private static final int SETS_PER_FRAME = 64;

        Classic(NavDevice dev, int framesInFlight) {
            super(dev);
            pools = new long[Math.max(1, framesInFlight)];
            try (MemoryStack s = MemoryStack.stackPush()) {
                VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, s);
                b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2).stageFlags(PUSH_STAGES);
                b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2).stageFlags(PUSH_STAGES);
                var p = s.mallocLong(1);
                check(vkCreateDescriptorSetLayout(dev.device, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, p), "nav classic layout");
                setLayout = p.get(0);
                VkDescriptorPoolSize.Buffer sz = VkDescriptorPoolSize.calloc(2, s);
                sz.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2 * SETS_PER_FRAME);
                sz.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2 * SETS_PER_FRAME);
                for (int i = 0; i < pools.length; i++) {
                    check(vkCreateDescriptorPool(dev.device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(SETS_PER_FRAME).pPoolSizes(sz), null, p),
                            "nav classic pool");
                    pools[i] = p.get(0);
                }
                makePipelineLayout(s);
            }
        }

        @Override
        public void beginFrame(int frameSlot) {
            vkResetDescriptorPool(dev.device, pools[Math.floorMod(frameSlot, pools.length)], 0);
        }

        // native scratch of bind(), made once (LWJGL struct wrappers per call were ~360 B per bind); filled through
        // the structs' addresses as WideBinding does. Same descriptor writes as before: both elements of each array.
        private final VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc();
        private final java.nio.LongBuffer layoutArg = org.lwjgl.system.MemoryUtil.memAllocLong(1), setArg = org.lwjgl.system.MemoryUtil.memAllocLong(1);
        private final VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4);
        private final VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(4);
        private boolean scratchReady;

        @Override
        public void bind(VkCommandBuffer cb, int bindPoint, int frameSlot, Img[] sampled, Img[] storage, ByteBuffer push) {
            push.putInt(0, 0).putInt(4, 1).putInt(8, 0).putInt(12, 1);
            if (!scratchReady) { // setLayout is made by the constructor
                layoutArg.put(0, setLayout);
                allocInfo.sType$Default();
                VkDescriptorSetAllocateInfo.ndescriptorSetCount(allocInfo.address(), 1);
                org.lwjgl.system.MemoryUtil.memPutAddress(allocInfo.address() + VkDescriptorSetAllocateInfo.PSETLAYOUTS,
                        org.lwjgl.system.MemoryUtil.memAddress(layoutArg));
                scratchReady = true;
            }
            VkDescriptorSetAllocateInfo.ndescriptorPool(allocInfo.address(), pools[Math.floorMod(frameSlot, pools.length)]);
            check(vkAllocateDescriptorSets(dev.device, allocInfo, setArg), "nav classic set");
            long set = setArg.get(0);
            // both elements of each array are written (unused ones repeat the first): a statically used binding must be complete
            int ns = sampled == null || sampled.length == 0 ? 0 : 2, nw = storage == null || storage.length == 0 ? 0 : 2;
            int k = 0;
            for (int i = 0; i < ns; i++) {
                Img im = i < sampled.length && sampled[i] != null ? sampled[i] : sampled[0];
                write(k++, set, 0, i, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, im, sampler);
            }
            for (int i = 0; i < nw; i++) {
                Img im = i < storage.length && storage[i] != null ? storage[i] : storage[0];
                write(k++, set, 1, i, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, im, VK_NULL_HANDLE);
            }
            if (k > 0) nvkUpdateDescriptorSets(dev.device, k, writes.address(), 0, 0L);
            vkCmdBindDescriptorSets(cb, bindPoint, pipelineLayout, 0, setArg, null);
            // counters: one set allocated, written and bound per raster pass
            BindStats.inc(BindStats.NAV_CLASSIC, BindStats.ALLOCS);
            if (k > 0) BindStats.inc(BindStats.NAV_CLASSIC, BindStats.UPDATES);
            BindStats.add(BindStats.NAV_CLASSIC, BindStats.WRITES, k);
            BindStats.inc(BindStats.NAV_CLASSIC, BindStats.BINDS);
        }

        private void write(int k, long set, int binding, int element, int type, Img im, long samp) {
            long ii = infos.address() + (long) k * VkDescriptorImageInfo.SIZEOF;
            VkDescriptorImageInfo.nsampler(ii, samp);
            VkDescriptorImageInfo.nimageView(ii, im.view());
            VkDescriptorImageInfo.nimageLayout(ii, im.layout());
            long w = writes.address() + (long) k * VkWriteDescriptorSet.SIZEOF;
            VkWriteDescriptorSet.nsType(w, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
            org.lwjgl.system.MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PNEXT, 0L);
            VkWriteDescriptorSet.ndstSet(w, set);
            VkWriteDescriptorSet.ndstBinding(w, binding);
            VkWriteDescriptorSet.ndstArrayElement(w, element);
            VkWriteDescriptorSet.ndescriptorCount(w, 1);
            VkWriteDescriptorSet.ndescriptorType(w, type);
            org.lwjgl.system.MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PIMAGEINFO, ii);
            org.lwjgl.system.MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PBUFFERINFO, 0L);
            org.lwjgl.system.MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PTEXELBUFFERVIEW, 0L);
        }

        @Override
        public void close() {
            allocInfo.free();
            org.lwjgl.system.MemoryUtil.memFree(layoutArg);
            org.lwjgl.system.MemoryUtil.memFree(setArg);
            writes.free();
            infos.free();
            for (long p : pools) vkDestroyDescriptorPool(dev.device, p, null);
            super.close();
        }
    }
}
