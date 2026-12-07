package net.vulkanmod.vulkan;

import net.vulkanmod.vulkan.memory.buffer.StagingBuffer;
import dev.elemore.vulkrow.frame.clock.FrameClock;
import net.vulkanmod.vulkan.queue.GpuClock;

import com.mojang.blaze3d.platform.GlStateManager;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.gl.VkGlFramebuffer;
import net.vulkanmod.mixin.window.WindowAccessor;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.profiling.Profiler;
import net.vulkanmod.render.texture.ImageUploadHelper;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.Uniforms;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.util.VUtil;
import net.vulkanmod.vulkan.util.VkResult;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.mojang.blaze3d.platform.GlConst.GL_COLOR_BUFFER_BIT;
import static com.mojang.blaze3d.platform.GlConst.GL_DEPTH_BUFFER_BIT;
import static net.vulkanmod.vulkan.Vulkan.*;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

public class Renderer {
    private static Renderer INSTANCE;

    private static VkDevice device;

    private static boolean swapChainUpdate = false;
    public static boolean skipRendering = false;

    public static void initRenderer() {
        INSTANCE = new Renderer();
        dev.elemore.vulkrow.perf.PipelineStats.RECORDING = Renderer::isRecordingSafe; // "in frame" for the pipeline-creation counter
        if (dev.elemore.vulkrow.apiimpl.FrameProfiler.ON) { // gate metric in the profile tail
            dev.elemore.vulkrow.apiimpl.FrameProfiler.addSection("pipes", frames -> dev.elemore.vulkrow.perf.PipelineStats.compact());
            // gate metric: descriptor updates / sets / pushes per frame, per binding path
            dev.elemore.vulkrow.apiimpl.FrameProfiler.addSection("binds", frames -> dev.elemore.vulkrow.perf.BindStats.line());
        }
        INSTANCE.init();
        // api 4: mod GPU buffers / compute / targets on Vulkrow's device. Only records the sizes; the
        // device objects are created on a mod's first api-4 call (GpuCore.get)
        dev.elemore.vulkrow.gpu.game.GpuLifecycle.install(FrameClock.RING, INSTANCE.swapChain.getWidth(), INSTANCE.swapChain.getHeight());
        // first-launch safety net: ONE line proving the state of the build (switches, device features, api, natives)
        net.vulkanmod.Initializer.LOGGER.info(dev.elemore.vulkrow.diag.StartupReport.line());
    }

    public static Renderer getInstance() {
        return INSTANCE;
    }

    public static Drawer getDrawer() {
        return INSTANCE.drawer;
    }

    public static int getCurrentFrame() {
        return currentFrame;
    }

    public static int getCurrentImage() {
        return imageIndex;
    }

    private final Set<Pipeline> usedPipelines = new ObjectOpenHashSet<>();
    // Vulkrow (int-2b): bound pipeline + depth bias / line width of the frame command buffer, by the Vulkan
    // dynamic-state rules (dev.elemore.vulkrow.render.CmdState; offline: passResumeTest)
    private final dev.elemore.vulkrow.render.CmdState cmdState = new dev.elemore.vulkrow.render.CmdState(new dev.elemore.vulkrow.render.CmdState.Backend() {
        public void bindPipeline(long handle) {
            vkCmdBindPipeline(currentCmdBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        }

        public void depthBias(float constant, float slope) {
            vkCmdSetDepthBias(currentCmdBuffer, constant, 0.0f, slope);
        }

        public void lineWidth(float width) {
            vkCmdSetLineWidth(currentCmdBuffer, width);
        }

        public void dynamicState(int group, int value, int attachments, long extraMasks) { // b
            net.vulkanmod.vulkan.shader.B3dPipelines.emitDynamic(currentCmdBuffer, group, value, attachments, extraMasks);
        }
    });

    private Drawer drawer;

    private SwapChain swapChain;

    // per-frame copies exist FrameClock.RING times for the whole session, indexed by the clock's slot; frames in
    // flight are the clock's latency limit (frameQueueSize), changed at any frame without a device idle. No frame fences:
    // the frame submit signals the graphics queue's timeline with its clock serial.
    private static final int RING = FrameClock.RING;
    private final FrameClock clock = GpuClock.clock();
    private List<VkCommandBuffer> commandBuffers;
    private ArrayList<Long> imageAvailableSemaphores;
    /** per frame slot, the acquire semaphore of frame generation's second swapchain image */
    private ArrayList<Long> fgAcquireSemaphores;
    /** this frame's second swapchain image (the generated picture, presented first), -1: none */
    private static int fgImageIndex = -1;
    private boolean fgAcquiredPending;
    private static boolean loggedFgUnplanned;

    /** the frame generation image acquired for the frame being recorded, -1 when the frame does not generate */
    public static int getFgImage() {
        return fgImageIndex;
    }
    private ArrayList<Long> renderFinishedSemaphores;

    private Framebuffer boundFramebuffer;
    private RenderPass boundRenderPass;

    private static int currentFrame = 0;
    private static int imageIndex;
    private static long lastReset = -1;
    private VkCommandBuffer currentCmdBuffer;
    private boolean recordingCmds = false;

    MainPass mainPass;

    private final List<Runnable> onResizeCallbacks = new ObjectArrayList<>();

    public Renderer() {
        device = Vulkan.getVkDevice();
        clock.setLatency(dev.elemore.vulkrow.render.FrameSlots.clamp(Initializer.CONFIG.frameQueueSize));
    }

    public static void setLineWidth(float width) {
        if (INSTANCE.boundFramebuffer == null) {
            return;
        }
        VkCommandBuffer cb = recordingCommandBuffer("setLineWidth");
        if (cb == null) return;
        INSTANCE.cmdState.setLineWidth(width); // int-2b: deferred while the bound pipeline makes line width static
    }

    private void init() {
        MemoryManager.createInstance();
        Vulkan.createStagingBuffers();

        swapChain = new SwapChain();
        mainPass = DefaultMainPass.create();

        drawer = new Drawer();
        drawer.createResources(RING);

        Uniforms.setupDefaultUniforms();
        PipelineManager.init();
        UploadManager.createInstance();

        allocateCommandBuffers();
        createSyncObjects();
    }

    private void allocateCommandBuffers() {
        int framesNum = RING;
        commandBuffers = new ArrayList<>(framesNum);

        try (MemoryStack stack = stackPush()) {

            VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack);
            allocInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            allocInfo.commandPool(getCommandPool());
            allocInfo.level(VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            allocInfo.commandBufferCount(framesNum);

            PointerBuffer pCommandBuffers = stack.mallocPointer(framesNum);

            int vkResult = vkAllocateCommandBuffers(device, allocInfo, pCommandBuffers);
            if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate command buffers: %s".formatted(VkResult.decode(vkResult)));
            }

            for (int i = 0; i < framesNum; i++) {
                commandBuffers.add(new VkCommandBuffer(pCommandBuffers.get(i), device));
            }
        }
    }

