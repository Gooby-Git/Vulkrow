package net.vulkanmod.vulkan.shader;

import dev.elemore.vulkrow.perf.BindStats;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.function.Consumer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * how a Blaze3D pipeline's one descriptor set (its UBOs, then its image slots) reaches a draw, in a class a harness can
 * load (no Renderer / DeviceManager statics: the device, the set layout and the resolved per-draw inputs come in as arguments).
 * <ul>
 * <li>{@link Legacy}: VulkanMod's per-pipeline, per-frame descriptor pool, moved from Pipeline.DescriptorSets. A set is rewritten
 * (every binding) whenever a texture or a ring buffer changed since this pipeline's last draw of the frame; the UBOs are
 * UNIFORM_BUFFER_DYNAMIC and their ring offsets go in as dynamic offsets of the per-draw vkCmdBindDescriptorSets. The pool doubles
 * when a frame needs more sets (old pool freed by {@code deferFree}). This is the oracle.</li>
 * <li>{@link Push} ({@code -Dvulkrow.rw.binds=graph}): the set layout is the pipeline layout's push-descriptor set
 * (VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT, core in 1.4) and every draw pushes it with vkCmdPushDescriptorSet: the
 * UBOs become plain UNIFORM_BUFFER descriptors whose ring offset is written in the descriptor (a push set cannot hold dynamic
 * buffers), the images as before. No pools, no sets, no vkUpdateDescriptorSets; the write structs are allocated once per pipeline
 * and patched per draw (no per-draw allocation). Optional texture cache (harness only, see {@link Push#cacheTextures}).</li>
 * </ul>
 * Binding numbers, types, stages and the byte-equal result come from the same {@link Shape}; {@code b3dBindReplay} proves legacy ==
 * push bytes over a GUI-like draw stream with a foreign recorder.
 */
public final class B3dBinds {
    private B3dBinds() {
    }

    /** the pipeline's descriptors in Pipeline order: UBOs (buffers list) then image descriptors */
    public static final class Shape {
        public final int[] uboBinding, uboRange, uboStages;
        public final int[] imgBinding, imgType, imgStages;
        public final boolean[] imgSampler;

        public Shape(int[] uboBinding, int[] uboRange, int[] uboStages, int[] imgBinding, int[] imgType, int[] imgStages, boolean[] imgSampler) {
            this.uboBinding = uboBinding;
            this.uboRange = uboRange;
            this.uboStages = uboStages;
            this.imgBinding = imgBinding;
            this.imgType = imgType;
            this.imgStages = imgStages;
            this.imgSampler = imgSampler;
        }

        public int ubos() {
            return uboBinding.length;
        }

        public int images() {
            return imgBinding.length;
        }

        public int descriptors() {
            return uboBinding.length + imgBinding.length;
        }
    }

    /** the resolved inputs of one draw (reused: the caller overwrites them before each bind) */
    public static final class Draw {
        public final long[] ubBuffer;
        public final int[] ubOffset;
        public final long[] view, sampler;
        public final int[] layout;

        public Draw(Shape s) {
            ubBuffer = new long[s.ubos()];
            ubOffset = new int[s.ubos()];
            view = new long[s.images()];
            sampler = new long[s.images()];
            layout = new int[s.images()];
        }
    }

    public interface Binder {
        void bind(VkCommandBuffer cb, int bindPoint, long pipelineLayout, Draw d);

        /** the frame slot this binder serves starts a new frame (legacy: its sets may be reused) */
        void resetFrame();

        void close();
    }

    /**
     * true when {@code s} can be a push-descriptor set on a device with {@code maxPushDescriptors}: every descriptor counts (arrays are
     * never used by Blaze3D shaders: descriptorCount 1 each).
     */
    public static boolean pushFits(Shape s, int maxPushDescriptors) {
        return s.descriptors() > 0 && s.descriptors() <= maxPushDescriptors;
    }

    /** the set layout (legacy: as Pipeline.createDescriptorSetLayout always made it; push: the push flag and plain UNIFORM_BUFFER UBOs) */
    public static long createSetLayout(VkDevice d, Shape sh, boolean push) {
        try (MemoryStack stack = stackPush()) {
            int n = sh.descriptors();
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(n, stack);
            // legacy indexes the buffer by binding number (Pipeline: bindings.get(ubo.getBinding())): bindings are 0..n-1
            for (int i = 0; i < sh.ubos(); i++)
                bindings.get(sh.uboBinding[i]).binding(sh.uboBinding[i]).descriptorCount(1)
                        .descriptorType(push ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
                        .pImmutableSamplers(null).stageFlags(sh.uboStages[i]);
            for (int i = 0; i < sh.images(); i++)
                bindings.get(sh.imgBinding[i]).binding(sh.imgBinding[i]).descriptorCount(1).descriptorType(sh.imgType[i])
                        .pImmutableSamplers(null).stageFlags(sh.imgStages[i]);
            VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
            if (push) layoutInfo.flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR);
            LongBuffer p = stack.mallocLong(1);
            if (vkCreateDescriptorSetLayout(d, layoutInfo, null, p) != VK_SUCCESS)
                throw new RuntimeException("Failed to create descriptor set layout");
            return p.get(0);
        }
    }

    /** VulkanMod's per-pipeline descriptor pool for one frame slot (moved from Pipeline.DescriptorSets; behaviour unchanged) */
    public static final class Legacy implements Binder {
        private final VkDevice device;
        private final Shape shape;
        private final long setLayout;
        private final Consumer<Runnable> deferFree;
        private int poolSize = 10;
        private long descriptorPool;
        private long[] sets; // upstream VulkanMod 00f3013: heap array (the native buffer leaked on every pool growth)
        private long currentSet;
        private int currentIdx = -1;

        private final long[] boundUBs;
        private final long[] boundView, boundSampler;
        private final int[] boundLayout;
        private final IntBuffer dynamicOffsets;

        public Legacy(VkDevice device, Shape shape, long setLayout, Consumer<Runnable> deferFree) {
            this.device = device;
            this.shape = shape;
            this.setLayout = setLayout;
            this.deferFree = deferFree;
            this.boundView = new long[shape.images()];
            this.boundSampler = new long[shape.images()];
            this.boundLayout = new int[shape.images()];
            this.dynamicOffsets = MemoryUtil.memAllocInt(shape.ubos());
            this.boundUBs = new long[shape.ubos()];
            try (MemoryStack stack = stackPush()) {
                this.createDescriptorPool(stack);
                this.createDescriptorSets();
            }
        }

        @Override
        public void bind(VkCommandBuffer commandBuffer, int bindPoint, long pipelineLayout, Draw d) {
            try (MemoryStack stack = stackPush()) {
                for (int i = 0; i < shape.ubos(); i++) dynamicOffsets.put(i, d.ubOffset[i]);
                this.updateDescriptorSet(stack, d);
                vkCmdBindDescriptorSets(commandBuffer, bindPoint, pipelineLayout, 0, stack.longs(currentSet), dynamicOffsets);
                BindStats.inc(BindStats.B3D, BindStats.BINDS);
            }
        }

        private boolean needsUpdate(Draw d) {
            if (currentIdx == -1)
                return true;
            for (int j = 0; j < shape.images(); ++j)
                if (boundView[j] != d.view[j] || boundSampler[j] != d.sampler[j] || boundLayout[j] != d.layout[j])
                    return true;
            for (int j = 0; j < shape.ubos(); ++j)
                if (this.boundUBs[j] != d.ubBuffer[j])
                    return true;
            return false;
        }

        private void checkPoolSize(MemoryStack stack) {
            if (this.currentIdx >= this.poolSize) {
                this.poolSize *= 2;
                this.createDescriptorPool(stack);
                this.createDescriptorSets();
                this.currentIdx = 0;
            }
        }

        private void updateDescriptorSet(MemoryStack stack, Draw d) {
            if (!needsUpdate(d))
                return;
            this.currentIdx++;
            checkPoolSize(stack);
            this.currentSet = this.sets[this.currentIdx];

            int n = shape.descriptors();
            VkWriteDescriptorSet.Buffer descriptorWrites = VkWriteDescriptorSet.calloc(n, stack);
            int i = 0;
            for (int u = 0; u < shape.ubos(); u++) {
                boundUBs[u] = d.ubBuffer[u];
                VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack);
                bufferInfo.buffer(boundUBs[u]);
                bufferInfo.range(shape.uboRange[u]);
                descriptorWrites.get(i).sType$Default().dstBinding(shape.uboBinding[u]).dstArrayElement(0)
                        .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(1).pBufferInfo(bufferInfo).dstSet(currentSet);
                ++i;
            }
            for (int j = 0; j < shape.images(); ++j) {
                VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, stack);
                imageInfo.imageLayout(d.layout[j]);
                imageInfo.imageView(d.view[j]);
                if (shape.imgSampler[j])
                    imageInfo.sampler(d.sampler[j]);
                descriptorWrites.get(i).sType$Default().dstBinding(shape.imgBinding[j]).dstArrayElement(0)
                        .descriptorType(shape.imgType[j]).descriptorCount(1).pImageInfo(imageInfo).dstSet(currentSet);
                boundView[j] = d.view[j];
                boundSampler[j] = d.sampler[j];
                boundLayout[j] = d.layout[j];
                ++i;
            }
            vkUpdateDescriptorSets(device, descriptorWrites, null);
            BindStats.inc(BindStats.B3D, BindStats.UPDATES);
            BindStats.add(BindStats.B3D, BindStats.WRITES, n);
        }

        private void createDescriptorSets() {
            // Upstream VulkanMod 397186a: the layout array is poolSize longs and poolSize doubles with the draws per frame of this
            // pipeline; on the 64 KB thread MemoryStack a pool of a few thousand sets overflowed it.
            LongBuffer layouts = MemoryUtil.memAllocLong(this.poolSize);
            try (MemoryStack stack = stackPush()) {
                for (int i = 0; i < this.poolSize; ++i) layouts.put(i, setLayout);
                VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                        .descriptorPool(descriptorPool).pSetLayouts(layouts);
                this.sets = new long[this.poolSize];
                int result = dev.elemore.vulkrow.memory.MemoryGuard.check(vkAllocateDescriptorSets(device, allocInfo, this.sets), "vkAllocateDescriptorSets");
                if (result != VK_SUCCESS)
                    throw new RuntimeException("Failed to allocate descriptor sets. Result:" + result);
                BindStats.add(BindStats.B3D, BindStats.ALLOCS, this.poolSize);
            } finally {
                MemoryUtil.memFree(layouts);
            }
        }

        private void createDescriptorPool(MemoryStack stack) {
            int size = shape.descriptors();
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(size, stack);
            int i;
            for (i = 0; i < shape.ubos(); ++i)
                poolSizes.get(i).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(this.poolSize);
            for (; i < size; ++i) // VulkanMod sizes every image slot as a combined image sampler (also a storage image slot)
                poolSizes.get(i).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(this.poolSize);
            VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().pPoolSizes(poolSizes).maxSets(this.poolSize);
            LongBuffer pDescriptorPool = stack.mallocLong(1);
            if (dev.elemore.vulkrow.memory.MemoryGuard.check(vkCreateDescriptorPool(device, poolInfo, null, pDescriptorPool), "vkCreateDescriptorPool") != VK_SUCCESS)
                throw new RuntimeException("Failed to create descriptor pool");
            if (this.descriptorPool != VK_NULL_HANDLE) {
                final long oldDescriptorPool = this.descriptorPool;
                deferFree.accept(() -> vkDestroyDescriptorPool(device, oldDescriptorPool, null));
            }
            this.descriptorPool = pDescriptorPool.get(0);
        }

        @Override
        public void resetFrame() {
            this.currentIdx = -1;
        }

        @Override
        public void close() {
            vkResetDescriptorPool(device, descriptorPool, 0);
            vkDestroyDescriptorPool(device, descriptorPool, null);
            MemoryUtil.memFree(this.dynamicOffsets);
        }
    }

    /**
     * the pipeline's set as its layout's push-descriptor set, pushed on every draw. {@link #cacheTextures} (harness only; the game
     * leaves it off in slice 1): when the images equal the last push into the same command buffer and nothing foreign was recorded
     * since ({@link #foreign()}), push the UBO descriptors alone (partial push: the images keep their pushed values while the layout
     * stays compatible). A cache like this MUST be invalidated by every foreign recorder: b3dBindReplay's negative control shows
     * what happens otherwise.
     */
    public static final class Push implements Binder {
        private final Shape shape;
        private final long fn;
        private final VkWriteDescriptorSet.Buffer writes;
        private final VkDescriptorBufferInfo.Buffer bufInfo;
        private final VkDescriptorImageInfo.Buffer imgInfo;
        public boolean cacheTextures;
        private long cachedCb, cachedLayout;
        private final long[] cView, cSampler;
        private final int[] cLayout;

        public Push(VkDevice device, Shape shape) {
            this.shape = shape;
            this.fn = dev.elemore.vulkrow.vk.VulkrowVk14.functions(device).cmdPushDescriptorSet;
            if (fn == 0) throw new IllegalStateException("vkCmdPushDescriptorSet is not available on this device");
            int n = shape.descriptors();
            writes = VkWriteDescriptorSet.calloc(n);
            bufInfo = VkDescriptorBufferInfo.calloc(Math.max(1, shape.ubos()));
            imgInfo = VkDescriptorImageInfo.calloc(Math.max(1, shape.images()));
            int i = 0;
            for (int u = 0; u < shape.ubos(); u++, i++) {
                bufInfo.get(u).range(shape.uboRange[u]);
                writes.get(i).sType$Default().dstBinding(shape.uboBinding[u]).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                        .pBufferInfo(VkDescriptorBufferInfo.create(bufInfo.address(u), 1));
            }
            for (int j = 0; j < shape.images(); j++, i++)
                writes.get(i).sType$Default().dstBinding(shape.imgBinding[j]).descriptorType(shape.imgType[j]).descriptorCount(1)
                        .pImageInfo(VkDescriptorImageInfo.create(imgInfo.address(j), 1));
            cView = new long[shape.images()];
            cSampler = new long[shape.images()];
            cLayout = new int[shape.images()];
        }

        @Override
        public void bind(VkCommandBuffer cb, int bindPoint, long pipelineLayout, Draw d) {
            for (int u = 0; u < shape.ubos(); u++) {
                long a = bufInfo.address(u);
                VkDescriptorBufferInfo.nbuffer(a, d.ubBuffer[u]);
                VkDescriptorBufferInfo.noffset(a, d.ubOffset[u]);
            }
            int n = shape.descriptors();
            if (cacheTextures && shape.ubos() > 0 && cachedCb == cb.address() && cachedLayout == pipelineLayout && sameImages(d)) {
                n = shape.ubos(); // the UBO writes come first
            } else {
                for (int j = 0; j < shape.images(); j++) {
                    long a = imgInfo.address(j);
                    VkDescriptorImageInfo.nsampler(a, shape.imgSampler[j] ? d.sampler[j] : VK_NULL_HANDLE);
                    VkDescriptorImageInfo.nimageView(a, d.view[j]);
                    VkDescriptorImageInfo.nimageLayout(a, d.layout[j]);
                    cView[j] = d.view[j];
                    cSampler[j] = d.sampler[j];
                    cLayout[j] = d.layout[j];
                }
                cachedCb = cb.address();
                cachedLayout = pipelineLayout;
            }
            JNI.callPJPV(cb.address(), bindPoint, pipelineLayout, 0, n, writes.address(), fn);
            BindStats.inc(BindStats.B3D, BindStats.PUSHES);
            BindStats.add(BindStats.B3D, BindStats.PUSH_WRITES, n);
        }

        private boolean sameImages(Draw d) {
            for (int j = 0; j < shape.images(); j++)
                if (cView[j] != d.view[j] || cSampler[j] != d.sampler[j] || cLayout[j] != d.layout[j]) return false;
            return true;
        }

        /** something else was recorded into the command buffer (another layout bound, other descriptors pushed): push everything next */
        public void foreign() {
            cachedCb = 0;
        }

        @Override
        public void resetFrame() {
            cachedCb = 0;
        }

        @Override
        public void close() {
            writes.free();
            bufInfo.free();
            imgInfo.free();
        }
    }
}
