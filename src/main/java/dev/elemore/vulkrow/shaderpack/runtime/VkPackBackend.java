package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.perf.PipelineStats;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import dev.elemore.vulkrow.gpu.DynRendering;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_ERROR_OUT_OF_POOL_MEMORY;

/**
 * The Vulkan half of a {@link GpuBackend} shared by the offline replay device ({@link HeadlessVkBackend}, lavapipe) and
 * the in-game backend ({@code VulkrowVkBackend}, Vulkrow's own device): render passes, framebuffers, pipelines, descriptors,
 * barriers, clears, mips, copies, blits, draws and dispatches. Vulkan 1.0 render passes only (Vulkrow's device does not
 * enable dynamic rendering), so the replay runs exactly the code the game runs. Subclasses own the device, memory,
 * the recording command buffer, per-frame descriptor pools and the (deferred) release of objects.
 * <p>
 * Every image the pack owns lives in GENERAL layout (attachment, sampling, storage and transfer all allowed); imported
 * images (the raster path's scene colour / depth) are transitioned to a transfer layout around each blit and returned
 * to the layout they had. {@link #barrier} is one full memory barrier.
 */
public abstract class VkPackBackend implements GpuBackend {

    protected static final int QUAD_STRIDE = 80; // pos vec4, uv vec4, white vec4, zero vec4, int zero ivec4

    /** an image: owned (alloc != null) or imported (alloc == null, layout callbacks) */
    protected static final class Img {
        final ImageDesc d;
        final long image, viewAll, viewMip0;
        final int format, aspect;
        final Object alloc;
        final ImportedLayout imported;
        boolean freed;
        /** generateMips: 0 unknown, 1 blit, 2 draw fallback (no linear blit for the format), -1 none */
        int mipMode;
        /** the depth-only sampling view this backend made of an imported depth/stencil image (0: none); destroyed with the image */
        long ownedView;

        Img(ImageDesc d, long image, long viewAll, long viewMip0, int format, int aspect, Object alloc, ImportedLayout imported) {
            this.d = d;
            this.image = image;
            this.viewAll = viewAll;
            this.viewMip0 = viewMip0;
            this.format = format;
            this.aspect = aspect;
            this.alloc = alloc;
            this.imported = imported;
        }
    }

    /** current layout of an imported image, read and written around transfers */
    public interface ImportedLayout {
        int get();

        void set(int layout);

        /** move the image to its sampling layout (owner's rule, recorded outside every render pass) */
        default void toSampled() {
        }

        /** the owner has uploads for it queued but not recorded yet (game: in-frame batch) */
        default boolean pending() {
            return false;
        }

        /** the frame command buffer samples it now (game: markFrameUse: later uploads this frame follow it) */
        default void noteSampled() {
        }

        /** the owner's sampler for this image (game: VulkanImage.getSampler, read at each descriptor write); 0 = none */
        default long sampler() {
            return 0L;
        }
    }

    /** the device was created with vertexPipelineStoresAndAtomics / fragmentStoresAndAtomics */
    protected abstract boolean vertexStoresEnabled();

    protected abstract boolean fragmentStoresEnabled();

    /** the device was created with geometryShader */
    protected abstract boolean geometryShaderEnabled();

    /** TESS: the device was created with tessellationShader */
    protected abstract boolean tessellationShaderEnabled();

    /** negative control (packFullVkRepro -Pmode=old): create the pipeline whatever the device's store features */
    static boolean skipStoreCheckForTest;

    /**
     * a vertex (fragment) stage that may write a storage image or
     * buffer is only legal with vertexPipelineStoresAndAtomics (fragmentStoresAndAtomics). On a device without the bit
     * the pipeline is refused by name (the executor reports it; the pack path degrades) instead of being created
     * invalid. Every desktop driver in the hw matrix offers both; DeviceManager enables them (DeviceProfile).
     */
    private void storeFeatureCheck(PipelineDesc d) {
        if (skipStoreCheckForTest || d.computeSpirv() != null)
            return;
        if (!vertexStoresEnabled()) {
            List<String> w = new ArrayList<>(dev.elemore.vulkrow.shaderpack.SpirvReflect.writableStorage(d.vertexSpirv()));
            if (d.geometrySpirv() != null)
                w.addAll(dev.elemore.vulkrow.shaderpack.SpirvReflect.writableStorage(d.geometrySpirv()));
            for (byte[] t : new byte[][]{d.tessControlSpirv(), d.tessEvalSpirv()}) // TESS: also pre-raster stages
                if (t != null)
                    w.addAll(dev.elemore.vulkrow.shaderpack.SpirvReflect.writableStorage(t));
            if (!w.isEmpty())
                throw new IllegalStateException(d.id() + ": vertex stage writes " + w + " but the device has no vertexPipelineStoresAndAtomics");
        }
        if (!fragmentStoresEnabled()) {
            List<String> w = dev.elemore.vulkrow.shaderpack.SpirvReflect.writableStorage(d.fragmentSpirv());
            if (!w.isEmpty())
                throw new IllegalStateException(d.id() + ": fragment stage writes " + w + " but the device has no fragmentStoresAndAtomics");
        }
    }

    static final boolean TRACE_BLEND = Boolean.getBoolean("vulkrow.pack.traceBlend");

    /** one texel copied into a small host buffer, decoded when the frame's commands have executed */
    @Override
    public void readTexelAsync(int image, int x, int y, java.util.function.Consumer<float[]> done) {
        Img im = img(image);
        HostBuf st = hostBuffer(16, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        try (MemoryStack s = stackPush()) {
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.imageSubresource().aspectMask(im.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.imageOffset().set(Math.max(0, Math.min(x, im.d.width() - 1)), Math.max(0, Math.min(y, im.d.height() - 1)), 0);
            r.imageExtent().width(1).height(1).depth(1);
            vkCmdCopyImageToBuffer(cmd(), im.image, VK_IMAGE_LAYOUT_GENERAL, st.buffer(), r);
        }
        String fmt = im.d.vkFormat();
        releaseLater(() -> {
            float[] px = TexelCodec.decode(fmt, st.mapped(), 1);
            freeHostBuffer(st);
            done.accept(px);
        });
    }

    /** the device was created with independentBlend (per-attachment blend states) */
    protected abstract boolean independentBlendEnabled();

    /** robust access for this backend's pack pipelines (the game device's decision, or the offline device's) */
    protected dev.elemore.vulkrow.vk.DeviceProfile.PackRobust robustness() {
        return dev.elemore.vulkrow.vk.DeviceProfile.game().packRobustness();
    }

    private static boolean differs(VkPipelineColorBlendAttachmentState a, VkPipelineColorBlendAttachmentState b) {
        return a.blendEnable() != b.blendEnable() || a.srcColorBlendFactor() != b.srcColorBlendFactor() || a.dstColorBlendFactor() != b.dstColorBlendFactor()
                || a.srcAlphaBlendFactor() != b.srcAlphaBlendFactor() || a.dstAlphaBlendFactor() != b.dstAlphaBlendFactor()
                || a.colorBlendOp() != b.colorBlendOp() || a.alphaBlendOp() != b.alphaBlendOp() || a.colorWriteMask() != b.colorWriteMask();
    }

    private final Map<Integer, Boolean> blendableFormats = new HashMap<>();

    /** the format has VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT (optimal tiling); cached per format */
    private boolean blendable(int format) {
        return blendableFormats.computeIfAbsent(format, f -> {
            try (MemoryStack s = stackPush()) {
                VkFormatProperties fp = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(phys(), f, fp);
                return (fp.optimalTilingFeatures() & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT) != 0;
            }
        });
    }

    /** a layout a sampled-image descriptor may name */
    static boolean samplingLayout(int l) {
        return l == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL || l == VK_IMAGE_LAYOUT_GENERAL
                || l == VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL;
    }

    @Override
    public boolean sampleReady(int image) {
        Img im = img(image);
        return im.imported == null || samplingLayout(im.imported.get()) && !im.imported.pending();
    }

    @Override
    public void prepareSample(int image) {
        Img im = img(image);
        if (im.imported == null)
            return;
        if (!samplingLayout(im.imported.get()) || im.imported.pending())
            im.imported.toSampled();
        im.imported.noteSampled();
    }

    @Override
    public void noteSampled(int image) {
        Img im = img(image);
        if (im.imported != null)
            im.imported.noteSampled();
    }

    /** descriptors that named an imported image in a non-sampling layout (a missed prepareSample; logged once) */
    public int unpreparedSamples;

    protected record HostBuf(long buffer, Object alloc, long size, ByteBuffer mapped) {}

    private record Pipe(String id, long pipeline, long layout, long set0, long set1, boolean compute, boolean aux) {
        Pipe(String id, long pipeline, long layout, long set0, long set1, boolean compute) {
            this(id, pipeline, layout, set0, set1, compute, false);
        }
    }

    protected final List<Img> imgs = new ArrayList<>();
    private final List<HostBuf> bufs = new ArrayList<>();
    private final List<Pipe> pipes = new ArrayList<>();
    private final Map<String, Long> samplers = new HashMap<>();
    private HostBuf quad;
    public final List<String> log = new ArrayList<>();

    // ------------------------------------------------------------------------------------------------ subclass

    protected abstract VkDevice device();

    protected abstract VkPhysicalDevice phys();

    protected abstract long pipelineCache();

    /** the command buffer being recorded for this frame */
    protected abstract VkCommandBuffer cmd();

    /** allocate a device image (memory accounted and gated by the subclass); returns {image, allocation object} */
    /** {@code dims}: 1, 2 or 3 (VK_IMAGE_TYPE_1D/2D/3D from {@link ImageDesc#dims}) */
    protected abstract Object[] allocImage(ImageDesc d, int format, int usage, int dims);

    /** release an owned image + its views; deferred until no in-flight frame uses it (in game) */
    protected abstract void releaseImage(long image, Object alloc, long[] views);

    /** release framebuffers / other handles after in-flight frames */
    protected abstract void releaseLater(Runnable r);

    protected abstract HostBuf hostBuffer(long size, int usage);

    protected abstract void freeHostBuffer(HostBuf b);

    /** free after the current frame has executed */
    protected abstract void freeHostBufferAfterFrame(HostBuf b);

    protected abstract long descriptorPool();

    /** the current pool is full: switch {@link #descriptorPool} to a fresh one for this frame; false = cannot */
    protected boolean descriptorPoolExhausted() {
        return false;
    }

    /**
     * the fullscreen quad as Iris draws it, vertex for vertex. Iris FullScreenQuadRenderer builds a QUADS mesh
     * (0,0) (1,0) (1,1) (0,1) with uv = position, drawn through vanilla's sequential quad index buffer (RenderSystem
     * sharedSequentialQuad: 0 1 2, 2 3 0), so the diagonal runs (0,0)-(1,1); GL's default provoking vertex is the LAST one
     * (radeonsi PA_SU_SC_MODE_CNTL.PROVOKING_VTX_LAST = !flatshade_first, RADV sets it only for VK_PROVOKING_VERTEX_MODE_LAST),
     * and AMD flat shading reads P0, so the hardware must put the provoking vertex at P0, which is also the base of smooth
     * interpolation (inferred, not documented: hence the switch below). Vulkrow used a strip (0,0) (1,0) (0,1) (1,1): the other diagonal and other base vertices, which moved the
     * interpolated texcoord by an ulp on most pixels; Bliss hashes texcoord (lib/color_dither.glsl nrand(texcoord):
     * fract(sin(dot)) * 43758) in its final dithers, so the ulp became +-2 levels of white noise on every pose (nether MAE
     * 0.93 of pure noise, equal-pixel rate split by triangle). Mode (-Dvulkrow.pack.quad): {@code iris} (default) = Iris's
     * triangles, each rotated so its GL last vertex comes first (Vulkan's default first-vertex convention then gives the
     * same P0); {@code iris-first} = the same triangles unrotated; {@code strip} = the old strip.
     */
    static final String QUAD_MODE = System.getProperty("vulkrow.pack.quad", "iris");

    /** the fullscreen vertices (u, v; position = uv) in draw order for a quad mode; 6 = triangle list, 4 = strip */
    static float[][] quadVertices(String mode) {
        float[][] c = {{0, 0}, {1, 0}, {1, 1}, {0, 1}}; // Iris's QUADS vertex order
        int[] idx = switch (mode) {
            case "strip" -> new int[]{0, 1, 3, 2};
            case "iris-first" -> new int[]{0, 1, 2, 2, 3, 0};
            default -> new int[]{2, 0, 1, 0, 2, 3}; // (0 1 2) and (2 3 0), last vertex rotated to the front
        };
        float[][] v = new float[idx.length][];
        for (int i = 0; i < idx.length; i++)
            v[i] = c[idx[i]];
        return v;
    }

    static boolean quadStrip() {
        return "strip".equals(QUAD_MODE);
    }

    protected void initQuad() {
        float[][] v = quadVertices(QUAD_MODE);
        quad = hostBuffer((long) v.length * QUAD_STRIDE, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        for (int i = 0; i < v.length; i++) {
            ByteBuffer m = quad.mapped();
            int o = i * QUAD_STRIDE;
            m.putFloat(o, v[i][0]).putFloat(o + 4, v[i][1]).putFloat(o + 8, 0).putFloat(o + 12, 1);
            m.putFloat(o + 16, v[i][0]).putFloat(o + 20, v[i][1]).putFloat(o + 24, 0).putFloat(o + 28, 1);
            m.putFloat(o + 32, 1).putFloat(o + 36, 1).putFloat(o + 40, 1).putFloat(o + 44, 1);
            m.putFloat(o + 60, 1);
            for (int k = 64; k < 80; k++)
                m.put(o + k, (byte) 0);
        }
    }

    static void check(int r, String what) {
        if (r != VK_SUCCESS)
            throw new IllegalStateException(what + " failed: VkResult " + r);
    }

    public static int vkFormat(String name) {
        try {
            return VK10.class.getField("VK_FORMAT_" + name).getInt(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("unknown VkFormat " + name);
        }
    }

    // ------------------------------------------------------------------------------------------------ images

    @Override
    public int createImage(ImageDesc d) {
        d = shadowDepthFallback(d);
        int fmt = vkFormat(d.vkFormat());
        return createImage(d, fmt);
    }

    /** shadow maps are planned D16_UNORM (Iris's Z16 on Mesa); a device without linear filtering / attachment
     *  support for it keeps D32_SFLOAT (D16_UNORM attachment + sampled is mandatory, linear filtering of it is not) */
    protected ImageDesc shadowDepthFallback(ImageDesc d) {
        if (!d.vkFormat().equals("D16_UNORM"))
            return d;
        int need = VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
        try (MemoryStack s = stackPush()) {
            VkFormatProperties fp = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(phys(), VK_FORMAT_D16_UNORM, fp);
            if ((fp.optimalTilingFeatures() & need) == need)
                return d;
        }
        if (!shadowDepthFallbackLogged) {
            shadowDepthFallbackLogged = true;
            System.out.println("[Vulkrow] pack shadow depth: D16_UNORM lacks attachment/linear-filter support on this device, using D32_SFLOAT");
        }
        return d.withFormat("D32_SFLOAT");
    }

    private boolean shadowDepthFallbackLogged;

    /** offline harness backends read any image back: they add TRANSFER_SRC to every image; the game path costs nothing */
    protected boolean readbackUsage() {
        return false;
    }

    protected int createImage(ImageDesc d, int fmt) {
        boolean depth = d.vkFormat().startsWith("D");
        int aspect = depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
        int usage = 0, need = 0;
        for (String u : d.usage())
            switch (u) {
                case "COLOR_ATTACHMENT" -> {
                    if (!depth) {
                        usage |= VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
                        need |= VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT;
                    }
                }
                case "SAMPLED" -> {
                    usage |= VK_IMAGE_USAGE_SAMPLED_BIT;
                    need |= VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
                }
                case "STORAGE" -> {
                    usage |= VK_IMAGE_USAGE_STORAGE_BIT;
                    need |= VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT;
                }
                case "TRANSFER_SRC" -> usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
                case "TRANSFER_DST" -> usage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                case "DEPTH", "DEPTH_STENCIL_ATTACHMENT" -> usage |= VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
                default -> {
                }
            }
        if (readbackUsage())
            usage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT; // V6AB: offline readback copies any image out (VUID-vkCmdCopyImageToBuffer-srcImage-00186)
        try (MemoryStack s = stackPush()) {
            VkFormatProperties fp = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(phys(), fmt, fp);
            if ((fp.optimalTilingFeatures() & need) != need)
                throw new IllegalStateException(d.name() + ": " + d.vkFormat() + " lacks format features 0x"
                        + Integer.toHexString(need & ~fp.optimalTilingFeatures()) + " (FormatCaps runtime check)");
        }
        int dims = d.dims();
        Object[] a = allocImage(d, fmt, usage, dims);
        long image = (Long) a[0];
        long viewAll = a.length > 2 && a[2] != null ? (Long) a[2] : view(image, dims, fmt, aspect, 0, d.mips());
        long viewMip0 = d.mips() == 1 ? viewAll : (a.length > 3 && a[3] != null ? (Long) a[3] : view(image, dims, fmt, aspect, 0, 1));
        int swizzle = (usage & VK_IMAGE_USAGE_SAMPLED_BIT) == 0 ? SWZ_IDENTITY
                : d.alphaOne() && !depth ? SWZ_ALPHA_ONE : depth && d.depthRRR1() ? SWZ_RRR1 : SWZ_IDENTITY;
        if (swizzle != SWZ_IDENTITY) {
            // a GL format without alpha (RGB16F, RGB8...) on a 4-component image: GL samples alpha 1.0 whatever
            // a pass wrote, so the SAMPLED view (descriptors use viewAll) swizzles A to ONE. Attachments and storage images
            // use viewMip0, which must keep the identity swizzle (VUID-VkWriteDescriptorSet-descriptorType-00336 and the
            // colour attachment rules); with one mip level viewMip0 is the old identity view.
            // shadowtex0 / shadowtex1 are sampled (R, R, R, 1) as Iris's configureDepthSampler swizzle; the
            // depth attachment keeps viewMip0 (identity, required for an attachment view).
            long sampled = view(image, dims, fmt, aspect, 0, d.mips(), swizzle);
            if (viewMip0 != viewAll && !(a.length > 2 && a[2] != null))
                vkDestroyImageView(device(), viewAll, null); // our own identity all-mips view: never handed out, now unused
            viewAll = sampled;
        }
        imgs.add(new Img(d, image, viewAll, viewMip0, fmt, aspect, a[1], null));
        int h = imgs.size() - 1;
        // GENERAL for its whole life, zeroed (GL drivers hand zeroed memory to packs). A new image has
        // no earlier access, so the transition waits for nothing (TOP_OF_PIPE, no source access) and only orders the
        // zeroing clear after it (TRANSFER, TRANSFER_WRITE); the clear itself is ordered before first use by the executor
        creationBarriers++;
        try (MemoryStack s = stackPush()) {
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(image).srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            b.subresourceRange().aspectMask(barrierAspect(fmt, aspect)).baseMipLevel(0).levelCount(d.mips()).baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, b);
        }
        clear(h, new float[]{0, 0, 0, 0});
        return h;
    }

    /** register an image this backend does not own */
    protected int importRaw(ImageDesc d, long image, long viewAll, int format, ImportedLayout layout) {
        int aspect = d.vkFormat().startsWith("D") ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
        long sampled = viewAll;
        long owned = 0;
        if (aspect == VK_IMAGE_ASPECT_DEPTH_BIT && barrierAspect(format, aspect) != aspect) {
            // a sampled view of a D24S8 / D32S8 image names ONE aspect;
            // the owner's view (DEPTH|STENCIL) stays the attachment / storage view (viewMip0)
            owned = sampled = view(image, 2, format, VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1);
        }
        Img im = new Img(d, image, sampled, viewAll, format, aspect, null, layout);
        im.ownedView = owned;
        imgs.add(im);
        return imgs.size() - 1;
    }

    protected long view(long image, int dims, int fmt, int aspect, int base, int count) {
        return view(image, dims, fmt, aspect, base, count, SWZ_IDENTITY);
    }

    /** {@code alphaOne}: components R, G, B, ONE (GL samples alpha 1.0 from a format without alpha) */
    protected long view(long image, int dims, int fmt, int aspect, int base, int count, boolean alphaOne) {
        return view(image, dims, fmt, aspect, base, count, alphaOne ? SWZ_ALPHA_ONE : SWZ_IDENTITY);
    }

    /** sampled-view component mappings: identity; (R, G, B, ONE) for GL formats without alpha; (R, R, R, ONE) for Iris's shadow depth */
    static final int SWZ_IDENTITY = 0, SWZ_ALPHA_ONE = 1, SWZ_RRR1 = 2;

    protected long view(long image, int dims, int fmt, int aspect, int base, int count, int swizzle) {
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(image)
                    .viewType(viewType(dims)).format(fmt);
            if (swizzle == SWZ_ALPHA_ONE)
                vi.components().r(VK_COMPONENT_SWIZZLE_IDENTITY).g(VK_COMPONENT_SWIZZLE_IDENTITY).b(VK_COMPONENT_SWIZZLE_IDENTITY)
                        .a(VK_COMPONENT_SWIZZLE_ONE);
            else if (swizzle == SWZ_RRR1)
                vi.components().r(VK_COMPONENT_SWIZZLE_R).g(VK_COMPONENT_SWIZZLE_R).b(VK_COMPONENT_SWIZZLE_R).a(VK_COMPONENT_SWIZZLE_ONE);
            vi.subresourceRange().aspectMask(aspect).baseMipLevel(base).levelCount(count).baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device(), vi, null, lb), "vkCreateImageView");
            return lb.get(0);
        }
    }

