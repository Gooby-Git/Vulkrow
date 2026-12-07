package net.vulkanmod.vulkan.framebuffer;

import dev.elemore.vulkrow.gpu.DynRendering;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.VK10.*;

/**
 * A rendering scope of one {@link Framebuffer}: its attachments' formats, load / store ops and the layout each colour
 * attachment is left in. There is no VkRenderPass or VkFramebuffer behind it any more. {@link #begin} opens a
 * dynamic-rendering scope on the framebuffer's CURRENT images (the swapchain's acquired image, the scene target's active
 * set), {@link #endRenderPass} closes it and records what the render pass's final layout used to do as an explicit
 * transition (PRESENT_SRC for the swapchain, SHADER_READ_ONLY for GL framebuffers sampled later). Pipelines are built for
 * {@link #formats()}, so any scope with the same formats draws with the same pipelines. The object itself stays the
 * identity callers compare (DefaultMainPass, MainPassArbiter, the G-buffer phases).
 */
public class RenderPass {
    Framebuffer framebuffer;

    /**
     * feedback loop. An image sampled while it is an attachment of the bound scope: the scope is ended and
     * restarted with that attachment in GENERAL (initial and end transitions recorded in the frame command buffer around
     * the restart). {@code pending*} = requested for the next begin of a framebuffer that has the image; {@code active*} =
     * the images GENERAL in the scope now. One bound scope at a time, so static.
     */
    private static VulkanImage pendingColor, pendingDepth, activeColor, activeDepth;
    private int activeMask;

    /** the image is an attachment of the bound scope and is GENERAL for it (a feedback loop already set up) */
    public static boolean isFeedbackActive(VulkanImage image) {
        return image != null && (image == activeColor || image == activeDepth);
    }

    /** request GENERAL for {@code image} in the next scope begun on a framebuffer that attaches it */
    public static void requestFeedback(VulkanImage image, boolean depth) {
        if (depth) pendingDepth = image; else pendingColor = image;
    }

    final int attachmentCount;
    AttachmentInfo colorAttachmentInfo;
    AttachmentInfo depthAttachmentInfo;

    /**
     * extra colour attachments after colour 0 (fragment locations 1..). Empty for every scope but
     * the deferred ones. Loaded or cleared to zero bits, stored, COLOR_ATTACHMENT_OPTIMAL in and out; the owner
     * (dev.elemore.vulkrow.deferred.GBufferTargets) transitions them before the scope begins and passes their images to begin.
     */
    private final int[] extraFormats, extraLoadOps;
    private final AttachmentFormats formats;

    public RenderPass(Framebuffer framebuffer, AttachmentInfo colorAttachmentInfo, AttachmentInfo depthAttachmentInfo) {
        this(framebuffer, colorAttachmentInfo, depthAttachmentInfo, new int[0], new int[0]);
    }

    /** a scope with extra colour attachments ({@code formats[i]}, {@code loadOps[i]} LOAD or CLEAR); needs colour 0 and depth. */
    public static RenderPass withExtraColor(Framebuffer framebuffer, AttachmentInfo colorAttachmentInfo, AttachmentInfo depthAttachmentInfo,
                                            int[] formats, int[] loadOps) {
        if (colorAttachmentInfo == null || depthAttachmentInfo == null || formats.length != loadOps.length || formats.length == 0)
            throw new IllegalArgumentException("extra colour attachments need colour 0, depth and one load op per format");
        return new RenderPass(framebuffer, colorAttachmentInfo, depthAttachmentInfo, formats.clone(), loadOps.clone());
    }

    private RenderPass(Framebuffer framebuffer, AttachmentInfo colorAttachmentInfo, AttachmentInfo depthAttachmentInfo,
                       int[] extraFormats, int[] extraLoadOps) {
        this.extraFormats = extraFormats;
        this.extraLoadOps = extraLoadOps;
        this.framebuffer = framebuffer;
        this.colorAttachmentInfo = colorAttachmentInfo;
        this.depthAttachmentInfo = depthAttachmentInfo;

        int count = 0;
        if (colorAttachmentInfo != null)
            count++;
        if (depthAttachmentInfo != null)
            count++;

        this.attachmentCount = count + extraFormats.length;
        int[] colours = new int[colorAttachmentInfo == null ? 0 : 1 + extraFormats.length];
        if (colours.length > 0) {
            colours[0] = colorAttachmentInfo.format;
            System.arraycopy(extraFormats, 0, colours, 1, extraFormats.length);
        }
        this.formats = AttachmentFormats.of(colours, depthAttachmentInfo != null ? depthAttachmentInfo.format : 0);
    }

