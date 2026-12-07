package dev.elemore.vulkrow.frame.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.system.MemoryUtil.memPutAddress;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Frame API addition: the WIDE pass binding, for world-segment passes
 * that read more than the heap's 2 sampled + 2 storage images (light.resolve reads three R32_UINT G-buffer words, depth,
 * the shadow mask, GI and the light volume's two buffers). One small set per pass and frame slot on both backends (the
 * Classic scheme), its own set layout and pipeline layout; the push range is the heap's (128 B, same stages), so the push
 * block layout of a pass is free from byte 0 (no heap indices).
 * <pre>
 *   binding 0: COMBINED_IMAGE_SAMPLER x {@value #SAMPLED}   float / depth images   GLSL navW[i]   (nav_wide.glsl)
 *   binding 1: STORAGE_IMAGE x {@value #STORAGE}            rgba16f / rgba8 out    navWOutF16[i] / navWOutU8[i]
 *   binding 2: STORAGE_BUFFER x {@value #BUFFERS}           readonly uint words    navWB[i].w[]
 *   binding 3: COMBINED_IMAGE_SAMPLER x {@value #USAMPLED}  uint images (G-buffer) navWU[i]
 *   binding 4: UNIFORM_BUFFER x 1                           the pass's parameter block (its own std140 struct)
 * </pre>
 * Every element of a kind the pass gives is written (unused ones repeat the first): a statically used binding must be
 * complete. A kind the pass gives nothing for stays unwritten, so the shader must not use it. The heap's own set 0 is
 * re-bound by the next heap bind ({@link ResourceHeap#invalidateBinding}).
 * <p>
 * Fits the binding model: one set per layout, 17 descriptors (under maxPushDescriptors 32),
 * no dynamic-offset buffers, so the set can become the layout's push-descriptor set (vkCmdPushDescriptorSet) without a
 * shader change; pooled sets are used otherwise.
 */
public final class WideBinding implements AutoCloseable {
    public static final int SAMPLED = 6, STORAGE = 2, BUFFERS = 4, USAMPLED = 4, SETS_PER_FRAME = 32;

    private final NavDevice dev;
    private final long sampler;
    private final long[] pools;
    private long setLayout, pipelineLayout;
    // native scratch of bind(), made once (a WIDE pass binds every frame; LWJGL struct wrappers made per call were
    // the No-RT world chain's steady-state allocation). Filled through the structs' addresses: no Java object per call.
    private static final int MAX_WRITES = SAMPLED + USAMPLED + STORAGE + BUFFERS + 1;
    private final VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc();
    private final java.nio.LongBuffer layoutArg = org.lwjgl.system.MemoryUtil.memAllocLong(1), setArg = org.lwjgl.system.MemoryUtil.memAllocLong(1);
    private final VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(MAX_WRITES);
    private final VkDescriptorImageInfo.Buffer imageInfos = VkDescriptorImageInfo.calloc(SAMPLED + USAMPLED + STORAGE);
    private final VkDescriptorBufferInfo.Buffer bufferInfos = VkDescriptorBufferInfo.calloc(BUFFERS + 1);

    WideBinding(NavDevice dev, long sampler, int framesInFlight) {
        this.dev = dev;
        this.sampler = sampler;
        this.pools = new long[Math.max(1, framesInFlight)];
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(5, s);
            b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(SAMPLED).stageFlags(ResourceHeap.PUSH_STAGES);
            b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(STORAGE).stageFlags(ResourceHeap.PUSH_STAGES);
            b.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(BUFFERS).stageFlags(ResourceHeap.PUSH_STAGES);
            b.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(USAMPLED).stageFlags(ResourceHeap.PUSH_STAGES);
            b.get(4).binding(4).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(ResourceHeap.PUSH_STAGES);
            var p = s.mallocLong(1);
            check(vkCreateDescriptorSetLayout(dev.device, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, p), "nav wide layout");
            setLayout = p.get(0);
            VkDescriptorPoolSize.Buffer all = VkDescriptorPoolSize.calloc(4, s);
            all.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount((SAMPLED + USAMPLED) * SETS_PER_FRAME);
            all.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(STORAGE * SETS_PER_FRAME);
            all.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(BUFFERS * SETS_PER_FRAME);
            all.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(SETS_PER_FRAME);
            for (int i = 0; i < pools.length; i++) {
                check(vkCreateDescriptorPool(dev.device, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(SETS_PER_FRAME).pPoolSizes(all), null, p),
                        "nav wide pool");
                pools[i] = p.get(0);
            }
            VkPushConstantRange.Buffer pc = VkPushConstantRange.calloc(1, s).stageFlags(ResourceHeap.PUSH_STAGES).offset(0).size(ResourceHeap.PUSH_BYTES);
            check(vkCreatePipelineLayout(dev.device, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(setLayout))
                    .pPushConstantRanges(pc), null, p), "nav wide pipeline layout");
            pipelineLayout = p.get(0);
        }
        layoutArg.put(0, setLayout);
        allocInfo.sType$Default();
        VkDescriptorSetAllocateInfo.ndescriptorSetCount(allocInfo.address(), 1);
        memPutAddress(allocInfo.address() + VkDescriptorSetAllocateInfo.PSETLAYOUTS, org.lwjgl.system.MemoryUtil.memAddress(layoutArg));
    }

    public long pipelineLayout() {
        return pipelineLayout;
    }

    /** the frame slot came round: its sets may be reused */
    void beginFrame(int frameSlot) {
        vkResetDescriptorPool(dev.device, pools[Math.floorMod(frameSlot, pools.length)], 0);
    }

    /**
     * Allocates, writes and binds one set: {@code sampled} float/depth images, {@code usampled} uint images, {@code storage}
     * write-only images, {@code buffers} whole storage buffers, {@code ubo} the parameter block (VK_NULL_HANDLE: none).
     * Any array may be null.
     */
    public void bind(VkCommandBuffer cb, int bindPoint, int frameSlot, ResourceHeap.Img[] sampled, ResourceHeap.Img[] usampled,
                     ResourceHeap.Img[] storage, long[] buffers, long ubo) {
        int ns = count(sampled, SAMPLED), nu = count(usampled, USAMPLED), nw = count(storage, STORAGE), nb = buffers == null ? 0 : buffers.length;
        if (nb > BUFFERS || nb > 0 && buffers[0] == VK_NULL_HANDLE) throw new IllegalArgumentException("WIDE: " + nb + " buffers (max " + BUFFERS + ", first non-null)");
        // same set, same writes as (one pooled set per call, every element of a given kind written)
        VkDescriptorSetAllocateInfo.ndescriptorPool(allocInfo.address(), pools[Math.floorMod(frameSlot, pools.length)]);
        check(vkAllocateDescriptorSets(dev.device, allocInfo, setArg), "nav wide set");
        long set = setArg.get(0);
        int k = 0, ii = 0, bi = 0;
        if (ns > 0) for (int i = 0; i < SAMPLED; i++) k = image(k, ii++, set, 0, i, pick(sampled, i), true);
        if (nu > 0) for (int i = 0; i < USAMPLED; i++) k = image(k, ii++, set, 3, i, pick(usampled, i), true);
        if (nw > 0) for (int i = 0; i < STORAGE; i++) k = image(k, ii++, set, 1, i, pick(storage, i), false);
        if (nb > 0) for (int i = 0; i < BUFFERS; i++)
            k = buffer(k, bi++, set, 2, i, i < buffers.length && buffers[i] != VK_NULL_HANDLE ? buffers[i] : buffers[0], VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
        if (ubo != VK_NULL_HANDLE) k = buffer(k, bi, set, 4, 0, ubo, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
        if (k > 0) nvkUpdateDescriptorSets(dev.device, k, writes.address(), 0, 0L);
        vkCmdBindDescriptorSets(cb, bindPoint, pipelineLayout, 0, setArg, null);
    }

    /** write {@code k}: one image descriptor (info {@code ii}); returns k + 1 */
    private int image(int k, int ii, long set, int binding, int element, ResourceHeap.Img im, boolean sampledKind) {
        long info = imageInfos.address() + (long) ii * VkDescriptorImageInfo.SIZEOF;
        VkDescriptorImageInfo.nsampler(info, sampledKind ? sampler : VK_NULL_HANDLE);
        VkDescriptorImageInfo.nimageView(info, im.view());
        VkDescriptorImageInfo.nimageLayout(info, im.layout());
        write(k, set, binding, element, sampledKind ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, info, 0L);
        return k + 1;
    }

    /** write {@code k}: one whole-buffer descriptor (info {@code bi}); returns k + 1 */
    private int buffer(int k, int bi, long set, int binding, int element, long buf, int type) {
        long info = bufferInfos.address() + (long) bi * VkDescriptorBufferInfo.SIZEOF;
        VkDescriptorBufferInfo.nbuffer(info, buf);
        VkDescriptorBufferInfo.noffset(info, 0L);
        VkDescriptorBufferInfo.nrange(info, VK_WHOLE_SIZE);
        write(k, set, binding, element, type, 0L, info);
        return k + 1;
    }

    private void write(int k, long set, int binding, int element, int type, long imageInfo, long bufferInfo) {
        long w = writes.address() + (long) k * VkWriteDescriptorSet.SIZEOF;
        VkWriteDescriptorSet.nsType(w, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
        memPutAddress(w + VkWriteDescriptorSet.PNEXT, 0L);
        VkWriteDescriptorSet.ndstSet(w, set);
        VkWriteDescriptorSet.ndstBinding(w, binding);
        VkWriteDescriptorSet.ndstArrayElement(w, element);
        VkWriteDescriptorSet.ndescriptorCount(w, 1);
        VkWriteDescriptorSet.ndescriptorType(w, type);
        memPutAddress(w + VkWriteDescriptorSet.PIMAGEINFO, imageInfo);
        memPutAddress(w + VkWriteDescriptorSet.PBUFFERINFO, bufferInfo);
        memPutAddress(w + VkWriteDescriptorSet.PTEXELBUFFERVIEW, 0L);
    }

    private static int count(ResourceHeap.Img[] a, int max) {
        if (a == null || a.length == 0) return 0;
        if (a.length > max || a[0] == null) throw new IllegalArgumentException("WIDE: " + a.length + " images (max " + max + ", first non-null)");
        return a.length;
    }

    private static ResourceHeap.Img pick(ResourceHeap.Img[] a, int i) {
        return i < a.length && a[i] != null ? a[i] : a[0];
    }

    @Override
    public void close() {
        allocInfo.free();
        org.lwjgl.system.MemoryUtil.memFree(layoutArg);
        org.lwjgl.system.MemoryUtil.memFree(setArg);
        writes.free();
        imageInfos.free();
        bufferInfos.free();
        for (long p : pools) vkDestroyDescriptorPool(dev.device, p, null);
        vkDestroyPipelineLayout(dev.device, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(dev.device, setLayout, null);
    }
}
