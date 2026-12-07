package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.debug.DebugSwitches;
import dev.elemore.vulkrow.shaderpack.StandardMacros;

import java.nio.file.Path;

/**
 * The pack path's entry points from the renderer. DEFAULT OFF and inert: every hook starts with one volatile
 * read and returns at once unless {@code vulkrow.pack.enabled} is on (property at startup or VulkrowDebug at runtime). This
 * class touches no game or Vulkan class itself; {@link PackRuntimeImpl} (loaded only once enabled) does the work.
 * <ul>
 *   <li>{@link #onWorldEnd()}: from WorldStages at Fabric's WorldRenderEvents.END (after the whole world, before the
 *       GUI): post mode runs Navidson's deferred/composite/final over the raster picture and copies the output into
 *       the scene target, so the GUI, F3 and F2 screenshots sit on top of it.</li>
 *   <li>{@link #onSetLevel()}: world unload / change: every pack image is freed (rebuilt at the next frame).</li>
 * </ul>
 */
public final class PackRuntime {
    // the world depth phase stays standard while a pack is active (installed here so no other file references
    // PackRuntime: packDefaultOffTest's reference count; a never-loaded PackRuntime means no pack, the probe's default)
    static { dev.elemore.vulkrow.gpu.depth.DepthPhase.packActive = PackRuntime::active; }


    private static volatile boolean active;
    private static volatile boolean startupChecked;
    private static volatile PackRuntimeImpl impl;

    private PackRuntime() {}

    /**
     * the pack draws Vulkrow's LODs with its own LOD programs this frame (full mode, a pack with dh_* or vista_*):
     * the LOD renderer then culls early (before the pack's gbuffers) and skips its own composite. False with a pack
     * without LOD programs: the LOD renderer composites after the pack instead ({@link #packFrameActive}).
     */
    public static boolean lodByPack() {
        return packFrameActive() && PackRuntimeImpl.lodPath != StandardMacros.LodPath.NONE;
    }

    /** the pack's world frame replaces the raster picture this frame (full mode) */
    public static boolean packFrameActive() {
        return active && impl != null && net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive;
    }

    /** the pack's {@code weather} property, applied while the pack frame is active */
    public static volatile boolean weatherOff, weatherParticlesOff;

    /**
     * Iris ShaderProperties:255-262: {@code weather = <rain/snow> [<rain particles>]}; a word other than "true" switches
     * that part off, an absent property or second word keeps it on. Returns {weather, particles}.
     */
    public static boolean[] weatherSwitches(String value) {
        if (value == null)
            return new boolean[]{true, true};
        String[] parts = value.trim().split(" ");
        return new boolean[]{parts[0].equals("true"), parts.length < 2 || parts[1].equals("true")};
    }

    /**
     * the pack's {@code vignette} and {@code underwaterOverlay} properties. Iris (PackDirectives) defaults BOTH
     * to false: under any shader pack vanilla's GUI vignette and the in-water screen overlay are off unless the pack asks
     * for them (MixinGui.renderVignette, MixinScreenEffectRenderer.renderWater).
     */
    public static volatile boolean packVignette, packUnderwaterOverlay;

    /**
     * the pack's {@code sun}, {@code moon}, {@code stars}, {@code sky} properties (Iris PackDirectives:
     * each defaults to true; MixinLevelRenderer_SunMoonToggle skips the sun quad, the moon quad, the stars (star brightness -0.1),
     * the sky disc + sunrise fan + horizon/void disc), applied while the pack frame is active. {@code sky} also gates the horizon
     * prism (PackRuntimeImpl.worldHorizon).
     */
    public static volatile boolean packSun = true, packMoon = true, packStars = true, packSkyDisc = true;

    /**
     * the pack's {@code frustum.culling} / {@code occlusion.culling} (Iris PackDirectives, default true): false turns
     * the main pass's frustum test (Iris NonCullingFrustum) / occlusion graph culling (Iris smartCull off) off, read by SectionGraph.
     * Terrain and block entities (their sections) through SectionGraph; entities through VulkrowPackEntityFrustumM
     * (NonCullingFrustum in the main pass's shouldRender call, Iris's cullingFrustum swap).
     */
    public static volatile boolean packFrustumCulling = true, packOcclusionCulling = true;

    public static boolean skipFrustumCulling() {
        return !packFrustumCulling && packFrameActive();
    }

    public static boolean skipOcclusionCulling() {
        return !packOcclusionCulling && packFrameActive();
    }