    private void createSyncObjects() {
        // Vulkrow: render-finished semaphores are per swapchain IMAGE, not per frame in flight. Presentation
        // holds the semaphore until that image is re-acquired, so reusing it by frame index re-signals a semaphore
        // the swapchain may still wait on (validation: "being signaled by VkQueue ... may still be in use by VkSwapchainKHR").
        int imageCount = swapChain.getImagesNum();
        acquiredPending = false; // fresh, unsignaled semaphores
        imageAvailableSemaphores = new ArrayList<>(RING);
        fgAcquireSemaphores = new ArrayList<>(RING);
        fgAcquiredPending = false;
        fgImageIndex = -1;
        renderFinishedSemaphores = new ArrayList<>(imageCount);

        try (MemoryStack stack = stackPush()) {

            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack);
            semaphoreInfo.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);

            LongBuffer pSemaphore = stack.mallocLong(1);

            for (int i = 0; i < RING; i++) {
                if (vkCreateSemaphore(device, semaphoreInfo, null, pSemaphore) != VK_SUCCESS)
                    throw new RuntimeException("Failed to create the acquire semaphore of frame slot " + i);
                imageAvailableSemaphores.add(pSemaphore.get(0));
                if (vkCreateSemaphore(device, semaphoreInfo, null, pSemaphore) != VK_SUCCESS)
                    throw new RuntimeException("Failed to create the frame generation acquire semaphore of frame slot " + i);
                fgAcquireSemaphores.add(pSemaphore.get(0));
            }

