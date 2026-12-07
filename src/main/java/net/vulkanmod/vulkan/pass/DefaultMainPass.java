package net.vulkanmod.vulkan.pass;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.gl.VkGlTexture;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SceneTarget;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Main pass. Vulkrow: the main render target is Vulkrow's own {@link SceneTarget} (colour + depth), not the
 * swapchain. The frame ends with one copy (same format and size) or blit (otherwise) from the scene colour
 * into the acquired swapchain image, after the GUI. Nothing else in a frame touches a swapchain image, so
 * screenshots, flushCmds submits and readbacks between frames never see a presentable image.
 * <p>
 * The MainPass interface and the public methods the 0.5.5 base had (create, rebindMainTarget, bindAsTexture,
 * getColorAttachment, begin, end, onResize, cleanUp) keep their signatures. (The AsyncParticles freeze on these
 * members ended when AsyncParticles was dropped from the supported mods.)
 * <p>
 * <b>MAIN TARGET CONTRACT.</b> Two features change "what the main target is" inside a frame:
 * render scale (the world image set) and, next, the shader pack's MRT world pass. Both follow
 * these rules so they compose:
 * <ol>
 *   <li><b>One owner, one accessor.</b> This class owns which images are the main target. {@link #mainTarget()} is the
 *       ONLY way to ask: its colour / depth / width / height at the moment of the call are the images draws land in
 *       now (render-size world images inside the render-scale world phase, window-size display images otherwise).
 *       Nobody caches those images across a phase boundary; resolve them at bind time, every time.</li>
 *   <li><b>Phases are opened and closed only here:</b> {@link #beginWorld} / {@link #endWorld} (render scale) and the
 *       copy points {@link #copyWorld} (AFTER_ENTITIES opaque copy, pre-hand depth). A feature that needs a different
 *       set of attachments for part of the world (the gbuffer MRT pass) adds its own begin/end pair HERE, nested
 *       inside the world phase, never around it: it ends the bound pass, binds its framebuffer built from
 *       {@code mainTarget().getColorAttachment()/getDepthAttachment()} plus its own extra attachments AT BIND TIME (same
 *       size as mainTarget(): render size when render scale is on), and on exit resumes the main pass through
 *       {@link #rebindMainTarget()} / {@code VulkanImage.endPassRunResume} (both resume on the ACTIVE set).</li>
 *   <li><b>No resize or cleanup inside a phase.</b> {@code SceneTarget.resizeIfNeeded}, {@link #onResize},
 *       {@link #cleanUp} force the display set first; they run between frames only.</li>
 *   <li><b>{@link #end} closes whatever is open</b> (world phase, and the pass if it adds one) before the
 *       swapchain copy, so a phase left open by an exception never reaches present.</li>
 *   <li>The world pass did NOT become a nested pair here: it binds pack attachments (gbuffers), never
 *       the main target, and yields to every foreign recording through the Substitution.HOOK reads in Renderer.beginRendering /
 *       endRenderPass and VulkanImage.endPassRunResume. Who may be active together and who wins (render scale, world
 *       pass, api 4.1 main join, runOutsideMainPass, PassResume): {@code dev.elemore.vulkrow.render.MainPassArbiter}.</li>
 *   <li><b>Every phase change notifies api 4</b> ({@code GpuLifecycle.worldPhase}): scaled mod targets follow the
 *       phase they are drawn in.</li>
 * </ol>
 */
public class DefaultMainPass implements MainPass {

    public static DefaultMainPass create() {
        return new DefaultMainPass();
    }

    private final SceneTarget sceneTarget;

    /**
     * a nested phase whose pass has extra colour attachments (the No-RT G-buffer,
     * {@code dev.elemore.vulkrow.deferred}). It builds its framebuffer from {@code target}'s CURRENT colour + depth at begin
     * (the active set: render size inside the render-scale phase) and begins one of its own passes; every resume inside the
     * phase ({@link #rebindMainTarget}, PassResume) begins it again with first = false (load).
     */
    public interface ExtraPhase {
        void begin(VkCommandBuffer commandBuffer, MemoryStack stack, SceneTarget target, boolean first);

        /** the pass is one this phase begins (it is the main target while the phase is open) */
        boolean owns(RenderPass pass);
    }

    private ExtraPhase extraPhase;

    /** First pass of a frame: clears colour + depth (vanilla runTick does RenderSystem.clear(16640) there). */
    private RenderPass mainRenderPass;
    /** Re-binding the main target mid-frame (after an off-screen pass, a flush, a bindRead): loads contents. */
    private RenderPass auxRenderPass;

    /** GL texture ids of the scene images. Stable for the whole session: resize rebinds the same ids. */
    private final VkGlTexture colorTexture;
    private final VkGlTexture depthTexture;

    /** True between begin() at frame start and end(); a begin() inside a frame (Renderer.flushCmds) resumes. */
    private boolean frameOpen = false;
    private boolean loggedCopyMode = false;

    /** Swapchain image index acquired for the open frame (begin() at frame start runs right after the acquire). */
    private int acquiredImage = -1;
    /** Frames whose scene colour was copied to an acquired swapchain image (for tests: must grow every frame). */
    private static long framesCopied = 0;
    private boolean loggedInvariant = false;

    DefaultMainPass() {
        SwapChain swapChain = Renderer.getInstance().getSwapChain();
        int width = swapChain.getWidth() > 0 ? SceneTarget.sceneSize(swapChain.getWidth()) : 854;
        int height = swapChain.getHeight() > 0 ? SceneTarget.sceneSize(swapChain.getHeight()) : 480;

        this.sceneTarget = new SceneTarget(width, height);

        createRenderPasses();

        this.colorTexture = VkGlTexture.getTexture(VkGlTexture.genTextureId());
        this.depthTexture = VkGlTexture.getTexture(VkGlTexture.genTextureId());
        bindTextureIds();

        Initializer.LOGGER.info("Vulkrow: scene target {}x{} colour format {} depth format {} (colour tex {}, depth tex {})",
                width, height, this.sceneTarget.getFormat(), this.sceneTarget.getDepthFormat(),
                this.colorTexture.id, this.depthTexture.id);
    }

    private void createRenderPasses() {
        RenderPass.Builder builder = RenderPass.builder(this.sceneTarget);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getDepthAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);

        this.mainRenderPass = builder.build();

        builder = RenderPass.builder(this.sceneTarget);
        builder.getColorAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getDepthAttachmentInfo().setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        builder.getColorAttachmentInfo().setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

        this.auxRenderPass = builder.build();
    }

    @Override
    public void begin(VkCommandBuffer commandBuffer, MemoryStack stack) {
        RenderPass renderPass;

        if (!this.frameOpen) frameOnGraph = dev.elemore.vulkrow.frame.Rw.MAIN; // one read per frame (Rw.set flips between frames)
        if (!this.frameOpen && frameOnGraph) {
            beginOnGraph(commandBuffer, stack);
            return;
        }
        if (!this.frameOpen) {
            // LEGACY (-Dvulkrow.rw.main=legacy, the oracle): frame start: contents are cleared by the render pass, so the old
            // layout does not matter (UNDEFINED as the old layout is always valid). Frames are never dropped any more
            // (Renderer.submitFrame); this stays because the clear makes the previous contents dead anyway.
            this.sceneTarget.getColorAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            this.sceneTarget.getDepthAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            this.frameOpen = true;
            // Renderer.beginFrame calls this right after a successful vkAcquireNextImageKHR.
            this.acquiredImage = Renderer.getCurrentImage();
            renderPass = this.mainRenderPass;
        } else {
            // Resumed after Renderer.flushCmds: keep what was drawn so far.
            renderPass = this.auxRenderPass;
        }

        this.sceneTarget.beginRenderPass(commandBuffer, renderPass, stack);

        VkViewport.Buffer pViewport = this.sceneTarget.viewport(stack);
        vkCmdSetViewport(commandBuffer, 0, pViewport);

        VkRect2D.Buffer pScissor = this.sceneTarget.scissor(stack);
        vkCmdSetScissor(commandBuffer, 0, pScissor);
    }

    @Override
    public void end(VkCommandBuffer commandBuffer) {
        // the pack world pass still live here means WorldRenderEvents.END
        // did not run (renderLevel threw): close it and turn it off for the session, never carry it into the next frame
        if ((dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK & dev.elemore.vulkrow.shaderpack.runtime.Substitution.WORLD) != 0)
            dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.frameEnded();
        // safety: a deferred phase left open (an exception between its begin and end) never reaches the copy
        if (this.extraPhase != null)
            endExtraPhase();
        // safety: a world phase left open (renderLevel threw, a mod skipped the GUI) is closed before the copy
        if (this.sceneTarget.isWorldActive())
            endWorld();
        Renderer.getInstance().endRenderPass(commandBuffer);
        if (this.sceneTarget.isUiActive()) { // the graph's end composites ui.color over the scene colour
            this.sceneTarget.activateDisplay();
            net.vulkanmod.vulkan.shader.PipelineState.uiPassA = net.vulkanmod.vulkan.shader.PipelineState.uiPassB = null;
            bindTextureIds();
            syncMainTarget();
        }

        // Invariant: a frame that is submitted targets the image acquired for it, and every such
        // frame copies the scene target to it. Violations are logged once and fail under -ea.
        boolean acquired = this.frameOpen && this.acquiredImage == Renderer.getCurrentImage();
        if (!acquired) {
            if (!this.loggedInvariant) {
                Initializer.LOGGER.error("Vulkrow: frame end without a matching acquire (frameOpen={}, acquired={}, current={}); swapchain left untouched",
                        this.frameOpen, this.acquiredImage, Renderer.getCurrentImage());
                this.loggedInvariant = true;
            }
            if (this.graphFrame != null) this.graphFrame.abandon(); // no image to present into
            assert false : "frame end without a matching swapchain acquire";
        } else if (this.graphFrame != null && this.graphFrame.open()) {
            // fix-ups of what the frame left the scene images in, the present copy, the swapchain's final layout
            this.graphFrame.end();
            Renderer.getInstance().getSwapChain().getColorAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
            framesCopied++;
        } else {
            // legacy copy (also a graph frame that fell back mid-frame, MainSlots.enter): its swapchain transition waits at
            // COLOR_ATTACHMENT_OUTPUT, so the submit must wait for the acquire there (Renderer.submitFrame reads this)
            frameOnGraph = false;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                copyToSwapChain(commandBuffer, stack);
            }
            framesCopied++;
        }

        this.frameOpen = false;
        this.acquiredImage = -1;

        int result = vkEndCommandBuffer(commandBuffer);
        if (result != VK_SUCCESS) {
            throw new RuntimeException("Failed to record command buffer:" + result);
        }
    }

    /**
     * The only place a frame touches the swapchain: scene colour -> acquired image -> PRESENT_SRC.
     * The first barrier's source stage is COLOR_ATTACHMENT_OUTPUT, the stage at which Renderer.submitFrame
     * waits on the image-available semaphore, so the transition is ordered after the acquire.
     */
    private void copyToSwapChain(VkCommandBuffer commandBuffer, MemoryStack stack) {
        SwapChain swapChain = Renderer.getInstance().getSwapChain();
        VulkanImage src = this.sceneTarget.getColorAttachment();
        VulkanImage dst = swapChain.getColorAttachment();

        // EXTENSION POINT (SceneTarget.KEEP_PREVIOUS_FRAME): copy scene colour/depth to history images here.

        src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);

        dst.setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        // TRANSFER too, so the transition chains with the acquire wait on either path's wait stage
        VulkanImage.transitionLayout(stack, commandBuffer, dst,
                VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);

        // Vulkrow: the scene target holds GL row order (row 0 = bottom), the swapchain is top-down: one blit
        // with the destination rows swapped. Copy only if blitting is impossible (picture would be upside down).
        boolean copy = !swapChain.canBlitTo();
        boolean sameSize = src.width == dst.width && src.height == dst.height;

        if (!this.loggedCopyMode) {
            Initializer.LOGGER.info("Vulkrow: frame end {} scene {}x{} fmt {} -> swapchain {}x{} fmt {}",
                    copy ? "vkCmdCopyImage (NO FLIP: swapchain format has no BLIT_DST)" : "vkCmdBlitImage (vertical flip)",
                    src.width, src.height, src.format, dst.width, dst.height, dst.format);
            this.loggedCopyMode = true;
        }

        if (copy) {
            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            region.dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            region.srcOffset().set(0, 0, 0);
            region.dstOffset().set(0, 0, 0);
            region.extent().set(Math.min(src.width, dst.width), Math.min(src.height, dst.height), 1);

            vkCmdCopyImage(commandBuffer, src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                           dst.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        } else {
            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            blit.dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
            blit.srcOffsets(0).set(0, 0, 0);
            blit.srcOffsets(1).set(src.width, src.height, 1);
            blit.dstOffsets(0).set(0, dst.height, 0);
            blit.dstOffsets(1).set(dst.width, 0, 1);

            vkCmdBlitImage(commandBuffer, src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                           dst.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit,
                           sameSize ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        }

        VulkanImage.transitionLayout(stack, commandBuffer, dst,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // the frame owner is the frame graph (dev.elemore.vulkrow.frame.MainGraph / frame.vk.MainFrame).

    /** the frame being recorded (or last submitted) runs on the graph; Renderer.submitFrame picks the acquire wait stage by it */
    public static boolean frameOnGraph;

    /** null until the first graph frame; lives as long as the device */
    private dev.elemore.vulkrow.frame.vk.MainFrame graphFrame;
    private static dev.elemore.vulkrow.frame.vk.NavDevice graphDevice;

    /**
     * Frame start on the graph: the graph records its prologue and opens the CLEAR scope of the {@code blaze3d} IMMEDIATE
     * pass on the scene target's display set, then hands the scope to this class: from here it is {@code mainRenderPass},
     * bound, ended and resumed by VulkanMod as before. The scene images' layouts are the graph's (VulkanImage's trackers are
     * its ImageStates); {@link #end} hands back to the graph, which fixes up and presents.
     */
    private void beginOnGraph(VkCommandBuffer commandBuffer, MemoryStack stack) {
        if (this.graphFrame == null) {
            if (graphDevice == null) {
                dev.elemore.vulkrow.vk.DeviceProfile caps = dev.elemore.vulkrow.vk.DeviceProfile.game();
                graphDevice = new dev.elemore.vulkrow.frame.vk.NavDevice(net.vulkanmod.vulkan.Vulkan.getVkDevice(), true, caps.bindless(), caps.gpl(),
                        net.vulkanmod.vulkan.queue.Queue.getQueueFamilies().graphicsFamily,
                        r -> net.vulkanmod.vulkan.queue.GpuClock.graveyard().retire(r));
            }
            this.graphFrame = new dev.elemore.vulkrow.frame.vk.MainFrame(graphDevice, Renderer.getFramesNum(), VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    line -> Initializer.LOGGER.info("Vulkrow: {}", line));
            this.graphFrame.scopeBound = () -> Renderer.getInstance().getBoundRenderPass() != null; // review: ext work must leave no scope
            this.graphFrame.worldEnd(dev.elemore.vulkrow.temporal.TemporalRuntime.GRAPH_WORLD_END); // whoever closes the graph world
        }
        this.frameOpen = true;
        this.acquiredImage = Renderer.getCurrentImage();
        SwapChain swapChain = Renderer.getInstance().getSwapChain();
        VulkanImage color = this.sceneTarget.getColorAttachment(), depth = this.sceneTarget.getDepthAttachment();
        VulkanImage swap = swapChain.getColorAttachment();
        boolean blit = swapChain.canBlitTo();
        if (!this.loggedCopyMode) {
            Initializer.LOGGER.info("Vulkrow: frame graph present {} scene {}x{} fmt {} -> swapchain {}x{} fmt {}",
                    blit ? "vkCmdBlitImage (vertical flip)" : "vkCmdCopyImage (NO FLIP: swapchain format has no BLIT_DST)",
                    color.width, color.height, color.format, swap.width, swap.height, swap.format);
            this.loggedCopyMode = true;
        }
        // the UI split is planned only while a consumer needs a UI-free world picture (else the direct path)
        if (this.sceneTarget.isUiActive()) { // review: a frame that died mid-GUI without abandonFrame (a swallowed exception)
            this.sceneTarget.activateDisplay();
            bindTextureIds();
            syncMainTarget();
        }
        if (dev.elemore.vulkrow.frame.Rw.UI && dev.elemore.vulkrow.frame.Rw.uiSplitConsumers > 0 && !this.sceneTarget.isWorldActive()) {
            this.sceneTarget.ensureUiImages();
            VulkanImage uc = this.sceneTarget.getUiColor(), ud = this.sceneTarget.getUiDepth();
            this.graphFrame.uiTargets(uc.getId(), uc.getImageView(), uc.state(), ud.getId(), ud.getImageView(), ud.state());
        } else {
            this.graphFrame.uiTargets(0L, 0L, null, 0L, 0L, null);
        }
        // frame generation (Renderer acquired a second image for an armed frame; needs the UI split above)
        int fgi = Renderer.getFgImage();
        VulkanImage fgTarget = dev.elemore.vulkrow.upscale.fg.FrameGen.target(color.width, color.height, color.format, fgi >= 0);
        if (fgTarget != null)
            this.graphFrame.frameGen(dev.elemore.vulkrow.upscale.fg.FrameGen.INTERPOLATOR, fgTarget.getId(), fgTarget.getImageView(),
                    Renderer.getInstance().getSwapChain().getImageId(fgi), Renderer.getInstance().getSwapChain().getImageView(fgi));
        else
            this.graphFrame.frameGen(null, 0L, 0L, 0L, 0L);
        worldTargetsOnGraph();
        this.graphFrame.begin(commandBuffer, Renderer.getCurrentFrame(), color.getId(), color.getImageView(), color.format, color.state(),
                depth.getId(), depth.getImageView(), depth.format, depth.state(), color.width, color.height,
                swap.getId(), swap.getImageView(), swap.format, swap.width, swap.height, blit, dev.elemore.vulkrow.render.MainSlots.beginFrame());
        dev.elemore.vulkrow.upscale.fg.FrameGen.planned(this.graphFrame.worldDepth());
        this.mainRenderPass.adopt();
        Renderer.getInstance().setBoundFramebuffer(this.sceneTarget);
        Renderer.setViewportState(0, 0, this.sceneTarget.getWidth(), this.sceneTarget.getHeight());
        Renderer.setScissor(0, 0, this.sceneTarget.getWidth(), this.sceneTarget.getHeight());
        vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
        vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // UI split. Mixin call sites:
    // VulkrowUiSplitM (Gui.renderHotbarAndDecorations HEAD = the split point; GameRenderer.processBlurEffect HEAD = collapse).

    /**
     * The split point: the GUI from here on renders into the ui images (premultiplied over transparent black, own depth).
     * The caller flushed pending GUI geometry. No-op (false) unless this graph frame planned the split and has not split
     * yet, the display set is active, no deferred phase is open and the main target is bound.
     */
    public boolean splitUi() {
        if (!uiSplitAhead())
            return false;
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("splitUi");
        if (commandBuffer == null)
            return false;
        Renderer.getInstance().endRenderPass(commandBuffer);
        this.sceneTarget.activateUi();
        bindTextureIds();
        syncMainTarget();
        this.graphFrame.enterUi(); // passes over the slots not reached, opens the CLEAR ui scope, hands it to us
        Renderer.getInstance().invalidateBoundState(); // slot passes recorded on the way may have bound their own pipelines
        net.vulkanmod.vulkan.shader.PipelineState.uiPassA = this.mainRenderPass; // premultiplied coverage into ui.color
        net.vulkanmod.vulkan.shader.PipelineState.uiPassB = this.auxRenderPass;
        this.mainRenderPass.adopt();
        Renderer.getInstance().setBoundFramebuffer(this.sceneTarget);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
            vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
        }
        dev.elemore.vulkrow.glshim.GlState.reapplyViewportAndScissor();
        return true;
    }

    /** the frame being submitted planned fg.present (its second swapchain image is written) */
    public boolean fgPlanned() {
        return this.graphFrame != null && this.graphFrame.fgPlanned();
    }

    /** the frame being submitted wrote a generated picture into its second image (false: a duplicate of the real one) */
    public boolean fgGenerated() {
        return this.graphFrame != null && this.graphFrame.fgGenerated();
    }

    /** true when {@link #splitUi} would split now (the mixin flushes the GUI batch only then: the direct path stays untouched) */
    public boolean uiSplitAhead() {
        return this.graphFrame != null && this.graphFrame.open() && this.graphFrame.uiAhead() && !this.sceneTarget.isWorldActive()
                && !this.sceneTarget.isUiActive() && this.extraPhase == null && isMainTargetBound();
    }

    /**
     * Composite now and continue the GUI on the scene colour (the 1.21 menu blur reads the whole picture). No-op (false)
     * unless the frame is split. The frame counts as COMPOSITED: a frame-generation consumer must not treat this frame's
     * scene colour as UI-free.
     */
    public boolean collapseUi() {
        if (this.graphFrame == null || !this.sceneTarget.isUiActive() || this.extraPhase != null || !isMainTargetBound())
            return false; // review: never end a pass that is not ours
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("collapseUi");
        if (commandBuffer == null)
            return false;
        Renderer.getInstance().endRenderPass(commandBuffer);
        this.sceneTarget.activateDisplay();
            net.vulkanmod.vulkan.shader.PipelineState.uiPassA = net.vulkanmod.vulkan.shader.PipelineState.uiPassB = null;
        bindTextureIds();
        syncMainTarget();
        this.graphFrame.collapseUi(); // ui.composite, then the ui.after span: our own LOAD pass resumes on the scene images
        // ui.composite bound its own pipeline (no dynamic depth bias): the next GUI bind must record and set depth bias
        // again (r7-ui-vt: 5x "VK_DYNAMIC_STATE_DEPTH_BIAS ... invalidated by vkCmdBindPipeline" behind the menu blur at world join)
        Renderer.getInstance().invalidateBoundState();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
            vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
        }
        dev.elemore.vulkrow.glshim.GlState.reapplyViewportAndScissor();
        return true;
    }

    /**
     * the frame being recorded died before {@link #end} (Renderer.recoverUnsubmittedAcquire): its
     * command buffer is never submitted, so the next begin must start a new frame (CLEAR), the graph forgets its cursor and
     * the scene trackers forget layouts the GPU never reached (UNDEFINED is always a valid old layout; both are cleared).
     */
    public void abandonFrame() {
        if (this.extraPhase != null) this.extraPhase = null;
        this.worldOnGraph = false;
        if (this.sceneTarget.isWorldActive()) {
            this.sceneTarget.activateDisplay();
            bindTextureIds();
            syncMainTarget();
            dev.elemore.vulkrow.gpu.game.GpuLifecycle.worldPhase(false, 0, 0);
            dev.elemore.vulkrow.temporal.TemporalRuntime.worldClosed();
        }
        this.frameOpen = false;
        this.acquiredImage = -1;
        if (this.sceneTarget.isUiActive()) {
            this.sceneTarget.activateDisplay();
            net.vulkanmod.vulkan.shader.PipelineState.uiPassA = net.vulkanmod.vulkan.shader.PipelineState.uiPassB = null;
            bindTextureIds();
            syncMainTarget();
        }
        if (this.graphFrame != null) this.graphFrame.abandon();
        this.sceneTarget.getColorAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        this.sceneTarget.getDepthAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
    }

    /** graph frame statistics for the telemetry / self-check lines (null before the first graph frame) */
    public dev.elemore.vulkrow.frame.vk.MainFrame graphFrame() {
        return this.graphFrame;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // render scale: the world phase renders into SceneTarget's render-size world image set (see SceneTarget).
    // Called only by dev.elemore.vulkrow.temporal.TemporalRuntime, only with vulkrow.upscale.mode set.

    /**
     * Opens the world phase: ends whatever pass is bound, makes the world images the main target (texture ids and
     * MainTarget fields follow), and begins the CLEARING main pass on them (vanilla clears again in renderLevel).
     * @return false when nothing is recording (the phase is not opened)
     */
    public boolean beginWorld(int renderWidth, int renderHeight) {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("beginWorld");
        if (commandBuffer == null || this.sceneTarget.isWorldActive() || this.sceneTarget.isUiActive() || !this.frameOpen)
            return false; // review: a second renderLevel after the UI split stays on the display images

        // allocate BEFORE ending the bound pass: an allocation failure (memory refusal, forced by
        // -Dvulkrow.test.failInit=renderScale) throws with the frame untouched, and the caller turns render scale off
        dev.elemore.vulkrow.diag.FeatureFailures.inject("renderScale");
        this.sceneTarget.ensureWorldImages(renderWidth, renderHeight);
        // the graph's world scope when this frame's plan imported exactly these world images (same size)
        this.worldOnGraph = this.graphFrame != null && this.graphFrame.worldAhead() && dev.elemore.vulkrow.temporal.TemporalRuntime.graphScale()
                && this.graphFrame.worldImage() == this.sceneTarget.getWorldColor().getId() && this.extraPhase == null && isMainTargetBound()
                // the plan's upscale node is the kind this frame needs (FSR turned on / off after the plan was chosen: legacy)
                && this.graphFrame.temporalPlanned() == dev.elemore.vulkrow.temporal.TemporalRuntime.graphTemporal();
        Renderer.getInstance().endRenderPass(commandBuffer);
        this.sceneTarget.activateWorld();
        bindTextureIds();
        syncMainTarget();
        dev.elemore.vulkrow.gpu.game.GpuLifecycle.worldPhase(true, renderWidth, renderHeight); // contract rule 5
        if (this.worldOnGraph) {
            try {
                this.graphFrame.enterWorld(); // passes over nothing (blaze3d is the only segment before it), opens the CLEAR world scope
            } catch (RuntimeException e) {
                worldGraphFailed(e);
            }
        } else if (this.graphFrame != null && this.graphFrame.worldAhead()) {
            try {
                this.graphFrame.passWorld(); // a scaled plan, a legacy world this frame: the plan's world goes by before the legacy phase
            } catch (RuntimeException e) {
                worldGraphFailed(e);
            }
        }
        if (this.worldOnGraph) {
            Renderer.getInstance().invalidateBoundState(); // as splitUi: the graph's barriers ran between VulkanMod's binds
            this.mainRenderPass.adopt();
            Renderer.getInstance().setBoundFramebuffer(this.sceneTarget);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
                vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
            }
            return true;
        }

        // contents are cleared; UNDEFINED -> attachment waits for all earlier commands (BOTTOM_OF_PIPE source)
        this.sceneTarget.getColorAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        this.sceneTarget.getDepthAttachment().setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.sceneTarget.beginRenderPass(commandBuffer, this.mainRenderPass, stack);
            vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
            vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
        }
        return true;
    }

    /**
     * Closes the world phase: ends the pass, lets TemporalRuntime record velocity / debug view / upscale (world colour
     * -> display colour), restores the display images as the main target and resumes the main pass on them (LOAD).
     */
    public void endWorld() {
        if (!this.sceneTarget.isWorldActive())
            return;
        if (this.extraPhase != null) // nested inside the world phase, never around it (contract rule 2)
            endExtraPhase();
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("endWorld");
        if (commandBuffer == null) {
            this.sceneTarget.activateDisplay();
            bindTextureIds();
            syncMainTarget();
            dev.elemore.vulkrow.gpu.game.GpuLifecycle.worldPhase(false, 0, 0);
            dev.elemore.vulkrow.temporal.TemporalRuntime.worldClosed();
            return;
        }
        Renderer.getInstance().endRenderPass(commandBuffer);
        VulkanImage worldColor = this.sceneTarget.getColorAttachment();
        VulkanImage worldDepth = this.sceneTarget.getDepthAttachment();
        VulkanImage displayColor = this.sceneTarget.getDisplayColor();
        boolean graph = this.worldOnGraph;
        this.worldOnGraph = false;
        if (graph) { // the upscale node of the main graph (fix-ups of the world images, velocity + FSR or the blit, world.after)
            try {
                this.graphFrame.upscaleWorld(); // runs TemporalRuntime.GRAPH_WORLD_END's camera history roll before the nodes
            } catch (RuntimeException e) {
                worldGraphFailed(e);
                graph = false; // the legacy recording below upscales this frame
            }
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (graph) dev.elemore.vulkrow.temporal.TemporalRuntime.worldEndOnGraph();
            else dev.elemore.vulkrow.temporal.TemporalRuntime.recordWorldEnd(commandBuffer, stack, worldColor, worldDepth, displayColor);
        } catch (RuntimeException e) {
            // never leave the frame with the world set bound: the display set comes back, render scale goes off
            dev.elemore.vulkrow.temporal.TemporalRuntime.worldEndFailed(e);
        } finally {
            this.sceneTarget.activateDisplay();
            bindTextureIds();
            syncMainTarget();
            dev.elemore.vulkrow.gpu.game.GpuLifecycle.worldPhase(false, 0, 0);
            dev.elemore.vulkrow.temporal.TemporalRuntime.worldClosed();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
            vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
        }
    }

    /**
     * Copies the world colour and/or depth (same formats and size; null = skip) and resumes the main pass (LOAD).
     * Called right before vanilla's pre-hand depth clear in renderLevel (depth: motion vectors and the upscaler need
     * the SCENE depth; the depth buffer at world end only holds the hand) and at WorldRenderEvents.AFTER_ENTITIES
     * (opaque colour + depth for the reactive / T&C masks). One pass break + the copies, only when the velocity pass
     * or a temporal upscaler is on.
     */
    public boolean copyWorld(VulkanImage colourDst, VulkanImage depthDst) {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("copyWorld");
        if (commandBuffer == null || !this.sceneTarget.isWorldActive() || !isMainTargetBound())
            return false;
        Renderer.getInstance().endRenderPass(commandBuffer);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (colourDst != null)
                copyForCompute(stack, commandBuffer, this.sceneTarget.getColorAttachment(), colourDst, VK_IMAGE_ASPECT_COLOR_BIT);
            if (depthDst != null)
                copyForCompute(stack, commandBuffer, this.sceneTarget.getDepthAttachment(), depthDst, VK_IMAGE_ASPECT_DEPTH_BIT);
            if (this.extraPhase != null) // resume the open deferred phase, not the plain pass
                this.extraPhase.begin(commandBuffer, stack, this.sceneTarget, false);
            else
                this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            vkCmdSetViewport(commandBuffer, 0, this.sceneTarget.viewport(stack));
            vkCmdSetScissor(commandBuffer, 0, this.sceneTarget.scissor(stack));
        }
        dev.elemore.vulkrow.glshim.GlState.reapplyViewportAndScissor();
        return true;
    }

    /**
     * the world colour into {@code colourDst} while NO pass is bound (inside a
     * GpuCore.runOutsideMainPass break, next to a DepthSnapshots take: one break for both). The colour's layout is restored.
     */
    public boolean copyWorldColourOutside(VulkanImage colourDst) {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("copyWorldColour");
        if (commandBuffer == null || !this.sceneTarget.isWorldActive() || Renderer.getInstance().getBoundRenderPass() != null)
            return false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanImage src = this.sceneTarget.getColorAttachment();
            int old = src.getCurrentLayout();
            copyForCompute(stack, commandBuffer, src, colourDst, VK_IMAGE_ASPECT_COLOR_BIT);
            if (old != VK_IMAGE_LAYOUT_UNDEFINED) src.transitionImageLayout(stack, commandBuffer, old);
        }
        return true;
    }

    /** src -> dst (same format), dst left in SHADER_READ_ONLY for a compute reader. */
    private static void copyForCompute(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage src, VulkanImage dst, int aspect) {
        src.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        dst.setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        dst.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
        region.srcSubresource().set(aspect, 0, 0, 1);
        region.dstSubresource().set(aspect, 0, 0, 1);
        region.extent().set(Math.min(src.width, dst.width), Math.min(src.height, dst.height), 1);
        vkCmdCopyImage(commandBuffer, src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        VulkanImage.transitionLayout(stack, commandBuffer, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // the render-resolution world on the main graph (MainGraph world / upscale /
    // world.after). The world images stay SceneTarget's (VulkanMod's main target follows the bound set); the graph imports them
    // as the render size class, opens the world scope and records the upscale node. Frames the slice does not cover (temporal
    // upscalers, velocity, packs) keep the legacy phase above.

    /** the world phase of the frame being recorded runs on the graph */
    private boolean worldOnGraph;
    private static boolean loggedWorldGraph;

    /** frame begin: the world image set this frame's plan imports (none unless the graph can take this frame's world) */
    private void worldTargetsOnGraph() {
        this.worldOnGraph = false;
        if (!dev.elemore.vulkrow.temporal.TemporalRuntime.graphScale() || this.sceneTarget.isWorldActive()) {
            this.graphFrame.worldTargets(0L, 0L, null, 0L, 0L, null, 0, 0);
            this.graphFrame.temporalTargets(null, 0L, 0L, null, 0L, 0L, null, 0L, 0L, null, 0L, 0L, null);
            return;
        }
        int w = dev.elemore.vulkrow.temporal.TemporalFrame.renderW, h = dev.elemore.vulkrow.temporal.TemporalFrame.renderH;
        try {
            this.sceneTarget.ensureWorldImages(w, h); // usually a no-op (beginWorld made them last frame)
        } catch (RuntimeException e) {
            this.graphFrame.worldTargets(0L, 0L, null, 0L, 0L, null, 0, 0); // beginWorld's path reports it
            return;
        }
        VulkanImage wc = this.sceneTarget.getWorldColor(), wd = this.sceneTarget.getWorldDepth();
        // FSR's velocity + upscale nodes and their inputs (or none: the bilinear node; false: this frame stays legacy)
        if (!dev.elemore.vulkrow.temporal.TemporalRuntime.graphTargets(this.graphFrame, wc, wd, this.sceneTarget.getDisplayColor())) {
            this.graphFrame.worldTargets(0L, 0L, null, 0L, 0L, null, 0, 0);
            return;
        }
        this.graphFrame.worldTargets(wc.getId(), wc.getImageView(), wc.state(), wd.getId(), wd.getImageView(), wd.state(), w, h);
    }

    /** a graph invariant broke while entering / leaving the world: the frame goes on legacy (MainSlots' rule), logged once */
    private void worldGraphFailed(RuntimeException e) {
        if (!loggedWorldGraph) {
            loggedWorldGraph = true;
            Initializer.LOGGER.error("Vulkrow: frame graph world phase failed; this frame continues on the legacy path", e);
        }
        this.worldOnGraph = false;
        this.graphFrame.abandon();
    }

    /** Frees the world images when the mode goes off (deferred frees; display set must be active). */
    public void releaseWorld() {
        if (!this.sceneTarget.isWorldActive())
            this.sceneTarget.releaseWorldImages();
    }

    public static long getFramesCopied() {
        return framesCopied;
    }

    @Override
    public void cleanUp() {
        if (this.graphFrame != null) {
            this.graphFrame.close();
            this.graphFrame = null;
        }
        this.sceneTarget.cleanUp();
    }

    /**
     * Called by Renderer.recreateSwapChain after a device wait idle (resize, fullscreen, vsync, out-of-date,
     * frame queue change). Recreates the scene images only when the size changed; keeps them while the
     * window is minimised (0x0 swapchain) so readers never see a zero-sized target.
     */
    @Override
    public void onResize() {
        boolean wasUi = this.sceneTarget.isUiActive(); // review: a resize mid-GUI must not leave the main target on ui.color
        this.sceneTarget.activateDisplay();
        if (wasUi) bindTextureIds();
        this.frameOpen = false;
        if (this.graphFrame != null) this.graphFrame.abandon(); // the command buffers were reset
        this.acquiredImage = -1;

        SwapChain swapChain = Renderer.getInstance().getSwapChain();
        if (swapChain.getWidth() > 0 && swapChain.getHeight() > 0) {
            int width = SceneTarget.sceneSize(swapChain.getWidth());
            int height = SceneTarget.sceneSize(swapChain.getHeight());

            if (this.sceneTarget.resizeIfNeeded(width, height)) {
                bindTextureIds();
                Initializer.LOGGER.info("Vulkrow: scene target resized to {}x{}", width, height);
            }
        }

        syncMainTarget();
        this.loggedCopyMode = false;
    }

    private void bindTextureIds() {
        VkGlTexture.bindIdToImage(this.colorTexture.id, this.sceneTarget.getColorAttachment());
        VkGlTexture.bindIdToImage(this.depthTexture.id, this.sceneTarget.getDepthAttachment());
    }

    /** Keeps Minecraft's MainTarget size fields equal to the scene images (screenshots size their buffers from them). */
    public void syncMainTarget() {
        Minecraft minecraft = Minecraft.getInstance();
        RenderTarget mainTarget = minecraft != null ? minecraft.getMainRenderTarget() : null;
        if (mainTarget == null)
            return;

        mainTarget.width = this.sceneTarget.getWidth();
        mainTarget.height = this.sceneTarget.getHeight();
        mainTarget.viewWidth = this.sceneTarget.getWidth();
        mainTarget.viewHeight = this.sceneTarget.getHeight();
    }

    @Override
    public void rebindMainTarget() {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("rebindMainTarget"); // rc3r2
        if (commandBuffer == null)
            return;

        // Do not rebind if the framebuffer is already bound
        RenderPass boundRenderPass = Renderer.getInstance().getBoundRenderPass();
        ExtraPhase phase = this.extraPhase;
        if (phase != null ? boundRenderPass != null && phase.owns(boundRenderPass)
                : boundRenderPass == this.mainRenderPass || boundRenderPass == this.auxRenderPass)
            return;

        Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (phase != null)
                phase.begin(commandBuffer, stack, this.sceneTarget, false); // resume the deferred pass (load)
            else
                this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
        }
    }

    /**
     * opens {@code phase} (ends the bound pass, begins the phase's first pass). False (nothing changed) outside a
     * frame recording or while another extra phase is open.
     */
    public boolean beginExtraPhase(ExtraPhase phase) {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("beginExtraPhase");
        if (commandBuffer == null || this.extraPhase != null || !this.frameOpen)
            return false;
        Renderer.getInstance().endRenderPass(commandBuffer);
        this.extraPhase = phase;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            phase.begin(commandBuffer, stack, this.sceneTarget, true);
        } catch (RuntimeException e) {
            this.extraPhase = null;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                if (Renderer.getInstance().getBoundRenderPass() == null)
                    this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
            }
            throw e;
        }
        return true;
    }

    /** closes the open extra phase (ends its pass if bound, resumes the main pass). No-op when none is open. */
    public void endExtraPhase() {
        if (this.extraPhase == null)
            return;
        this.extraPhase = null;
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("endExtraPhase");
        if (commandBuffer == null)
            return;
        Renderer.getInstance().endRenderPass(commandBuffer);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.sceneTarget.beginRenderPass(commandBuffer, this.auxRenderPass, stack);
        }
    }

    public boolean extraPhaseOpen() {
        return this.extraPhase != null;
    }

    @Override
    public void bindAsTexture() {
        VkCommandBuffer commandBuffer = Renderer.recordingCommandBuffer("bindAsTexture");
        if (commandBuffer == null) {
            VTextureSelector.bindTexture(this.sceneTarget.getColorAttachment());
            return;
        }

        // Check if render pass is using the framebuffer
        RenderPass boundRenderPass = Renderer.getInstance().getBoundRenderPass();
        if (isMainTargetBound())
            Renderer.getInstance().endRenderPass(commandBuffer);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            this.sceneTarget.getColorAttachment().transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }

        VTextureSelector.bindTexture(this.sceneTarget.getColorAttachment());
    }

    @Override
    public VkGlTexture getColorAttachment() {
        return this.colorTexture;
    }

    @Override
    public VkGlTexture getDepthAttachment() {
        return this.depthTexture;
    }

    /**
     * main-target contract, rule 1: the target draws land in NOW (its colour / depth / size are the active set:
     * render-size world images inside the render-scale world phase, display images otherwise). Resolve at bind time.
     */
    public SceneTarget mainTarget() {
        return this.sceneTarget;
    }

    /** true inside the render-scale world phase (mainTarget() is the render-size world set) */
    public boolean inWorldPhase() {
        return this.sceneTarget.isWorldActive();
    }

    @Override
    public SceneTarget getSceneTarget() {
        return this.sceneTarget;
    }

    @Override
    public boolean isMainTargetBound() {
        RenderPass boundRenderPass = Renderer.getInstance().getBoundRenderPass();
        ExtraPhase phase = this.extraPhase;
        return boundRenderPass == this.mainRenderPass || boundRenderPass == this.auxRenderPass
                || (phase != null && boundRenderPass != null && phase.owns(boundRenderPass));
    }
}