    /** Iris CloudSetting of the pack's {@code clouds} property: null (DEFAULT: the player's option), "off", "fast", "fancy" */
    public static volatile String packClouds;

    /** Iris ShaderProperties "clouds": exactly off / fast / fancy (no trim, case-sensitive); anything else is DEFAULT (null) */
    public static String cloudSetting(String value) {
        return value == null ? null : switch (value) {
            case "off", "fast", "fancy" -> value;
            default -> null;
        };
    }

    /** the pack's sunPathRotation (Iris-folded directive) in degrees, set with the other directives per frame */
    public static volatile float packSunPathRotation;

    /** the tilt of vanilla's sun / moon / stars this frame (Iris: pipeline.getSunPathRotation(); 0 without a pack frame) */
    public static float sunPathRotation() {
        return packFrameActive() ? packSunPathRotation : 0f;
    }

    /** vanilla's sun quad is skipped this frame */
    public static boolean skipSun() {
        return !packSun && packFrameActive();
    }

    public static boolean skipMoon() {
        return !packMoon && packFrameActive();
    }

    public static boolean skipStars() {
        return !packStars && packFrameActive();
    }

    public static boolean skipSkyDisc() {
        return !packSkyDisc && packFrameActive();
    }

    /**
     * Iris MixinOptions_CloudsOverride: while a pack is in use and the render distance is at least 4, a clouds property of
     * off / fast / fancy replaces the player's cloud mode; null = keep it.
     */
    public static net.minecraft.client.CloudStatus cloudsOverride(int renderDistance) {
        String c = packClouds;
        if (c == null || renderDistance < 4 || !active || impl == null)
            return null;
        return switch (c) {
            case "off" -> net.minecraft.client.CloudStatus.OFF;
            case "fast" -> net.minecraft.client.CloudStatus.FAST;
            default -> net.minecraft.client.CloudStatus.FANCY;
        };
    }

    /** Iris ShaderProperties.handleBooleanDirective: "true"/"1", "false"/"0", anything else (or absent) = the default */
    /**
     * Iris's PackDirectives values the ported uniform providers read, from a folder's directive strings in
     * Vulkrow's plan (Iris-folded by the front end) and the shaders.properties oldHandLight flag; defaults as Iris's.
     */
    public static dev.elemore.vulkrow.shaderpack.iris.IrisInputs.Directives irisDirectives(java.util.Map<String, String> dir, String oldHandLightFlag) {
        return dev.elemore.vulkrow.shaderpack.iris.IrisInputs.Directives.of((float) num(dir.get("sunPathRotation"), 0),
                (float) num(dir.get("eyeBrightnessHalflife"), 10), (float) num(dir.get("wetnessHalflife"), 600),
                (float) num(dir.get("drynessHalflife"), 200), booleanDirective(oldHandLightFlag, true),
                (float) num(dir.get("shadowIntervalSize"), 2), (float) num(dir.get("shadowNearPlane"), IrisShadowMatrices.NEAR),
                (float) num(dir.get("shadowFarPlane"), IrisShadowMatrices.FAR), (float) num(dir.get("shadowDistance"), IrisShadowMatrices.DEFAULT_DISTANCE));
    }

    private static double num(String s, double dflt) {
        return SyntheticFullScene.parse(s, dflt);
    }

    public static boolean booleanDirective(String value, boolean dflt) {
        if (value == null)
            return dflt;
        String v = value; // Iris handleBooleanDirective compares the raw value: "true " is not true
        if (v.equals("true") || v.equals("1"))
            return true;
        if (v.equals("false") || v.equals("0"))
            return false;
        return dflt;
    }

    /** the loaded pack renders a shadow pass (Iris: a ShadowRenderer exists) */
    public static volatile boolean packHasShadowPass;

    /** vanilla's round entity blob shadows are not drawn this frame (Iris shouldDisableVanillaEntityShadows) */
    public static boolean skipBlobShadows() {
        return packHasShadowPass && packFrameActive();
    }

    /** vanilla's vignette is not drawn this frame (pack frame active and the pack did not ask for it) */
    public static boolean skipVignette() {
        return !packVignette && packFrameActive();
    }

    /** vanilla's in-water screen overlay is not drawn this frame */
    public static boolean skipUnderwaterOverlay() {
        return !packUnderwaterOverlay && packFrameActive();
    }

    /** rain/snow skipped this frame (Iris MixinLevelRenderer_SunMoonToggle.iris$disableWeather) */
    public static boolean skipWeather() {
        return weatherOff && packFrameActive();
    }

