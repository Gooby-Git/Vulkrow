package net.vulkanmod.vulkan.framebuffer;

import it.unimi.dsi.fastutil.objects.Reference2LongArrayMap;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Vulkrow: the scene colour + depth images that back {@code Minecraft.getMainRenderTarget()}.
 * <p>
 * Everything the game draws in a frame (world, post chains, GUI) lands here. The swapchain image is
 * touched only once per frame, at the tail of {@code DefaultMainPass.end}, by a copy/blit from this
 * target. Screenshots and readbacks read this target, so they never touch a presentable image.
 * <p>
 * Default configuration reproduces the 0.5.5 base exactly: colour {@code R8G8B8A8_UNORM} (the format the
 * base picked for the swapchain on this hardware; a UNORM -> UNORM copy changes no bits, and a UNORM ->
 * sRGB swapchain fallback is encoded by the blit exactly as rendering into an sRGB attachment would be),
 * depth {@link Vulkan#getDefaultDepthFormat()} (the base's swapchain depth format), size = swapchain extent,
 * colour sampler linear + clamp, depth sampler nearest + repeat (the base's swapchain image samplers).
 * <p>
 * EXTENSION POINTS for later phases. None of these is read or implemented yet; they exist so later
 * changes touch one place. Changing any of them away from the default is NOT supported until the
 * listed work lands.
 * <ul>
 *   <li>{@link #RENDER_SCALE}: superseded by the WORLD IMAGE SET below; stays 1.0 (the display images are
 *       always window-sized).</li>
 *   <li>{@link #COLOR_FORMAT}: float scene colour (e.g. R16G16B16A16_SFLOAT) for HDR / RT. Needs
 *       VulkanImage.Builder.formatSize support, a tonemap/convert pass instead of the plain blit, and
 *       screenshot conversion (MNativeImage assumes 4-byte RGBA). Render passes and their pipelines are
 *       keyed by RenderPass identity, so a format change must rebuild both.</li>
 *   <li>{@link #EXTRA_COLOR_ATTACHMENTS}: G-buffer / MRT attachments. Framebuffer and RenderPass support
 *       one colour attachment.</li>
 *   <li>{@link #KEEP_PREVIOUS_FRAME}: previous-frame colour/depth copy for temporal passes. The
 *       hook point is {@code DefaultMainPass.copyToSwapChain}, right before the swapchain copy.</li>
 * </ul>
 */
public class SceneTarget extends Framebuffer {
    /** Superseded by the world image set ({@link #activateWorld}); must stay 1.0. */
    public static final float RENDER_SCALE = 1.0f;
    /** EXTENSION POINT: only R8G8B8A8_UNORM is supported today. */
    public static final int COLOR_FORMAT = VK_FORMAT_R8G8B8A8_UNORM;
    /** EXTENSION POINT: only 0 is supported today. */
    public static final int EXTRA_COLOR_ATTACHMENTS = 0;
    /** EXTENSION POINT: not implemented; must stay false. */
    public static final boolean KEEP_PREVIOUS_FRAME = false;

    static final int COLOR_USAGE = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
            | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    static final int DEPTH_USAGE = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
            | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;

    public SceneTarget(int width, int height) {
        super();
        this.format = COLOR_FORMAT;
        this.depthFormat = Vulkan.getDefaultDepthFormat();
        this.width = width;
        this.height = height;
        this.hasColorAttachment = true;
        this.hasDepthAttachment = true;
        this.attachmentCount = 2;
        this.linearFiltering = true;
        this.depthLinearFiltering = false;

        this.createImages();
    }

    /** Scene size for a window/swapchain dimension. EXTENSION POINT: apply {@link #RENDER_SCALE} here. */
    public static int sceneSize(int windowSize) {
        return windowSize;
    }

    @Override
    public void createImages() {
        this.colorAttachment = VulkanImage.builder(this.width, this.height)
                .setName("Vulkrow scene colour")
                .setFormat(this.format)
                .setUsage(displayColorUsage())
                .setLinearFiltering(true)
                .setClamp(true)
                .createVulkanImage();

        this.depthAttachment = VulkanImage.builder(this.width, this.height)
                .setName("Vulkrow scene depth")
                .setFormat(this.depthFormat)
                .setUsage(DEPTH_USAGE)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    /**
     * Recreates the images when the size changed. Images are freed through the deferred free list
     * (callers run after a device wait idle). The render passes stay valid: they depend on formats only.
     * @return true when new images were created (texture ids must be rebound)
     */
    public boolean resizeIfNeeded(int newWidth, int newHeight) {
        activateDisplay(); // sizes below are the display images'
        if (newWidth <= 0 || newHeight <= 0)
            return false;
        if (newWidth == this.width && newHeight == this.height)
            return false;

        this.resize(newWidth, newHeight);
        return true;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // WORLD IMAGE SET. With vulkrow.upscale.mode set, the world (renderLevel .. just before the GUI) renders into a
    // second colour + depth pair at RENDER size. While it is active, this object's colour/depth/width/height ARE the
    // world images, so everything that means "the main target" (Minecraft's MainTarget fields, the stable GL texture
    // ids, the main render passes, screenshots taken in the world phase, bindAsTexture) follows without a second code
    // path. The render passes are shared (same formats): no extra pipelines are compiled. Each set has its own
    // VkFramebuffers. The display set is restored before the GUI and before anything outside the frame (resize,
    // cleanup) touches this object. Mode off: none of this is ever allocated (UpscaleDefaultOffTest).

    /**
     * STORAGE only when the upscale device features were enabled (debug views write the world colour from compute):
     * storage usage can turn off colour compression (DCC on AMD), a cost the plain render-scale path should not pay.
     */
    /** FSR writes the upscaled picture into the display colour by storage: STORAGE only when FSR can run. */
    static int displayColorUsage() {
        return dev.elemore.vulkrow.vk.DeviceProfile.game().fsrCapable() ? COLOR_USAGE | VK_IMAGE_USAGE_STORAGE_BIT : COLOR_USAGE;
    }

    static int worldColorUsage() {
        return dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable() ? COLOR_USAGE | VK_IMAGE_USAGE_STORAGE_BIT : COLOR_USAGE;
    }

    private VulkanImage worldColor, worldDepth;
    private int worldWidth, worldHeight;
    private VulkanImage displayColor, displayDepth;
    private int displayWidth, displayHeight;
    private boolean worldActive;

    public boolean isWorldActive() {
        return this.worldActive;
    }

    public boolean hasWorldImages() {
        return this.worldColor != null;
    }

    /** (Re)creates the render-size world images when missing or of another size. Only with the display set active. */
    public void ensureWorldImages(int w, int h) {
        if (this.worldActive)
            throw new IllegalStateException("ensureWorldImages while the world set is active");
        if (this.worldColor != null && this.worldWidth == w && this.worldHeight == h)
            return;
        releaseWorldImages();
        this.worldWidth = w;
        this.worldHeight = h;
        this.worldColor = VulkanImage.builder(w, h)
                .setName("Vulkrow world colour (render scale)")
                .setFormat(this.format)
                .setUsage(worldColorUsage())
                .setLinearFiltering(true)
                .setClamp(true)
                .createVulkanImage();
        this.worldDepth = VulkanImage.builder(w, h)
                .setName("Vulkrow world depth (render scale)")
                .setFormat(this.depthFormat)
                .setUsage(DEPTH_USAGE)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    /** Frees the world images (deferred frees). Only with the display set active. */
    public void releaseWorldImages() {
        if (this.worldActive)
            throw new IllegalStateException("releaseWorldImages while the world set is active");
        if (this.worldColor != null)
            this.worldColor.free();
        if (this.worldDepth != null)
            this.worldDepth.free();
        this.worldColor = this.worldDepth = null;
    }

    /** The world images become this target's attachments (size = render size). */
    public void activateWorld() {
        if (this.worldActive || this.uiActive || this.worldColor == null) // review: never while the GUI owns the ui set
            return;
        this.displayColor = this.colorAttachment;
        this.displayDepth = this.depthAttachment;
        this.displayWidth = this.width;
        this.displayHeight = this.height;
        this.colorAttachment = this.worldColor;
        this.depthAttachment = this.worldDepth;
        this.width = this.worldWidth;
        this.height = this.worldHeight;
        this.worldActive = true;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // UI IMAGE SET. With the UI split on (DefaultMainPass.uiSplitWanted), the GUI from the split point on renders
    // into display-size ui images (colour: premultiplied over transparent black; depth: the GUI's own, so the scene depth
    // keeps the world depth). Same swap as the world set, so the main target (MainTarget fields, texture ids, render
    // passes) follows. The display set comes back at the composite (DefaultMainPass.collapseUi) or at frame end.
    private VulkanImage uiColor, uiDepth;
    private VulkanImage sceneColor, sceneDepth;
    private boolean uiActive;

    public boolean isUiActive() {
        return this.uiActive;
    }

    public VulkanImage getUiColor() {
        return this.uiColor;
    }

    public VulkanImage getUiDepth() {
        return this.uiDepth;
    }

    /** (Re)creates the ui images at the display size. Only with the display set active. */
    public void ensureUiImages() {
        if (this.worldActive || this.uiActive)
            throw new IllegalStateException("ensureUiImages while another set is active");
        if (this.uiColor != null && this.uiColor.width == this.width && this.uiColor.height == this.height)
            return;
        releaseUiImages();
        this.uiColor = VulkanImage.builder(this.width, this.height)
                .setName("Vulkrow ui colour")
                .setFormat(this.format)
                .setUsage(COLOR_USAGE) // no STORAGE: keeps compression (DCC) on a full-screen blended target
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();
        this.uiDepth = VulkanImage.builder(this.width, this.height)
                .setName("Vulkrow ui depth")
                .setFormat(this.depthFormat)
                .setUsage(DEPTH_USAGE)
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
    }

    /** Frees the ui images (deferred frees). Only with the display set active. */
    public void releaseUiImages() {
        if (this.uiActive)
            throw new IllegalStateException("releaseUiImages while the ui set is active");
        if (this.uiColor != null)
            this.uiColor.free();
        if (this.uiDepth != null)
            this.uiDepth.free();
        this.uiColor = this.uiDepth = null;
    }

    /** The ui images become this target's attachments (same size as the display images). */
    public void activateUi() {
        if (this.uiActive || this.worldActive || this.uiColor == null)
            return;
        this.sceneColor = this.colorAttachment;
        this.sceneDepth = this.depthAttachment;
        this.colorAttachment = this.uiColor;
        this.depthAttachment = this.uiDepth;
        this.uiActive = true;
    }

    /** Back to the window-size display images (from the world or the ui set). */
    public void activateDisplay() {
        if (this.uiActive) {
            net.vulkanmod.vulkan.shader.PipelineState.uiPassA = net.vulkanmod.vulkan.shader.PipelineState.uiPassB = null; // review
            this.colorAttachment = this.sceneColor;
            this.depthAttachment = this.sceneDepth;
            this.sceneColor = this.sceneDepth = null;
            this.uiActive = false;
        }
        if (!this.worldActive)
            return;
        this.colorAttachment = this.displayColor;
        this.depthAttachment = this.displayDepth;
        this.width = this.displayWidth;
        this.height = this.displayHeight;
        this.worldActive = false;
    }

    public VulkanImage getWorldColor() {
        return this.worldColor;
    }

    public VulkanImage getWorldDepth() {
        return this.worldDepth;
    }

    /** the display colour whichever set is active */
    public VulkanImage getDisplayColor() {
        return this.worldActive ? this.displayColor : this.uiActive ? this.sceneColor : this.colorAttachment;
    }

    @Override
    public void cleanUp(boolean cleanImages) {
        activateDisplay();
        if (cleanImages) {
            releaseWorldImages();
            releaseUiImages();
        }
        super.cleanUp(cleanImages);
    }
}
