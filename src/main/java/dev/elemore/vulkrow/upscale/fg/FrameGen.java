package dev.elemore.vulkrow.upscale.fg;

import dev.elemore.vulkrow.frame.DepthConvention;
import dev.elemore.vulkrow.frame.vk.MainFrame;
import dev.elemore.vulkrow.upscale.ImageRef;
import dev.elemore.vulkrow.upscale.fsr.FsrFrameGeneration;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.queue.QueueLocks;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSwapchainPresentFenceInfoEXT;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * frame generation in the game. Off by default: the Vulkrow tab's "Frame generation" row (vulkrow.json {@code frameGeneration}),
 * {@code -Dvulkrow.rw.fg=graph} forces it on where it can run, {@code -Dvulkrow.rw.fg=off} forces it off.
 * <p>
 * Per frame (render thread): {@link #armFrame} decides BEFORE the acquire whether this frame generates (one log line per
 * distinct reason when it cannot: no frame graph / UI split, a shader pack, Fabulous, no FSR 3.1 this frame, swapchain too
 * small, scene format without storage, library or context failure, depth convention mismatch). An armed frame acquires a
 * second swapchain image; the main frame graph (MainGraph fg.*) interpolates the UI-free scene colour into {@code fg.interp},
 * composites the frame's GUI over it and copies it into that image; {@link FgPresenter} shows it, then the real frame, paced
 * by {@link FgPacer}. The GUI is never interpolated: both pictures get the same ui.color.
 * <p>
 * Depth: the interpolation context takes DEPTH_INVERTED from the frame plan's world depth convention
 * ({@code MainGraph.worldDepthConvention()}, through {@link MainFrame#worldDepth()}) and DEPTH_INFINITE always (Vulkrow's world
 * projection has no far plane). A plan convention that disagrees with the FSR depth input's (DepthContract.REVERSED: the
 * velocity pass writes the merged depth in the launch convention) resets instead of interpolating, logged once.
 */
public final class FrameGen {
    private FrameGen() {}

    public static final String RW_KEY = "vulkrow.rw.fg";
    /** +1: -Dvulkrow.rw.fg=graph|on, -1: off|legacy, 0: the option */
    private static final int FORCE = force(System.getProperty(RW_KEY));
    /** native flags of FsrNative.fgCreate: bit0 HDR colour, bit1 DEPTH_INVERTED, bit2 DEPTH_INFINITE (older libraries ignore 1-2) */
    public static final int CREATE_HDR = 1, CREATE_DEPTH_INVERTED = 2, CREATE_DEPTH_INFINITE = 4;