            for (int i = 0; i < imageCount; i++) {
                if (vkCreateSemaphore(device, semaphoreInfo, null, pSemaphore) != VK_SUCCESS)
                    throw new RuntimeException("Failed to create render-finished semaphore for swapchain image: " + i);
                renderFinishedSemaphores.add(pSemaphore.get(0));
            }
        }
    }

    public void preInitFrame() {
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.PRE_FRAME); // perf/frame-attrib
        try {
            preInitFrame0();
        } finally {
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.PRE_FRAME);
        }
    }

    private void preInitFrame0() {
        Profiler p = Profiler.getMainProfiler();
        p.pop();
        p.round();
        p.push("Frame_ops");

        // runTick might be called recursively,
        // this check forces sync to avoid upload corruption
        if (lastReset == clock.openFrame()) {
            waitFences();
        }
        lastReset = clock.openFrame();
        currentFrame = clock.slot();

        drawer.resetBuffers(currentFrame);

        WorldRenderer.getInstance().uploadSections();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.UPLOAD_SUBMIT);
        UploadManager.INSTANCE.submitUploads();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.UPLOAD_SUBMIT);
    }

    // Vulkrow: under -ea, the render thread's LWJGL MemoryStack must be back where it was at beginFrame
    // when endFrame returns (a missing pop grows it each frame until "Out of stack space").
    private static final boolean STACK_CHECK;
    static {
        boolean ea = false;
        assert ea = true;
        STACK_CHECK = ea;
    }
    private long frameStackPointer = -1;
    private static boolean stackLeakLogged;

    private void checkStackBalance(String where) {
        long p = MemoryStack.stackGet().getPointer();
        if (where == null) {
            frameStackPointer = p;
            return;
        }
        if (frameStackPointer >= 0 && p != frameStackPointer && !stackLeakLogged) {
            stackLeakLogged = true;
            Initializer.LOGGER.error("Vulkrow: the render thread's MemoryStack moved by {} bytes between beginFrame and {} (a stackPush without pop, "
                    + "or a calloc on a caller's stack in a loop). Run with -Dorg.lwjgl.util.DebugStack=true to get the call site.",
                    frameStackPointer - p, where, new Throwable("checked here"));
            assert false : "MemoryStack leak on the render thread";
        }
    }

    private boolean inBeginFrame;

    public void beginFrame() {
        dev.elemore.vulkrow.gpu.depth.DepthPhase.endWorld(); // recovery: a cancelled / thrown renderLevel never leaks the reversed phase into the next frame
        boolean outer = !inBeginFrame;
        if (STACK_CHECK && outer) checkStackBalance(null);
        inBeginFrame = true;
        if (outer) dev.elemore.vulkrow.frame.Rw.frameStart(); // oracle flips (Rw.set) take effect between frames only
        if (dev.elemore.vulkrow.diag.SlowFrames.ON && outer) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.BEGIN); // perf/frame-attrib
        try {
            beginFrame0();
        } finally {
            if (outer) inBeginFrame = false;
            if (dev.elemore.vulkrow.diag.SlowFrames.ON && outer) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.BEGIN);
        }
    }

    private void beginFrame0() {
        dev.elemore.vulkrow.diag.RenderWatchdog.heartbeat(); // rc3r2: stall diagnostics
        dev.elemore.vulkrow.diag.LoadWatch.tick(); // evidence if a world load hangs
        { // gate metric: pipelines created in a frame after the first world frame without a loading screen
            Minecraft mc = Minecraft.getInstance();
            dev.elemore.vulkrow.perf.PipelineStats.worldFrame(mc.level != null && !(mc.screen instanceof net.minecraft.client.gui.screens.LevelLoadingScreen)
                    && !(mc.screen instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen));
        }
        dev.elemore.vulkrow.perf.BindStats.frame(); // roll the per-frame descriptor counters
        dev.elemore.vulkrow.memory.MemoryGuard.tick(); // device-memory cap / out-of-memory exit
        if (dev.elemore.vulkrow.diag.MemStats.ON) dev.elemore.vulkrow.diag.MemStats.frame();
        if (dev.elemore.vulkrow.diag.ImageTrace.ON) dev.elemore.vulkrow.diag.ImageTrace.frame();
        Profiler p = Profiler.getMainProfiler();
        p.pop();
        p.push("Frame_fence");

        // Vulkrow: a 0x0 swapchain sets skipRendering (and Minecraft.noRender) until the next swapchain
        // update, which used to come only from a GLFW framebuffer-size event. A surface that regains its
        // extent without that event left the game frozen on the last presented frame (no acquire, no
        // render, no present). Poll the surface while skipping instead.
        if (skipRendering && !swapChainUpdate && swapChain.getWidth() == 0 && SwapChain.surfaceHasExtent()) {
            Initializer.LOGGER.info("Vulkrow: surface extent is back while rendering was skipped; recreating the swapchain");
            swapChainUpdate = true;
        }

        // never recreate while a frame command buffer is recording (recreateSwapChain resets it unexecuted, and the
        // layout tracker would keep what it recorded); the update runs at the next beginFrame after endFrame submitted.
        if (swapChainUpdate && !recordingCmds) {
            recreateSwapChain();
            swapChainUpdate = false;

            if (getSwapChain().getWidth() == 0 || getSwapChain().getHeight() == 0) {
                Initializer.LOGGER.info("Vulkrow: swapchain extent is 0, skipping rendering until the surface has a size");
                skipRendering = true;
                Minecraft.getInstance().noRender = true;
            } else {
                skipRendering = false;
                Minecraft.getInstance().noRender = false;
            }
        }


        if (skipRendering || recordingCmds)
            return;

        // frame pacing on the clock. frameQueueSize is the latency limit, applied here at any frame (no idle);
        // the wait (bounded) is for frame open - latency, which also frees this frame's slot (last used RING frames ago).
        clock.setLatency(dev.elemore.vulkrow.render.FrameSlots.clamp(Initializer.CONFIG.frameQueueSize));
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.FENCE);
        clock.beginFrame();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.FENCE);
        currentFrame = clock.slot();
        // finished upload buffers recycled, staging epochs completed (no wait)
        Synchronization.INSTANCE.poll();
        dev.elemore.vulkrow.gpu.game.GpuLifecycle.frameStart(currentFrame); // api 4: this slot's descriptor sets are free

        // Vulkrow: the previous frame acquired a swapchain image but never submitted (an exception between
        // acquire and submit, e.g. the OutOfMemoryError in endFrame). Its acquire semaphore is still signaled;
        // acquiring with it again is invalid ("semaphore still signaled"). Replace that slot's semaphore.
        if (acquiredPending)
            recoverUnsubmittedAcquire();

        p.pop();
        p.push("Begin_rendering");

        MemoryManager.getInstance().initFrame(); // the graveyard destroys what finished
        drawer.setCurrentFrame(currentFrame);

        resetDescriptors();

        currentCmdBuffer = commandBuffers.get(currentFrame);
        vkResetCommandBuffer(currentCmdBuffer, 0);

        try (MemoryStack stack = stackPush()) {

            IntBuffer pImageIndex = stack.mallocInt(1);
            // decided before the acquire (an armed frame acquires two images; the presenter must have room for them)
            fgImageIndex = -1;
            boolean fg = dev.elemore.vulkrow.upscale.fg.FrameGen.armFrame(swapChain.getImagesNum(), swapChain.minImageCount())
                    && dev.elemore.vulkrow.upscale.fg.FrameGen.presenter().awaitAcquireRoom(2, swapChain.getImagesNum() - swapChain.minImageCount());
            // a real-only acquire leaves room for the presenter's queued presents too (spec guarantee: acquired-unpresented
            // <= imageCount - minImageCount); QueueLocks.acquire releases the swapchain lock between 2 ms slices anyway
            if (!fg) dev.elemore.vulkrow.upscale.fg.FrameGen.roomForRealAcquire(swapChain.getImagesNum() - swapChain.minImageCount());

            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.ACQUIRE);
            // the swapchain is externally synchronized with the FG presenter thread's presents
            int vkResult = dev.elemore.vulkrow.memory.MemoryGuard.check(net.vulkanmod.vulkan.queue.QueueLocks.acquire(device, swapChain.getId(), VUtil.UINT64_MAX,
                                                 imageAvailableSemaphores.get(currentFrame), VK_NULL_HANDLE, pImageIndex), "vkAcquireNextImageKHR");
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.ACQUIRE);

            if (vkResult == VK_SUBOPTIMAL_KHR || vkResult == VK_ERROR_OUT_OF_DATE_KHR || swapChainUpdate) {
                swapChainUpdate = true;
                skipRendering = true;
                beginFrame();

                return;
            } else if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Cannot acquire next swap chain image: %s".formatted(VkResult.decode(vkResult)));
            }

            imageIndex = pImageIndex.get(0);
            acquiredPending = true;
            if (fg) {
                int r2 = dev.elemore.vulkrow.memory.MemoryGuard.check(net.vulkanmod.vulkan.queue.QueueLocks.acquire(device, swapChain.getId(), VUtil.UINT64_MAX,
                        fgAcquireSemaphores.get(currentFrame), VK_NULL_HANDLE, pImageIndex), "vkAcquireNextImageKHR (frame generation)");
                if (r2 == VK_SUCCESS || r2 == VK_SUBOPTIMAL_KHR) {
                    fgImageIndex = pImageIndex.get(0);
                    fgAcquiredPending = true;
                    dev.elemore.vulkrow.upscale.fg.FrameGen.presenter().acquired(2);
                    if (r2 == VK_SUBOPTIMAL_KHR) swapChainUpdate = true; // presented, then recreated at the next beginFrame
                } else {
                    swapChainUpdate = true; // this frame goes on with the real image only
                }
            }

            this.beginRenderPass(stack);
        }

        p.pop();
    }

    private void beginRenderPass(MemoryStack stack) {
        VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack);
        beginInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
        beginInfo.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);

        VkCommandBuffer commandBuffer = currentCmdBuffer;

        int vkResult = vkBeginCommandBuffer(commandBuffer, beginInfo);
        if (vkResult != VK_SUCCESS) {
            throw new RuntimeException("Failed to begin recording command buffer: %s".formatted(VkResult.decode(vkResult)));
        }

        recordingCmds = true;
        cmdState.forgetBinding(); // int-2b: a new command buffer has nothing bound (flushCmds kept a stale handle before)
        // Vulkrow: GPU timestamps start outside the render pass
        if (dev.elemore.vulkrow.apiimpl.FrameProfiler.ON)
            dev.elemore.vulkrow.apiimpl.FrameProfiler.frameStart(commandBuffer, currentFrame);
        // Vulkrow: Telemetry overlay GPU frame time + render-thread start stamp (one plain static test when off)
        if (dev.elemore.vulkrow.telemetry.TelemetryGpu.ON)
            dev.elemore.vulkrow.telemetry.TelemetryGpu.frameStart(commandBuffer, currentFrame);
        // Vulkrow: a new frame command buffer; uses recorded in the previous one have executed or will
        // execute before anything recorded from now on (see VulkanImage.uploadOwned / frameUse).
        net.vulkanmod.vulkan.texture.VulkanImage.nextFrameSerial();
        // api 4: BEFORE_MAIN_PASS: the frame command buffer records, no render pass is bound (mod compute,
        // uploads, own passes). Fires every frame, also on menus.
        { var gc = dev.elemore.vulkrow.gpu.GpuCore.orNull(); if (gc != null) gc.frameRecordingStarted(); } // UPLOAD-SYNC: deferred api-4 uploads land first
        dev.elemore.vulkrow.apiimpl.FrameHooks.dispatch(dev.elemore.vulkrow.api.FrameStage.BEFORE_MAIN_PASS);
        { var gc = dev.elemore.vulkrow.gpu.GpuCore.orNull(); if (gc != null) gc.settleAll(); } // api 4.1: writes visible to main-pass reads
        mainPass.begin(commandBuffer, stack);

        cmdState.newCommandBuffer(); // depth bias 0, line width 1 (was resetDynamicState)

        // Vulkrow: frame hooks, FRAME_BEGIN (main target bound, nothing drawn yet)
        dev.elemore.vulkrow.apiimpl.FrameHooks.beginFrame(Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false),
                swapChain.getWidth(), swapChain.getHeight());
        dev.elemore.vulkrow.apiimpl.FrameHooks.dispatch(dev.elemore.vulkrow.api.FrameStage.FRAME_BEGIN);
    }

    public void endFrame() {
        if (skipRendering || !recordingCmds)
            return;

        Profiler p = Profiler.getMainProfiler();
        p.push("End_rendering");

        // perf/uploads: queued in-frame uploads are recorded before the frame command buffer ends
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.FLUSH_INFRAME); // perf/frame-attrib
        net.vulkanmod.vulkan.texture.VulkanImage.flushInFrame();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.FLUSH_INFRAME);

        // Vulkrow (rc3r2): mainPass.end ends the command buffer; from here on nothing may record into it, even if
        // the submit below throws (device lost / out of date during a world teardown).
        if (dev.elemore.vulkrow.telemetry.TelemetryGpu.ON) dev.elemore.vulkrow.telemetry.TelemetryGpu.frameEnd(currentCmdBuffer);
        try {
            mainPass.end(currentCmdBuffer);
        } finally {
            recordingCmds = false;
        }

        // perf/uploads: submit this frame's uploads and close its epoch; no CPU wait (was a full fence wait every frame)
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.UPLOAD_SUBMIT);
        StagingBuffer.flushConsumers();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) {
            dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.UPLOAD_SUBMIT);
            dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.SUBMIT);
        }

        submitFrame();
        if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.SUBMIT);

        // Vulkrow: AFTER_PRESENT (no command buffer is recording; CPU-side work only)
        dev.elemore.vulkrow.apiimpl.FrameHooks.dispatch(dev.elemore.vulkrow.api.FrameStage.AFTER_PRESENT);
        if (STACK_CHECK) checkStackBalance("endFrame");

        p.pop();
        p.push("Post_rendering");
    }

    /** Vulkrow: a swapchain image was acquired with imageAvailableSemaphores[currentFrame] and not yet submitted. */
    private boolean acquiredPending;
    private static boolean loggedAcquireRecovery;

    private void recoverUnsubmittedAcquire() {
        acquiredPending = false;
        if (!loggedAcquireRecovery) {
            loggedAcquireRecovery = true;
            Initializer.LOGGER.warn("Vulkrow: the last frame acquired a swapchain image but was never submitted (an error in the frame); "
                    + "recreating its acquire semaphore (logged once)");
        }
        net.vulkanmod.vulkan.queue.QueueLocks.deviceWaitIdle(device); // every queue's lock
        // the main pass must not resume a frame that never reached its end (and the graph forgets it)
        if (mainPass instanceof DefaultMainPass d) d.abandonFrame();
        if (fgAcquiredPending) { // its second image too; the swapchain is recreated (both images stay acquired until then)
            fgAcquiredPending = false;
            fgImageIndex = -1;
            dev.elemore.vulkrow.upscale.fg.FrameGen.presenter().released(2);
            swapChainUpdate = true;
            try (MemoryStack stack = stackPush()) {
                LongBuffer p = stack.mallocLong(1);
                if (vkCreateSemaphore(device, VkSemaphoreCreateInfo.calloc(stack).sType$Default(), null, p) == VK_SUCCESS) {
                    vkDestroySemaphore(device, fgAcquireSemaphores.get(currentFrame), null);
                    fgAcquireSemaphores.set(currentFrame, p.get(0));
                }
            }
        }
        // the frame that did not submit did not advance currentFrame, so its semaphore is this slot's
        long old = imageAvailableSemaphores.get(currentFrame);
        try (MemoryStack stack = stackPush()) {
            VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer p = stack.mallocLong(1);
            if (vkCreateSemaphore(device, info, null, p) == VK_SUCCESS) {
                vkDestroySemaphore(device, old, null);
                imageAvailableSemaphores.set(currentFrame, p.get(0));
            }
        }
    }

    private void submitFrame() {
        // a recorded frame command buffer is ALWAYS submitted. The base returned here when a swapchain
        // update was pending (Minecraft.resizeDisplay mid-frame, e.g. a GUI-scale change on a screen open): the upload
        // buffer was already submitted, the frame buffer was reset unexecuted by recreateSwapChain, but every layout
        // change it recorded stayed in the VulkanImage tracker (and its in-frame uploads were lost). The next frame then
        // skipped barriers the GPU never ran: gate-create "GlTexture 292 depth expects DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        // current SHADER_READ_ONLY" ("... current UNDEFINED"). Submitting and presenting is valid: the swapchain is
        // only recreated at the next beginFrame; a present that returns OUT_OF_DATE / SUBOPTIMAL is handled below.

        try (MemoryStack stack = stackPush()) {
            int vkResult;

            VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack);
            submitInfo.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);

            // perf/uploads: also wait (on the GPU) for the upload batches submitted since the last frame, at the stages that read
            // uploaded data (Synchronization.UPLOAD_WAIT_STAGES), one timeline value per upload queue.
            // the frame signals renderFinished (binary, for the present) and the graphics timeline with its clock
            // serial (no fence: frame pacing and every deferred free read that timeline).
            long[][] uploadWaits = Synchronization.INSTANCE.takeUploadWaits();
            long[] upQueues = uploadWaits[0], upVals = uploadWaits[1];
            int fgi = fgImageIndex;
            int nw = 1 + upQueues.length + (fgi >= 0 ? 1 : 0);
            java.nio.LongBuffer waits = stack.mallocLong(nw);
            java.nio.IntBuffer stages = stack.mallocInt(nw);
            java.nio.LongBuffer waitValues = stack.mallocLong(nw);
            waits.put(imageAvailableSemaphores.get(currentFrame));
            // on the frame graph only the present copy touches the swapchain image (MainGraph: its import starts at
            // ALL_TRANSFER), so the acquire is waited for at TRANSFER and the frame's colour writes no longer wait for the
            // presentation engine; the legacy oracle path still transitions it at COLOR_ATTACHMENT_OUTPUT.
            stages.put(net.vulkanmod.vulkan.pass.DefaultMainPass.frameOnGraph ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
            waitValues.put(0L);
            for (int i = 0; i < upQueues.length; i++) {
                waits.put(GpuClock.timeline((int) upQueues[i]));
                stages.put(Synchronization.UPLOAD_WAIT_STAGES);
                waitValues.put(upVals[i]);
            }
            if (fgi >= 0) { // the generated picture's swapchain image is touched only by fg.present (a transfer)
                waits.put(fgAcquireSemaphores.get(currentFrame));
                stages.put(VK_PIPELINE_STAGE_TRANSFER_BIT);
                waitValues.put(0L);
            }
            waits.flip();
            stages.flip();
            waitValues.flip();
            submitInfo.waitSemaphoreCount(nw);
            submitInfo.pWaitSemaphores(waits);
            submitInfo.pWaitDstStageMask(stages);
            submitInfo.pCommandBuffers(stack.pointers(currentCmdBuffer));

            var gq = DeviceManager.getGraphicsQueue();
            long lockT0 = System.nanoTime();
            // the graphics timeline rises in submission order (Queue.submit takes the same lock); the VkQueue's
            // lock, shared with the transfer / compute / present Queue objects that alias it and with the FG presenter
            synchronized (gq.lock()) {
                net.vulkanmod.vulkan.queue.QueueLocks.noteSubmitWait(lockT0);
                long serial = clock.issue(FrameClock.GRAPHICS);
                if (fgi >= 0) {
                    submitInfo.pSignalSemaphores(stack.longs(renderFinishedSemaphores.get(imageIndex), gq.timeline(), renderFinishedSemaphores.get(fgi)));
                    submitInfo.pNext(VkTimelineSemaphoreSubmitInfo.calloc(stack).sType$Default()
                            .pWaitSemaphoreValues(waitValues).pSignalSemaphoreValues(stack.longs(0L, serial, 0L)).address());
                } else {
                    submitInfo.pSignalSemaphores(stack.longs(renderFinishedSemaphores.get(imageIndex), gq.timeline()));
                    submitInfo.pNext(VkTimelineSemaphoreSubmitInfo.calloc(stack).sType$Default()
                            .pWaitSemaphoreValues(waitValues).pSignalSemaphoreValues(stack.longs(0L, serial)).address());
                }
                if ((vkResult = dev.elemore.vulkrow.memory.MemoryGuard.check(vkQueueSubmit(gq.queue(), submitInfo, VK_NULL_HANDLE), "frame vkQueueSubmit")) != VK_SUCCESS) {
                    for (int i = 0; i < upQueues.length; i++) Synchronization.INSTANCE.addFrameWait((int) upQueues[i], upVals[i]); // a retry still waits them
                    throw new RuntimeException("Failed to submit draw command buffer: %s".formatted(VkResult.decode(vkResult)));
                }
                clock.frameSubmitted(serial);
            }
            currentFrame = clock.slot(); // as: between frames the slot index is the NEXT frame's
            acquiredPending = false; // the submit waits the acquire semaphore
            fgAcquiredPending = false;
            if (fgi >= 0) { // both presents go to the presenter thread (generated first, then real, paced)
                fgImageIndex = -1;
                boolean planned = mainPass instanceof DefaultMainPass d && d.fgPlanned();
                if (!planned && !loggedFgUnplanned) {
                    loggedFgUnplanned = true;
                    Initializer.LOGGER.warn("Vulkrow frame generation: an image was acquired but the frame planned no fg.present (presented as is; recreating the swapchain)");
                    swapChainUpdate = true;
                }
                boolean generated = planned && mainPass instanceof DefaultMainPass d2 && d2.fgGenerated();
                // reserved fences belong to the presenter thread until its present returned (PresentFences)
                long f1 = presentFences ? presentFencePool.reserve() : 0L, f2 = presentFences ? presentFencePool.reserve() : 0L;
                var presenter = dev.elemore.vulkrow.upscale.fg.FrameGen.presenter();
                presenter.submit(fgi, renderFinishedSemaphores.get(fgi), f1, imageIndex, renderFinishedSemaphores.get(imageIndex), f2, generated, swapChain.fifo());
                int pr = presenter.takeResult();
                if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_SUBOPTIMAL_KHR) swapChainUpdate = true;
                else if (pr != VK_SUCCESS) Initializer.LOGGER.warn("Vulkrow frame generation: a present returned {}", VkResult.decode(pr));
                return;
            }
            // a real-only frame after generated ones: the presenter's queued presents go first (present order)
            dev.elemore.vulkrow.upscale.fg.FrameGen.drainPresenter();

            VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack);
            presentInfo.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);

            presentInfo.pWaitSemaphores(stack.longs(renderFinishedSemaphores.get(imageIndex)));

            presentInfo.swapchainCount(1);
            presentInfo.pSwapchains(stack.longs(swapChain.getId()));

            presentInfo.pImageIndices(stack.ints(imageIndex));
            long realFence = presentFences ? presentFencePool.reserve() : 0L;
            if (presentFences) // VK_EXT_swapchain_maintenance1: a fence per present retires swapchains / present semaphores
                presentInfo.pNext(VkSwapchainPresentFenceInfoEXT.calloc(stack).sType$Default()
                        .pFences(stack.longs(realFence)).address());
            PresentPacer.attach(stack, presentInfo); // optional present_id, no-op by default

            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.enter(dev.elemore.vulkrow.diag.SlowFrames.Phase.PRESENT);
            try {
                vkResult = net.vulkanmod.vulkan.queue.QueueLocks.present(DeviceManager.getPresentQueue().lock(), DeviceManager.getPresentQueue().queue(), presentInfo);
            } catch (RuntimeException | Error e) {
                if (presentFences) presentFencePool.dropped(realFence);
                throw e;
            }
            if (presentFences) presentFencePool.presented(realFence, vkResult); // the pool owns the fence again
            vkResult = dev.elemore.vulkrow.memory.MemoryGuard.check(vkResult, "vkQueuePresentKHR");
            if (dev.elemore.vulkrow.diag.SlowFrames.ON) dev.elemore.vulkrow.diag.SlowFrames.exit(dev.elemore.vulkrow.diag.SlowFrames.Phase.PRESENT);

            if (vkResult == VK_SUCCESS) PresentPacer.afterPresent(device, swapChain.getId()); // optional, no-op by default

            if (vkResult == VK_ERROR_OUT_OF_DATE_KHR || vkResult == VK_SUBOPTIMAL_KHR || swapChainUpdate) {
                swapChainUpdate = true;
                return;
            } else if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to present rendered frame: %s".formatted(VkResult.decode(vkResult)));
            }
        }
    }

    /**
     * Called in case draw results are needed before the end of the frame
     */
    public void flushCmds() {
        if (!this.recordingCmds)
            return;
        net.vulkanmod.vulkan.texture.VulkanImage.flushInFrame(); // perf/uploads

        try (MemoryStack stack = stackPush()) {
            int vkResult;

            this.endRenderPass(currentCmdBuffer);
            vkEndCommandBuffer(currentCmdBuffer);
            this.recordingCmds = false; // Vulkrow (rc3r2): ended; beginRenderPass below sets it again

            waitFences();

            // a mid-frame submit signals the graphics timeline (not a frame: the frame count does not move) and
            // waits for it (a counted clock stall: readbacks need the results now)
            VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack);
            submitInfo.sType(VK_STRUCTURE_TYPE_SUBMIT_INFO);
            submitInfo.pCommandBuffers(stack.pointers(currentCmdBuffer));
            var gq = DeviceManager.getGraphicsQueue();
            long serial;
            synchronized (gq.lock()) {
                serial = clock.issue(FrameClock.GRAPHICS);
                net.vulkanmod.vulkan.queue.UploadSubmit.signalTimeline(stack, submitInfo, gq.timeline(), serial);
                if ((vkResult = dev.elemore.vulkrow.memory.MemoryGuard.check(vkQueueSubmit(gq.queue(), submitInfo, VK_NULL_HANDLE), "frame vkQueueSubmit")) != VK_SUCCESS)
                    throw new RuntimeException("Failed to submit draw command buffer: %s".formatted(VkResult.decode(vkResult)));
            }
            clock.awaitSerial(FrameClock.GRAPHICS, serial); // bounded

            this.beginRenderPass(stack);
        }
    }

    public void endRenderPass() {
        endRenderPass(currentCmdBuffer);
    }

    public void endRenderPass(VkCommandBuffer commandBuffer) {
        if ((dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK & 2) != 0) // the world pass's attachments close first
            dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.closeForForeign();
        if (skipRendering || !recordingCmds || this.boundFramebuffer == null)
            return;

        this.boundRenderPass.endRenderPass(currentCmdBuffer);

        this.boundRenderPass = null;
        this.boundFramebuffer = null;

        VkGlFramebuffer.resetBoundFramebuffer();
    }

    public boolean beginRendering(RenderPass renderPass, Framebuffer framebuffer) {
        if (skipRendering || !recordingCmds)
            return false;
        if ((dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK & 2) != 0) // never begin a pass inside the world pass's attachments
            dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.closeForForeign();
        // perf/uploads: queued in-frame uploads go before an off-screen pass that may render into or sample them
        if (this.boundFramebuffer != framebuffer && net.vulkanmod.vulkan.texture.VulkanImage.anyInFramePending())
            net.vulkanmod.vulkan.texture.VulkanImage.flushInFrame();

        if (this.boundFramebuffer != framebuffer) {
            this.endRenderPass(currentCmdBuffer);

            try (MemoryStack stack = stackPush()) {
                framebuffer.beginRenderPass(currentCmdBuffer, renderPass, stack);
            }

            this.boundFramebuffer = framebuffer;
        }
        return true;
    }

    public void addUsedPipeline(Pipeline pipeline) {
        usedPipelines.add(pipeline);
    }

    public void removeUsedPipeline(Pipeline pipeline) {
        usedPipelines.remove(pipeline);
    }

    private void waitFences() {
        // Make sure there are no uploads/transitions scheduled.
        // Vulkrow: the shared staging buffer may be reset here, before the frame command buffer is
        // submitted, because only upload command buffers read it (invariant in StagingBuffer, checked at every
        // recording site). flushConsumersAndReset submits all of them (UploadManager and IndirectBuffer included,
        // which the base left out) and waits before the reset.
        StagingBuffer.flushConsumersAndReset();
    }

    /**
     * Vulkrow (G1 fix; int-2b): something bound its own graphics pipeline into the frame command buffer: the next bind must
     * not be skipped and depth bias / line width are undefined (set again at the next bind that declares them).
     */
    public void invalidateBoundState() {
        cmdState.foreign();
    }

    /** int-2b: bound pipeline + dynamic state of the frame command buffer (PassResume restores Vulkrow's bind through it) */
    public dev.elemore.vulkrow.render.CmdState cmdState() {
        return cmdState;
    }

    /**
     * Vulkrow api 4.1: a mod pipeline was bound inside the main pass; Vulkrow's next bind must not be skipped.
     * Same as {@link #invalidateBoundState()} (one implementation).
     */
    public void invalidateBoundPipeline() {
        invalidateBoundState();
    }

    private void resetDescriptors() {
        for (Pipeline pipeline : usedPipelines) {
            pipeline.resetDescriptorPool(currentFrame);
        }

        usedPipelines.clear();
        cmdState.forgetBinding();
    }

    @SuppressWarnings("UnreachableCode")
    private int lastResizeW = -1, lastResizeH = -1;

    private void recreateSwapChain() {
        dev.elemore.vulkrow.upscale.fg.FrameGen.drainPresenter(); // nothing may still present into the old swapchain
        waitFences();
        Vulkan.waitIdle();
        Synchronization.INSTANCE.deviceIdle(); // submitted frames are done: complete their epochs

        commandBuffers.forEach(commandBuffer -> vkResetCommandBuffer(commandBuffer, 0));
        recordingCmds = false;
        // Vulkrow (rc3r2): the reset command buffers hold no render pass any more: forget the bound target, so
        // clears / viewport / scissor between here and the next frame do not record into a reset buffer.
        this.boundFramebuffer = null;
        this.boundRenderPass = null;
        net.vulkanmod.gl.VkGlFramebuffer.resetBoundFramebuffer();

        synchronized (net.vulkanmod.vulkan.queue.QueueLocks.SWAPCHAIN) { // a present that outlived the drain waits
            swapChain.recreate();
        }
        dev.elemore.vulkrow.upscale.fg.FrameGen.swapchainRecreated();

        //Semaphores need to be recreated in order to make them unsignaled
        destroySyncObjects();
        if (presentFences) presentFencePool.queueIdle(); // presents that failed with an error stop gating
        GpuClock.graveyard().queueIdle(); // the queue is idle: retired binary semaphores (no present fence) go now

        // a frameQueueSize change no longer recreates anything here (the clock's latency limit, beginFrame)

        createSyncObjects();
        this.mainPass.onResize();

        // only a REAL size change resizes the game's render targets. The base called resizeDisplay()
        // on every swapchain recreation, including OUT_OF_DATE / SUBOPTIMAL ones at the same extent (gamescope, focus
        // changes), so every post chain and mod render target (Satin, GPUBooster...) was destroyed and recreated, the
        // "resize storm" that multiplies any per-resize leak.
        int newW = swapChain.getWidth(), newH = swapChain.getHeight();
        boolean sizeChanged = newW != this.lastResizeW || newH != this.lastResizeH;
        this.lastResizeW = newW;
        this.lastResizeH = newH;
        this.onResizeCallbacks.forEach(Runnable::run);
        if (sizeChanged) {
            ((WindowAccessor) (Object) Minecraft.getInstance().getWindow()).getEventHandler().resizeDisplay();
            dev.elemore.vulkrow.gpu.game.GpuLifecycle.resize(newW, newH); // api 4 screen-scaled targets
        }

    }

    public void cleanUpResources() {
        dev.elemore.vulkrow.upscale.fg.FrameGen.destroyNow(); // presenter thread stopped before the semaphores go
        WorldRenderer.getInstance().cleanUp();
        destroySyncObjects();
        GpuClock.graveyard().drainAll(); // shutdown, device idle: present-gated graves too, before their fences go
        destroyPresentFences();

        drawer.cleanUpResources();
        mainPass.cleanUp();
        swapChain.cleanUp();

        PipelineManager.destroyPipelines();
        VTextureSelector.getWhiteTexture().free();
    }

    // present fences (VK_EXT_swapchain_maintenance1): a fence per present gates the retired swapchain and its present
    // semaphores. net.vulkanmod.vulkan.queue.PresentFences owns them (one owner per fence: a fence handed to the FG
    // presenter is never polled or reset until its vkQueuePresentKHR returned; never reused while pending).
    private final boolean presentFences = dev.elemore.vulkrow.vk.DeviceProfile.game().swapchainMaintenance1();
    private final net.vulkanmod.vulkan.queue.PresentFences presentFencePool = presentFences
            ? new net.vulkanmod.vulkan.queue.PresentFences(net.vulkanmod.vulkan.queue.PresentFences.vk(Vulkan.getVkDevice())) : null;

    /** the present fence pool (null without VK_EXT_swapchain_maintenance1); the FG presenter reports its presents here */
    public static net.vulkanmod.vulkan.queue.PresentFences presentFencePool() {
        return INSTANCE == null ? null : INSTANCE.presentFencePool;
    }

    /** null without present fences (the graves then go at the recreate's idle), else "every present so far finished" */
    private java.util.function.BooleanSupplier lastPresentDone() {
        return presentFences ? presentFencePool.gateForLast() : null;
    }

    /** the gate for objects the presentation engine may still use (SwapChain's retired swapchain); null = queue idle */
    public static java.util.function.BooleanSupplier lastPresentGate() {
        return INSTANCE == null ? null : INSTANCE.lastPresentDone();
    }

    /** shutdown (device idle, presenter stopped): every pooled present fence */
    private void destroyPresentFences() {
        if (presentFences) presentFencePool.destroyAll();
    }

    /**
     * binary acquire / present semaphores are retired like a swapchain: a present cannot signal a timeline, so
     * they go at the queue-idle wait of a recreate (or, with VK_EXT_swapchain_maintenance1, a present fence), never by serial.
     */
    private void destroySyncObjects() {
        long[] all = new long[imageAvailableSemaphores.size() + renderFinishedSemaphores.size() + fgAcquireSemaphores.size()];
        int i = 0;
        for (long semaphore : imageAvailableSemaphores) all[i++] = semaphore;
        for (long semaphore : fgAcquireSemaphores) all[i++] = semaphore;
        for (long semaphore : renderFinishedSemaphores) all[i++] = semaphore;
        GpuClock.graveyard().retireAfterPresent(lastPresentDone(), () -> {
            for (long semaphore : all) vkDestroySemaphore(device, semaphore, null);
        });
    }

    public void addOnResizeCallback(Runnable runnable) {
        this.onResizeCallbacks.add(runnable);
    }

    public void bindGraphicsPipeline(GraphicsPipeline pipeline) {
        // Vulkrow: pack program substitution (observe, or the world pass binding the pack pipeline for this draw's
        // class instead); default off: one static volatile read
        if (dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK != 0
                && dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.bind(pipeline))
            return;
        VkCommandBuffer commandBuffer = recordingCommandBuffer("bindGraphicsPipeline");
        if (commandBuffer == null) return;

        PipelineState currentState = PipelineState.getCurrentPipelineState(boundRenderPass);
        final long handle = pipeline.getHandle(currentState);

        // b: a pipeline keyed with per-draw groups (rw pipes=graph) is shared by states that differ only there,
        // so the same handle may need other dynamic values: hand them over first, record only what changed
        final int draw = pipeline.drawGroups();
        if (draw != 0)
            pipeline.wantDrawState(cmdState, currentState);

        if (cmdState.boundHandle() == handle) {
            if (draw != 0)
                cmdState.applyDraw();
            return;
        }

        // int-2b: records the bind, then the depth bias / line width this pipeline declares and that are stale
        cmdState.bind(handle, pipeline.dynamicStatesOf(currentState), draw, pipeline);
        addUsedPipeline(pipeline);
    }

    public void uploadAndBindUBOs(Pipeline pipeline) {
        // Vulkrow: a substituted draw binds the pack program's descriptor sets instead (one static volatile read when off)
        if (dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK != 0
                && dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.beforeDraw(pipeline))
            return;
        VkCommandBuffer commandBuffer = recordingCommandBuffer("uploadAndBindUBOs");
        if (commandBuffer == null) return;
        pipeline.bindDescriptorSets(commandBuffer, currentFrame);
    }

    public void pushConstants(Pipeline pipeline) {
        VkCommandBuffer commandBuffer = recordingCommandBuffer("pushConstants");
        if (commandBuffer == null) return;

        PushConstants pushConstants = pipeline.getPushConstants();

        try (MemoryStack stack = stackPush()) {
            ByteBuffer buffer = stack.malloc(pushConstants.getSize());
            long ptr = MemoryUtil.memAddress0(buffer);
            pushConstants.update(ptr);

            nvkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, pushConstants.getSize(), ptr);
        }

    }

    public Pipeline getBoundPipeline() {
        return (Pipeline) cmdState.boundOwner();
    }

    public void setBoundFramebuffer(Framebuffer framebuffer) {
        this.boundFramebuffer = framebuffer;
    }

    public Framebuffer getBoundFramebuffer() {
        return boundFramebuffer;
    }

    public void setBoundRenderPass(RenderPass boundRenderPass) {
        this.boundRenderPass = boundRenderPass;
    }

    public RenderPass getBoundRenderPass() {
        return boundRenderPass;
    }

    public void setMainPass(MainPass mainPass) {
        this.mainPass = mainPass;
    }

    public MainPass getMainPass() {
        return this.mainPass;
    }

    public SwapChain getSwapChain() {
        return swapChain;
    }

    public static void setDepthBias(float constant, float slope) {
        VkCommandBuffer commandBuffer = recordingCommandBuffer("setDepthBias");
        if (commandBuffer == null) return;

        // every Blaze3D / GL-shim bias goes through here; "toward the camera" flips sign on a reversed buffer
        INSTANCE.cmdState.setDepthBias(dev.elemore.vulkrow.gpu.depth.DepthPhase.bias(constant), dev.elemore.vulkrow.gpu.depth.DepthPhase.bias(slope)); // int-2b: deferred while a foreign pipeline may be bound
    }

    public static void clearAttachments(int v) {
        Framebuffer framebuffer = Renderer.getInstance().boundFramebuffer;
        if (framebuffer == null)
            return;

        clearAttachments(v, framebuffer.getWidth(), framebuffer.getHeight());
    }

    public static void clearAttachments(int v, int width, int height) {
        if (skipRendering)
            return;
        VkCommandBuffer cb = recordingCommandBuffer("clearAttachments");
        if (cb == null)
            return;

        try (MemoryStack stack = stackPush()) {
            //ClearValues have to be different for each attachment to clear,
            //it seems it uses the same buffer: color and depth values override themselves
            VkClearValue colorValue = VkClearValue.calloc(stack);
            colorValue.color().float32(VRenderSystem.clearColor);

            VkClearValue depthValue = VkClearValue.calloc(stack);
            depthValue.depthStencil().set(dev.elemore.vulkrow.gpu.depth.DepthPhase.clearValue(VRenderSystem.clearDepthValue), 0); // mirrored in the reversed world phase

            int attachmentsCount = v == (GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT) ? 2 : 1;
            final VkClearAttachment.Buffer pAttachments = VkClearAttachment.malloc(attachmentsCount, stack);
            switch (v) {
                case GL_DEPTH_BUFFER_BIT -> {

                    VkClearAttachment clearDepth = pAttachments.get(0);
                    clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                    clearDepth.colorAttachment(0);
                    clearDepth.clearValue(depthValue);
                }
                case GL_COLOR_BUFFER_BIT -> {

                    VkClearAttachment clearColor = pAttachments.get(0);
                    clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                    clearColor.colorAttachment(0);
                    clearColor.clearValue(colorValue);
                }
                case GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT -> {

                    VkClearAttachment clearColor = pAttachments.get(0);
                    clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                    clearColor.colorAttachment(0);
                    clearColor.clearValue(colorValue);

                    VkClearAttachment clearDepth = pAttachments.get(1);
                    clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                    clearDepth.colorAttachment(0);
                    clearDepth.clearValue(depthValue);
                }
                default -> throw new RuntimeException("unexpected value");
            }

            //Rect to clear
            VkRect2D renderArea = VkRect2D.malloc(stack);
            renderArea.offset().set(0, 0);
            renderArea.extent().set(width, height);

            VkClearRect.Buffer pRect = VkClearRect.malloc(1, stack);
            pRect.rect(renderArea);
            pRect.baseArrayLayer(0);
            pRect.layerCount(1);

            vkCmdClearAttachments(cb, pAttachments, pRect);
        }
    }

    public static void setInvertedViewport(int x, int y, int width, int height) {
        // Vulkrow: GL row order on purpose (post passes, off-screen FBO begin), conventions in
        // dev.elemore.vulkrow.glshim.Orientation. Applied directly: going through GlStateManager._viewport picks the
        // layout from the bound target, which is not bound yet here.
        float[] v = dev.elemore.vulkrow.glshim.Orientation.vkViewport(dev.elemore.vulkrow.glshim.Orientation.Target.OFFSCREEN,
                x, y, width, height, 0);
        setVkViewport(v[0], v[1], v[2], v[3]);
        dev.elemore.vulkrow.glshim.GlState.recordViewport(x, y, width, height);
    }

    /** Vulkrow: a Vulkan viewport exactly as given (sign included); callers get the values from Orientation. */
    public static void setVkViewport(float x, float y, float width, float height) {
        if (!INSTANCE.recordingCmds)
            return;
        try (MemoryStack stack = stackPush()) {
            VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
            viewport.x(x);
            viewport.y(y);
            viewport.width(width);
            viewport.height(height);
            viewport.minDepth(0.0f);
            viewport.maxDepth(1.0f);
            { VkCommandBuffer cb = recordingCommandBuffer("setViewport"); if (cb != null) vkCmdSetViewport(cb, 0, viewport); }
        }
    }

    /** Vulkrow: a Vulkan scissor exactly as given (from Orientation.vkScissor). */
    public static void setVkScissor(int x, int y, int width, int height) {
        if (INSTANCE.boundFramebuffer == null || !INSTANCE.recordingCmds)
            return;
        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer scissor = VkRect2D.malloc(1, stack);
            scissor.offset().set(x, y);
            scissor.extent().set(width, height);
            { VkCommandBuffer cb = recordingCommandBuffer("setScissor"); if (cb != null) vkCmdSetScissor(cb, 0, scissor); }
        }
    }

    public static void resetViewport() {
        int width = INSTANCE.getSwapChain().getWidth();
        int height = INSTANCE.getSwapChain().getHeight();

        setViewportState(0, 0, width, height);
    }

    public static void setViewportState(int x, int y, int width, int height) {
        GlStateManager._viewport(x, y, width, height);
    }

    public static void setViewport(int x, int y, int width, int height) {
        try (MemoryStack stack = stackPush()) {
            setViewport(x, y, width, height, stack);
        }
    }

    public static void setViewport(int x, int y, int width, int height, MemoryStack stack) {
        if (!INSTANCE.recordingCmds)
            return;

        VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
        viewport.x(x);
        viewport.y(height + y);
        viewport.width(width);
        viewport.height(-height);
        viewport.minDepth(0.0f);
        viewport.maxDepth(1.0f);

        { VkCommandBuffer cb = recordingCommandBuffer("setViewport"); if (cb != null) vkCmdSetViewport(cb, 0, viewport); }
    }

    public static void setScissor(int x, int y, int width, int height) {
        if (INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            int framebufferHeight = INSTANCE.boundFramebuffer.getHeight();

            x = Math.max(0, x);

            VkRect2D.Buffer scissor = VkRect2D.malloc(1, stack);
            scissor.offset().set(x, framebufferHeight - (y + height));
            scissor.extent().set(width, height);

            { VkCommandBuffer cb = recordingCommandBuffer("setScissor"); if (cb != null) vkCmdSetScissor(cb, 0, scissor); }
        }
    }

    public static void resetScissor() {
        if (INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer scissor = INSTANCE.boundFramebuffer.scissor(stack);
            { VkCommandBuffer cb = recordingCommandBuffer("setScissor"); if (cb != null) vkCmdSetScissor(cb, 0, scissor); }
        }
    }

    public static void pushDebugSection(String s) {
        if (Vulkan.ENABLE_VALIDATION_LAYERS) {
            VkCommandBuffer commandBuffer = recordingCommandBuffer("pushDebugSection");
            if (commandBuffer == null) return;

            try (MemoryStack stack = stackPush()) {
                VkDebugUtilsLabelEXT markerInfo = VkDebugUtilsLabelEXT.calloc(stack);
                markerInfo.sType(VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT);
                ByteBuffer string = stack.UTF8(s);
                markerInfo.pLabelName(string);
                vkCmdBeginDebugUtilsLabelEXT(commandBuffer, markerInfo);
            }
        }
    }

    public static void popDebugSection() {
        if (Vulkan.ENABLE_VALIDATION_LAYERS) {
            VkCommandBuffer commandBuffer = recordingCommandBuffer("popDebugSection");
            if (commandBuffer == null) return;

            vkCmdEndDebugUtilsLabelEXT(commandBuffer);
        }
    }

    public static void popPushDebugSection(String s) {
        popDebugSection();
        pushDebugSection(s);
    }

    /** per-frame copies (slots) for the whole session; never changes (frames in flight: {@link #getLatency}) */
    public static int getFramesNum() {
        return RING;
    }

    /** frames in flight now (frameQueueSize, the clock's latency limit) */
    public static int getLatency() {
        return INSTANCE.clock.latency();
    }

    public static VkCommandBuffer getCommandBuffer() {
        return INSTANCE.currentCmdBuffer;
    }

    private static final java.util.Set<String> LOGGED_NOT_RECORDING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Vulkrow (rc3r2): THE check before recording into the frame command buffer. Returns it only while a frame
     * is recording (begun, not yet ended / reset); otherwise null, and the first call per {@code what} logs where it came
     * from. Every Renderer entry point that records goes through this, so a skipped frame, a swapchain recreate, a
     * world teardown or a disconnect screen turns stray GL-emulation calls into no-ops instead of commands into a
     * command buffer that is not recording (validation "vkBeginCommandBuffer() was not called", then a driver crash).
     */
    public static VkCommandBuffer recordingCommandBuffer(String what) {
        Renderer r = INSTANCE;
        if (r != null && r.recordingCmds && r.currentCmdBuffer != null)
            return r.currentCmdBuffer;
        if (LOGGED_NOT_RECORDING.add(what))
            Initializer.LOGGER.warn("Vulkrow: {} outside a recording frame ignored (logged once)", what, new Throwable("called from"));
        return null;
    }

    /** UPLOAD-SYNC: a frame command buffer is recording (no log, no renderer = false) */
    public static boolean isRecordingSafe() {
        Renderer r = INSTANCE;
        return r != null && r.recordingCmds && r.currentCmdBuffer != null;
    }

    public static boolean isRecording() {
        return INSTANCE.recordingCmds;
    }

    public static void scheduleSwapChainUpdate() {
        swapChainUpdate = true;
    }
}