    /** rain splash particles off (Iris disableRainParticles: tickRain sees ParticleStatus.MINIMAL) */
    public static boolean skipRainParticles() {
        return weatherParticlesOff && packFrameActive();
    }

    /** true only after the pack path was switched on: the jar is inert otherwise */
    public static boolean active() {
        return active;
    }

    public static void onWorldEnd() {
        if (!active) {
            if (startupChecked)
                return;
            startupChecked = true;
            boolean byProperty = "true".equals(System.getProperty(PackSwitches.ENABLED)) || "on".equals(System.getProperty(PackSwitches.ENABLED));
            // vulkrow.json at level GLSL with a pack chosen starts the pack path too (the -D property still wins)
            boolean byConfig = !byProperty && dev.elemore.vulkrow.shaderpack.ui.PackSelection.startupWantedFromGame();
            if (!byProperty && !byConfig)
                return;
            PackSwitches.registerAll();
            if (byConfig) {
                Path dir = dev.elemore.vulkrow.shaderpack.ui.PackSelection.packsDir(net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath());
                DebugSwitches.publish(PackSwitches.PATH, dev.elemore.vulkrow.shaderpack.ui.PackSelection.plan(net.vulkanmod.Initializer.CONFIG, dir).path().toString());
                DebugSwitches.publish(PackSwitches.ENABLED, "on");
            }
            setEnabled(true);
            if (!active)
                return;
        }
        PackRuntimeImpl i = impl;
        if (i != null)
            i.worldEnd();
    }

    /** FULL mode, WorldRenderEvents.START: decides whether the raster terrain layers are skipped this frame;
     *  begins a world-pass frame when vulkrow.pack.world.split is on */
    public static void onWorldStart() {
        PackRuntimeImpl i = impl;
        boolean on = active && i != null && i.fullReady();
        if (net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive != on) // no volatile write per frame when off
            net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive = on;
        if (on && i.worldBegin()) // world pass (split / substitute switches; off = nothing)
            i.worldHorizon(); // Iris' horizon prism through the pack's gbuffers_skybasic, before vanilla's sky
    }

    /** LevelRenderer.renderLevel right after FogRenderer.levelFogColor() (VulkrowWeatherContextM.vulkrow$levelFogColor) */
    public static void onLevelFogColor() {
        if (!active)
            return;
        PackRuntimeImpl i = impl;
        if (i != null)
            i.levelFogColor();
    }

    /** , WorldRenderEvents.AFTER_SETUP (after the sky) */
    public static void onAfterSky() {
        if (!active)
            return;
        PackRuntimeImpl i = impl;
        if (i != null) {
            i.afterTerrainFog(); // the terrain fog state for gbuffer / deferred programs (IrisFog)
            i.worldAfterSky();
        }
    }

    /** diag: BEFORE_ENTITIES calls by outcome (inactive, no impl/terrain, world, full) */
    public static final long[] DIAG_BEFORE_ENTITIES = new long[4];

    /** FULL mode, WorldRenderEvents.BEFORE_ENTITIES: shadow + gbuffers + the whole chain, output and depth back
     *  (world pass: shadow .. gbuffers-solid only) */

    public static void onBeforeEntities() {
        if (!active) {
            DIAG_BEFORE_ENTITIES[0]++;
            return;
        }
        PackRuntimeImpl i = impl;
        if (i != null && net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive) {
            if (i.worldFrameActive()) {
                DIAG_BEFORE_ENTITIES[2]++;
                i.worldOpaque();
            } else {
                DIAG_BEFORE_ENTITIES[3]++;
                i.fullFrame();
            }
        } else
            DIAG_BEFORE_ENTITIES[1]++;
    }

    /**
     * called right before vanilla renders the entities (after its model-view push). Under a
     * MIXED or BEFORE pack ordering during a world-pass frame, draws the early particle sheets now (opaque phase: the pack's
     * gbuffers_particles chain, lit by deferred) through {@code render}, then leaves {@link ParticlePhase#current} at the
     * phase vanilla's own later call must use. AFTER, no pack, or no world-pass frame: nothing (one field test).
     */
    public static void beforeEntityParticles(Runnable render) {
        ParticlePhase.current = ParticlePhase.Phase.EVERYTHING;
        if (!active)
            return;
        PackRuntimeImpl i = impl;
        if (i == null || !net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive || !i.worldFrameActive())
            return;
        ParticlePhase.Phase early = ParticlePhase.early(i.particleOrdering);
        if (early == null)
            return;
        ParticlePhase.current = early;
        try {
            render.run();
        } finally {
            ParticlePhase.current = ParticlePhase.late(i.particleOrdering);
        }
    }