    static int force(String v) {
        if (v == null) return 0;
        v = v.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "graph", "on", "true", "1" -> 1;
            case "off", "legacy", "false", "0" -> -1;
            default -> 0;
        };
    }

    public static boolean wanted() {
        return FORCE > 0 || FORCE == 0 && Initializer.CONFIG != null && Initializer.CONFIG.frameGeneration;
    }

    /** extra swapchain images while frame generation is wanted (two acquired per frame + one waiting for its paced present) */
    public static int extraSwapImages() {
        return wanted() ? 2 : 0;
    }

    // ------------------------------------------------------------------------------------------------ per-frame decision

    private static boolean registered;
    private static String offReason;
    /** a failure that keeps FG off until the option is toggled (context create, memory, format) */
    private static String sticky;
    private static int sceneFormat;
    private static int formatChecked = -1;
    private static boolean formatStorage;
    /** this frame armed FG; the last FG frame presented a generated picture */
    private static boolean armed, generatedLately;

    /**
     * Renderer.beginFrame, before the acquire. True: acquire a second image, the frame plans fg.*. Keeps the UI split
     * registered while FG is wanted (so the decision does not flip the plan every menu frame).
     */
    public static boolean armFrame(int imageCount, int minImageCount) {
        boolean want = wanted();
        armed = false;
        generatedLately = false; // set again by this frame's interpolation (FrameLimiter reads it after the frame)
        if (!want && (sticky != null || offReason != null)) {
            FrameGenLog.rearm(); // switched off: the next attempt gets its reason lines again
            sticky = null;
            offReason = null;
        }
        String r = want ? blocker(imageCount, minImageCount) : null;
        // the UI split stays registered while FG can run (menus included: no plan flip per menu frame); a blocked or
        // unwanted FG costs nothing (no split, no extra images used)
        boolean split = want && r == null;
        if (split != registered) {
            dev.elemore.vulkrow.frame.Rw.uiSplitConsumers += split ? 1 : -1;
            registered = split;
        }
        if (!want) return false;
        if (r != null) {
            if (!r.equals(offReason)) FrameGenLog.once("off: " + r);
            offReason = r;
            return false;
        }
        if (offReason != null || !loggedOn) {
            FrameGenLog.once("on: FSR 3.1.6 frame interpolation, Vulkrow presenter (" + imageCount + " swapchain images)");
            loggedOn = true;
        }
        offReason = null;
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.level == null || FgInputs.serial == 0) return false; // menus: real frames only (no reason line, not an error)
        armed = true;
        return true;
    }

    private static boolean loggedOn, loggedMismatch;
    private static String swapReason, libReason, fmtReason;
    private static int swapReasonKey;

    static String blocker(int imageCount, int minImageCount) {
        if (!dev.elemore.vulkrow.frame.Rw.MAIN || !dev.elemore.vulkrow.frame.Rw.UI)
            return "needs the frame graph and its UI split (-Dvulkrow.rw.main / -Dvulkrow.rw.ui are legacy)";
        if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active())
            return "a shader pack is on (FSR 3.1 and its motion vectors are for Vulkrow's own rendering only)";
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null && mc.options.graphicsMode().get() == GraphicsStatus.FABULOUS)
            return "Fabulous graphics is on (its transparency chain writes no motion vectors)";
        if (sticky != null) return sticky;
        // the dynamic reasons are built once per distinct value (a blocked FG must not allocate per frame either)
        if (imageCount - minImageCount < 2) {
            if (swapReason == null || swapReasonKey != imageCount * 1000 + minImageCount) {
                swapReasonKey = imageCount * 1000 + minImageCount;
                swapReason = "the swapchain cannot hold two acquired images (" + imageCount + " images, surface minimum " + minImageCount + ")";
            }
            return swapReason;
        }
        if (!dev.elemore.vulkrow.upscale.fsr.NativeLoader.load()) {
            if (libReason == null) libReason = "FSR library unavailable: " + dev.elemore.vulkrow.upscale.fsr.NativeLoader.unavailableReason();
            return libReason;
        }
        if (sceneFormat != 0 && !storage(sceneFormat)) {
            if (fmtReason == null) fmtReason = "the scene colour format " + sceneFormat + " has no storage-image support on this device";
            return fmtReason;
        }
        if (FgInputs.serial > 0 && !FgInputs.fsr)
            return "needs the FSR 3.1 upscaler on Vulkrow's own rendering (Vulkrow tab: Upscaler FSR 3.1)";
        return null;
    }

    private static boolean storage(int format) {
        if (format != formatChecked) {
            formatChecked = format;
            try (org.lwjgl.system.MemoryStack s = org.lwjgl.system.MemoryStack.stackPush()) {
                VkFormatProperties p = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(Vulkan.getVkDevice().getPhysicalDevice(), format, p);
                formatStorage = (p.optimalTilingFeatures() & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
            }
        }
        return formatStorage;
    }

    /** this frame armed FG (after armFrame) */
    public static boolean armed() {
        return armed;
    }

    /** FrameLimiter: halve the real-frame cap while FG doubles the presented rate (the cap stays the presented rate) */
    public static boolean halvesLimit() {
        return generatedLately;
    }

    // ------------------------------------------------------------------------------------------------ targets

    private static VulkanImage interp;
    private static DepthConvention planDepth = DepthConvention.STANDARD;

    /**
     * DefaultMainPass, every graph frame before MainFrame.begin: the scene colour format (for the storage check) and, on an
     * armed frame, the interpolation target (display size, scene format). Null: no FG this frame (the caller plans none).
     */
    public static VulkanImage target(int width, int height, int format, boolean armedFrame) {
        sceneFormat = format;
        if (!armedFrame) return null;
        if (interp != null && interp.width == width && interp.height == height && interp.format == format) return interp;
        if (interp != null) {
            VulkanImage old = interp;
            MemoryManager.getInstance().addFrameOp(old::free); // the frames that used it finished when this slot comes round
            interp = null;
        }
        try {
            interp = VulkanImage.builder(width, height).setName("Vulkrow FG interpolated frame").setFormat(format)
                    .setUsage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .setLinearFiltering(false).setClamp(true).createVulkanImage();
        } catch (RuntimeException | OutOfMemoryError e) {
            fail("the interpolation target could not be created (" + e + ")");
            return null;
        }
        return interp;
    }

    /** DefaultMainPass after MainFrame.begin: the world depth convention of this frame's plan */
    public static void planned(DepthConvention worldDepth) {
        planDepth = worldDepth;
    }

    private static void fail(String why) {
        sticky = why;
        FrameGenLog.once("off: " + why);
    }

    // ------------------------------------------------------------------------------------------------ interpolation

    private static FsrFrameGeneration ctx;
    private static int cRw, cRh, cDw, cDh, cFmt, cFlags;
    private static long ctxBytes, usedSerial = -1, frameId;
    private static boolean ctxFresh;
    private static final FsrFrameGeneration.Frame FRAME = new FsrFrameGeneration.Frame();
    // ImageRefs are records: rebuilt only when the image handle changes (no per-frame allocation)
    private static ImageRef colorRef = ImageRef.NONE, outRef = ImageRef.NONE, depthRef = ImageRef.NONE, mvRef = ImageRef.NONE;

    /** MainFrame's fg.interpolate body (render thread, inside the frame command buffer) */
    public static final MainFrame.FrameInterpolator INTERPOLATOR = FrameGen::record;

    private static boolean record(VkCommandBuffer cb, long colorImage, int colorFormat, int w, int h, long outImage) {
        boolean fresh = FgInputs.fsr && FgInputs.serial != usedSerial;
        if (!fresh || FgInputs.depthImage == 0 || FgInputs.velocityImage == 0) {
            usedSerial = FgInputs.serial;
            ctxFresh = true; // a frame without world inputs breaks the history: the next one resets
            return false;
        }
        usedSerial = FgInputs.serial;
        boolean inverted = planDepth == DepthConvention.REVERSED;
        if (inverted != dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED) {
            if (!loggedMismatch) FrameGenLog.once("reset: the frame plan's world depth is " + planDepth + " but the FSR depth input is "
                    + (dev.elemore.vulkrow.gpu.depth.DepthContract.REVERSED ? "REVERSED" : "STANDARD") + " (no interpolation across conventions)");
            loggedMismatch = true;
            ctxFresh = true;
            return false;
        }
        int flags = CREATE_DEPTH_INFINITE | (inverted ? CREATE_DEPTH_INVERTED : 0);
        if (!ensure(FgInputs.renderW, FgInputs.renderH, w, h, colorFormat, flags)) return false;
        if (inverted && !ctxHonoursDepthFlags) {
            fail("reversed depth needs a libvulkrow_fsr built with depth flag support (this one ignores DEPTH_INVERTED)");
            return false;
        }
        if (colorRef.image() != colorImage || colorRef.width() != w || colorRef.height() != h)
            colorRef = new ImageRef(colorImage, colorFormat, w, h, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, ImageRef.LAYOUT_SHADER_READ_ONLY);
        if (outRef.image() != outImage || outRef.width() != w || outRef.height() != h)
            outRef = new ImageRef(outImage, colorFormat, w, h, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, ImageRef.LAYOUT_GENERAL);
        if (depthRef.image() != FgInputs.depthImage || depthRef.width() != FgInputs.renderW || depthRef.height() != FgInputs.renderH)
            depthRef = new ImageRef(FgInputs.depthImage, FgInputs.depthFormat, FgInputs.renderW, FgInputs.renderH, FgInputs.depthUsage, ImageRef.LAYOUT_SHADER_READ_ONLY);
        if (mvRef.image() != FgInputs.velocityImage || mvRef.width() != FgInputs.renderW || mvRef.height() != FgInputs.renderH)
            mvRef = new ImageRef(FgInputs.velocityImage, FgInputs.velocityFormat, FgInputs.renderW, FgInputs.renderH, FgInputs.velocityUsage, ImageRef.LAYOUT_SHADER_READ_ONLY);
        FsrFrameGeneration.Frame f = FRAME;
        f.commandBuffer = cb.address();
        f.color = colorRef;
        f.output = outRef;
        f.depth = depthRef;
        f.motionVectors = mvRef;
        f.jitterX = FgInputs.jitterX;
        f.jitterY = FgInputs.jitterY;
        f.mvScaleX = FgInputs.renderW;
        f.mvScaleY = FgInputs.renderH;
        f.renderWidth = FgInputs.renderW;
        f.renderHeight = FgInputs.renderH;
        f.displayWidth = w;
        f.displayHeight = h;
        f.frameTimeMs = FgInputs.frameTimeMs;
        f.cameraNear = FgInputs.cameraNear;
        f.cameraFar = ctxHonoursDepthFlags ? Float.MAX_VALUE : 1.0e5f; // an older library reads a finite far plane
        f.fovYRadians = FgInputs.fovY;
        f.frameId = ++frameId;
        FgPresenter p = presenter;
        f.reset = ctxFresh || FgInputs.reset;
        try {
            ctx.dispatch(f);
        } catch (RuntimeException e) {
            fail("frame interpolation dispatch failed (" + e.getMessage() + ")");
            return false;
        }
        // below the pacer's floor (under 20 real fps) the history is kept but duplicates are shown (no warped frames)
        boolean shown = !f.reset && (p == null || p.interpolating());
        ctxFresh = false;
        generatedLately = shown;
        return shown;
    }

    private static boolean ctxHonoursDepthFlags;
    /** kill switch: -Dvulkrow.fg.viewRetire=false hands the SDK the plain vkGetDeviceProcAddr again (views destroyed at its ring wrap) */
    private static final boolean VIEW_RETIRE = !"false".equals(System.getProperty("vulkrow.fg.viewRetire"));

    private static boolean ensure(int rw, int rh, int dw, int dh, int fmt, int flags) {
        if (ctx != null && rw == cRw && rh == cRh && dw == cDw && dh == cDh && fmt == cFmt && flags == cFlags) return true;
        destroyLater();
        long estimate = (long) dw * dh * 48L;
        if (!dev.elemore.vulkrow.memory.MemoryGuard.allowOptional(estimate)) {
            fail("not enough device memory budget for the interpolation context (~" + (estimate >> 20) + " MiB)");
            return false;
        }
        try {
            VkDevice d = Vulkan.getVkDevice();
            int shim = dev.elemore.vulkrow.vk.DeviceProfile.game().fp16ShadersAllowed() ? 0 : dev.elemore.vulkrow.upscale.fsr.FsrUpscaler.NO_FP16;
            // the SDK's per-dispatch image views are destroyed through the graveyard (frames in flight), not at its ring wrap
            long gdpa = 0L;
            if (VIEW_RETIRE) {
                dev.elemore.vulkrow.upscale.fsr.FfxViewRetire.sink = r -> MemoryManager.getInstance().addFrameOp(r);
                gdpa = dev.elemore.vulkrow.upscale.fsr.FfxViewRetire.gdpa(0L);
            }
            ctx = new FsrFrameGeneration(d.getPhysicalDevice().getInstance().address(), d.getPhysicalDevice().address(), d.address(), gdpa,
                    flags, shim, rw, rh, dw, dh, fmt);
        } catch (RuntimeException | LinkageError e) {
            ctx = null;
            fail("the interpolation context could not be created (" + e.getMessage() + ")");
            return false;
        }
        ctxBytes = ctx.memory[0] + ctx.memory[1];
        dev.elemore.vulkrow.memory.MemoryGuard.addExternal(ctxBytes);
        ctxHonoursDepthFlags = ctx.info != null && ctx.info.contains("depthFlags");
        cRw = rw; cRh = rh; cDw = dw; cDh = dh; cFmt = fmt; cFlags = flags;
        ctxFresh = true;
        FrameGenLog.once("context " + rw + "x" + rh + " -> " + dw + "x" + dh + " fmt " + fmt + " flags " + flags + ", "
                + (ctxBytes >> 20) + " MiB (" + ctx.info + ")");
        return true;
    }

    private static void destroyLater() {
        if (ctx == null) return;
        FsrFrameGeneration old = ctx;
        long bytes = ctxBytes;
        ctx = null;
        ctxBytes = 0;
        MemoryManager.getInstance().addFrameOp(() -> {
            old.close();
            dev.elemore.vulkrow.memory.MemoryGuard.addExternal(-bytes);
        });
    }

    // ------------------------------------------------------------------------------------------------ presenter

    private static FgPresenter presenter;

    /** the presenter (created on first use, render thread) */
    public static FgPresenter presenter() {
        if (presenter == null) {
            FrameGenLog.sink = s -> Initializer.LOGGER.info(s);
            presenter = new FgPresenter(new VkSink(), FgPresenter.SYSTEM, !"false".equals(System.getProperty("vulkrow.fg.presenterThread")));
        }
        return presenter;
    }

    /**
     * render thread, before a real-only frame's acquire (which holds QueueLocks.SWAPCHAIN): the presenter's
     * unpresented images + 1 must fit in {@code room} (imageCount - minImageCount), so the acquire returns without a present;
     * no presenter or an idle one costs nothing, a stuck one is drained (bounded) first.
     */
    public static void roomForRealAcquire(int room) {
        FgPresenter p = presenter;
        if (p == null || p.idle()) return;
        if (!p.awaitAcquireRoom(1, room)) drainPresenter();
    }

    /** render thread: every queued present is shown (before a real-only present, a recreate, shutdown) */
    public static void drainPresenter() {
        FgPresenter p = presenter;
        if (p != null && !p.idle() && !p.drain()) FrameGenLog.once("presenter did not drain within 5 s");
    }

    /** a swapchain recreate / resize: presents drained (caller), history reset, unpresented count back to 0 */
    public static void swapchainRecreated() {
        if (presenter != null) {
            FrameGenLog.once(QueueLocks.statLine()); // what the queue lock cost the render thread so far
            presenter.released(presenter.unpresented());
            presenter.pacer.reset();
            presenter.interval = 0;
        }
        ctxFresh = true;
    }

    /** shutdown, device idle */
    public static void destroyNow() {
        if (presenter != null) {
            FrameGenLog.once(QueueLocks.statLine());
            presenter.close();
            presenter = null;
        }
        if (ctx != null) {
            ctx.close();
            dev.elemore.vulkrow.memory.MemoryGuard.addExternal(-ctxBytes);
            ctx = null;
        }
        if (interp != null) {
            interp.free();
            interp = null;
        }
    }

    /**
     * vkQueuePresentKHR from the presenter thread: structs allocated once; the queue + swapchain locks held for the call only.
     * the present fence is RESERVED in Renderer's PresentFences until this call reports it presented (or dropped).
     */
    static final class VkSink implements FgPresenter.Sink {
        private final VkPresentInfoKHR info = VkPresentInfoKHR.calloc();
        private final VkSwapchainPresentFenceInfoEXT fenceInfo = VkSwapchainPresentFenceInfoEXT.calloc();
        private final LongBuffer sems = MemoryUtil.memAllocLong(1), chains = MemoryUtil.memAllocLong(1), fences = MemoryUtil.memAllocLong(1);
        private final IntBuffer idx = MemoryUtil.memAllocInt(1);

        @Override
        public int present(int image, long sem, long fence) {
            sems.put(0, sem);
            chains.put(0, Renderer.getInstance().getSwapChain().getId());
            idx.put(0, image);
            info.sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR).pWaitSemaphores(sems).swapchainCount(1).pSwapchains(chains).pImageIndices(idx);
            if (fence != 0) {
                fences.put(0, fence);
                fenceInfo.sType$Default().pFences(fences);
                info.pNext(fenceInfo.address());
            } else {
                info.pNext(0L);
            }
            // the present queue's VkQueue lock (the same object as the graphics / transfer / compute queue's when
            // they alias one VkQueue, e.g. lavapipe's single queue) plus the swapchain lock (the render thread acquires)
            var pq = DeviceManager.getPresentQueue();
            var pool = fence != 0 ? Renderer.presentFencePool() : null;
            int r;
            try {
                r = QueueLocks.present(pq.lock(), pq.queue(), info);
            } catch (RuntimeException | Error e) {
                if (pool != null) pool.dropped(fence);
                throw e;
            }
            // only now (the call returned, the locks are released) may the render thread poll / reset this fence
            if (pool != null) pool.presented(fence, r);
            return r;
        }

        @Override
        public void skipped(long fence) {
            var pool = fence != 0 ? Renderer.presentFencePool() : null;
            if (pool != null) pool.dropped(fence);
        }
    }
}