    /**
     * invariant: each attachment goes from its TRACKED layout to the scope's attachment layout here, in the
     * buffer that records the scope (compare and skip: no barrier when already there), and is marked used by the frame (see
     * VulkanImage.markAttachmentUse). endRenderPass sets the tracker to the final layout.
     */
    private void prepareAttachments(VkCommandBuffer commandBuffer, MemoryStack stack) {
        // an attachment requested as a feedback target (sampled while attached) is GENERAL for this scope
        int mask = 0;
        VulkanImage color = null, depth = null;
        if (colorAttachmentInfo != null) {
            color = framebuffer.getColorAttachment();
            if (pendingColor != null && pendingColor == color) mask |= 1;
        }
        if (depthAttachmentInfo != null) {
            depth = framebuffer.getDepthAttachment();
            if (pendingDepth != null && pendingDepth == depth) mask |= 2;
        }
        pendingColor = pendingDepth = null;
        this.activeMask = mask;
        activeColor = (mask & 1) != 0 ? color : null;
        activeDepth = (mask & 2) != 0 ? depth : null;
        if (color != null) {
            color.transitionImageLayout(stack, commandBuffer, (mask & 1) != 0 ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            color.markAttachmentUse();
        }
        if (depth != null) {
            depth.transitionImageLayout(stack, commandBuffer, (mask & 2) != 0 ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            depth.markAttachmentUse();
        }
    }

    /**
     * Opens the scope on the framebuffer's current images. {@code extras}: the extra colour images (locations 1..), in
     * COLOR_ATTACHMENT_OPTIMAL already; null for a scope without extras. Clear values: colour 0 = VRenderSystem.clearColor,
     * depth 1, extras all-zero bits (= invalid G-buffer texel), as the render passes cleared.
     */
    public void begin(VkCommandBuffer commandBuffer, MemoryStack stack, VulkanImage[] extras) {
        if (extraFormats.length != (extras == null ? 0 : extras.length))
            throw new IllegalArgumentException("scope has " + extraFormats.length + " extra colour attachments, begin got " + (extras == null ? 0 : extras.length));
        prepareAttachments(commandBuffer, stack);

        VkRenderingAttachmentInfo.Buffer colours = null;
        if (colorAttachmentInfo != null) {
            colours = DynRendering.colors(stack, 1 + extraFormats.length);
            java.nio.FloatBuffer cc = VRenderSystem.clearColor;
            DynRendering.color(colours.get(0), framebuffer.getColorAttachment().getImageView(),
                    (activeMask & 1) != 0 ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    colorAttachmentInfo.loadOp, colorAttachmentInfo.storeOp, cc.get(0), cc.get(1), cc.get(2), cc.get(3));
            for (int e = 0; e < extraFormats.length; e++)
                DynRendering.colorZero(colours.get(1 + e), extras[e].getImageView(), VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        extraLoadOps[e], VK_ATTACHMENT_STORE_OP_STORE);
        }
        VkRenderingAttachmentInfo depth = null;
        if (depthAttachmentInfo != null)
            depth = DynRendering.depth(stack, framebuffer.getDepthAttachment().getImageView(),
                    (activeMask & 2) != 0 ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    depthAttachmentInfo.loadOp, depthAttachmentInfo.storeOp, dev.elemore.vulkrow.gpu.depth.DepthPhase.clearValue(1.0f));

        dev.elemore.vulkrow.apiimpl.FrameCounters.pass(dev.elemore.vulkrow.apiimpl.FrameCounters.MAIN);
        DynRendering.begin(commandBuffer, DynRendering.info(stack, framebuffer.getWidth(), framebuffer.getHeight(), colours, depth,
                depthAttachmentInfo != null ? depthAttachmentInfo.format : 0));

        Renderer.getInstance().setBoundRenderPass(this);
    }

    /**
     * the frame graph opened a scope with this scope's formats on the framebuffer's current images (the
     * {@code blaze3d} IMMEDIATE pass, attachments already in their attachment layouts and tracked so) and hands it over:
     * from here on it is this scope, ended by {@link #endRenderPass} like one begun by {@link #begin}. No feedback setup
     * (a pending request applies at the next begin).
     */
    public void adopt() {
        this.activeMask = 0;
        activeColor = activeDepth = null;
        if (colorAttachmentInfo != null) framebuffer.getColorAttachment().markAttachmentUse();
        if (depthAttachmentInfo != null) framebuffer.getDepthAttachment().markAttachmentUse();
        Renderer.getInstance().setBoundRenderPass(this);
    }

    /**
     * Closes the scope. A feedback attachment stays GENERAL (the tracker says so); any other attachment whose final layout
     * differs from its attachment layout is transitioned now, outside the scope (what the render pass's finalLayout and
     * its external subpass dependency did: PRESENT_SRC for the swapchain image, SHADER_READ_ONLY for a sampled target).
     */
    public void endRenderPass(VkCommandBuffer commandBuffer) {
        DynRendering.end(commandBuffer);
        final int mask = this.activeMask;
        this.activeMask = 0;
        activeColor = activeDepth = null;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (colorAttachmentInfo != null) {
                VulkanImage c = framebuffer.getColorAttachment();
                if ((mask & 1) != 0) c.setCurrentLayout(VK_IMAGE_LAYOUT_GENERAL);
                else {
                    c.setCurrentLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                    c.transitionImageLayout(stack, commandBuffer, colorAttachmentInfo.finalLayout);
                }
            }
            if (depthAttachmentInfo != null) {
                VulkanImage d = framebuffer.getDepthAttachment();
                if ((mask & 2) != 0) d.setCurrentLayout(VK_IMAGE_LAYOUT_GENERAL);
                else {
                    d.setCurrentLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
                    d.transitionImageLayout(stack, commandBuffer, depthAttachmentInfo.finalLayout);
                }
            }
        }

        Renderer.getInstance().setBoundRenderPass(null);
    }

    public Framebuffer getFramebuffer() {
        return framebuffer;
    }

    /** the attachment shape pipelines drawn in this scope are built for (interned: identity = value) */
    public AttachmentFormats formats() {
        return formats;
    }

    /** colour attachments of the scope (1 for every scope but the deferred ones); pipelines size their blend state by it */
    public int colorAttachmentCount() {
        return colorAttachmentInfo == null ? 0 : 1 + extraFormats.length;
    }

    /** format of extra colour attachment {@code i} (location {@code i + 1}) */
    public int extraColorFormat(int i) {
        return extraFormats[i];
    }

    public int extraColorCount() {
        return extraFormats.length;
    }

    /** colour / depth attachment formats (0 = none) */
    public int colorFormat() {
        return colorAttachmentInfo != null ? colorAttachmentInfo.format : 0;
    }

    public int depthFormat() {
        return depthAttachmentInfo != null ? depthAttachmentInfo.format : 0;
    }

    public static class AttachmentInfo {
        final Type type;
        final int format;
        int finalLayout;
        int loadOp;
        int storeOp;

        public AttachmentInfo(Type type, int format) {
            this.type = type;
            this.format = format;
            this.finalLayout = type.defaultLayout;

            this.loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            this.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        }

        public AttachmentInfo setOps(int loadOp, int storeOp) {
            this.loadOp = loadOp;
            this.storeOp = storeOp;

            return this;
        }

        public AttachmentInfo setLoadOp(int loadOp) {
            this.loadOp = loadOp;

            return this;
        }

        public AttachmentInfo setFinalLayout(int finalLayout) {
            this.finalLayout = finalLayout;

            return this;
        }

        public enum Type {
            COLOR(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL),
            DEPTH(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            final int defaultLayout;

            Type(int layout) {
                defaultLayout = layout;
            }
        }
    }

    public static Builder builder(Framebuffer framebuffer) {
        return new Builder(framebuffer);
    }

    public static class Builder {
        Framebuffer framebuffer;
        AttachmentInfo colorAttachmentInfo;
        AttachmentInfo depthAttachmentInfo;

        public Builder(Framebuffer framebuffer) {
            this.framebuffer = framebuffer;

            if (framebuffer.hasColorAttachment)
                colorAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.COLOR, framebuffer.format).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
            if (framebuffer.hasDepthAttachment)
                depthAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.DEPTH, framebuffer.depthFormat).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_DONT_CARE);
        }

        public RenderPass build() {
            return new RenderPass(framebuffer, colorAttachmentInfo, depthAttachmentInfo);
        }

        public Builder setLoadOp(int loadOp) {
            if (colorAttachmentInfo != null) {
                colorAttachmentInfo.setLoadOp(loadOp);
            }
            if (depthAttachmentInfo != null) {
                depthAttachmentInfo.setLoadOp(loadOp);
            }


            return this;
        }

        public AttachmentInfo getColorAttachmentInfo() {
            return colorAttachmentInfo;
        }

        public AttachmentInfo getDepthAttachmentInfo() {
            return depthAttachmentInfo;
        }
    }
}