    /** vanilla's translucent terrain layer (Vulkrow's WorldRenderer, full mode): deferred runs here */
    public static void onTranslucentTerrain() {
        if (!active)
            return;
        PackRuntimeImpl i = impl;
        if (i != null)
            i.worldTranslucent();
    }

    public static void onSetLevel() {
        PackRuntimeImpl i = impl;
        if (i != null)
            i.unload();
    }

    /** the "Look is ray tracing" refusal is logged once per session */
    private static boolean lookRefusalLogged;

    /** a switch from another thread waits this long for the render thread */
    static final long SWITCH_WAIT_MS = 10_000;

    /**
     * VulkrowDebug / startup: switch the pack path on or off (off frees everything). Always applied ON THE RENDER
     * THREAD ({@link RenderThreadCall}): the pack path is render-thread only, and a disable from another thread freed
     * images under a pack frame being recorded and tore the executor down twice (double vkDestroyFramebuffer).
     */
    public static String setEnabled(boolean on) {
        return RenderThreadCall.call(() -> setEnabledNow(on), SWITCH_WAIT_MS);
    }

    private static synchronized String setEnabledNow(boolean on) {
        if (on) {
            // MainPassArbiter rule 8: the configured Look wins; RAY_TRACED keeps the pack path off (one line)
            String look = dev.elemore.vulkrow.render.MainPassArbiter.packRefusal(dev.elemore.vulkrow.rt.game.RtSwitch.lookRayTraced());
            if (look != null) {
                active = false;
                if (!lookRefusalLogged) {
                    lookRefusalLogged = true;
                    try {
                        net.vulkanmod.Initializer.LOGGER.warn("Vulkrow pack: {}", look);
                    } catch (Throwable ignored) {
                        System.out.println("Vulkrow pack: " + look); // offline
                    }
                }
                requestFormat(); // a FULL session refused by the Look goes back to the 16-byte sections
                return "refused: " + look;
            }
            try {
                dev.elemore.vulkrow.diag.FeatureFailures.inject("pack");
                if (impl == null)
                    impl = new PackRuntimeImpl();
                String r = impl.enable();
                active = impl.usable();
                if (!active)
                    requestFormat(); // refused / unreadable pack: no 36-byte sections without a pack
                return r; // the format follows once the pack has loaded (PackRuntimeImpl.ensureLoaded)
            } catch (RuntimeException | LinkageError e) {
                // an exception here used to reach WorldRenderEvents.END (crash): the raster picture stays
                active = false;
                net.vulkanmod.render.chunk.WorldRenderer.packTerrainActive = false;
                try {
                    if (impl != null) impl.disable();
                } catch (RuntimeException ignored) {
                }
                requestFormat();
                return "error: " + dev.elemore.vulkrow.diag.FeatureFailures.record("pack", e, "shader pack path off for this session (raster picture)");
            }
        }
        active = false;
        if (impl != null)
            impl.disable();
        formatNow(); // shaders off: back to the 16-byte sections (No-RT, RT, raster need them) before the next frame, no restart
        return "ok";
    }

    // ------------------------------------------------------------------------------------------------ format

    /** a format switch is queued for the next task drain (the pack frame waits instead of a one-frame post flash) */
    static volatile boolean formatQueued;

