package dev.elemore.vulkrow.deferred;

import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SceneTarget;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT G-buffer images and the two nested phases of the main pass ({@link DefaultMainPass.ExtraPhase},
 * contract rule 2): OPAQUE (scene colour + depth + the opaque G-buffer, cleared on the phase's first begin) around
 * the opaque terrain layers, TRANSLUCENT (+ the front-surface texel, cleared too) around the translucent layer.
 * Images follow the main target's size at begin (render size inside the render-scale phase). Framebuffers are made at
 * begin for the CURRENT colour / depth / G-buffer views (dynamic-rendering scopes, nothing cached per view).
 * Created lazily on the first No-RT frame, freed by {@link #free} (tier change, world unload, resize).
 * <p>
 * two layouts, fixed per object. WIDE ({@link GBufferLayout}): one RGBA32UI opaque image + one RGBA16UI
 * translucent image, 24 B/px. COMPACT ({@link dev.elemore.vulkrow.nav.gbuffer.GBufferCompact}): three R32_UINT opaque words
 * (attachments 2, 3, 4 of the pass = fragment locations 1, 2, 3) + one R32_UINT translucent word, 16 B/px.
 */
public final class GBufferTargets {
    /** VK_FORMAT_R32_UINT, every word of the compact layout */
    public static final int COMPACT_FORMAT = VK_FORMAT_R32_UINT;

    public final boolean compact;
    private VulkanImage[] opaque, translucent;
    private int width, height;
    private RenderPass opaqueClear, opaqueLoad, transClear, transLoad;
    private SceneTarget passOwner;

    public final Phase opaquePhase = new Phase(0);
    public final Phase translucentPhase = new Phase(1);

    public GBufferTargets(boolean compact) {
        this.compact = compact;
    }

    /** opaque images: 1 (wide) or 3 (compact words) */
    public int opaqueWords() {
        return compact ? 3 : 1;
    }

    /** opaque image {@code i} (0 = the wide texel or compact w0), null before the first begin */
    public VulkanImage opaque(int i) {
        return opaque == null ? null : opaque[i];
    }

    public VulkanImage translucent() {
        return translucent == null ? null : translucent[0];
    }

    /** every allocated G-buffer image (opaque words, then translucent); empty before the first begin */
    public VulkanImage[] images() {
        if (opaque == null) return new VulkanImage[0];
        VulkanImage[] all = java.util.Arrays.copyOf(opaque, opaque.length + 1);
        all[opaque.length] = translucent[0];
        return all;
    }

    public long bytes() {
        if (opaque == null) return 0;
        return compact ? dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.bytes(width, height) : GBufferLayout.bytes(width, height);
    }

    /** The phase objects DefaultMainPass opens; {@code first} = this frame's first begin of the phase (clears its texel). */
    public final class Phase implements DefaultMainPass.ExtraPhase {
        final int kind;

        Phase(int kind) {
            this.kind = kind;
        }

        @Override
        public void begin(VkCommandBuffer cb, MemoryStack stack, SceneTarget target, boolean first) {
            ensure(target);
            VulkanImage[] imgs = kind == 0 ? opaque : translucent;
            for (VulkanImage img : imgs) {
                if (first)
                    img.setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED); // cleared by the pass: old contents are dead
                img.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                img.markAttachmentUse();
            }
            RenderPass rp = kind == 0 ? (first ? opaqueClear : opaqueLoad) : (first ? transClear : transLoad);
            target.beginRenderPass(cb, rp, imgs, stack);
            vkCmdSetViewport(cb, 0, target.viewport(stack));
            vkCmdSetScissor(cb, 0, target.scissor(stack));
            dev.elemore.vulkrow.glshim.GlState.reapplyViewportAndScissor();
        }

        @Override
        public boolean owns(RenderPass pass) {
            return kind == 0 ? pass == opaqueClear || pass == opaqueLoad : pass == transClear || pass == transLoad;
        }

        /** the scope whose formats the terrain variant pipelines are built for (clear and load have the same formats) */
        public RenderPass pass() {
            return kind == 0 ? opaqueLoad : transLoad;
        }
    }

    private void ensure(SceneTarget target) {
        int w = target.getWidth(), h = target.getHeight();
        if (passOwner != target || opaqueClear == null)
            createPasses(target);
        if (opaque != null && w == width && h == height)
            return;
        releaseImages();
        width = w;
        height = h;
        int usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        opaque = new VulkanImage[opaqueWords()];
        for (int i = 0; i < opaque.length; i++)
            opaque[i] = VulkanImage.builder(w, h).setName(compact ? "Vulkrow No-RT G-buffer (compact w" + i + ")" : "Vulkrow No-RT G-buffer (opaque)")
                    .setFormat(compact ? COMPACT_FORMAT : GBufferLayout.OPAQUE_FORMAT).setUsage(usage).setLinearFiltering(false).setClamp(true).createVulkanImage();
        translucent = new VulkanImage[]{VulkanImage.builder(w, h).setName(compact ? "Vulkrow No-RT G-buffer (compact translucent)" : "Vulkrow No-RT G-buffer (translucent front)")
                .setFormat(compact ? COMPACT_FORMAT : GBufferLayout.TRANSLUCENT_FORMAT).setUsage(usage).setLinearFiltering(false).setClamp(true).createVulkanImage()};
    }

    private void createPasses(SceneTarget target) {
        destroyPasses();
        passOwner = target;
        int cf = target.getFormat(), df = target.getDepthFormat();
        int[] of = new int[opaqueWords()];
        java.util.Arrays.fill(of, compact ? COMPACT_FORMAT : GBufferLayout.OPAQUE_FORMAT);
        int[] tf = {compact ? COMPACT_FORMAT : GBufferLayout.TRANSLUCENT_FORMAT};
        opaqueClear = pass(target, cf, df, of, VK_ATTACHMENT_LOAD_OP_CLEAR);
        opaqueLoad = pass(target, cf, df, of, VK_ATTACHMENT_LOAD_OP_LOAD);
        transClear = pass(target, cf, df, tf, VK_ATTACHMENT_LOAD_OP_CLEAR);
        transLoad = pass(target, cf, df, tf, VK_ATTACHMENT_LOAD_OP_LOAD);
    }

    /** colour + depth load/store exactly like DefaultMainPass's aux pass (same final layouts: compatible attachments) */
    private static RenderPass pass(SceneTarget target, int colorFormat, int depthFormat, int[] extraFormats, int extraLoad) {
        RenderPass.AttachmentInfo c = new RenderPass.AttachmentInfo(RenderPass.AttachmentInfo.Type.COLOR, colorFormat)
                .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE).setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        RenderPass.AttachmentInfo d = new RenderPass.AttachmentInfo(RenderPass.AttachmentInfo.Type.DEPTH, depthFormat)
                .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        int[] loads = new int[extraFormats.length];
        java.util.Arrays.fill(loads, extraLoad);
        return RenderPass.withExtraColor(target, c, d, extraFormats, loads);
    }

    private void releaseImages() {
        for (VulkanImage[] set : new VulkanImage[][]{opaque, translucent})
            if (set != null) for (VulkanImage img : set) img.free();
        opaque = translucent = null;
        width = height = 0;
    }

    private void destroyPasses() {
        opaqueClear = opaqueLoad = transClear = transLoad = null;
        passOwner = null;
    }

    /**
     * Images back to nothing (deferred frees); the next begin recreates them. The four scope objects stay for the session
     * (pipelines are keyed by their formats). Never inside an open phase.
     */
    public void free() {
        releaseImages();
    }

    /** game shutdown (Vulkan.cleanUp, device idle): images (deferred frees, run before the device goes) and the scopes. */
    public void destroy() {
        releaseImages();
        destroyPasses();
    }
}