    /** the earlier form (three = 3D, else 2D), kept for callers on other branches */
    protected long view(long image, boolean three, int fmt, int aspect, int base, int count) {
        return view(image, three ? 3 : 2, fmt, aspect, base, count);
    }

    static int viewType(int dims) {
        return dims == 1 ? VK_IMAGE_VIEW_TYPE_1D : dims == 3 ? VK_IMAGE_VIEW_TYPE_3D : VK_IMAGE_VIEW_TYPE_2D;
    }

    static int imageType(int dims) {
        return dims == 1 ? VK_IMAGE_TYPE_1D : dims == 3 ? VK_IMAGE_TYPE_3D : VK_IMAGE_TYPE_2D;
    }

    /** layout transitions of a depth/stencil image must name both aspects (copies and sampled views use depth only) */
    protected static int barrierAspect(int format, int aspect) {
        return switch (format) {
            case VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D32_SFLOAT_S8_UINT, VK_FORMAT_D16_UNORM_S8_UINT ->
                    VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
            default -> aspect;
        };
    }

    protected static void layout(VkCommandBuffer c, long image, int aspect, int mips, int from, int to) {
        try (MemoryStack s = stackPush()) {
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().oldLayout(from).newLayout(to)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(image)
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            b.subresourceRange().aspectMask(aspect).baseMipLevel(0).levelCount(mips).baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, b);
        }
    }

    /** harness seam: raw handles for engine passes recorded beside the pack (owned images stay in GENERAL) */
    public VkDevice vkDevice() {
        return device();
    }

    public VkCommandBuffer commandBuffer() {
        return cmd();
    }

    public long imageView(int image) {
        return img(image).viewMip0;
    }

    @Override
    public ImageDesc desc(int image) {
        return imgs.get(image).d;
    }

    protected Img img(int h) {
        Img im = imgs.get(h);
        if (im.freed)
            throw new IllegalStateException("use after free: " + im.d.name());
        return im;
    }

    @Override
    public void freeImage(int image) {
        Img im = imgs.get(image);
        if (im.freed)
            return;
        im.freed = true;
        long[][] mv = mipDraw.remove(im); // the draw-mip views and sets of this image
        if (mv != null) {
            for (long v : mv[0]) releaseLater(() -> vkDestroyImageView(device(), v, null));
            // its sets stay in their pool (never freed one by one: a pool is destroyed whole); a RETIRED pool (full,
            // replaced by a successor) is destroyed once none of its sets belongs to a live image (repeated resizes grew the list)
            for (long pool : mv[2]) {
                int[] live = mipPoolLive.get(pool);
                if (live != null && --live[0] == 0 && pool != mipPool)
                    retireMipPool(pool);
            }
        }
        if (im.ownedView != 0) {
            long v = im.ownedView;
            im.ownedView = 0;
            releaseLater(() -> vkDestroyImageView(device(), v, null));
        }
        if (im.alloc != null) {
            long[] views = im.viewMip0 != im.viewAll ? new long[]{im.viewAll, im.viewMip0} : new long[]{im.viewAll};
            releaseImage(im.image, im.alloc, views);
        }
    }

    @Override
    public void freePipeline(int pipeline) {
        Pipe p = pipes.get(pipeline);
        if (p == null)
            return;
        pipes.set(pipeline, null);
        releaseLater(() -> {
            vkDestroyPipeline(device(), p.pipeline(), null);
            vkDestroyPipelineLayout(device(), p.layout(), null);
            vkDestroyDescriptorSetLayout(device(), p.set0(), null);
            vkDestroyDescriptorSetLayout(device(), p.set1(), null);
        });
    }

    public int liveImages() {
        int n = 0;
        for (Img im : imgs)
            if (!im.freed && im.alloc != null)
                n++;
        return n;
    }

    @Override
    public void upload(int image, float[] rgba) {
        Img im = img(image);
        ByteBuffer data = TexelCodec.encode(im.d.vkFormat(), rgba);
        HostBuf st = hostBuffer(Math.max(16, data.remaining()), VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        st.mapped().put(0, data, 0, data.remaining());
        try (MemoryStack s = stackPush()) {
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.imageSubresource().aspectMask(im.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.imageExtent().width(im.d.width()).height(im.d.height()).depth(im.d.depth());
            vkCmdCopyBufferToImage(cmd(), st.buffer(), im.image, VK_IMAGE_LAYOUT_GENERAL, r);
        }
        freeHostBufferAfterFrame(st);
    }

    /** storage buffers up to this size stay host-visible (zeroed by the CPU); larger ones are device-local */
    static final long HOST_SSBO_MAX = 64 * 1024;

    /**
     * (Iris ShaderStorageBuffer.createStatic: glBufferStorage + glClearBufferSubData(0)): a pack SSBO starts as
     * zeros, like Iris. Large ones (Complementary's colored-lighting voxel buffer, 50-810 MB by option) live in device
     * memory: the old host-visible random-access allocation put them in system RAM, read over PCIe by every shadow and
     * gbuffers draw. A device buffer is zeroed with vkCmdFillBuffer into the current command buffer, so this must be
     * called outside a render pass (FrameExecutor creates the declared buffers at frame begin).
     */
    @Override
    public int createBuffer(String name, long bytes) {
        long size = Math.max(16, (bytes + 3) & ~3L);
        int usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT;
        if (size <= HOST_SSBO_MAX) {
            HostBuf h = hostBuffer(size, usage);
            MemoryUtil.memSet(h.mapped(), 0);
            bufs.add(h);
            return bufs.size() - 1;
        }
        HostBuf d = deviceBuffer(size, usage | VK_BUFFER_USAGE_TRANSFER_DST_BIT, name);
        bufs.add(d);
        vkCmdFillBuffer(cmd(), d.buffer(), 0, VK_WHOLE_SIZE, 0);
        try (MemoryStack s = stackPush()) {
            VkBufferMemoryBarrier.Buffer bb = VkBufferMemoryBarrier.calloc(1, s);
            bb.get(0).sType$Default().srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(d.buffer()).offset(0).size(VK_WHOLE_SIZE).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, bb, null);
        }
        return bufs.size() - 1;
    }

    /** a device-local buffer without a mapping (mapped() == null); freed like a host buffer */
    protected abstract HostBuf deviceBuffer(long size, int usage, String name);

    private long maxStorageRange = -1;

    /**
     * the descriptor range of a storage buffer. Iris binds the whole buffer (glBindBufferBase) and
     * only refuses a buffer larger than VRAM; desktop drivers allow 4 GiB ranges (RADV maxStorageBufferRange = 2^32-1).
     * lavapipe reports 128 MiB: bind the first maxStorageBufferRange bytes there (shader reads past it are robust-access
     * zeros) instead of an invalid VK_WHOLE_SIZE.
     */
    long storageRange(long bufferSize) {
        if (maxStorageRange < 0)
            try (MemoryStack s = stackPush()) {
                VkPhysicalDeviceProperties pp = VkPhysicalDeviceProperties.calloc(s);
                vkGetPhysicalDeviceProperties(phys(), pp);
                maxStorageRange = Integer.toUnsignedLong(pp.limits().maxStorageBufferRange());
                if (maxStorageRange == 0)
                    maxStorageRange = Long.MAX_VALUE;
            }
        if (bufferSize <= maxStorageRange)
            return VK_WHOLE_SIZE;
        if (!clampedStorageLogged) {
            clampedStorageLogged = true;
            log.add("storage buffer of " + bufferSize + " B bound as its first " + maxStorageRange + " B (maxStorageBufferRange)");
        }
        return maxStorageRange & ~3L;
    }

    private boolean clampedStorageLogged;

    @Override
    public void freeStorageBuffer(int buffer) {
        HostBuf b = buffer >= 0 && buffer < bufs.size() ? bufs.get(buffer) : null;
        if (b == null)
            return;
        bufs.set(buffer, null); // the index is never reused (handles are list positions)
        freeHostBufferAfterFrame(b);
    }

    /**
     * leak counter: live objects this backend owns, by kind (owned images, pipelines, storage / vertex
     * buffers, framebuffers, render passes, samplers, UBO chunks, imported entries not yet forgotten). An executor
     * rebuild (resize, dimension) must leave every count where the same plan at the same size had it.
     */
    public java.util.Map<String, Integer> liveCounts() {
        java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
        int imported = 0;
        for (Img im : imgs)
            if (!im.freed && im.alloc == null)
                imported++;
        m.put("images", liveImages());
        m.put("imported", imported);
        m.put("pipelines", (int) pipes.stream().filter(java.util.Objects::nonNull).count());
        m.put("storageBuffers", (int) bufs.stream().filter(java.util.Objects::nonNull).count());
        m.put("vertexBuffers", (int) vbufs.stream().filter(java.util.Objects::nonNull).count());
        m.put("samplers", samplers.size());
        return m;
    }

    // ------------------------------------------------------------------------------------------------ pipelines

    private long module(byte[] spirv) {
        ByteBuffer code = MemoryUtil.memAlloc(spirv.length).put(spirv).flip();
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateShaderModule(device(), VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(code), null, lb), "shader module");
            return lb.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    private long setLayout(List<Slot> slots, int set) {
        try (MemoryStack s = stackPush()) {
            List<Slot> mine = new ArrayList<>();
            for (Slot sl : slots)
                if (sl.set() == set)
                    mine.add(sl);
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(mine.size(), s);
            for (int i = 0; i < mine.size(); i++) {
                Slot sl = mine.get(i);
                b.get(i).binding(sl.binding()).descriptorType(descType(sl.kind())).descriptorCount(1).stageFlags(VK_SHADER_STAGE_ALL);
            }
            LongBuffer lb = s.mallocLong(1);
            check(vkCreateDescriptorSetLayout(device(), VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lb), "set layout");
            return lb.get(0);
        }
    }

    static int descType(String kind) {
        return switch (kind) {
            // dynamic, so one descriptor set pair serves every batch of a geometry pass (per-batch dynamic offset)
            case "UNIFORM_BUFFER" -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC;
            case "STORAGE_IMAGE" -> VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
            case "STORAGE_BUFFER" -> VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            default -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        };
    }

    /** VkBlendOp by name (WorldPass.blendList) */
    private static int blendOp(String op) {
        return switch (op) {
            case "SUBTRACT" -> VK_BLEND_OP_SUBTRACT;
            case "REVERSE_SUBTRACT" -> VK_BLEND_OP_REVERSE_SUBTRACT;
            case "MIN" -> VK_BLEND_OP_MIN;
            case "MAX" -> VK_BLEND_OP_MAX;
            default -> VK_BLEND_OP_ADD;
        };
    }

    private static int blendFactor(String f) {
        return switch (f) {
            case "ZERO" -> VK_BLEND_FACTOR_ZERO;
            case "ONE" -> VK_BLEND_FACTOR_ONE;
            case "SRC_COLOR" -> VK_BLEND_FACTOR_SRC_COLOR;
            case "ONE_MINUS_SRC_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case "DST_COLOR" -> VK_BLEND_FACTOR_DST_COLOR;
            case "ONE_MINUS_DST_COLOR" -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case "SRC_ALPHA" -> VK_BLEND_FACTOR_SRC_ALPHA;
            case "ONE_MINUS_SRC_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case "DST_ALPHA" -> VK_BLEND_FACTOR_DST_ALPHA;
            case "ONE_MINUS_DST_ALPHA" -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case "SRC_ALPHA_SATURATE" -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            default -> VK_BLEND_FACTOR_ONE;
        };
    }

    /**
     * one dynamic-rendering scope over {@code colour} (+ {@code depth}, -1 = none) images, every attachment
     * LOAD/STORE in GENERAL (what the per-format render passes declared), render area {@code w x h}. Ends with
     * {@link DynRendering#end}.
     */
    private void beginScope(MemoryStack s, int[] colour, int depth, int w, int h) {
        VkRenderingAttachmentInfo.Buffer cs = colour.length > 0 ? DynRendering.colors(s, colour.length) : null;
        for (int i = 0; i < colour.length; i++)
            DynRendering.color(cs.get(i), img(colour[i]).viewMip0, VK_IMAGE_LAYOUT_GENERAL, VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE, 0, 0, 0, 0);
        VkRenderingAttachmentInfo ds = null;
        int df = 0;
        if (depth >= 0) {
            Img dm = img(depth);
            df = dm.format;
            ds = DynRendering.depth(s, dm.viewMip0, VK_IMAGE_LAYOUT_GENERAL, VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE, 1f);
        }
        DynRendering.begin(cmd(), DynRendering.info(s, w, h, cs, ds, df));
    }

    /**
     * The 36-byte WideTerrainVertex (GeometryNeeds.WIDE_TERRAIN) as vertex attributes, by Iris attribute
     * location. Scaled formats keep raw integers (positions are decoded in the shader by vulkrow_VertexDecode; light
     * 0..240 goes through gl_TextureMatrix[1] as in Iris). An input this layout has no data for reads the zero pad byte
     * at +35. Only formats Vulkan requires for vertex buffers are used.
     */
    public static int[] wideAttribute(int location, String type) {
        boolean sint = type.startsWith("i"), uint = type.startsWith("u");
        if (sint || uint)
            return new int[]{35, uint ? VK_FORMAT_R8_UINT : VK_FORMAT_R8_SINT};
        return switch (location) {
            case 0 -> new int[]{0, VK_FORMAT_R16G16B16A16_SSCALED};
            case 1 -> new int[]{12, VK_FORMAT_R8G8B8A8_UNORM};
            case 2 -> new int[]{8, VK_FORMAT_R16G16_UNORM};
            case 3, 4 -> new int[]{6, VK_FORMAT_R8G8_USCALED};
            case 6 -> new int[]{16, VK_FORMAT_R8G8B8A8_SNORM};
            // SSCALED so an unlisted block reads mc_Entity.x = -1 as in Iris (USCALED gave 65535: Complementary's
            // "mat < 10000 = unknown, non-solid" test failed); ids above 32767 would wrap (no known pack uses them)
            case 7 -> new int[]{32, VK_FORMAT_R16G16_SSCALED};
            case 8 -> new int[]{24, VK_FORMAT_R16G16_UNORM};
            case 9 -> new int[]{20, VK_FORMAT_R8G8B8A8_SNORM};
            case 10 -> new int[]{28, VK_FORMAT_R8G8B8A8_SSCALED};
            case dev.elemore.vulkrow.shaderpack.PackGlsl.UV0_BIAS_LOCATION -> new int[]{19, VK_FORMAT_R8_UNORM}; // uv bias bits
            default -> new int[]{35, VK_FORMAT_R8_UNORM};
        };
    }

    @Override
    public int createPipeline(PipelineDesc d) {
        storeFeatureCheck(d);
        // TESS: refusals before any Vulkan object is made (review: a refusal after the layout leaked it per attempt)
        if (d.computeSpirv() == null && (d.tessControlSpirv() != null || d.tessEvalSpirv() != null)) {
            if (!d.tessellated())
                throw new IllegalStateException(d.id() + ": only one tessellation stage (Vulkan needs both; the pack program is skipped)");
            if (!tessellationShaderEnabled())
                throw new IllegalStateException(d.id() + ": the program has tessellation stages but the device has no tessellationShader feature (the pack program is skipped)");
            if (d.geo() == null)
                throw new IllegalStateException(d.id() + ": tessellation stages in a fullscreen program are not drawn (the pack program is skipped)");
        }
        try (MemoryStack s = stackPush()) {
            long l0 = setLayout(d.slots(), 0), l1 = setLayout(d.slots(), 1);
            LongBuffer lb = s.mallocLong(1);
            check(vkCreatePipelineLayout(device(), VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(l0, l1)), null, lb),
                    "pipeline layout " + d.id());
            long layout = lb.get(0);
            ByteBuffer main = s.UTF8("main");
            if (d.computeSpirv() != null) {
                long m = module(d.computeSpirv());
                VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(layout);
                ci.get(0).pNext(PackRobustness.pipelineInfo(s, robustness(), ci.get(0).pNext()));
                ci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(m).pName(main);
                long pipeT0 = System.nanoTime();
                check(vkCreateComputePipelines(device(), pipelineCache(), ci, null, lb), "compute pipeline " + d.id());
                PipelineStats.created(PipelineStats.Kind.COMPUTE, System.nanoTime() - pipeT0);
                vkDestroyShaderModule(device(), m, null);
                pipes.add(new Pipe(d.id(), lb.get(0), layout, l0, l1, true));
                return pipes.size() - 1;
            }
            if (d.geometrySpirv() != null && !geometryShaderEnabled())
                throw new IllegalStateException(d.id() + ": the program has a geometry stage but the device has no geometryShader feature (the pack program is skipped)");
            // TESS: a tessellated program draws indexed triangle lists as 3-vertex patches; the fullscreen strip has no
            // triangle-list form here, so such a composite/final program is skipped (Iris: GL_INVALID_OPERATION there too)
            boolean tess = d.tessControlSpirv() != null || d.tessEvalSpirv() != null;
            long vm = module(d.vertexSpirv()), fm = module(d.fragmentSpirv());
            long gm = d.geometrySpirv() != null ? module(d.geometrySpirv()) : 0;
            long tcm = tess ? module(d.tessControlSpirv()) : 0, tem = tess ? module(d.tessEvalSpirv()) : 0;
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2 + (gm != 0 ? 1 : 0) + (tess ? 2 : 0), s);
            int si = 0;
            st.get(si++).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vm).pName(main);
            if (tess) {
                st.get(si++).sType$Default().stage(VK_SHADER_STAGE_TESSELLATION_CONTROL_BIT).module(tcm).pName(main);
                st.get(si++).sType$Default().stage(VK_SHADER_STAGE_TESSELLATION_EVALUATION_BIT).module(tem).pName(main);
            }
            if (gm != 0)
                st.get(si++).sType$Default().stage(VK_SHADER_STAGE_GEOMETRY_BIT).module(gm).pName(main);
            st.get(si).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fm).pName(main);
            Geo geo = d.geo();
            boolean wide = geo != null && "wide-terrain".equals(geo.layout());
            boolean pull = geo != null && "lod-pull".equals(geo.layout()); // no vertex input
            VanillaLayout vl = geo != null && VanillaLayout.is(geo.layout()) ? VanillaLayout.of(geo.layout()) : null;
            if (vl != null && vl.flatNormal) { // Iris new lines: the translator's widening path (PackGlsl.NEW_LINES_ID)
                VkSpecializationMapEntry.Buffer lme = VkSpecializationMapEntry.calloc(1, s);
                lme.get(0).constantID(dev.elemore.vulkrow.shaderpack.PackGlsl.NEW_LINES_ID).offset(0).size(4);
                ByteBuffer ld = s.malloc(4);
                ld.putInt(0, 1);
                st.get(0).pSpecializationInfo(VkSpecializationInfo.calloc(s).pMapEntries(lme).pData(ld));
            }
            // binding 2 (Iris's extended vertex data, AuxStream) only when the program reads one of its inputs
            boolean aux = false;
            if (vl != null)
                for (VertexInput in : d.inputs())
                    aux |= vl.attribute(in.location(), in.type()).binding() == 2;
            VkVertexInputBindingDescription.Buffer vb = VkVertexInputBindingDescription.calloc(pull ? 0 : vl != null ? (aux ? 3 : 2) : 1, s);
            if (!pull)
                vb.get(0).binding(0).stride(wide ? dev.elemore.vulkrow.shaderpack.mesh.WideTerrainVertex.BYTES : vl != null ? vl.stride : QUAD_STRIDE)
                        .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
            if (vl != null)
                vb.get(1).binding(1).stride(0).inputRate(VK_VERTEX_INPUT_RATE_VERTEX); // Iris's constants for missing inputs (VanillaLayout.defaults)
            if (aux)
                vb.get(2).binding(2).stride(ExtendedVertexData.STRIDE).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
            VkVertexInputAttributeDescription.Buffer va = VkVertexInputAttributeDescription.calloc(d.inputs().size(), s);
            for (int i = 0; i < d.inputs().size(); i++) {
                VertexInput in = d.inputs().get(i);
                if (vl != null) {
                    VanillaLayout.Attr a = vl.attribute(in.location(), in.type()); // binding 1 = Iris's constants
                    va.get(i).location(in.location()).binding(a.binding()).offset(a.offset()).format(a.format());
                    continue;
                }
                if (wide) {
                    int[] a = wideAttribute(in.location(), in.type());
                    va.get(i).location(in.location()).binding(0).offset(a[0]).format(a[1]);
                    continue;
                }
                boolean sint = in.type().startsWith("i"), uint = in.type().startsWith("u");
                int off = sint || uint ? 64 : switch (in.feed()) {
                    case "position" -> 0;
                    case "uv0" -> 16;
                    case "white" -> 32;
                    default -> 48;
                };
                va.get(i).location(in.location()).binding(0).offset(off)
                        .format(sint ? VK_FORMAT_R32G32B32A32_SINT : uint ? VK_FORMAT_R32G32B32A32_UINT : VK_FORMAT_R32G32B32A32_SFLOAT);
            }
            VkPipelineVertexInputStateCreateInfo vis = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default()
                    .pVertexBindingDescriptions(vb).pVertexAttributeDescriptions(va);
            VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default()
                    .topology(tess ? VK_PRIMITIVE_TOPOLOGY_PATCH_LIST : geo != null || !quadStrip() ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST : VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP);
            // TESS: 3 control points (GL default GL_PATCH_VERTICES; Iris never sets it); domain origin LOWER_LEFT = GL's, so a
            // tes `ccw` makes the same clip-space winding as on GL and the GL_BACK -> VK FRONT cull mapping below still holds
            VkPipelineTessellationStateCreateInfo ts = tess ? VkPipelineTessellationStateCreateInfo.calloc(s).sType$Default().patchControlPoints(3)
                    .pNext(VkPipelineTessellationDomainOriginStateCreateInfo.calloc(s).sType$Default()
                            .domainOrigin(org.lwjgl.vulkan.VK11.VK_TESSELLATION_DOMAIN_ORIGIN_LOWER_LEFT).address()) : null;
            VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1);
            VkPipelineRasterizationStateCreateInfo rs = VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL).cullMode(geo != null && geo.cullBack() ? VK_CULL_MODE_FRONT_BIT : VK_CULL_MODE_NONE) // GL_BACK -> VK FRONT (positive-height viewport mirrors y)
                    .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1f);
            if (geo != null && geo.depthBias()) // the draw's glPolygonOffset(factor, units) (crumbling, text, world border)
                rs.depthBiasEnable(true).depthBiasConstantFactor(geo.depthBiasConstant()).depthBiasSlopeFactor(geo.depthBiasSlope());
            int depthFmt = geo != null && geo.depthFormat() != null ? vkFormat(geo.depthFormat()) : 0;
            VkPipelineDepthStencilStateCreateInfo dss = VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default()
                    .depthTestEnable(depthFmt != 0 && geo.depthTest()).depthWriteEnable(depthFmt != 0 && geo.depthWrite())
                    .depthCompareOp(geo != null ? geo.depthCompareOp() : VK_COMPARE_OP_LESS_OR_EQUAL); // the draw's glDepthFunc (glint EQUAL)
            VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            int n = d.colourFormats().size();
            VkPipelineColorBlendAttachmentState.Buffer cb = VkPipelineColorBlendAttachmentState.calloc(n, s);
            int[] formats = new int[n];
            for (int i = 0; i < n; i++) {
                String f = d.colourFormats().get(i);
                formats[i] = vkFormat(f);
                cb.get(i).colorWriteMask(geo != null ? geo.colorWriteMask() : 0xF); // glColorMask (water mask: depth only)
                Object b = i < d.blend().size() ? d.blend().get(i) : "off";
                boolean integer = f.endsWith("INT");
                // a format without COLOR_ATTACHMENT_BLEND cannot blend
                // (lavapipe: R8G8B8A8_SNORM = Navidson colortex4 under the substituted translucent states); GL ignores
                // blending for such formats too, so the attachment is written unblended
                if (b instanceof List<?> l && (l.size() == 4 || l.size() == 6) && !integer && blendable(formats[i])) {
                    // elements 4 and 5 = colour / alpha blend op of a substituted draw (glBlendEquation)
                    cb.get(i).blendEnable(true).srcColorBlendFactor(blendFactor(String.valueOf(l.get(0))))
                            .dstColorBlendFactor(blendFactor(String.valueOf(l.get(1)))).colorBlendOp(l.size() == 6 ? blendOp(String.valueOf(l.get(4))) : VK_BLEND_OP_ADD)
                            .srcAlphaBlendFactor(blendFactor(String.valueOf(l.get(2)))).dstAlphaBlendFactor(blendFactor(String.valueOf(l.get(3))))
                            .alphaBlendOp(l.size() == 6 ? blendOp(String.valueOf(l.get(5))) : VK_BLEND_OP_ADD);
                }
            }
            if (dev.elemore.vulkrow.shaderpack.PackGlsl.CLAMP_PACKED) {
                int pk = 0;
                for (int i = 0; i < n && i < 32; i++)
                    if (formats[i] == VK_FORMAT_B10G11R11_UFLOAT_PACK32)
                        pk |= 1 << i;
                if (pk != 0) {
                    VkSpecializationMapEntry.Buffer me = VkSpecializationMapEntry.calloc(1, s);
                    me.get(0).constantID(dev.elemore.vulkrow.shaderpack.PackGlsl.PACKED_MASK_ID).offset(0).size(4);
                    ByteBuffer data = s.malloc(4);
                    data.putInt(0, pk);
                    st.get(si).pSpecializationInfo(VkSpecializationInfo.calloc(s).pMapEntries(me).pData(data));
                }
            }
            if (!independentBlendEnabled() && n > 1) {
                // without independentBlend every attachment takes attachment 0's state; if one of them cannot
                // blend (format), none blends
                boolean all = true;
                for (int i = 0; i < n; i++)
                    all &= blendable(formats[i]) && !d.colourFormats().get(i).endsWith("INT");
                for (int i = 1; i < n; i++)
                    if (differs(cb.get(0), cb.get(i)))
                        cb.get(i).set(cb.get(0));
                if (!all)
                    for (int i = 0; i < n; i++)
                        cb.get(i).blendEnable(false);
            }
            if (TRACE_BLEND) { // debug: the blend state each attachment of each pack pipeline was built with
                StringBuilder tb = new StringBuilder("vulkrow.pack.traceBlend " + d.id() + ":");
                for (int i = 0; i < n; i++)
                    tb.append(' ').append(d.colourFormats().get(i)).append(cb.get(i).blendEnable() ? "=blend(" + cb.get(i).srcColorBlendFactor()
                            + "," + cb.get(i).dstColorBlendFactor() + ")" : "=off");
                System.out.println(tb);
            }
            VkPipelineColorBlendStateCreateInfo cbs = VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(cb);
            VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default()
                    .pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                    .pStages(st).pVertexInputState(vis).pInputAssemblyState(ia).pViewportState(vp).pRasterizationState(rs)
                    .pMultisampleState(ms).pColorBlendState(cbs).pDynamicState(dyn).layout(layout).pNext(DynRendering.pipeline(s, formats, depthFmt).address());
            if (depthFmt != 0)
                ci.get(0).pDepthStencilState(dss);
            if (ts != null)
                ci.get(0).pTessellationState(ts);
            ci.get(0).pNext(PackRobustness.pipelineInfo(s, robustness(), ci.get(0).pNext()));
            long pipeT0 = System.nanoTime();
            check(vkCreateGraphicsPipelines(device(), pipelineCache(), ci, null, lb), "graphics pipeline " + d.id());
            PipelineStats.created(PipelineStats.Kind.GRAPHICS, System.nanoTime() - pipeT0);
            vkDestroyShaderModule(device(), vm, null);
            vkDestroyShaderModule(device(), fm, null);
            if (gm != 0)
                vkDestroyShaderModule(device(), gm, null);
            if (tess) {
                vkDestroyShaderModule(device(), tcm, null);
                vkDestroyShaderModule(device(), tem, null);
            }
            pipes.add(new Pipe(d.id(), lb.get(0), layout, l0, l1, false, aux));
            return pipes.size() - 1;
        }
    }

    // ------------------------------------------------------------------------------------------------ commands

    /** counters (barrier calls recorded by this backend): full fallbacks, compiled (masked) barriers, image creations */
    public long fullBarriers, maskedBarriers, creationBarriers;

    @Override
    public void barrier(int image, String from, String to) {
        fullBarriers++;
        try (MemoryStack s = stackPush()) {
            VkMemoryBarrier.Buffer b = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, b, null, null);
        }
    }

    /**
     * one barrier with the compiled masks (Sync values are the VK10 bit values). Owned images keep GENERAL;
     * an imported or freed image never appears in a compiled barrier (FrameExecutor tracks owned images only).
     */
    @Override
    public void barrier(Barrier b) {
        maskedBarriers++;
        try (MemoryStack s = stackPush()) {
            int ni = b.images().length, nb = b.buffers().length;
            VkImageMemoryBarrier.Buffer ib = ni == 0 ? null : VkImageMemoryBarrier.calloc(ni, s);
            for (int i = 0; i < ni; i++) {
                Img im = img(b.images()[i]);
                VkImageMemoryBarrier e = ib.get(i).sType$Default().oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(im.image)
                        .srcAccessMask(b.imageSrc()[i]).dstAccessMask(b.imageDst()[i]);
                e.subresourceRange().aspectMask(barrierAspect(im.format, im.aspect)).baseMipLevel(0).levelCount(im.d.mips())
                        .baseArrayLayer(0).layerCount(1);
            }
            VkBufferMemoryBarrier.Buffer bb = nb == 0 ? null : VkBufferMemoryBarrier.calloc(nb, s);
            for (int i = 0; i < nb; i++)
                bb.get(i).sType$Default().srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .buffer(bufs.get(b.buffers()[i]).buffer()).offset(0).size(VK_WHOLE_SIZE)
                        .srcAccessMask(b.bufferSrc()[i]).dstAccessMask(b.bufferDst()[i]);
            vkCmdPipelineBarrier(cmd(), b.srcStages(), b.dstStages(), 0, null, bb, ib);
        }
    }

    @Override
    public void clear(int image, float[] rgba) {
        Img im = img(image);
        try (MemoryStack s = stackPush()) {
            VkImageSubresourceRange r = VkImageSubresourceRange.calloc(s).aspectMask(im.aspect).baseMipLevel(0)
                    .levelCount(im.d.mips()).baseArrayLayer(0).layerCount(1);
            // an imported image (the scene colour, cleared transparent for the world pass) is cleared in TRANSFER_DST
            int was = enterTransfer(im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            int lay = im.imported != null ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
            if (im.imported != null)
                r.levelCount(1);
            if (im.aspect == VK_IMAGE_ASPECT_DEPTH_BIT) {
                vkCmdClearDepthStencilImage(cmd(), im.image, lay, VkClearDepthStencilValue.calloc(s).depth(rgba[0]), r);
            } else {
                VkClearColorValue cv = VkClearColorValue.calloc(s);
                if (im.d.vkFormat().endsWith("UINT") || im.d.vkFormat().endsWith("SINT"))
                    cv.uint32(0, Math.round(rgba[0])).uint32(1, Math.round(rgba[1])).uint32(2, Math.round(rgba[2])).uint32(3, Math.round(rgba[3]));
                else
                    cv.float32(0, rgba[0]).float32(1, rgba[1]).float32(2, rgba[2]).float32(3, rgba[3]);
                vkCmdClearColorImage(cmd(), im.image, lay, cv, r);
            }
            leaveTransfer(im, was, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
    }

    /** native scratch for generateMips (one VkImageBlit + one VkImageMemoryBarrier + VkFormatProperties) */
    private long mipScratch;

    @Override
    public void generateMips(int image) {
        Img im = img(image);
        if (mipScratch == 0)
            mipScratch = MemoryUtil.nmemCalloc(1, VkImageBlit.SIZEOF + VkImageMemoryBarrier.SIZEOF + VkFormatProperties.SIZEOF + 64);
        long blit = mipScratch, mb = blit + VkImageBlit.SIZEOF, fp = mb + VkImageMemoryBarrier.SIZEOF;
        if (im.mipMode == 0) { // the format check once per image (was a driver query per call)
            vkGetPhysicalDeviceFormatProperties(phys(), im.format, VkFormatProperties.create(fp));
            int need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            if ((im.aspect & VK_IMAGE_ASPECT_DEPTH_BIT) != 0) // depth blits must be NEAREST: a depth chain is always drawn
                im.mipMode = mipFallback(im) ? 2 : -1;
            else
                im.mipMode = (VkFormatProperties.noptimalTilingFeatures(fp) & need) == need ? 1 : mipFallback(im) ? 2 : -1;
        }
        if (im.mipMode == 2) {
            mipsByDraw(im);
            return;
        }
        if (im.mipMode < 0) {
            String note = "mips of " + im.d.name() + " skipped: " + im.d.vkFormat() + " cannot be blitted linearly here";
            if (!log.contains(note))
                log.add(note);
            return;
        }
        MemoryUtil.memSet(blit, 0, VkImageBlit.SIZEOF + VkImageMemoryBarrier.SIZEOF);
        long src = blit + VkImageBlit.SRCSUBRESOURCE, dst = blit + VkImageBlit.DSTSUBRESOURCE;
        VkImageSubresourceLayers.naspectMask(src, im.aspect);
        VkImageSubresourceLayers.nlayerCount(src, 1);
        VkImageSubresourceLayers.naspectMask(dst, im.aspect);
        VkImageSubresourceLayers.nlayerCount(dst, 1);
        // level m is read by the next blit: a transfer -> transfer barrier on this image only (was a full barrier)
        VkImageMemoryBarrier.nsType(mb, VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        VkImageMemoryBarrier.noldLayout(mb, VK_IMAGE_LAYOUT_GENERAL);
        VkImageMemoryBarrier.nnewLayout(mb, VK_IMAGE_LAYOUT_GENERAL);
        VkImageMemoryBarrier.nsrcQueueFamilyIndex(mb, VK_QUEUE_FAMILY_IGNORED);
        VkImageMemoryBarrier.ndstQueueFamilyIndex(mb, VK_QUEUE_FAMILY_IGNORED);
        VkImageMemoryBarrier.nimage(mb, im.image);
        VkImageMemoryBarrier.nsrcAccessMask(mb, VK_ACCESS_TRANSFER_WRITE_BIT);
        VkImageMemoryBarrier.ndstAccessMask(mb, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
        long range = mb + VkImageMemoryBarrier.SUBRESOURCERANGE;
        VkImageSubresourceRange.naspectMask(range, im.aspect);
        VkImageSubresourceRange.nlevelCount(range, im.d.mips());
        VkImageSubresourceRange.nlayerCount(range, 1);
        int w = im.d.width(), h = im.d.height();
        for (int m = 1; m < im.d.mips(); m++) {
            int nw = Math.max(1, w / 2), nh = Math.max(1, h / 2);
            VkImageSubresourceLayers.nmipLevel(src, m - 1);
            VkOffset3D.nx(blit + VkImageBlit.SRCOFFSETS + VkOffset3D.SIZEOF, w);
            VkOffset3D.ny(blit + VkImageBlit.SRCOFFSETS + VkOffset3D.SIZEOF, h);
            VkOffset3D.nz(blit + VkImageBlit.SRCOFFSETS + VkOffset3D.SIZEOF, 1);
            VkImageSubresourceLayers.nmipLevel(dst, m);
            VkOffset3D.nx(blit + VkImageBlit.DSTOFFSETS + VkOffset3D.SIZEOF, nw);
            VkOffset3D.ny(blit + VkImageBlit.DSTOFFSETS + VkOffset3D.SIZEOF, nh);
            VkOffset3D.nz(blit + VkImageBlit.DSTOFFSETS + VkOffset3D.SIZEOF, 1);
            nvkCmdBlitImage(cmd(), im.image, VK_IMAGE_LAYOUT_GENERAL, im.image, VK_IMAGE_LAYOUT_GENERAL, 1, blit, VK_FILTER_LINEAR);
            nvkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, 0L, 0, 0L, 1, mb);
            w = nw;
            h = nh;
        }
    }

    // ---- (Photon offline): mip chain by draws where the format has no linear blit (lavapipe: B10G11R11 lacks BLIT_DST).
    // GL's glGenerateMipmap (Iris) works for every colour format; one bilinear tap at the corner of each 2x2 source block is
    // the 2x2 box average for even sizes (GL leaves the filter implementation-defined).
    private static final String MIP_VS = "#version 450\nvoid main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }\n";
    private static final String MIP_FS = "#version 450\nlayout(set = 0, binding = 0) uniform sampler2D src;\nlayout(location = 0) out vec4 o;\n"
            + "void main() { o = textureLod(src, gl_FragCoord.xy * 2.0 / vec2(textureSize(src, 0)), 0.0); }\n";
    /** a depth level = the 2x2 box average of the level above (edge texels clamped), written through gl_FragDepth */
    private static final String MIP_FS_DEPTH = "#version 450\nlayout(set = 0, binding = 0) uniform sampler2D src;\n"
            + "void main() { ivec2 p = ivec2(gl_FragCoord.xy) * 2, m = textureSize(src, 0) - 1;\n"
            + "  gl_FragDepth = 0.25 * (texelFetch(src, min(p, m), 0).r + texelFetch(src, min(p + ivec2(1, 0), m), 0).r\n"
            + "    + texelFetch(src, min(p + ivec2(0, 1), m), 0).r + texelFetch(src, min(p + ivec2(1, 1), m), 0).r); }\n";
    private long mipFsDepth;
    private long mipSetLayout, mipLayout, mipPool, mipVs, mipFs;
    private final Map<Integer, Long> mipPipes = new HashMap<>();
    private final List<Long> mipOldPools = new ArrayList<>();
    /** sets of live images per mip pool (a retired pool is destroyed when it reaches 0) */
    private final Map<Long, int[]> mipPoolLive = new HashMap<>();

    /** destroys a retired mip pool with no set of a live image left (after the frames that may still bind its sets) */
    private void retireMipPool(long pool) {
        if (!mipOldPools.remove(pool))
            return;
        mipPoolLive.remove(pool);
        releaseLater(() -> vkDestroyDescriptorPool(device(), pool, null));
    }
    /** per image: {view of level 0..n-1} and {set sampling level 0..n-2} */
    private final Map<Img, long[][]> mipDraw = new java.util.IdentityHashMap<>();

    private boolean mipFallback(Img im) {
        boolean depth = im.aspect == VK_IMAGE_ASPECT_DEPTH_BIT;
        if (im.imported != null || im.d.usage() == null || !im.d.usage().contains(depth ? "DEPTH_STENCIL_ATTACHMENT" : "COLOR_ATTACHMENT")
                || !(depth || im.aspect == VK_IMAGE_ASPECT_COLOR_BIT))
            return false;
        try (MemoryStack s = stackPush()) {
            VkFormatProperties fp = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(phys(), im.format, fp);
            int need = depth ? VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                    : VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            if ((fp.optimalTilingFeatures() & need) != need)
                return false;
        }
        String note = "mips of " + im.d.name() + ": " + im.d.vkFormat() + (depth ? " is depth (box filter by draws, as glGenerateMipmap)"
                : " has no linear blit here, built by draws");
        if (!log.contains(note))
            log.add(note);
        return true;
    }

    private void mipsByDraw(Img im) {
        int levels = im.d.mips();
        boolean depth = im.aspect == VK_IMAGE_ASPECT_DEPTH_BIT; // shadowtex mip chains (Iris generateShadowMipmap)
        long[][] vs = mipDraw.get(im);
        try (MemoryStack s = stackPush()) {
            if (mipSetLayout == 0) {
                LongBuffer lb = s.mallocLong(1);
                VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(1, s);
                b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
                check(vkCreateDescriptorSetLayout(device(), VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lb), "mip set layout");
                mipSetLayout = lb.get(0);
                check(vkCreatePipelineLayout(device(), VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(mipSetLayout)), null, lb), "mip layout");
                mipLayout = lb.get(0);
                VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(1, s);
                ps.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(256);
                check(vkCreateDescriptorPool(device(), VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(256).pPoolSizes(ps), null, lb), "mip pool");
                mipPool = lb.get(0);
                mipVs = mipModule(s, dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.VERTEX, MIP_VS);
                mipFs = mipModule(s, dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.FRAGMENT, MIP_FS);
            }
            if (depth && mipFsDepth == 0)
                mipFsDepth = mipModule(s, dev.elemore.vulkrow.shaderpack.PackGlsl.Stage.FRAGMENT, MIP_FS_DEPTH);
            Long pipe = mipPipes.get(im.format);
            if (pipe == null) {
                pipe = mipPipeline(s, im.format, depth);
                mipPipes.put(im.format, pipe);
            }
            if (vs == null) {
                vs = new long[3][];
                vs[0] = new long[levels];
                vs[1] = new long[levels - 1];
                vs[2] = new long[levels - 1]; // the pool of each set
                for (int m = 0; m < levels; m++)
                    vs[0][m] = view(im.image, 2, im.format, depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT, m, 1);
                LongBuffer lb = s.mallocLong(1);
                for (int m = 0; m + 1 < levels; m++) {
                    int r = vkAllocateDescriptorSets(device(), VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(mipPool)
                            .pSetLayouts(s.longs(mipSetLayout)), lb);
                    if (r == VK_ERROR_OUT_OF_POOL_MEMORY || r == VK_ERROR_FRAGMENTED_POOL) { // full (resizes): a successor pool
                        long full = mipPool;
                        mipOldPools.add(full);
                        int[] fl = mipPoolLive.get(full);
                        if (fl == null || fl[0] == 0)
                            retireMipPool(full);
                        VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(1, s);
                        ps.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(256);
                        check(vkCreateDescriptorPool(device(), VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(256).pPoolSizes(ps), null, lb), "mip pool");
                        mipPool = lb.get(0);
                        r = vkAllocateDescriptorSets(device(), VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(mipPool)
                                .pSetLayouts(s.longs(mipSetLayout)), lb);
                    }
                    check(r, "mip set");
                    vs[1][m] = lb.get(0);
                    vs[2][m] = mipPool;
                    mipPoolLive.computeIfAbsent(mipPool, k -> new int[1])[0]++;
                    VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, s);
                    w.get(0).sType$Default().dstSet(vs[1][m]).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                            .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(sampler(depth ? "NEAREST" : "LINEAR_NOMIP")).imageView(vs[0][m]).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                    vkUpdateDescriptorSets(device(), w, null);
                }
                mipDraw.put(im, vs);
            }
            VkCommandBuffer cb = cmd();
            // allocation free from here (native scratch): viewport, scissor, set, rendering info + attachment, barrier
            if (mipRecScratch == 0)
                mipRecScratch = MemoryUtil.nmemCalloc(1, 512);
            long vp = mipRecScratch, sc = vp + 32, set = sc + 32, ri = set + 16, att = ri + 128, mb = att + 128;
            // the caller's barrier ordered earlier writes before TRANSFER (a mip step is a blit stage): chain on to the draws
            int attStages = depth ? VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT : VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            int attRw = depth ? VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                    : VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            int attW = depth ? VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT : VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            mipBarrier(cb, mb, im, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | attStages,
                    VK_ACCESS_SHADER_READ_BIT | attRw);
            int w = im.d.width(), h = im.d.height();
            for (int m = 1; m < levels; m++) {
                int nw = Math.max(1, w / 2), nh = Math.max(1, h / 2);
                MemoryUtil.memSet(ri, 0, 256);
                VkRenderingAttachmentInfo.nsType(att, VK13.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO);
                VkRenderingAttachmentInfo.nimageView(att, vs[0][m]);
                VkRenderingAttachmentInfo.nimageLayout(att, VK_IMAGE_LAYOUT_GENERAL);
                VkRenderingAttachmentInfo.nloadOp(att, VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                VkRenderingAttachmentInfo.nstoreOp(att, VK_ATTACHMENT_STORE_OP_STORE);
                VkRenderingInfo.nsType(ri, VK13.VK_STRUCTURE_TYPE_RENDERING_INFO);
                VkExtent2D.nwidth(ri + VkRenderingInfo.RENDERAREA + VkRect2D.EXTENT, nw);
                VkExtent2D.nheight(ri + VkRenderingInfo.RENDERAREA + VkRect2D.EXTENT, nh);
                VkRenderingInfo.nlayerCount(ri, 1);
                if (depth) {
                    MemoryUtil.memPutAddress(ri + VkRenderingInfo.PDEPTHATTACHMENT, att);
                } else {
                    VkRenderingInfo.ncolorAttachmentCount(ri, 1);
                    MemoryUtil.memPutAddress(ri + VkRenderingInfo.PCOLORATTACHMENTS, att);
                }
                VK13.nvkCmdBeginRendering(cb, ri);
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
                MemoryUtil.memPutLong(set, vs[1][m - 1]);
                nvkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, mipLayout, 0, 1, set, 0, 0L);
                VkViewport.nx(vp, 0);
                VkViewport.ny(vp, 0);
                VkViewport.nwidth(vp, nw);
                VkViewport.nheight(vp, nh);
                VkViewport.nminDepth(vp, 0);
                VkViewport.nmaxDepth(vp, 1);
                nvkCmdSetViewport(cb, 0, 1, vp);
                VkExtent2D.nwidth(sc + VkRect2D.EXTENT, nw);
                VkExtent2D.nheight(sc + VkRect2D.EXTENT, nh);
                nvkCmdSetScissor(cb, 0, 1, sc);
                vkCmdDraw(cb, 3, 1, 0, 0);
                VK13.vkCmdEndRendering(cb);
                mipBarrier(cb, mb, im, depth ? VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT : VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, attW,
                        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | attStages | VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_SHADER_READ_BIT | attRw);
                w = nw;
                h = nh;
            }
        }
    }

    private long mipRecScratch;

    private void mipBarrier(VkCommandBuffer cb, long mb, Img im, int srcStage, int srcAccess, int dstStage, int dstAccess) {
        MemoryUtil.memSet(mb, 0, VkImageMemoryBarrier.SIZEOF);
        VkImageMemoryBarrier.nsType(mb, VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        VkImageMemoryBarrier.noldLayout(mb, VK_IMAGE_LAYOUT_GENERAL);
        VkImageMemoryBarrier.nnewLayout(mb, VK_IMAGE_LAYOUT_GENERAL);
        VkImageMemoryBarrier.nsrcQueueFamilyIndex(mb, VK_QUEUE_FAMILY_IGNORED);
        VkImageMemoryBarrier.ndstQueueFamilyIndex(mb, VK_QUEUE_FAMILY_IGNORED);
        VkImageMemoryBarrier.nimage(mb, im.image);
        VkImageMemoryBarrier.nsrcAccessMask(mb, srcAccess);
        VkImageMemoryBarrier.ndstAccessMask(mb, dstAccess);
        long range = mb + VkImageMemoryBarrier.SUBRESOURCERANGE;
        VkImageSubresourceRange.naspectMask(range, im.aspect == VK_IMAGE_ASPECT_DEPTH_BIT ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT);
        VkImageSubresourceRange.nlevelCount(range, im.d.mips());
        VkImageSubresourceRange.nlayerCount(range, 1);
        nvkCmdPipelineBarrier(cb, srcStage, dstStage, 0, 0, 0L, 0, 0L, 1, mb);
    }

    private long mipModule(MemoryStack s, dev.elemore.vulkrow.shaderpack.PackGlsl.Stage st, String src) {
        var c = dev.elemore.vulkrow.shaderpack.PackCompiler.compile(st, src, "vulkrow-mips-" + st);
        if (c.spirv() == null) throw new IllegalStateException("mip shader: " + c.error());
        ByteBuffer code = s.malloc(c.spirv().length).put(c.spirv()).flip();
        LongBuffer lb = s.mallocLong(1);
        check(vkCreateShaderModule(device(), VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(code), null, lb), "mip module");
        return lb.get(0);
    }

    private long mipPipeline(MemoryStack s, int format, boolean depth) {
        VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
        st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(mipVs).pName(s.UTF8("main"));
        st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(depth ? mipFsDepth : mipFs).pName(s.UTF8("main"));
        VkPipelineColorBlendAttachmentState.Buffer ba = VkPipelineColorBlendAttachmentState.calloc(depth ? 0 : 1, s);
        if (!depth)
            ba.get(0).colorWriteMask(0xF);
        VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s);
        ci.get(0).sType$Default().pNext(DynRendering.pipeline(s, depth ? VK_FORMAT_UNDEFINED : format, depth ? format : VK_FORMAT_UNDEFINED).address()).pStages(st)
                .pDepthStencilState(depth ? VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(true)
                        .depthWriteEnable(true).depthCompareOp(VK_COMPARE_OP_ALWAYS) : null)
                .pVertexInputState(VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default())
                .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1))
                .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                        .cullMode(VK_CULL_MODE_NONE).lineWidth(1f))
                .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(ba))
                .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)))
                .layout(mipLayout);
        LongBuffer lb = s.mallocLong(1);
        check(vkCreateGraphicsPipelines(device(), VK_NULL_HANDLE, ci, null, lb), "mip pipeline");
        return lb.get(0);
    }

    /** the draw-mip objects (pipelines, layouts, pool, per-image level views) */
    private void destroyMipDraw() {
        // deferred like every other object here: the last frames' command buffers may still use them (VUID-...-01026)
        for (long[][] vs : mipDraw.values())
            for (long v : vs[0]) releaseLater(() -> vkDestroyImageView(device(), v, null));
        mipDraw.clear();
        for (long pp : mipPipes.values()) releaseLater(() -> vkDestroyPipeline(device(), pp, null));
        mipPipes.clear();
        if (mipSetLayout != 0) {
            long vsm = mipVs, fsm = mipFs, fsd = mipFsDepth, pool = mipPool, lay = mipLayout, sl = mipSetLayout;
            for (long op : mipOldPools) releaseLater(() -> vkDestroyDescriptorPool(device(), op, null));
            mipOldPools.clear();
            mipPoolLive.clear();
            // after any set frees freeImage queued (FIFO): the pool goes last
            releaseLater(() -> {
                vkDestroyShaderModule(device(), vsm, null);
                vkDestroyShaderModule(device(), fsm, null);
                if (fsd != 0)
                    vkDestroyShaderModule(device(), fsd, null);
                vkDestroyDescriptorPool(device(), pool, null);
                vkDestroyPipelineLayout(device(), lay, null);
                vkDestroyDescriptorSetLayout(device(), sl, null);
            });
            mipSetLayout = 0;
            mipFsDepth = 0;
        }
    }

    @Override
    public void copy(int src, int dst) {
        Img a = img(src), b = img(dst);
        try (MemoryStack s = stackPush()) {
            VkImageCopy.Buffer r = VkImageCopy.calloc(1, s);
            r.srcSubresource().aspectMask(a.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.dstSubresource().aspectMask(b.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
            r.extent().width(a.d.width()).height(a.d.height()).depth(a.d.depth());
            vkCmdCopyImage(cmd(), a.image, VK_IMAGE_LAYOUT_GENERAL, b.image, VK_IMAGE_LAYOUT_GENERAL, r);
        }
    }

    @Override
    public void blit(int src, int dst) {
        Img a = img(src), b = img(dst);
        int la = enterTransfer(a, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        int lb = enterTransfer(b, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        int sa = a.imported != null ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
        int sb = b.imported != null ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
        try (MemoryStack s = stackPush()) {
            boolean sameSize = a.d.width() == b.d.width() && a.d.height() == b.d.height();
            if (a.format == b.format && sameSize) {
                VkImageCopy.Buffer r = VkImageCopy.calloc(1, s);
                r.srcSubresource().aspectMask(a.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.dstSubresource().aspectMask(b.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.extent().width(a.d.width()).height(a.d.height()).depth(1);
                vkCmdCopyImage(cmd(), a.image, sa, b.image, sb, r);
            } else if (a.aspect == VK_IMAGE_ASPECT_COLOR_BIT && b.aspect == VK_IMAGE_ASPECT_COLOR_BIT
                    && !(formatHas(a.format, VK_FORMAT_FEATURE_BLIT_SRC_BIT) && formatHas(b.format, VK_FORMAT_FEATURE_BLIT_DST_BIT))) {
                // V6AB: the device cannot blit this colour pair (VUID-vkCmdBlitImage-dstImage-02000, e.g. B10G11R11 on
                // lavapipe): convert with a compute pass instead; leave the transfer layouts first, the pass samples and stores
                // review 5a0778f #1: an imported source (the scene colour, kept in COLOR_ATTACHMENT_OPTIMAL by its owner) is sampled
                // by the draw, so it goes TRANSFER_SRC -> SHADER_READ_ONLY (the layout the descriptor then names) and back to its own layout
                if (a.imported != null) {
                    layout(cmd(), a.image, barrierAspect(a.format, a.aspect), 1, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    a.imported.set(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                }
                leaveTransfer(b, lb, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                try {
                    computeBlit(a, b, src, dst);
                } finally {
                    if (a.imported != null)
                        leaveTransfer(a, la, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                }
                return;
            } else if (a.aspect == VK_IMAGE_ASPECT_COLOR_BIT && b.aspect == VK_IMAGE_ASPECT_COLOR_BIT) {
                VkImageBlit.Buffer r = VkImageBlit.calloc(1, s);
                r.srcSubresource().aspectMask(a.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.srcOffsets(1).set(a.d.width(), a.d.height(), 1);
                r.dstSubresource().aspectMask(b.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.dstOffsets(1).set(b.d.width(), b.d.height(), 1);
                // review 5a0778f #2: LINEAR needs SAMPLED_IMAGE_FILTER_LINEAR on the source format (VUID-vkCmdBlitImage-filter-02001)
                vkCmdBlitImage(cmd(), a.image, sa, b.image, sb, r,
                        formatHas(a.format, VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST);
            } else if (a.format == b.format && a.aspect == VK_IMAGE_ASPECT_DEPTH_BIT && depthBlit(a.format)) {
                // depth resized for passes after the upscale cut: NEAREST is the only filter allowed for depth
                VkImageBlit.Buffer r = VkImageBlit.calloc(1, s);
                r.srcSubresource().aspectMask(a.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.srcOffsets(1).set(a.d.width(), a.d.height(), 1);
                r.dstSubresource().aspectMask(b.aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.dstOffsets(1).set(b.d.width(), b.d.height(), 1);
                vkCmdBlitImage(cmd(), a.image, sa, b.image, sb, r, VK_FILTER_NEAREST);
            } else {
                String note = "blit " + a.d.name() + " -> " + b.d.name() + " skipped: depth formats or sizes differ";
                if (!log.contains(note))
                    log.add(note);
            }
        }
        leaveTransfer(a, la, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        leaveTransfer(b, lb, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    }

    private final Map<Long, Boolean> formatFeatureOk = new HashMap<>();

    /** V6AB: does the format support the optimal-tiling feature bit (queried once per format and bit) */
    private boolean formatHas(int format, int bit) {
        return formatFeatureOk.computeIfAbsent(((long) format << 32) | bit, k -> {
            try (MemoryStack s = stackPush()) {
                VkFormatProperties fp = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(phys(), format, fp);
                return (fp.optimalTilingFeatures() & bit) == bit;
            }
        });
    }

    private final Map<String, Integer> blitPipes = new HashMap<>();

    private static final String BLIT_VS = "#version 450\nvoid main() { int i = gl_VertexIndex; "
            + "gl_Position = vec4(float(i & 1) * 2.0 - 1.0, float((i >> 1) & 1) * 2.0 - 1.0, 0.0, 1.0); }\n";
    private static final String BLIT_FS = "#version 450\nlayout(set = 0, binding = 0) uniform U { vec4 dstSize; };\n"
            + "layout(set = 0, binding = 1) uniform sampler2D srcImg;\nlayout(location = 0) out vec4 col;\n"
            + "void main() { col = textureLod(srcImg, gl_FragCoord.xy / dstSize.xy, 0.0); }\n";

    /**
     * V6AB: colour copy/convert/scale by a fullscreen draw (sample src, write dst as a colour attachment) for pairs the
     * device cannot blit; fenced on both sides because the executor's access tracking only knows transfers here.
     */
    private void computeBlit(Img a, Img b, int src, int dst) {
        boolean srcOk = a.imported != null || a.d.usage().contains("SAMPLED");
        if (!srcOk || !b.d.usage().contains("COLOR_ATTACHMENT") || b.imported != null) {
            String note = "blit " + a.d.name() + " -> " + b.d.name() + " skipped: " + b.d.vkFormat() + " has no blit support and no draw fallback here";
            if (!log.contains(note))
                log.add(note);
            return;
        }
        String note = "blit " + a.d.name() + " -> " + b.d.name() + ": " + b.d.vkFormat() + " lacks BLIT_DST here, using a fullscreen draw";
        if (!log.contains(note))
            log.add(note);
        int pipe = blitPipes.computeIfAbsent(b.d.vkFormat(), k -> {
            byte[] vs = spirv(dev.elemore.vulkrow.gpu.Glsl.compile("engine:blit.vert", BLIT_VS, dev.elemore.vulkrow.gpu.Glsl.VERTEX));
            byte[] fs = spirv(dev.elemore.vulkrow.gpu.Glsl.compile("engine:blit.frag", BLIT_FS, dev.elemore.vulkrow.gpu.Glsl.FRAGMENT));
            return createPipeline(new PipelineDesc("engine:blit-" + k, vs, fs, null, List.of(), List.of(k), List.of(),
                    List.of(new Slot(0, 0, "UNIFORM_BUFFER", "U", "U"), new Slot(0, 1, "SAMPLER", "sampler2D", "srcImg"))));
        });
        java.nio.ByteBuffer u = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.nativeOrder());
        u.putFloat(0, b.d.width()).putFloat(4, b.d.height());
        fence();
        draw(new Draw("engine:blit", pipe, new int[]{dst}, new int[]{0, 0, b.d.width(), b.d.height()},
                Map.of(1, Bind.image(src, formatHas(a.format, VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) ? "LINEAR_NOMIP" : "NEAREST")), Map.of(), u.array()));
        fence();
    }

    private static byte[] spirv(java.nio.ByteBuffer sp) {
        try {
            byte[] bytes = new byte[sp.remaining()];
            sp.duplicate().get(bytes);
            return bytes;
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(sp); // Glsl.compile hands the caller a memAlloc'd buffer (review 5a0778f #3)
        }
    }

    /** full memory barrier around the compute blit (the executor's access tracking only knows transfers here) */
    private void fence() {
        try (MemoryStack s = stackPush()) {
            vkCmdPipelineBarrier(cmd(), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                    VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                            .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT), null, null);
        }
    }

    private final Map<Integer, Boolean> depthBlitOk = new HashMap<>();

    private boolean depthBlit(int format) {
        return depthBlitOk.computeIfAbsent(format, f -> {
            try (MemoryStack s = stackPush()) {
                VkFormatProperties fp = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(phys(), f, fp);
                int need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT;
                return (fp.optimalTilingFeatures() & need) == need;
            }
        });
    }

    private int enterTransfer(Img im, int to) {
        if (im.imported == null)
            return VK_IMAGE_LAYOUT_GENERAL;
        int was = im.imported.get();
        layout(cmd(), im.image, barrierAspect(im.format, im.aspect), 1, was, to);
        return was;
    }

    private void leaveTransfer(Img im, int was, int now) {
        if (im.imported == null)
            return;
        int back = was == VK_IMAGE_LAYOUT_UNDEFINED ? VK_IMAGE_LAYOUT_GENERAL : was;
        layout(cmd(), im.image, barrierAspect(im.format, im.aspect), 1, now, back);
        im.imported.set(back);
    }

    protected long sampler(String kind) {
        if (Bind.OWN.equals(kind)) // an image without an owner sampler (pack-made, offline) reads as before
            kind = "NEAREST";
        Long hit = samplers.get(kind); // no capturing lambda on the per-draw path
        if (hit != null) return hit;
        return samplers.computeIfAbsent(kind, k -> {
            try (MemoryStack s = stackPush()) {
                // "REPEAT_<kind>" wraps (Iris: noise texture, PNG custom textures without mcmeta clamp)
                boolean repeat = k.startsWith("REPEAT_");
                String b = repeat ? k.substring(7) : k;
                boolean mipPrefix = b.startsWith("MIP_"); // Iris's MIPPED_* shadow samplers (every level)
                if (mipPrefix)
                    b = b.substring(4);
                boolean linear = b.equals("LINEAR") || b.equals("LINEAR_NOMIP") || b.equals("COMPARE");
                boolean mips = mipPrefix || b.equals("LINEAR"); // only a pass's own mipmapped targets read other levels
                int wrap = repeat ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
                VkSamplerCreateInfo ci = VkSamplerCreateInfo.calloc(s).sType$Default()
                        .magFilter(linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST).minFilter(linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                        .mipmapMode(linear ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                        .addressModeU(wrap).addressModeV(wrap).addressModeW(wrap).maxLod(mips ? VK_LOD_CLAMP_NONE : 0f)
                        .compareEnable(b.equals("COMPARE") || b.equals("COMPARE_NEAREST")).compareOp(VK_COMPARE_OP_LESS_OR_EQUAL); // COMPARE_NEAREST
                LongBuffer lb = s.mallocLong(1);
                check(vkCreateSampler(device(), ci, null, lb), "sampler");
                return lb.get(0);
            }
        });
    }

    // ---- per-frame-slot uniform ring (perf: no buffer allocation per draw; chunks are kept and reused)
    private static final int UBO_CHUNK = 1 << 20, UBO_ALIGN = 256;
    private final List<List<HostBuf>> uboChunks = new ArrayList<>();
    private int uboSlot, uboChunk, uboCursor;

    /** call when frame slot {@code slot} starts recording again (its previous use has completed) */
    protected void resetUboRing(int slot) {
        while (uboChunks.size() <= slot)
            uboChunks.add(new ArrayList<>());
        uboSlot = slot;
        uboChunk = 0;
        uboCursor = 0;
    }

    /** the last {@link #uboAlloc}'s chunk index and byte offset (fields, not a returned array: no allocation per draw) */
    private int uboAtChunk, uboAtOffset;

    /** reserves {@code bytes} in the current slot's ring: {@link #uboAtChunk} / {@link #uboAtOffset} */
    private void uboAlloc(int bytes) {
        if (uboChunks.isEmpty())
            resetUboRing(0);
        List<HostBuf> chunks = uboChunks.get(uboSlot);
        int size = (bytes + UBO_ALIGN - 1) / UBO_ALIGN * UBO_ALIGN;
        if (uboChunk < chunks.size() && uboCursor + size > chunks.get(uboChunk).size()) {
            uboChunk++;
            uboCursor = 0;
        }
        if (uboChunk >= chunks.size())
            chunks.add(hostBuffer(Math.max(UBO_CHUNK, size), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT));
        else if (uboCursor == 0 && chunks.get(uboChunk).size() < size) {
            // a shared geometry block (many batches) can outgrow a reused chunk: replace it with a big enough one
            // (this slot's previous frame has completed, so nothing reads the old chunk)
            freeHostBufferAfterFrame(chunks.get(uboChunk));
            chunks.set(uboChunk, hostBuffer(Math.max(UBO_CHUNK, size), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT));
        }
        uboAtChunk = uboChunk;
        uboAtOffset = uboCursor;
        uboCursor += size;
    }

    /** chunks in use (tests / profile) */
    public int uboChunks() {
        int n = 0;
        for (List<HostBuf> l : uboChunks)
            n += l.size();
        return n;
    }

    private long[] sets(Pipe p, Map<Integer, Bind> set0, Map<Integer, Bind> set1, byte[] ubo) {
        uboAlloc(Math.max(16, ubo.length));
        HostBuf u = uboChunks.get(uboSlot).get(uboAtChunk);
        u.mapped().put(uboAtOffset, ubo);
        return sets(p, set0, set1, u.buffer(), uboAtOffset, Math.max(16, ubo.length));
    }

    /**
     * one set pair for many uniform blocks: the blocks are packed {@code stride} apart from one ring offset and
     * each batch binds the pair with dynamic offset {@code i * stride}. Returns {set0, set1, stride}.
     */
    private long[] setsShared(Pipe p, Map<Integer, Bind> set0, Map<Integer, Bind> set1, List<GeoBatch> batches) {
        int max = 16;
        for (GeoBatch b : batches)
            max = Math.max(max, b.uniforms().length);
        int stride = (max + UBO_ALIGN - 1) / UBO_ALIGN * UBO_ALIGN;
        uboAlloc(stride * Math.max(1, batches.size()));
        HostBuf u = uboChunks.get(uboSlot).get(uboAtChunk);
        int at = uboAtOffset;
        for (int i = 0; i < batches.size(); i++)
            u.mapped().put(at + i * stride, batches.get(i).uniforms());
        long[] ds = sets(p, set0, set1, u.buffer(), at, max);
        return new long[]{ds[0], ds[1], stride};
    }

    /** a bind map as arrays (identity cache: the executor's maps are cached per pass), so writing it allocates nothing */
    private record BindArr(int[] keys, Bind[] binds) {}

    private final Map<Map<Integer, Bind>, BindArr> bindArrs = new java.util.IdentityHashMap<>();

    private BindArr bindArr(Map<Integer, Bind> m) {
        BindArr r = bindArrs.get(m);
        if (r == null) {
            if (bindArrs.size() > 4096) bindArrs.clear(); // maps made per call (not cached by their owner) must not leak
            int[] k = new int[m.size()];
            Bind[] v = new Bind[m.size()];
            int i = 0;
            for (Map.Entry<Integer, Bind> e : m.entrySet()) {
                k[i] = e.getKey();
                v[i++] = e.getValue();
            }
            bindArrs.put(m, r = new BindArr(k, v));
        }
        return r;
    }

    /** native scratch for the descriptor writes (grown, never freed per call); returned set pair reused per call */
    private long dsScratch, dsScratchCap;
    private final long[] setsOut = new long[2];
    private static final long DS_ALLOC = 0, DS_LAYOUTS = 64, DS_OUT = 80, DS_WRITES = 96;

    private long dsScratch(int writes) {
        long need = DS_WRITES + (long) writes * (VkWriteDescriptorSet.SIZEOF + Math.max(VkDescriptorImageInfo.SIZEOF, VkDescriptorBufferInfo.SIZEOF));
        if (need > dsScratchCap) {
            if (dsScratch != 0) MemoryUtil.nmemFree(dsScratch);
            dsScratchCap = Math.max(need, 4096);
            dsScratch = MemoryUtil.nmemCalloc(1, dsScratchCap);
        }
        return dsScratch;
    }

    /**
     * Allocates and writes the pass's set pair (set 0: the uniform block + images, set 1: buffers). Allocation free
     * (native scratch, static struct setters, cached bind arrays); the returned array is reused by the next call.
     */
    private long[] sets(Pipe p, Map<Integer, Bind> set0, Map<Integer, Bind> set1, long uboBuffer, long uboOffset, long uboRange) {
        BindArr b0 = bindArr(set0), b1 = bindArr(set1);
        int count = 1 + b0.keys.length + b1.keys.length;
        long base = dsScratch(count);
        MemoryUtil.memSet(base, 0, DS_WRITES + (long) count * VkWriteDescriptorSet.SIZEOF);
        long ai = base + DS_ALLOC, lay = base + DS_LAYOUTS, out = base + DS_OUT;
        MemoryUtil.memPutLong(lay, p.set0());
        MemoryUtil.memPutLong(lay + 8, p.set1());
        VkDescriptorSetAllocateInfo.nsType(ai, VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO);
        VkDescriptorSetAllocateInfo.ndescriptorPool(ai, descriptorPool());
        VkDescriptorSetAllocateInfo.ndescriptorSetCount(ai, 2);
        MemoryUtil.memPutAddress(ai + VkDescriptorSetAllocateInfo.PSETLAYOUTS, lay);
        int r = nvkAllocateDescriptorSets(device(), ai, out);
        if ((r == VK_ERROR_OUT_OF_POOL_MEMORY || r == VK_ERROR_FRAGMENTED_POOL) && descriptorPoolExhausted()) {
            // substituted draws take two sets each; a busy world pass outgrows one pool per frame
            VkDescriptorSetAllocateInfo.ndescriptorPool(ai, descriptorPool());
            r = nvkAllocateDescriptorSets(device(), ai, out);
        }
        check(r, "descriptor sets");
        long s0 = MemoryUtil.memGetLong(out), s1 = MemoryUtil.memGetLong(out + 8);
        long w = base + DS_WRITES, info = w + (long) count * VkWriteDescriptorSet.SIZEOF;
        int infoSize = Math.max(VkDescriptorImageInfo.SIZEOF, VkDescriptorBufferInfo.SIZEOF);
        MemoryUtil.memSet(info, 0, (long) count * infoSize);
        VkWriteDescriptorSet.nsType(w, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
        VkWriteDescriptorSet.ndstSet(w, s0);
        VkWriteDescriptorSet.ndstBinding(w, 0);
        VkWriteDescriptorSet.ndescriptorType(w, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC);
        VkWriteDescriptorSet.ndescriptorCount(w, 1);
        VkDescriptorBufferInfo.nbuffer(info, uboBuffer);
        VkDescriptorBufferInfo.noffset(info, uboOffset);
        VkDescriptorBufferInfo.nrange(info, uboRange);
        MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PBUFFERINFO, info);
        int i = 1;
        for (int set = 0; set < 2; set++) {
            BindArr ba = set == 0 ? b0 : b1;
            for (int j = 0; j < ba.keys.length; j++, i++) {
                Bind b = ba.binds[j];
                long x = w + (long) i * VkWriteDescriptorSet.SIZEOF, xi = info + (long) i * infoSize;
                VkWriteDescriptorSet.nsType(x, VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                VkWriteDescriptorSet.ndstSet(x, set == 0 ? s0 : s1);
                VkWriteDescriptorSet.ndstBinding(x, ba.keys[j]);
                VkWriteDescriptorSet.ndescriptorCount(x, 1);
                if (b.external() != 0 || b.buffer() >= 0) { // external: a buffer of another renderer (Vulkrow's LODs)
                    HostBuf sb = b.external() != 0 ? null : bufs.get(b.buffer());
                    VkWriteDescriptorSet.ndescriptorType(x, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
                    VkDescriptorBufferInfo.nbuffer(xi, sb == null ? b.external() : sb.buffer());
                    VkDescriptorBufferInfo.noffset(xi, 0);
                    VkDescriptorBufferInfo.nrange(xi, sb == null ? VK_WHOLE_SIZE : storageRange(sb.size()));
                    MemoryUtil.memPutAddress(x + VkWriteDescriptorSet.PBUFFERINFO, xi);
                } else {
                    Img im = img(b.image());
                    boolean storage = "STORAGE".equals(b.sampler());
                    if (im.imported != null && !samplingLayout(im.imported.get()) && unpreparedSamples++ == 0)
                        log.add("imported " + im.d.name() + " sampled in layout " + im.imported.get() + " (no prepareSample before its descriptor)");
                    VkDescriptorImageInfo.nimageView(xi, storage ? im.viewMip0 : im.viewAll);
                    // an imported image (the block atlas) is sampled in the layout Vulkrow keeps it in
                    VkDescriptorImageInfo.nimageLayout(xi, im.imported != null && im.imported.get() != VK_IMAGE_LAYOUT_UNDEFINED ? im.imported.get() : VK_IMAGE_LAYOUT_GENERAL);
                    if (!storage) {
                        long own = Bind.OWN.equals(b.sampler()) && im.imported != null ? im.imported.sampler() : 0L;
                        VkDescriptorImageInfo.nsampler(xi, own != 0L ? own : sampler(b.sampler()));
                    }
                    VkWriteDescriptorSet.ndescriptorType(x, storage ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
                    MemoryUtil.memPutAddress(x + VkWriteDescriptorSet.PIMAGEINFO, xi);
                }
            }
        }
        nvkUpdateDescriptorSets(device(), count, w, 0, 0L);
        setsOut[0] = s0;
        setsOut[1] = s1;
        return setsOut;
    }

    @Override
    public void draw(Draw d) {
        Pipe p = pipes.get(d.pipeline());
        long[] ds = sets(p, d.set0(), d.set1(), d.uniforms());
        try (MemoryStack s = stackPush()) {
            int n = d.colour().length;
            int[] formats = new int[n];
            int aw = Integer.MAX_VALUE, ah = Integer.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                Img im = img(d.colour()[i]);
                formats[i] = im.format;
                aw = Math.min(aw, im.d.width());
                ah = Math.min(ah, im.d.height());
            }
            int[] v = d.viewport();
            if (n == 0) { // storage-only pass (every draw buffer is also a storage image): the viewport is the extent
                aw = v[0] + v[2];
                ah = v[1] + v[3];
            }
            dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.PACK);
            beginScope(s, d.colour(), -1, aw, ah);
            drawBody(s, p, ds, v, aw, ah);
            DynRendering.end(cmd());
        }
    }

    /**
     * {@link #draw} inside a rendering scope the frame graph opened over
     * {@code d.colour()} (GENERAL, LOAD / STORE, render area = the attachments' common extent): viewport, scissor, pipeline,
     * sets, the quad. Same commands as {@link #draw} minus its own scope.
     */
    public void drawInScope(Draw d) {
        Pipe p = pipes.get(d.pipeline());
        long[] ds = sets(p, d.set0(), d.set1(), d.uniforms());
        try (MemoryStack s = stackPush()) {
            int aw = Integer.MAX_VALUE, ah = Integer.MAX_VALUE;
            for (int h : d.colour()) {
                Img im = img(h);
                aw = Math.min(aw, im.d.width());
                ah = Math.min(ah, im.d.height());
            }
            dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.PACK);
            drawBody(s, p, ds, d.viewport(), aw, ah);
        }
    }

    /** the frame graph's view of an owned image: {vkImage, attachment view (mip 0), mip levels, vkFormat}; null when imported */
    public long[] graphImage(int h) {
        Img im = img(h);
        if (im.imported != null) return null;
        return new long[]{im.image, im.viewMip0, im.d.mips(), im.format};
    }

    /** two: the frame graph's view of a pack buffer (SSBO): {vkBuffer, size} */
    public long[] graphBuffer(int h) {
        HostBuf b = bufs.get(h);
        return new long[]{b.buffer(), b.size()};
    }

    /**
     * the device can record the frame graph's chains (synchronization2 + dynamic rendering enabled). In game the
     * Vulkrow device is Vulkan 1.4 with synchronization2 (baseline); offline backends say what they enabled.
     */
    public boolean graphChains() {
        return true;
    }

    /** the device for the pack's frame-graph executor (no bindless, no GPL, CPU scope times only) */
    public dev.elemore.vulkrow.frame.vk.NavDevice navDevice() {
        if (navDevice == null) navDevice = new dev.elemore.vulkrow.frame.vk.NavDevice(device(), true, false, false, 0, this::releaseLater);
        return navDevice;
    }

    private dev.elemore.vulkrow.frame.vk.NavDevice navDevice;
    /** frame-graph chains recorded on this device (closed with the backend if their executor was not closed) */
    final java.util.Set<PackChainGraph> graphChains = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    /** closes every live chain's executor (backend close, before the device's objects go) */
    protected void closeGraphChains() {
        for (PackChainGraph c : new ArrayList<>(graphChains))
            c.close();
        graphChains.clear();
    }

    /** native scratch for drawBody (viewport, scissor, set pair, dynamic offset, vertex buffer + offset) */
    private long drawScratch;

    private void drawBody(MemoryStack s, Pipe p, long[] ds, int[] v, int aw, int ah) {
        if (drawScratch == 0)
            drawScratch = MemoryUtil.nmemCalloc(1, 128);
        long vp = drawScratch, sc = vp + VkViewport.SIZEOF, sets = sc + VkRect2D.SIZEOF + 8, off = sets + 16, vb = off + 8;
        VkViewport.nx(vp, v[0]);
        VkViewport.ny(vp, v[1]);
        VkViewport.nwidth(vp, v[2]);
        VkViewport.nheight(vp, v[3]);
        VkViewport.nminDepth(vp, 0);
        VkViewport.nmaxDepth(vp, 1);
        VkOffset2D.nx(sc + VkRect2D.OFFSET, v[0]);
        VkOffset2D.ny(sc + VkRect2D.OFFSET, v[1]);
        VkExtent2D.nwidth(sc + VkRect2D.EXTENT, Math.max(0, Math.min(v[2], aw - v[0]))); // offset viewports (scale.<pass> x y)
        VkExtent2D.nheight(sc + VkRect2D.EXTENT, Math.max(0, Math.min(v[3], ah - v[1])));
        MemoryUtil.memPutLong(sets, ds[0]);
        MemoryUtil.memPutLong(sets + 8, ds[1]);
        MemoryUtil.memPutInt(off, 0);
        MemoryUtil.memPutLong(vb, quad.buffer());
        MemoryUtil.memPutLong(vb + 8, 0L);
        VkCommandBuffer cb = cmd();
        nvkCmdSetViewport(cb, 0, 1, vp);
        nvkCmdSetScissor(cb, 0, 1, sc);
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, p.pipeline());
        nvkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, p.layout(), 0, 2, sets, 1, off);
        nvkCmdBindVertexBuffers(cb, 0, 1, vb, vb + 8);
        vkCmdDraw(cb, quadStrip() ? 4 : 6, 1, 0, 0); // Iris's two triangles (quadVertices)
    }

    private final List<HostBuf> vbufs = new ArrayList<>();
    private HostBuf zeroVertex;

    /** binding 1 of vanilla layouts: Iris's constants for inputs a format lacks (VanillaLayout.defaults) */
    private HostBuf defaultVertex() {
        if (zeroVertex == null) {
            zeroVertex = hostBuffer(64, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
            zeroVertex.mapped().put(0, VanillaLayout.defaults());
        }
        return zeroVertex;
    }
    private HostBuf quadIndex;
    private int quadIndexQuads;

    @Override
    public int createVertexBuffer(String name, ByteBuffer data) {
        HostBuf b = hostBuffer(Math.max(16, data.remaining()), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        b.mapped().put(0, data, data.position(), data.remaining());
        vbufs.add(b);
        return vbufs.size() - 1;
    }

    @Override
    public void freeBuffer(int buffer) {
        HostBuf b = buffer >= 0 && buffer < vbufs.size() ? vbufs.get(buffer) : null;
        if (b == null)
            return;
        vbufs.set(buffer, null);
        freeHostBufferAfterFrame(b);
    }

    /** shared quad index buffer (0 1 2, 2 3 0 per quad), grown on demand */
    private long quadIndices(int quads) {
        if (quadIndex == null || quadIndexQuads < quads) {
            if (quadIndex != null)
                freeHostBufferAfterFrame(quadIndex);
            int n = Math.max(quads, 4096);
            quadIndex = hostBuffer(n * 6L * 4, VK_BUFFER_USAGE_INDEX_BUFFER_BIT);
            ByteBuffer m = quadIndex.mapped();
            for (int q = 0; q < n; q++) {
                int v = q * 4, o = q * 24;
                m.putInt(o, v).putInt(o + 4, v + 1).putInt(o + 8, v + 2).putInt(o + 12, v + 2).putInt(o + 16, v + 3).putInt(o + 20, v);
            }
            quadIndexQuads = n;
        }
        return quadIndex.buffer();
    }

    @Override
    public void drawGeometry(GeoDraw d) {
        Pipe p = pipes.get(d.pipeline());
        int maxQuads = 1;
        for (GeoBatch gb : d.batches())
            maxQuads = Math.max(maxQuads, gb.quads());
        long[] ds = setsShared(p, d.set0(), d.set1(), d.batches()); // one set pair, a dynamic offset per batch
        int nb = d.batches().size();
        long ib = quadIndices(maxQuads);
        try (MemoryStack s = stackPush()) {
            int n = d.colour().length;
            int[] formats = new int[n];
            int aw = Integer.MAX_VALUE, ah = Integer.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                Img im = img(d.colour()[i]);
                formats[i] = im.format;
                aw = Math.min(aw, im.d.width());
                ah = Math.min(ah, im.d.height());
            }
            int depthFmt = 0;
            if (d.depth() >= 0) {
                Img dm = img(d.depth());
                depthFmt = dm.format;
                aw = Math.min(aw, dm.d.width());
                ah = Math.min(ah, dm.d.height());
            }
            dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.PACK);
            beginScope(s, d.colour(), d.depth(), aw, ah);
            int[] v = d.viewport();
            vkCmdSetViewport(cmd(), 0, VkViewport.calloc(1, s).x(v[0]).y(v[1]).width(v[2]).height(v[3]).minDepth(0).maxDepth(1));
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.get(0).offset().set(v[0], v[1]);
            sc.get(0).extent().set(Math.min(v[2], aw), Math.min(v[3], ah));
            vkCmdSetScissor(cmd(), 0, sc);
            vkCmdBindPipeline(cmd(), VK_PIPELINE_BIND_POINT_GRAPHICS, p.pipeline());
            if (p.aux()) // binding 2 (aux stream) as in bindExternalDraw: zeros, the batches carry no aux stream (VUID 04007)
                vkCmdBindVertexBuffers(cmd(), 2, s.longs(auxFallback().buffer()), s.longs(0));
            boolean boundQuadIndex = false;
            LongBuffer pair = s.longs(ds[0], ds[1]);
            java.nio.IntBuffer dyn = s.mallocInt(1);
            for (int i = 0; i < nb; i++) {
                GeoBatch gb = d.batches().get(i);
                dyn.put(0, (int) (i * ds[2]));
                PackFrameInputs.Indirect ind = gb.indirect();
                if (ind != null) {
                    // Vulkrow's own section buffers and the indirect commands it wrote
                    if (ind.drawCount() <= 0)
                        continue;
                    vkCmdBindDescriptorSets(cmd(), VK_PIPELINE_BIND_POINT_GRAPHICS, p.layout(), 0, pair, dyn);
                    if (ind.vertexBuffer() != 0) // 0 = vertex pulling (LOD lists), no vertex buffer
                        vkCmdBindVertexBuffers(cmd(), 0, s.longs(ind.vertexBuffer()), s.longs(0));
                    vkCmdBindIndexBuffer(cmd(), ind.indexBuffer(), 0, ind.indexType());
                    if (ind.countBuffer() != 0) // the LOD cull's count-headed lists (tier T-A)
                        org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount(cmd(), ind.indirectBuffer(), ind.indirectOffset(), ind.countBuffer(),
                                ind.countOffset(), ind.drawCount(), ind.stride());
                    else
                        vkCmdDrawIndexedIndirect(cmd(), ind.indirectBuffer(), ind.indirectOffset(), ind.drawCount(), ind.stride());
                    boundQuadIndex = false;
                    continue;
                }
                if (gb.quads() <= 0)
                    continue;
                if (!boundQuadIndex) {
                    vkCmdBindIndexBuffer(cmd(), ib, 0, VK_INDEX_TYPE_UINT32);
                    boundQuadIndex = true;
                }
                vkCmdBindDescriptorSets(cmd(), VK_PIPELINE_BIND_POINT_GRAPHICS, p.layout(), 0, pair, dyn);
                vkCmdBindVertexBuffers(cmd(), 1, s.longs(defaultVertex().buffer()), s.longs(0)); // constants binding (vanilla layouts)
                if (gb.vertexBuffer() >= 0)
                    vkCmdBindVertexBuffers(cmd(), 0, s.longs(vbufs.get(gb.vertexBuffer()).buffer()), s.longs(0));
                else
                    vkCmdBindVertexBuffers(cmd(), 0, s.longs(gb.externalBuffer()), s.longs(gb.externalOffset()));
                vkCmdDrawIndexed(cmd(), gb.quads() * 6, 1, 0, 0, 0);
            }
            DynRendering.end(cmd());
        }
    }

    // ------------------------------------------------------------------------------------------------ external draws

    private boolean attachmentsOpen;

    /** one render pass instance over a pack pass's attachments for draws Vulkrow's renderer issues (substituted draws) */
    @Override
    public void beginAttachments(String pass, int[] colour, int depth, int[] viewport) {
        if (attachmentsOpen)
            throw new IllegalStateException("beginAttachments " + pass + " while attachments are open");
        try (MemoryStack s = stackPush()) {
            int n = colour.length;
            int[] formats = new int[n];
            int aw = Integer.MAX_VALUE, ah = Integer.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                Img im = img(colour[i]);
                formats[i] = im.format;
                aw = Math.min(aw, im.d.width());
                ah = Math.min(ah, im.d.height());
            }
            int depthFmt = 0;
            if (depth >= 0) {
                Img dm = img(depth);
                depthFmt = dm.format;
                aw = Math.min(aw, dm.d.width());
                ah = Math.min(ah, dm.d.height());
            }
            dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.PACK);
            beginScope(s, colour, depth, aw, ah);
            vkCmdSetViewport(cmd(), 0, VkViewport.calloc(1, s).x(viewport[0]).y(viewport[1]).width(viewport[2]).height(viewport[3]).minDepth(0).maxDepth(1));
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.get(0).offset().set(viewport[0], viewport[1]);
            sc.get(0).extent().set(Math.min(viewport[2], aw), Math.min(viewport[3], ah));
            vkCmdSetScissor(cmd(), 0, sc);
            attachmentsOpen = true;
        }
    }

    @Override
    public void bindExternalDraw(String pass, int pipeline, Map<Integer, Bind> set0, Map<Integer, Bind> set1, byte[] uniforms) {
        if (!attachmentsOpen)
            throw new IllegalStateException("bindExternalDraw " + pass + " outside beginAttachments");
        Pipe p = pipes.get(pipeline);
        long[] ds = sets(p, set0, set1, uniforms);
        try (MemoryStack s = stackPush()) {
            vkCmdBindPipeline(cmd(), VK_PIPELINE_BIND_POINT_GRAPHICS, p.pipeline());
            vkCmdBindDescriptorSets(cmd(), VK_PIPELINE_BIND_POINT_GRAPHICS, p.layout(), 0, s.longs(ds[0], ds[1]), s.ints(0));
            vkCmdBindVertexBuffers(cmd(), 1, s.longs(defaultVertex().buffer()), s.longs(0)); // inputs the vanilla format lacks
            if (p.aux()) // zeros until the Drawer binds the draw's aux stream (a VBO draw keeps them)
                vkCmdBindVertexBuffers(cmd(), 2, s.longs(auxFallback().buffer()), s.longs(0));
        }
    }

    @Override
    public boolean pipelineAux(int pipeline) {
        return pipeline >= 0 && pipeline < pipes.size() && pipes.get(pipeline).aux();
    }

    /** vertices the zero aux fallback covers (a larger draw that skips the Drawer's CPU path reads past it: robust access) */
    static final int AUX_FALLBACK_VERTICES = 1 << 16;
    private HostBuf auxFallback;

    private HostBuf auxFallback() {
        if (auxFallback == null) {
            auxFallback = hostBuffer((long) AUX_FALLBACK_VERTICES * ExtendedVertexData.STRIDE, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
            ByteBuffer m = auxFallback.mapped();
            MemoryUtil.memSet(MemoryUtil.memAddress0(m), 0, m.capacity());
        }
        return auxFallback;
    }

    @Override
    public void endAttachments() {
        if (!attachmentsOpen)
            throw new IllegalStateException("endAttachments without beginAttachments");
        DynRendering.end(cmd());
        attachmentsOpen = false;
    }

    @Override
    public void dispatch(Dispatch d) {
        Pipe p = pipes.get(d.pipeline());
        long[] ds = sets(p, d.set0(), d.set1(), d.uniforms());
        // native scratch for the set pair + dynamic offset (MemoryStack.longs / ints wrap heap buffer objects)
        if (dispatchScratch == 0)
            dispatchScratch = MemoryUtil.nmemCalloc(1, 32);
        MemoryUtil.memPutLong(dispatchScratch, ds[0]);
        MemoryUtil.memPutLong(dispatchScratch + 8, ds[1]);
        MemoryUtil.memPutInt(dispatchScratch + 16, 0);
        VkCommandBuffer cb = cmd();
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p.pipeline());
        nvkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, p.layout(), 0, 2, dispatchScratch, 1, dispatchScratch + 16);
        int[] g = d.groups();
        vkCmdDispatch(cb, g[0], g[1], g[2]);
    }

    private long dispatchScratch;

    private final List<HostBuf> rawBufs = new ArrayList<>();

    /**
     * a host-visible VkBuffer holding {@code data} (storage, index and indirect use), standing
     * in for a buffer another renderer owns (Vulkrow's LOD buffers). Freed by {@link #freeRawBuffers} or with the shared
     * objects.
     */
    public long rawBuffer(ByteBuffer data) {
        int usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT
                | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        HostBuf b = hostBuffer(Math.max(16, data.remaining()), usage);
        b.mapped().put(0, data, data.position(), data.remaining());
        rawBufs.add(b);
        return b.buffer();
    }

    public void freeRawBuffers() {
        for (HostBuf b : rawBufs)
            freeHostBufferAfterFrame(b);
        rawBufs.clear();
    }

    /** destroys pipelines, layouts, samplers, render passes, framebuffers (deferred), owned images and buffers */
    protected void destroyShared() {
        if (dsScratch != 0) {
            MemoryUtil.nmemFree(dsScratch);
            dsScratch = 0;
            dsScratchCap = 0;
        }
        if (mipScratch != 0) {
            MemoryUtil.nmemFree(mipScratch);
            mipScratch = 0;
        }
        destroyMipDraw();
        if (mipRecScratch != 0) {
            MemoryUtil.nmemFree(mipRecScratch);
            mipRecScratch = 0;
        }
        if (drawScratch != 0) {
            MemoryUtil.nmemFree(drawScratch);
            drawScratch = 0;
        }
        if (dispatchScratch != 0) {
            MemoryUtil.nmemFree(dispatchScratch);
            dispatchScratch = 0;
        }
        freeRawBuffers();
        for (int i = 0; i < imgs.size(); i++)
            freeImage(i);
        List<Pipe> ps = new ArrayList<>();
        for (Pipe p : pipes)
            if (p != null)
                ps.add(p);
        List<Long> sm = new ArrayList<>(samplers.values());
        List<HostBuf> bs = new ArrayList<>();
        for (HostBuf b : bufs)
            if (b != null) // freeStorageBuffer leaves null slots
                bs.add(b);
        for (List<HostBuf> l : uboChunks)
            bs.addAll(l);
        uboChunks.clear();
        for (HostBuf vb : vbufs)
            if (vb != null)
                bs.add(vb);
        vbufs.clear();
        if (quadIndex != null)
            bs.add(quadIndex);
        if (zeroVertex != null)
            bs.add(zeroVertex);
        zeroVertex = null;
        if (auxFallback != null)
            bs.add(auxFallback);
        auxFallback = null;
        quadIndex = null;
        quadIndexQuads = 0;
        HostBuf q = quad;
        releaseLater(() -> {
            for (Pipe p : ps) {
                vkDestroyPipeline(device(), p.pipeline(), null);
                vkDestroyPipelineLayout(device(), p.layout(), null);
                vkDestroyDescriptorSetLayout(device(), p.set0(), null);
                vkDestroyDescriptorSetLayout(device(), p.set1(), null);
            }
            for (long x : sm)
                vkDestroySampler(device(), x, null);
            for (HostBuf b : bs)
                freeHostBuffer(b);
            if (q != null)
                freeHostBuffer(q);
        });
        pipes.clear();
        blitPipes.clear(); // review 5a0778f #3: indices into pipes
        samplers.clear();
        bufs.clear();
        quad = null;
    }

    protected static IntBuffer unused(IntBuffer b) {
        return b;
    }
}