    /**
     * queue {@link #applyFormatNow} on the render thread's task queue (drained between frames, never inside a
     * frame being recorded). Callers run mid-frame (WorldRenderEvents.END startup enable, ensureLoaded at START, a
     * failure) or from a screen. Offline (no game): nothing.
     */
    static void requestFormat() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc == null)
                return;
            formatQueued = true;
            mc.tell(() -> {
                formatQueued = false;
                applyFormatNow();
            });
        } catch (Throwable t) { // offline tools: no game
            formatQueued = false;
        }
    }

    /**
     * {@link #applyFormatNow} right away (setEnabled(false) runs on the render thread between frames: a screen,
     * the Look row, a task drain), so the tier that follows (No-RT shadows read a fixed 16-byte stride, RT its BLAS
     * input) never sees a 36-byte frame. Offline (no game): nothing.
     */
    static void formatNow() {
        try {
            if (net.minecraft.client.Minecraft.getInstance() == null)
                return;
        } catch (Throwable t) {
            return;
        }
        applyFormatNow();
    }

    /**
     * the section format the session wants NOW (PackStartup.wantFullNow: a running, loaded pack and the mode,
     * never with the RT look), applied through TerrainFormatSwitch: pipelines for the new stride, statics, the pack
     * executor dropped, levelRenderer.allChanged(). Render thread, between frames. A failed pipeline build keeps the
     * current format (logged once per failure).
     */
    static synchronized String applyFormatNow() {
        PackRuntimeImpl i = impl;
        boolean running = active && i != null && i.usable() && i.loadedNow();
        boolean want = PackStartup.wantFullNow(running);
        try {
            PackFormatSeams g = PackFormatSeams.GAME;
            if (!dev.elemore.vulkrow.render.TerrainFormatSwitch.apply(want, g))
                return "ok";
            String line = "sections now " + (want ? "36-byte pack format (FULL)" : "16-byte format") + ": terrain pipelines rebuilt ("
                    + g.retired + " old freed after the frames in flight, " + net.vulkanmod.render.PipelineManager.terrainPipelineCount()
                    + " live), remeshing";
            PackRuntimeImpl.log(line);
            return "ok (" + line + ")";
        } catch (RuntimeException | LinkageError e) {
            return "error: " + dev.elemore.vulkrow.diag.FeatureFailures.record("pack-format", e, "section format unchanged");
        }
    }

    /** the pack executor is dropped and rebuilt for the new mode at its next frame */
    static void formatChanged() {
        PackRuntimeImpl i = impl;
        if (i != null)
            i.formatChanged();
    }

    /** vulkrow.pack.mode changed at runtime (post | full | auto): FULL follows without a restart */
    static String modeChanged(String v) {
        PackStartup.modeOverride = v;
        if (impl == null)
            return "ok (applies when a pack runs)";
        return RenderThreadCall.call(PackRuntime::applyFormatNow, SWITCH_WAIT_MS);
    }

    /**
     * Vulkan.cleanUp, render thread,
     * device idle, BEFORE Vulkrow runs its frame ops and frees leftovers: the pack's images, pipelines, render passes,
     * framebuffers, samplers, buffers, descriptor pools and query pool are released (nothing called disable at exit).
     */
    public static synchronized void shutdown() {
        active = false;
        PackRuntimeImpl i = impl;
        if (i == null)
            return;
        try {
            i.shutdown();
        } catch (RuntimeException e) {
            net.vulkanmod.Initializer.LOGGER.warn("Vulkrow pack: shutdown release failed: {}", e.toString());
        }
    }

    /** called by PackRuntimeImpl when the path failed for the session */
    static void deactivate() {
        active = false;
    }

    /**
     * VulkrowDebug {@code vulkrow.pack.resetPipeline}: the running pack's pipeline rebuilt as a dimension change rebuilds it
     * (Iris MixinMinecraft_PipelineManagement: PipelineManager.destroyPipeline + preparePipeline; Vulkrow: {@link #onSetLevel}'s unload
     * plus the uniform side's new pipeline), on the render thread between frames. the test harness's gate resets every pose with it so
     * no pack history (TAA, accumulation, exposure, flood fill, mips) carries from one pose into the next on either renderer.
     */
    public static String resetPipeline() {
        return RenderThreadCall.call(PackRuntime::resetPipelineNow, SWITCH_WAIT_MS);
    }

    private static synchronized String resetPipelineNow() {
        PackRuntimeImpl i = impl;
        if (i == null || !active)
            return "ok (no pack running)";
        return i.resetPipeline();
    }

    /** VulkrowDebug (pack path changed): disable + enable, on the render thread (see {@link #setEnabled}) */
    public static String reload() {
        return RenderThreadCall.call(PackRuntime::reloadNow, SWITCH_WAIT_MS);
    }

    private static synchronized String reloadNow() {
        if (impl == null)
            return "ok (not running)";
        impl.disable();
        impl.dropLoaded(); // disable keeps the loaded pack; enable() then returned "ok" on the OLD pack
        if (!DebugSwitches.on(PackSwitches.ENABLED)) {
            active = false; // else the next frame rebuilds every pack image before a queued enabled=off frees them
            requestFormat();
            return "ok";
        }
        String r = impl.enable();
        active = impl.usable();
        if (!active)
            requestFormat(); // pack B refused: back to the 16-byte sections; else the format stays until B has loaded
        return r.equals("ok") ? "rebuild" : r;
    }

    public static String requestCapture(Path dir) {
        PackRuntimeImpl i = impl;
        if (i == null || !active)
            return "refused: the pack path is not running (vulkrow.pack.enabled=on first)";
        return i.requestCapture(dir);
    }
}
