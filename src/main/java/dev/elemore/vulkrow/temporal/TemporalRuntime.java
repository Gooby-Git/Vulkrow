package dev.elemore.vulkrow.temporal;

import dev.elemore.vulkrow.diag.FeatureFailures;

import com.mojang.blaze3d.platform.Window;
import dev.elemore.vulkrow.debug.DebugSwitches;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import dev.elemore.vulkrow.gpu.depth.DepthSnapshots;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageBlit;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the game-facing half of the temporal-upscaler inputs. Every entry point starts with the cheapest
 * possible "off" test and returns before touching any game or Vulkan class when {@code vulkrow.upscale.mode} is off.
 * Hooks (all render thread): {@code VulkrowRenderScaleM} (GameRenderer.render HEAD/TAIL, renderLevel HEAD, the
 * bindWrite before the GUI; post-chain sizes), WorldStages START (camera), DefaultMainPass (world end recording).
 *
 * <h2>What renders at which size (decisions)</h2>
 * RENDER size (world image set): everything from renderLevel HEAD up to the main-target bindWrite before the GUI:
 * sky, terrain, entities, block entities, particles, weather, clouds, the Fabulous transparency chain and the entity
 * outline chain (LevelRenderer's PostChains are resized to render size), the hand, GameRenderer.postEffect (spectator
 * / creeper vision: world-space), the world-icon screenshot (tryTakeScreenshotIfNeeded, in the world phase), Fabric
 * WorldRenderEvents hooks and Vulkrow frame hooks of the world stages, GL-shim draws issued in the world phase.
 * DISPLAY size: the upscaled picture, then the GUI/HUD, screens, the overlay, GameRenderer.blurEffect (menu blur
 * samples the display picture), F2 screenshots and the test harness's capture (Screenshot runs after GameRenderer.render),
 * the present blit (flip, unchanged: display colour -> swapchain).
 * Third-party RenderTargets / Satin effects keep DISPLAY-size targets (their resize comes from the window); when they
 * sample the main target in the world phase they read the render-size image by UV (correct, slightly wasteful) and a
 * depth copy across sizes goes through ImageUtil's NEAREST depth blit. Window.getWidth() stays the window size: mods
 * that set a display-size viewport in the world phase are mapped onto the render target ({@link TemporalFrame#fixRect},
 * switch vulkrow.upscale.viewportFix); sub-rects given in display pixels that fit inside the render target are NOT
 * recognisable and stay wrong (documented trap).
 *
 * <h2> additions</h2>
 * FSR 3.1 through {@link FsrAdapter}; per-object motion (rendered entities that moved, {@link ObjectMotion}, gathered at
 * the world start); the hand's own reprojection (view bob, captured at renderHandsWithItems); opaque colour + depth copy
 * at WorldRenderEvents.AFTER_ENTITIES for the reactive / T&C masks; merged depth (hand included) for the upscaler.
 * All of it only when the velocity pass runs (a temporal upscaler or a debug view, and the device features).
 */
public final class TemporalRuntime {
    private TemporalRuntime() {}

    private static boolean inGameRender;
    private static boolean wasActive;
    private static UpscalerAdapter adapter;
    private static VelocityPass velocityPass;
    /** render-size inputs; all null while off */
    private static VulkanImage velocityImage, mergedDepth, reactive, transparency, opaqueColour, reactiveSdk;
    /**
     * this frame's depth inputs. With {@code -Dvulkrow.rw.depthsnap=graph} (default) they are the
     * shared {@link DepthSnapshots} BEFORE_HAND / ENTITIES / TRANSLUCENT images (GENERAL, not owned: one copy per kind and frame
     * shared with the No-RT readers); with {@code legacy}, or when the api core is unavailable, the private copies below
     * (SHADER_READ_ONLY, owned). Readers take the layout from the image ({@link VulkanImage#getCurrentLayout}).
     */
    private static VulkanImage sceneDepth, opaqueDepth, phaseDepth;
    private static VulkanImage ownScene, ownOpaque, ownPhase;
    /** this runtime holds a DepthSnapshots reference (released when the mode goes off) */
    private static boolean snapRef;
    /** shared-snapshot breaks / copies recorded by the temporal hooks (diagnostics, depthReversedReplay counts the shared path) */
    public static long snapTakes;
    private static boolean haveSceneDepth, haveOpaque, havePhase;
    /** opaque terrain of this world frame drew with the sprite-marker variant (PipelineManager.beginSpriteFrame) */
    private static boolean spriteFrame;
    private static boolean warnedNoVelocity;
    private static long lastFrameNanos;
    private static float frameTimeMs = 16.7f, partialTick;
    private static Object lastLevel;
    private static int lastW, lastH;
    private static ScaleMode lastMode = ScaleMode.OFF;
    private static final double OBJECT_RANGE = 128.0;

    private static boolean warnedPack, packSwitched;
    private static boolean velocityFailed;
    private static final VulkanImage[] OUTS = new VulkanImage[4];
    private static final Matrix4f HAND_MV = new Matrix4f();

    /** GameRenderer.render HEAD */
    public static void onRenderHead() {
        if (!TemporalFrame.ACTIVE && !UpscaleSwitches.modeSet) { // one volatile read when off
            dev.elemore.vulkrow.frame.CameraCut.beginFrame(); // the Hi-Z cull's cut frame advances with the upscaler off too
            if (UpscaleSettings.packWatch) // only while a pack render scale is chosen or a pack's scale is applied
                UpscaleSettings.packCheck();
            return;
        }
        UpscaleSettings.packCheck(); // a pack started / stopped: its render scale (or FSR's mode) takes the switch
        // a shader pack never gets FSR, jitter or motion vectors; it renders its whole
        // chain at render size and the picture (pack output + whatever raster drew over it) is scaled to display size by
        // the bicubic pass before the hand and the GUI. Render scale 1.0 (native) means no world phase at all (as before).
        boolean pack = dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active();
        if (pack && !warnedPack) {
            Initializer.LOGGER.info("Vulkrow upscale: a shader pack is on: basic bicubic upscaling after the pack (no FSR, no jitter: true FSR is for "
                    + "Vulkrow's own rendering only); render scale 1.0 = no upscale");
            warnedPack = true;
        }
        if (pack != TemporalFrame.PACK) {
            TemporalFrame.PACK = pack;
            if (TemporalFrame.ACTIVE)
                packSwitched = true; // the GameRenderer post effect changes size (resized below with the next mode change)
        }
        UpscaleSwitches.registerAll();
        inGameRender = true;
        SwapChain sc = Renderer.getInstance().getSwapChain();
        ScaleMode m = UpscaleSwitches.mode();
        if (m != lastMode || sc.getWidth() != lastW || sc.getHeight() != lastH) {
            FsrAdapter.INSTANCE.retry(); // a mode or size change allows a new FSR attempt after a failure
            lastMode = m;
            lastW = sc.getWidth();
            lastH = sc.getHeight();
        }
        // the upscaler choice never offers FSR while a pack is on
        UpscalerAdapter a = pack ? PackBicubicAdapter.INSTANCE : UpscalerAdapter.select(DebugSwitches.getOr(UpscaleSwitches.UPSCALER, "auto"));
        if (adapter != a) {
            if (adapter != null)
                adapter.destroy(); // FSR: deferred frame op (FsrSession.closeLater)
            adapter = a;
            TemporalFrame.invalidateHistory(dev.elemore.vulkrow.frame.CameraCut.Reason.SWITCH);
        }
        boolean changed = TemporalFrame.beginFrame(sc.getWidth(), sc.getHeight(), a.temporal(), a.wantsVelocity());
        noteContext(); // H1C: F5, screens, dimension
        if (TemporalFrame.velocityOn && !dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable()) {
            if (!warnedNoVelocity) {
                Initializer.LOGGER.warn("Vulkrow upscale: velocity pass / debug view unavailable ({}); launch with -Dvulkrow.upscale.mode=<mode> so the device features are enabled",
                        dev.elemore.vulkrow.vk.DeviceProfile.game().upscaleReport());
                warnedNoVelocity = true;
            }
            TemporalFrame.velocityOn = false;
            TemporalFrame.debugMode = 0;
        }
        long now = System.nanoTime();
        if (lastFrameNanos != 0)
            frameTimeMs = TemporalFrame.clampFrameTime((now - lastFrameNanos) / 1.0e6f); // H1C: raw wall clock after a hitch is not a frame time
        if (dev.elemore.vulkrow.frame.Rw.HOLD) frameTimeMs = TemporalFrame.FRAME_TIME_MAX_MS; // FSR's auto exposure steps by a fixed dt
        lastFrameNanos = now;

        if (changed || packSwitched) {
            packSwitched = false;
            Initializer.LOGGER.info("Vulkrow upscale: mode {} display {}x{} render {}x{} upscaler {} jitter {} (phases {}) mipBias {}",
                    TemporalFrame.mode.key, TemporalFrame.displayW, TemporalFrame.displayH, TemporalFrame.renderW, TemporalFrame.renderH,
                    a.name(), TemporalFrame.JITTER_ON, TemporalFrame.phaseCount, TemporalFrame.mipBias);
            resizeWorldChains();
        }
        if (!TemporalFrame.ACTIVE && wasActive)
            deactivate();
        wasActive = TemporalFrame.ACTIVE;
    }

    /** H1C: camera type / screen / dimension changes drop the upscaler history (pure rule in {@link TemporalFrame#noteContext}). */
    private static void noteContext() {
        if (!TemporalFrame.ACTIVE)
            return;
        try {
            Minecraft mc = Minecraft.getInstance();
            boolean screen = mc.screen != null && !(mc.screen instanceof net.minecraft.client.gui.screens.ChatScreen); // chat is a thin overlay, not a new picture
            TemporalFrame.noteContext(mc.options.getCameraType(), screen, mc.level != null ? mc.level.dimension() : null);
        } catch (RuntimeException e) {
            // never let a context probe break the frame
        }
    }

    /** GameRenderer.render TAIL */
    public static void onRenderTail() {
        dev.elemore.vulkrow.frame.CameraCut.endFrame();
        if (!inGameRender)
            return;
        if (TemporalFrame.IN_WORLD)
            onBeforeGui();
        inGameRender = false;
    }

    /** GameRenderer.renderLevel HEAD, only inside GameRenderer.render (panorama / other renderLevel callers are left alone) */
    public static void onRenderLevelHead(float entityPartialTick) {
        if (!TemporalFrame.ACTIVE || !inGameRender || TemporalFrame.IN_WORLD)
            return;
        partialTick = entityPartialTick;
        haveSceneDepth = haveOpaque = havePhase = false;
        MainPass mp = Renderer.getInstance().getMainPass();
        try {
            if (mp instanceof DefaultMainPass dmp && dmp.beginWorld(TemporalFrame.renderW, TemporalFrame.renderH))
                TemporalFrame.IN_WORLD = true;
            // Voxel-Aware mask with a temporal upscaler: opaque terrain writes the animated-sprite marker (fsr.md G.10)
            spriteFrame = net.vulkanmod.render.PipelineManager.beginSpriteFrame(velocityFrame()
                    && TemporalFrame.reactiveMode == dev.elemore.vulkrow.upscale.ReactiveMode.VOXEL && adapter != null && adapter.temporal());
        } catch (RuntimeException e) {
            // world images could not be made (beginWorld allocates before touching the frame): window size
            offForSession("renderScale", e);
        }
    }

    /** a render-scale failure: ONE log line, the mode switch goes off, the world renders at window size. */
    public static void offForSession(String feature, Throwable t) {
        FeatureFailures.record(feature, t, "render scale and upscaling off for this session (the world renders at window size)");
        UpscaleSwitches.registerAll();
        DebugSwitches.set(UpscaleSwitches.MODE, "off");
    }

    /** DefaultMainPass.endWorld: recordWorldEnd threw; the display set is restored by the caller */
    public static void worldEndFailed(RuntimeException e) {
        offForSession("upscale", e);
    }

    /** the velocity pass will run this frame (it needs the device features) */
    private static boolean velocityFrame() {
        return TemporalFrame.IN_WORLD && TemporalFrame.velocityOn && dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable();
    }

    /** WorldRenderEvents.AFTER_ENTITIES (via WorldStages): opaque colour + depth for the reactive / T&C masks */
    public static void onAfterEntities() {
        if (!velocityFrame() || !(Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp))
            return;
        int w = TemporalFrame.renderW, h = TemporalFrame.renderH;
        try {
            opaqueColour = ensure(opaqueColour, w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, "opaque colour");
        } catch (RuntimeException e) {
            offForSession("upscale", e); // allocation before any pass change; this frame finishes without masks
            return;
        }
        // the ENTITIES snapshot (shared with the No-RT shadow / light apply) + the colour copy in ONE break
        boolean[] colour = {false};
        VulkanImage snap = snapOff ? null : snapshot(DepthSnapshots.Kind.ENTITIES, () -> colour[0] = dmp.copyWorldColourOutside(opaqueColour));
        if (snap != null) {
            opaqueDepth = snap;
            haveOpaque = colour[0];
            return;
        }
        try {
            ownOpaque = ensure(ownOpaque, w, h, Vulkan.getDefaultDepthFormat(), VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, "opaque depth");
        } catch (RuntimeException e) {
            offForSession("upscale", e);
            return;
        }
        opaqueDepth = ownOpaque;
        haveOpaque = dmp.copyWorld(opaqueColour, ownOpaque);
    }

    /**
     * the shared snapshot {@code k} of this frame (taken unless a No-RT reader already took it;
     * {@code alsoOutside} runs in the same break), or null on {@code depthsnap=legacy} / without the api core / when the
     * snapshot could not be made (the caller then makes its private copy, as before).
     */
    private static VulkanImage snapshot(DepthSnapshots.Kind k, Runnable alsoOutside) {
        if (!DepthSnapshots.ON) return null;
        try {
            dev.elemore.vulkrow.gpu.GpuCore core = dev.elemore.vulkrow.gpu.GpuCore.get();
            if (!snapRef) {
                DepthSnapshots.acquire();
                snapRef = true;
            }
            long frame = dev.elemore.vulkrow.apiimpl.FrameHooks.context().frameIndex();
            core.runOutsideMainPass(() -> {
                DepthSnapshots.take(k, frame);
                if (alsoOutside != null) alsoOutside.run();
            });
            snapTakes++;
            dev.elemore.vulkrow.api.RenderTargetHandle h = DepthSnapshots.taken(k, frame);
            Object n = h == null ? null : core.nativeImage(h);
            return n instanceof dev.elemore.vulkrow.gpu.VkGpuDevice.VkImg vi && vi.alloc instanceof VulkanImage img ? img : null;
        } catch (RuntimeException e) {
            if (!warnedSnap) {
                warnedSnap = true;
                Initializer.LOGGER.warn("Vulkrow upscale: shared depth snapshot {} unavailable ({}); private depth copies for this session", k, e.toString());
            }
            snapOff = true;
            return null;
        }
    }

    private static boolean warnedSnap;
    /** a snapshot failed once: private copies for the rest of the session (no retry per frame) */
    private static boolean snapOff;

    /**
     * WorldRenderEvents.AFTER_TRANSLUCENT (via WorldStages), Voxel-Aware reactive mode only: a depth copy after the
     * translucent terrain, tripwire and particles, before clouds and weather. Together with the opaque copy and the scene depth
     * it tells which draw phase wrote a pixel (VoxelMask). One extra pass split + a 4 B/px copy per frame in this mode.
     */
    public static void onAfterTranslucent() {
        if (!velocityFrame() || !haveOpaque || TemporalFrame.reactiveMode != dev.elemore.vulkrow.upscale.ReactiveMode.VOXEL
                || !(Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp))
            return;
        VulkanImage snap = snapOff ? null : snapshot(DepthSnapshots.Kind.TRANSLUCENT, null);
        if (snap != null) {
            phaseDepth = snap;
            havePhase = true;
            return;
        }
        try {
            ownPhase = ensure(ownPhase, TemporalFrame.renderW, TemporalFrame.renderH, Vulkan.getDefaultDepthFormat(),
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, "phase depth (after translucent)");
        } catch (RuntimeException e) {
            offForSession("upscale", e); // as onAfterEntities
            return;
        }
        phaseDepth = ownPhase;
        havePhase = dmp.copyWorld(null, ownPhase);
    }

    /** GameRenderer.renderLevel: the INVOKE of RenderSystem.clear right before renderItemInHand (depth-only clear) */
    public static void onBeforeHandClear() {
        if (!TemporalFrame.IN_WORLD)
            return;
        if (TemporalFrame.PACK) {
            // shader pack: the world phase (pack output + raster drawn over it) ends here, upscaled by the bicubic
            // pass; the hand, the post effect and the GUI draw at display size
            onBeforeGui();
            return;
        }
        UpscalerAdapter a = adapter != null ? adapter : UpscalerAdapter.Bilinear.INSTANCE;
        if (!(TemporalFrame.velocityOn || a.temporal()) || !(Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp))
            return;
        VulkanImage snap = snapOff ? null : snapshot(DepthSnapshots.Kind.BEFORE_HAND, null);
        if (snap != null) {
            // the api-4 copy (MainDepth.copy) leaves the shared image GENERAL after a transfer write and does
            // not track it; the graph's declared read (MainGraph.T_BEFORE_HAND) starts from this tracker (sync1 bit values = sync2)
            if (dev.elemore.vulkrow.frame.Rw.SCALE)
                snap.state().set(VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            sceneDepthFrame = dev.elemore.vulkrow.apiimpl.FrameHooks.context().frameIndex();
            sceneDepth = snap;
            haveSceneDepth = true;
            return;
        }
        try {
            ownScene = ensure(ownScene, TemporalFrame.renderW, TemporalFrame.renderH, Vulkan.getDefaultDepthFormat(),
                    VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, "scene depth before hand");
        } catch (RuntimeException e) {
            offForSession("upscale", e); // as onAfterEntities
            return;
        }
        sceneDepth = ownScene;
        haveSceneDepth = dmp.copyWorld(null, ownScene);
        if (haveSceneDepth) sceneDepthFrame = dev.elemore.vulkrow.apiimpl.FrameHooks.context().frameIndex();
    }

    /** ItemInHandRenderer.renderHandsWithItems in renderItemInHand: the hand's projection and bob model-view */
    public static void onHand(PoseStack poseStack) {
        if (!velocityFrame())
            return;
        Matrix4f mv = HAND_MV.set(RenderSystem.getModelViewMatrix()).mul(poseStack.last().pose()); // no per-frame Matrix4f
        TemporalFrame.onHand(RenderSystem.getProjectionMatrix(), mv);
    }

    /** the main-target bindWrite(true) in GameRenderer.render, right before the GUI */
    public static void onBeforeGui() {
        if (!TemporalFrame.IN_WORLD)
            return;
        if (Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp)
            dmp.endWorld();
        TemporalFrame.IN_WORLD = false;
        endSpriteFrame();
    }

    /** DefaultMainPass.endWorld, after the display images are the main target again */
    public static void worldClosed() {
        TemporalFrame.IN_WORLD = false;
        endSpriteFrame();
    }

    private static void endSpriteFrame() {
        if (spriteFrame) {
            spriteFrame = false;
            net.vulkanmod.render.PipelineManager.endSpriteFrame();
        }
    }

    /** Fabric WorldRenderEvents.START (via WorldStages): camera history + the objects that may move */
    public static void onWorldStart(double x, double y, double z, org.joml.Matrix4fc rotation, org.joml.Matrix4fc projection) {
        if (!TemporalFrame.IN_WORLD)
            return;
        Minecraft mc = Minecraft.getInstance();
        Object level = mc.level;
        if (level != lastLevel) {
            TemporalFrame.invalidateHistory(dev.elemore.vulkrow.frame.CameraCut.Reason.DIMENSION);
            lastLevel = level;
        }
        TemporalFrame.onWorldCamera(x, y, z, rotation, projection);
        if (velocityFrame() && mc.level != null)
            gatherObjects(mc, x, y, z);
    }

    private static void gatherObjects(Minecraft mc, double cx, double cy, double cz) {
        Entity cam = mc.getCameraEntity();
        boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        double r2 = OBJECT_RANGE * OBJECT_RANGE;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e == cam && firstPerson)
                continue;
            Vec3 p = e.getPosition(partialTick);
            double dx = p.x - cx, dy = p.y - cy, dz = p.z - cz;
            if (dx * dx + dy * dy + dz * dz > r2)
                continue;
            double yaw = e instanceof LivingEntity le ? Mth.rotLerp(partialTick, le.yBodyRotO, le.yBodyRot) : e.getViewYRot(partialTick);
            AABB b = e.getBoundingBox().move(p.x - e.getX(), p.y - e.getY(), p.z - e.getZ());
            // living things: +0.6 on top so the name tag (drawn above the head, moves with it) takes the object's motion
            double top = e instanceof LivingEntity ? 0.6 : 0.0;
            TemporalFrame.objects.submit((long) e.getId() << 8, p.x, p.y, p.z, yaw,
                    new double[]{b.minX, b.minY, b.minZ}, new double[]{b.maxX, b.maxY + top, b.maxZ});
        }
    }

    /** LevelRenderer / GameRenderer.postEffect PostChain sizes: render size while active */
    public static int chainWidth(int w) {
        return TemporalFrame.ACTIVE ? TemporalFrame.renderW : w;
    }

    public static int chainHeight(int h) {
        return TemporalFrame.ACTIVE ? TemporalFrame.renderH : h;
    }

    /** GameRenderer.postEffect runs after the hand: display size while a shader pack runs (the world phase ended before the hand) */
    public static int postEffectWidth(int w) {
        return TemporalFrame.ACTIVE && !TemporalFrame.PACK ? TemporalFrame.renderW : w;
    }

    public static int postEffectHeight(int h) {
        return TemporalFrame.ACTIVE && !TemporalFrame.PACK ? TemporalFrame.renderH : h;
    }

    private static void resizeWorldChains() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null)
            return;
        Window w = mc.getWindow();
        mc.gameRenderer.resize(w.getWidth(), w.getHeight());
    }

    private static VulkanImage ensure(VulkanImage img, int w, int h, int format, int usage, String what) {
        if (img != null && img.width == w && img.height == h)
            return img;
        if (img != null)
            img.free();
        return VulkanImage.builder(w, h)
                .setName("Vulkrow " + what + " (render scale)")
                .setFormat(format)
                .setUsage(usage)
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();
    }

    private static void deactivate() {
        if (Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp)
            dmp.releaseWorld();
        for (VulkanImage i : new VulkanImage[]{velocityImage, ownScene, mergedDepth, reactive, transparency, opaqueColour, ownOpaque, ownPhase, reactiveSdk})
            if (i != null)
                i.free();
        velocityImage = mergedDepth = reactive = transparency = opaqueColour = reactiveSdk = null;
        sceneDepth = opaqueDepth = phaseDepth = ownScene = ownOpaque = ownPhase = null;
        if (snapRef) { // the shared snapshots go with their last reader (items 12 to 14)
            snapRef = false;
            DepthSnapshots.release();
        }
        haveSceneDepth = haveOpaque = havePhase = false;
        if (adapter != null) {
            adapter.destroy();
            adapter = null;
        }
        // the compute pipelines are small (two pipelines + a pool + 7 KB per frame): kept until shutdown
        Initializer.LOGGER.info("Vulkrow upscale: off, world images and upscaler context released");
    }

    /**
     * Records the world-end work into the frame command buffer (no render pass open): velocity pass (motion, merged
     * depth, masks, debug view), then the upscale into the display colour.
     */
    public static void recordWorldEnd(VkCommandBuffer cmd, MemoryStack stack, VulkanImage worldColor, VulkanImage worldDepth, VulkanImage displayColor) {
        if (!endedOnGraph) // a graph world that failed in its upscale node already rolled the camera history
            TemporalFrame.endWorld();
        endedOnGraph = false;
        UpscalerAdapter a = adapter != null ? adapter : UpscalerAdapter.Bilinear.INSTANCE;
        int rw = worldColor.width, rh = worldColor.height;
        boolean ran = false;
        if (TemporalFrame.velocityOn && dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable() && (worldColor.usage & VK_IMAGE_USAGE_STORAGE_BIT) != 0) {
            ensureTemporalInputs(rw, rh);
            ensureVelocityPass();
        }
        if (TemporalFrame.velocityOn && velocityPass != null && dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable() && (worldColor.usage & VK_IMAGE_USAGE_STORAGE_BIT) != 0) {

            int cs = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
            VulkanImage.transitionLayout(stack, cmd, worldDepth, worldDepth.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT, cs, VK_ACCESS_SHADER_READ_BIT);
            VulkanImage.transitionLayout(stack, cmd, worldColor, worldColor.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, cs, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            // the SDK's own reactive pass (colour is GENERAL now, the opaque copy SHADER_READ_ONLY); falls back to the own pass without a context
            boolean sdk = false;
            if (TemporalFrame.reactiveMode == dev.elemore.vulkrow.upscale.ReactiveMode.SDK && haveOpaque && a instanceof FsrAdapter fa) {
                try {
                    reactiveSdk = ensure(reactiveSdk, rw, rh, VK_FORMAT_R32_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, "FSR generated reactive mask R32F");
                    VulkanImage.transitionLayout(stack, cmd, reactiveSdk, reactiveSdk.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, cs, VK_ACCESS_SHADER_WRITE_BIT);
                    sdk = fa.generateReactive(cmd, worldColor, opaqueColour, reactiveSdk, displayColor.width, displayColor.height, dev.elemore.vulkrow.upscale.fsr.ReactiveGen.DEFAULT);
                    VulkanImage.transitionLayout(stack, cmd, reactiveSdk, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                            cs, VK_ACCESS_SHADER_WRITE_BIT, cs, VK_ACCESS_SHADER_READ_BIT);
                    // the SDK pass read colour in GENERAL: order it before the velocity pass's debug-view write to the same image
                    org.lwjgl.vulkan.VkMemoryBarrier.Buffer mb = org.lwjgl.vulkan.VkMemoryBarrier.calloc(1, stack).sType$Default()
                            .srcAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                    vkCmdPipelineBarrier(cmd, cs, cs, 0, mb, null, null);
                } catch (RuntimeException e) {
                    sdk = false;
                    FeatureFailures.record("reactiveSdk", e, "the SDK reactive mask failed: the own colour-difference mask is used");
                }
            }
            OUTS[0] = velocityImage; OUTS[1] = mergedDepth; OUTS[2] = reactive; OUTS[3] = transparency; // no per-frame array
            for (VulkanImage out : OUTS)
                VulkanImage.transitionLayout(stack, cmd, out, out.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                        VulkanImage.stagesOfLayout(out.getCurrentLayout()), VulkanImage.writeAccessOfLayout(out.getCurrentLayout()),
                        cs, VK_ACCESS_SHADER_WRITE_BIT);

            VelocityPass.Frame f = velocityParams(worldColor, worldDepth, sdk, rw, rh);
            velocityPass.record(cmd, Renderer.getCurrentFrame(), f);

            int rd = cs | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            for (VulkanImage out : OUTS)
                VulkanImage.transitionLayout(stack, cmd, out, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        cs, VK_ACCESS_SHADER_WRITE_BIT, rd, VK_ACCESS_SHADER_READ_BIT);
            VulkanImage.transitionLayout(stack, cmd, worldColor, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    cs, VK_ACCESS_SHADER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT | cs, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT);
            ran = true;
        }

        float sharp = sharpness(displayColor.width, rw);
        // a temporal upscaler without the velocity pass has no usable motion vectors: bilinear for this frame
        UpscalerAdapter use = a.temporal() && !ran ? UpscalerAdapter.Bilinear.INSTANCE : a;
        use.dispatch(cmd, stack, new UpscalerAdapter.Inputs(worldColor, ran ? mergedDepth : (haveSceneDepth ? sceneDepth : worldDepth),
                ran ? velocityImage : null, displayColor,
                rw, rh, displayColor.width, displayColor.height,
                TemporalFrame.jitterPxX, TemporalFrame.jitterPxY, rw, rh,
                frameTimeMs, TemporalFrame.cameraNear, Float.MAX_VALUE, TemporalFrame.fovY, TemporalFrame.reset,
                ran && haveOpaque ? reactive : null, ran ? transparency : null, sharp));
        // frame interpolation reads the same depth / motion vectors later in this frame (left SHADER_READ_ONLY above)
        dev.elemore.vulkrow.upscale.fg.FgInputs.publish(ran && use == FsrAdapter.INSTANCE && FsrAdapter.INSTANCE.usable(),
                ran ? mergedDepth.getId() : 0L, ran ? mergedDepth.format : 0, ran ? mergedDepth.usage : 0,
                ran ? velocityImage.getId() : 0L, ran ? velocityImage.format : 0, ran ? velocityImage.usage : 0,
                rw, rh, TemporalFrame.jitterPxX, TemporalFrame.jitterPxY, frameTimeMs, TemporalFrame.cameraNear, TemporalFrame.fovY, TemporalFrame.reset);
        TemporalFrame.frameDone();
        haveSceneDepth = haveOpaque = havePhase = false;
    }


    /** RCAS sharpness of this frame (setting: off / auto = by the scale ratio / a number) */
    private static float sharpness(int displayW, int rw) {
        try {
            String sv = DebugSwitches.getOr(UpscaleSwitches.SHARPNESS, "off");
            return sv.equals("off") ? 0f : sv.equals("auto") ? dev.elemore.vulkrow.upscale.Rcas.forRatio((float) displayW / rw) : Float.parseFloat(sv);
        } catch (NumberFormatException e) {
            return 0f;
        }
    }

    /** the velocity pass parameters of this frame (legacy recordWorldEnd and the graph's velocity node: one code path, same bytes) */
    private static VelocityPass.Frame velocityParams(VulkanImage worldColor, VulkanImage worldDepth, boolean sdk, int rw, int rh) {
        VelocityPass.Frame f = TemporalFrame.params;
        f.endDepthView = worldDepth.getSampledView();
        f.sceneDepthView = haveSceneDepth ? sceneDepth.getSampledView() : 0L;
        f.sceneDepthLayout = haveSceneDepth ? sceneDepth.getCurrentLayout() : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        f.velocityView = velocityImage.getImageView();
        f.colourView = worldColor.getImageView();
        f.mergedDepthView = mergedDepth.getImageView();
        f.reactiveView = reactive.getImageView();
        f.tcView = transparency.getImageView();
        f.opaqueColourView = haveOpaque ? opaqueColour.getImageView() : 0L;
        f.opaqueDepthView = haveOpaque ? opaqueDepth.getSampledView() : 0L;
        f.opaqueDepthLayout = haveOpaque ? opaqueDepth.getCurrentLayout() : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        f.voxel = TemporalFrame.reactiveMode == dev.elemore.vulkrow.upscale.ReactiveMode.VOXEL;
        f.phaseDepthView = f.voxel && havePhase ? phaseDepth.getSampledView() : 0L;
        f.phaseDepthLayout = f.voxel && havePhase ? phaseDepth.getCurrentLayout() : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        f.sprites = f.voxel && spriteFrame && haveOpaque;   // the opaque copy carries the sprite marker
        f.sdkReactiveView = sdk ? reactiveSdk.getImageView() : 0L;
        f.width = rw;
        f.height = rh;
        f.mode = TemporalFrame.debugMode;
        f.reproject = TemporalFrame.reproject;
        f.invCurPR = TemporalFrame.invCurPR;
        f.handReproject = TemporalFrame.handValid ? TemporalFrame.handReproject : null;
        f.jitterNdcX = TemporalFrame.jitterNdcX;
        f.jitterNdcY = TemporalFrame.jitterNdcY;
        f.jitterPxX = TemporalFrame.jitterPxX;
        f.jitterPxY = TemporalFrame.jitterPxY;
        return f;
    }

    /**
     * this frame's world phase may run on the main graph (MainGraph world / upscale): render
     * scale on, no shader pack (bicubic), no debug view, and either a non-temporal upscaler without the velocity pass (slice 1,
     * the bilinear blit) or {@link #graphTemporal} (slice 2). Read at frame begin (plan key, last frame's sizes) and again at
     * beginWorld (after onRenderHead): both must agree, else the legacy phase.
     */
    public static boolean graphScale() {
        if (!(dev.elemore.vulkrow.frame.Rw.SCALE && TemporalFrame.ACTIVE && !TemporalFrame.PACK && TemporalFrame.debugMode == 0
                && TemporalFrame.renderW > 0 && TemporalFrame.renderH > 0))
            return false;
        return adapter == null || !adapter.temporal() ? !TemporalFrame.velocityOn : graphTemporal();
    }

    /**
     * the temporal world on the graph (MainGraph velocity + the COMPUTE upscale node): FSR is the adapter and
     * usable, the velocity pass can run (device features, not failed), the own reactive mask (VOXEL / colour difference; the SDK's
     * generated mask stays on the legacy phase). Else the frame's world runs legacy (which falls back to bilinear by itself).
     */
    public static boolean graphTemporal() {
        return dev.elemore.vulkrow.frame.Rw.SCALE && TemporalFrame.ACTIVE && !TemporalFrame.PACK && TemporalFrame.debugMode == 0
                && TemporalFrame.renderW > 0 && TemporalFrame.renderH > 0
                && adapter == FsrAdapter.INSTANCE && TemporalFrame.velocityOn && !velocityFailed
                && dev.elemore.vulkrow.vk.DeviceProfile.game().velocityCapable() && FsrAdapter.INSTANCE.usable()
                && TemporalFrame.reactiveMode != dev.elemore.vulkrow.upscale.ReactiveMode.SDK;
    }

    /** slice 2: the world / display images of this frame's graph world (set at frame begin by {@link #graphTargets}) */
    private static VulkanImage gWorldColor, gWorldDepth, gDisplay;
    /** slice 5: the FrameHooks frame index in which {@link #sceneDepth} was last written (the before-hand copy) */
    private static long sceneDepthFrame = Long.MIN_VALUE / 2;
    /** slice 2: the graph's velocity node wrote the inputs this frame; the upscale node dispatched FSR */
    private static boolean gVelocity, gFsr;

    /**
     * , frame begin (DefaultMainPass, before MainFrame.begin): the temporal upscaler and its four render-size
     * inputs for a temporal plan, or none. Allocates only when the render size changes (as recordWorldEnd's ensure).
     * @return false when the frame cannot be temporal on the graph (the caller then plans no scaled world: legacy)
     */
    public static boolean graphTargets(dev.elemore.vulkrow.frame.vk.MainFrame mf, VulkanImage worldColor, VulkanImage worldDepth, VulkanImage display) {
        if (!graphTemporal()) {
            mf.temporalTargets(null, 0, 0, null, 0, 0, null, 0, 0, null, 0, 0, null);
            return !(adapter != null && adapter.temporal()); // a temporal adapter the graph cannot take: legacy
        }
        int st = VK_IMAGE_USAGE_STORAGE_BIT;
        if ((worldColor.usage & st) == 0 || (display.usage & st) == 0) { // FSR writes the display colour as a storage image
            mf.temporalTargets(null, 0, 0, null, 0, 0, null, 0, 0, null, 0, 0, null);
            return false;
        }
        int rw = TemporalFrame.renderW, rh = TemporalFrame.renderH;
        try {
            ensureTemporalInputs(rw, rh);
            ensureVelocityPass();
        } catch (RuntimeException e) {
            offForSession("upscale", e);
            mf.temporalTargets(null, 0, 0, null, 0, 0, null, 0, 0, null, 0, 0, null);
            return false;
        }
        if (velocityPass == null) {
            mf.temporalTargets(null, 0, 0, null, 0, 0, null, 0, 0, null, 0, 0, null);
            return false;
        }
        gWorldColor = worldColor;
        gWorldDepth = worldDepth;
        gDisplay = display;
        mf.temporalTargets(GRAPH_UPSCALER, velocityImage.getId(), velocityImage.getImageView(), velocityImage.state(),
                mergedDepth.getId(), mergedDepth.getImageView(), mergedDepth.state(), reactive.getId(), reactive.getImageView(), reactive.state(),
                transparency.getId(), transparency.getImageView(), transparency.state());
        // slice 5 (depth contract): last frame's before-hand snapshot image (the shared DepthSnapshots one or the private copy;
        // stable across frames) is declared as velocity's read. A frame whose snapshot is another image (first frame, new size)
        // reads it as before (external, its own barriers); D32F only (the import's format and aspect)
        // Taken in the frame right before this one only: an image freed since (world unload, snapshot reader released, resize)
        // stays non-zero until its deferred free runs and must never be bound. mainPass.begin (here) runs before
        // FrameHooks.beginFrame, so "the previous frame" is frameIndex() now (or frameIndex() - 1 if that order ever flips).
        VulkanImage bh = sceneDepth;
        long gap = dev.elemore.vulkrow.apiimpl.FrameHooks.context().frameIndex() - sceneDepthFrame;
        if (bh != null && bh.getId() != 0 && (gap == 0 || gap == 1) && bh.width == rw && bh.height == rh && bh.format == VK_FORMAT_D32_SFLOAT)
            mf.beforeHandTarget(bh.getId(), bh.getImageView(), bh.state());
        else
            mf.beforeHandTarget(0, 0, null);
        return true;
    }

    private static void ensureTemporalInputs(int rw, int rh) {
        int st = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        velocityImage = ensure(velocityImage, rw, rh, VK_FORMAT_R16G16_SFLOAT, st, "velocity RG16F");
        mergedDepth = ensure(mergedDepth, rw, rh, VK_FORMAT_R32_SFLOAT, st, "merged depth R32F");
        reactive = ensure(reactive, rw, rh, VK_FORMAT_R8_UNORM, st, "reactive mask R8");
        transparency = ensure(transparency, rw, rh, VK_FORMAT_R8_UNORM, st, "transparency+composition mask R8");
    }

    private static void ensureVelocityPass() {
        if (velocityPass != null || velocityFailed)
            return;
        try {
            FeatureFailures.inject("velocity");
            velocityPass = new VelocityPass(Vulkan.getVkDevice(), dev.elemore.vulkrow.render.FrameSlots.MAX); // every frame queue size
        } catch (RuntimeException e) {
            velocityFailed = true; // no motion vectors for the session: temporal upscalers fall back to bilinear
            FeatureFailures.record("velocity", e, "no motion vectors: the upscale stays bilinear for this session");
        }
    }

    /**
     * the bodies of MainGraph's {@code velocity} and temporal {@code upscale} nodes. Same parameters and FFX
     * inputs as {@link #recordWorldEnd}; no VulkanImage transitions (the graph established the declared layouts).
     */
    private static final dev.elemore.vulkrow.frame.vk.MainFrame.TemporalUpscaler GRAPH_UPSCALER = new dev.elemore.vulkrow.frame.vk.MainFrame.TemporalUpscaler() {
        @Override
        public boolean velocity(VkCommandBuffer cb) {
            VulkanImage wc = gWorldColor, wd = gWorldDepth;
            if (velocityPass == null || wc == null || wd == null)
                return gVelocity = false;
            velocityPass.record(cb, Renderer.getCurrentFrame(), velocityParams(wc, wd, false, wc.width, wc.height));
            return gVelocity = true;
        }

        @Override
        public boolean upscale(VkCommandBuffer cb, boolean velocityRan) {
            VulkanImage wc = gWorldColor, out = gDisplay;
            gFsr = false;
            if (!velocityRan || wc == null || out == null)
                return false; // as legacy: a temporal upscaler without motion vectors = bilinear this frame (the node's blit)
            int rw = wc.width, rh = wc.height;
            gFsr = FsrAdapter.INSTANCE.dispatchDeclared(cb, wc, mergedDepth, velocityImage, haveOpaque ? reactive : null, transparency, out,
                    new FsrSession.Numbers(TemporalFrame.jitterPxX, TemporalFrame.jitterPxY, rw, rh, rw, rh, out.width, out.height,
                            sharpness(out.width, rw), frameTimeMs, TemporalFrame.cameraNear, Float.MAX_VALUE, TemporalFrame.fovY, TemporalFrame.reset));
            return gFsr;
        }
    };

    /**
     * the world on the graph ends (DefaultMainPass.endWorld), BEFORE the upscale node records: the camera history
     * rolls and the reprojection of this frame is built ({@link TemporalFrame#endWorld}, as recordWorldEnd's first step).
     */
    public static void worldEndOnGraphBegin() {
        TemporalFrame.endWorld();
        endedOnGraph = true;
        gVelocity = gFsr = false;
    }

    /**
     * MainFrame's world-end hook (DefaultMainPass sets it once): the camera history roll runs inside
     * MainFrame.upscaleWorld for every graph world, also one MainFrame.end closes because the owner left it open (that frame
     * used to reproject with last frame's matrices); the after-step then publishes the FG inputs and consumes the reset.
     */
    public static final dev.elemore.vulkrow.frame.vk.MainFrame.WorldEnd GRAPH_WORLD_END = new dev.elemore.vulkrow.frame.vk.MainFrame.WorldEnd() {
        @Override public void beforeUpscale() { worldEndOnGraphBegin(); }
        @Override public void afterUpscale() { worldEndOnGraph(); }
    };

    /** {@link #worldEndOnGraphBegin} ran and {@link #worldEndOnGraph} / recordWorldEnd did not yet */
    private static boolean endedOnGraph;

    /**
     * {@link #recordWorldEnd} without the recording, for a world phase on the graph (the upscale node recorded): the
     * per-frame bookkeeping only (frame-generation inputs, reset consumed).
     */
    public static void worldEndOnGraph() {
        boolean fsr = gFsr && FsrAdapter.INSTANCE.usable();
        int rw = TemporalFrame.renderW, rh = TemporalFrame.renderH;
        // frame interpolation reads the same depth / motion vectors later in this frame (left SHADER_READ_ONLY by the graph)
        dev.elemore.vulkrow.upscale.fg.FgInputs.publish(fsr, fsr ? mergedDepth.getId() : 0L, fsr ? mergedDepth.format : 0, fsr ? mergedDepth.usage : 0,
                fsr ? velocityImage.getId() : 0L, fsr ? velocityImage.format : 0, fsr ? velocityImage.usage : 0,
                rw, rh, TemporalFrame.jitterPxX, TemporalFrame.jitterPxY, frameTimeMs, TemporalFrame.cameraNear, TemporalFrame.fovY, TemporalFrame.reset);
        TemporalFrame.frameDone();
        haveSceneDepth = haveOpaque = havePhase = false;
        gVelocity = gFsr = endedOnGraph = false;
    }

    /** The bilinear null upscaler: src (render size) -> dst (display size), both GL row order, so no flip. */
    public static void blit(VkCommandBuffer cmd, MemoryStack stack, VulkanImage src, VulkanImage dst) {
        src.transitionImageLayout(stack, cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        dst.transitionImageLayout(stack, cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        boolean same = src.width == dst.width && src.height == dst.height;
        VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
        blit.srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        blit.dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        blit.srcOffsets(0).set(0, 0, 0);
        blit.srcOffsets(1).set(src.width, src.height, 1);
        blit.dstOffsets(0).set(0, 0, 0);
        blit.dstOffsets(1).set(dst.width, dst.height, 1);
        vkCmdBlitImage(cmd, src.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, same ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    }

    /** shutdown (Vulkan.cleanUp), GPU idle */
    public static void cleanUp() {
        if (velocityPass != null) {
            velocityPass.destroy();
            velocityPass = null;
        }
        FsrAdapter.INSTANCE.destroyNow();
        PackBicubicAdapter.INSTANCE.destroyNow();
        adapter = null;
    }
}
