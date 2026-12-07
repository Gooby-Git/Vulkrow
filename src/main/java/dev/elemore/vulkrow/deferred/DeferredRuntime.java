package dev.elemore.vulkrow.deferred;

import dev.elemore.vulkrow.api.FrameStage;
import dev.elemore.vulkrow.api.VulkrowFrame;
import dev.elemore.vulkrow.api.RenderPath;
import dev.elemore.vulkrow.tier.RenderTier;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;

/**
 * the No-RT tier's frame.
 * <p>
 * Design (forward-lit colour + side G-buffer): every draw keeps writing the forward colour exactly as in the Off tier;
 * the opaque terrain layers additionally write the opaque G-buffer texel (MRT, a nested phase of the main pass,
 * {@link GBufferTargets}) and the translucent layer the front-surface texel. With every effect off the picture is Off's by
 * construction (the G-buffer variant computes fragColor with the forward code), and nothing a mod draws in between can be
 * overwritten by a deferred resolve. The look passes then work on that picture: E_SKY (AFTER_SKY), E_FOG mountain mist
 * (WORLD_END, alpha blend by depth), E_GRADE (BEFORE_HUD, after the upscaler, hand included). Later rungs relight with the
 * G-buffer as a delta on the forward colour ({@code + albedo * (L_new - L_lightmap)}), which keeps that property.
 * <p>
 * Switches: tier No-RT (vulkrow.json renderTier / the tier row, hot swap); {@code -Dvulkrow.deferred.effects=sky,fog,grade}
 * (default all three; {@code none} = base only); {@code -Dvulkrow.deferred.gbuffer=false} (no G-buffer: look passes only);
 * {@code -Dvulkrow.deferred.view=albedo|normal|geo|light|relight|material|flags|translucent} (debug view).
 * the G-buffer layout ({@link #COMPACT}): compact 16 B/px under the nav render graph ({@code -Dvulkrow.nav.post=on}),
 * else the wide 24 B/px; {@code -Dvulkrow.nav.gbuffer=compact|wide} overrides (wide = the LabPBR permutation).
 * Off: one volatile read per hook site, nothing allocated, no hook registered.
 */
public final class DeferredRuntime {
    private DeferredRuntime() {}

    static final Logger LOG = LoggerFactory.getLogger("Vulkrow");
    public static final int E_SKY = 1, E_FOG = 2, E_GRADE = 4;
    static final int EFFECTS = parseEffects(System.getProperty("vulkrow.deferred.effects", "sky,fog,grade"));
    static final boolean GBUFFER = !"false".equals(System.getProperty("vulkrow.deferred.gbuffer"));
    /** -Dvulkrow.deferred.view=shadow (ShadowPass view pipeline; the G-buffer views are 1..8) */
    static final int VIEW_SHADOW = 9;
    /** -Dvulkrow.deferred.view=lightvolume (LightApply view pipeline: the volume's hue x level on the terrain) */
    static final int VIEW_LIGHT = 10;
    static final int VIEW = parseView(System.getProperty("vulkrow.deferred.view", ""));
    /** -Dvulkrow.deferred.stats=true logs the shadow pass counts every 5 s */
    static final boolean STATS = Boolean.getBoolean("vulkrow.deferred.stats");
    /** the terrain writes the compact G-buffer (nav.gbuffer.GBufferCompact) instead of the wide one; fixed per session */
    public static final boolean COMPACT = compactLayout(dev.elemore.vulkrow.nav.NavRuntime.POST, System.getProperty("vulkrow.nav.gbuffer"));

    /** {@code -Dvulkrow.nav.gbuffer=compact|wide}; default compact exactly when the nav render graph is on */
    static boolean compactLayout(boolean navPost, String prop) {
        if ("compact".equalsIgnoreCase(prop)) return true;
        if ("wide".equalsIgnoreCase(prop)) return false;
        return navPost;
    }

    /** the No-RT tier is selected (tier row / config); read once per hook site */
    private static volatile boolean wanted;
    private static boolean initialised, unsupported, failed;
    private static GBufferTargets targets;
    private static LookPasses look;
    private static ShadowFrame shadows;
    private static dev.elemore.vulkrow.nav.light.LightVoxels light;
    private static LightFrame lightFrame;
    private static WaterFrame waterFrame;
    private static BloomFrame bloomFrame;
    private static AtmosFrame atmosFrame;
    private static VulkrowFrame.Registration[] hooks;
    /** this world frame: terrain draws the G-buffer variants; which phase is open */
    private static boolean frameGb, opaqueOpen, opaqueDone, transOpen;
    /** the translucent phase ran this world frame (the front-surface word was written; not under Fabulous) */
    private static boolean transWritten;

    static int parseEffects(String s) {
        int e = 0;
        for (String p : s.toLowerCase(java.util.Locale.ROOT).split("[,; ]+"))
            e |= switch (p) {
                case "sky" -> E_SKY;
                case "fog", "mist" -> E_FOG;
                case "grade" -> E_GRADE;
                case "all" -> E_SKY | E_FOG | E_GRADE;
                default -> 0;
            };
        return e;
    }

    static int parseView(String s) {
        return switch (s) {
            case "albedo" -> 1;
            case "normal" -> 2;
            case "geo" -> 3;
            case "light" -> 4;
            case "relight" -> 5;
            case "material" -> 6;
            case "flags" -> 7;
            case "translucent" -> 8;
            case "shadow" -> VIEW_SHADOW; // shadow visibility, tinted per cascade
            case "lightvolume" -> VIEW_LIGHT;
            default -> 0;
        };
    }

    /** Tier row applier / launch (VulkrowOptions): render thread. Leaving No-RT frees everything at once. */
    public static void tierChanged(RenderTier tier) {
        boolean on = tier == RenderTier.NO_RT;
        initialised = true;
        if (on == wanted) return;
        wanted = on;
        if (on) install();
        else uninstall();
        LOG.info("Vulkrow: No-RT tier {} (effects {}, G-buffer {}{})", on ? "on" : "off", effectsString(), GBUFFER ? (COMPACT ? "compact" : "wide") : "off",
                VIEW != 0 ? ", debug view " + VIEW : "");
    }

    static String effectsString() {
        if (EFFECTS == 0) return "none";
        return ((EFFECTS & E_SKY) != 0 ? "sky " : "") + ((EFFECTS & E_FOG) != 0 ? "fog " : "") + ((EFFECTS & E_GRADE) != 0 ? "grade" : "").trim();
    }

    private static void lazyInit() {
        if (initialised) return;
        initialised = true;
        RenderTier t = RenderTier.parse(dev.elemore.vulkrow.config.VulkrowOptions.config().renderTier);
        if (t == RenderTier.NO_RT) tierChanged(t);
    }

    private static void install() {
        if (hooks != null) return;
        EnumSet<RenderPath> raster = EnumSet.of(RenderPath.RASTER);
        hooks = new VulkrowFrame.Registration[]{
                VulkrowFrame.addHook(FrameStage.BEFORE_MAIN_PASS, 0, raster, c -> look().beforeMainPass(c)),
                VulkrowFrame.addHook(FrameStage.AFTER_SKY, 0, raster, c -> look().sky(c)),
                // after the LOD composite (priority 0) so the depth copy holds the LODs; entities: before FSR's opaque copy
                VulkrowFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 500, raster, c -> shadows().opaqueDone(c, frameGb)),
                VulkrowFrame.addHook(FrameStage.AFTER_ENTITIES, 0, raster, c -> shadows().entitiesDone(c)),
                // after the LOD composite (AFTER_OPAQUE_TERRAIN at priority 0) only matters for later rungs; mist covers it at WORLD_END
                VulkrowFrame.addHook(FrameStage.WORLD_END, 1000, raster, DeferredRuntime::worldEnd),
                VulkrowFrame.addHook(FrameStage.BEFORE_HUD, 1000, raster, c -> look().grade(c)),
        };
        if (dev.elemore.vulkrow.nav.NavRuntime.POST) { // the render graph's post segment (identity), opt-in
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 1);
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.BEFORE_HUD, 1100, raster, dev.elemore.vulkrow.nav.NavRuntime::post);
        }
        if (dev.elemore.vulkrow.nav.NavRuntime.LIGHT) { // the coloured light volume (packs, uploads, one flood step) before the world draws
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 1);
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.BEFORE_MAIN_PASS, 100, raster, c -> light().beforeMainPass(c));
            // the apply after the shadows' depth copy / apply (it reuses their copies when they ran this frame)
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 2);
            hooks[hooks.length - 2] = VulkrowFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 510, raster, c -> lightFrame().opaqueDone(c, frameGb));
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.AFTER_ENTITIES, 10, raster, c -> lightFrame().entitiesDone(c));
        }
        if (dev.elemore.vulkrow.nav.NavRuntime.WATER && COMPACT) { // wetness + copies after the entities (after the light apply), the water re-shade after the translucent layer, storm fog at the world end
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 3);
            hooks[hooks.length - 3] = VulkrowFrame.addHook(FrameStage.AFTER_ENTITIES, 20, raster, c -> waterFrame().entitiesDone(c, frameGb));
            hooks[hooks.length - 2] = VulkrowFrame.addHook(FrameStage.AFTER_TRANSLUCENT, 0, raster, c -> waterFrame().translucentDone(c, frameGb && transWritten));
            // storm fog + lightning flash after the weather, before DeferredRuntime's own WORLD_END (1000: frameGb resets there)
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.WORLD_END, 900, raster, c -> waterFrame().worldEnd(c, frameGb));
        }
        if (dev.elemore.vulkrow.nav.NavRuntime.POST && AtmosFrame.ENABLED) { // shafts, light fog, mountain fog, fog wall, Nether / End haze
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 1);
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.WORLD_END, 880, raster, c -> atmosFrame().worldEnd(c, frameGb));
        }
        if (dev.elemore.vulkrow.nav.NavRuntime.POST && BloomFrame.ENABLED) { // the bloom source (depth copies, then WORLD_END)
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 3);
            hooks[hooks.length - 3] = VulkrowFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 520, raster, c -> bloomFrame().opaqueDone(c, frameGb));
            hooks[hooks.length - 2] = VulkrowFrame.addHook(FrameStage.AFTER_ENTITIES, 30, raster, c -> bloomFrame().entitiesDone(c));
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.WORLD_END, 950, raster, c -> bloomFrame().worldEnd(c, frameGb));
        }
        if (dev.elemore.vulkrow.nav.NortWorld.HOOKED) { // the world passes of the main frame graph (part nort; one volatile read when legacy)
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 3);
            // before ShadowFrame (500): arms the frame (ShadowFrame fits NAVIDSON for the graph, LightFrame steps aside)
            hooks[hooks.length - 3] = VulkrowFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 499, raster, dev.elemore.vulkrow.nav.NortWorld::opaque);
            // the terrain relight after the entities and their legacy shadow / light draws (0, 10) and BEFORE WaterFrame's
            // wet pass (20): the wetness + puddles darken and reflect on the relit terrain instead of being overwritten
            hooks[hooks.length - 2] = VulkrowFrame.addHook(FrameStage.AFTER_ENTITIES, 15, raster, dev.elemore.vulkrow.nav.NortWorld::entities);
            // before WaterFrame (0): the water passes, so the legacy water re-shade can step aside
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.AFTER_TRANSLUCENT, -10, raster, dev.elemore.vulkrow.nav.NortWorld::translucent);
            if (AtmosFrame.ENABLED) { // before AtmosFrame (880): the atmosphere as graph passes, AtmosFrame steps aside when they recorded
                hooks = java.util.Arrays.copyOf(hooks, hooks.length + 2);
                // the settings BEFORE the LOD late composite (LodHost, WORLD_END 0): if it enters the slot first, the
                // atmosphere passes run right after its ext@ pass, over the LOD picture; else the 870 hook enters
                hooks[hooks.length - 2] = VulkrowFrame.addHook(FrameStage.WORLD_END, -10, raster, dev.elemore.vulkrow.nav.NortWorld::worldEndFill);
                hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.WORLD_END, 870, raster, dev.elemore.vulkrow.nav.NortWorld::worldEnd);
            }
        }
        if (dev.elemore.vulkrow.nav.NavRuntime.SKY) { // the sky segment, before every other AFTER_SKY hook (the look sky steps aside)
            hooks = java.util.Arrays.copyOf(hooks, hooks.length + 1);
            hooks[hooks.length - 1] = VulkrowFrame.addHook(FrameStage.AFTER_SKY, -100, raster, dev.elemore.vulkrow.nav.NavRuntime::sky);
        }
    }

    private static void uninstall() {
        if (hooks != null)
            for (VulkrowFrame.Registration r : hooks) r.close();
        hooks = null;
        release();
    }

    /** Frees the G-buffer images and the look objects (deferred frees). Never inside an open phase. */
    public static void release() {
        closePhases();
        PipelineManager.endGBufferFrame();
        frameGb = false;
        if (targets != null) targets.free();
        if (look != null) look.close();
        look = null;
        if (shadows != null) shadows.close();
        shadows = null;
        if (lightFrame != null) lightFrame.close();
        lightFrame = null;
        if (waterFrame != null) waterFrame.close();
        waterFrame = null;
        if (bloomFrame != null) bloomFrame.close();
        bloomFrame = null;
        if (atmosFrame != null) atmosFrame.close();
        atmosFrame = null;
        if (light != null) light.close();
        light = null;
        dev.elemore.vulkrow.nav.NavRuntime.release();
    }

    /**
     * world unload (GpuLifecycle.worldUnloaded, render thread, outside any phase), BEFORE api 4 frees every
     * owner's objects. The look and shadow passes own "vulkrow-deferred" / "vulkrow-shadows" objects that GpuCore.freeAll is about to
     * free; they are closed and dropped here so the next world builds fresh ones (look() / shadows() are lazy). Without this
     * the kept instances wrote into closed buffers after a rejoin and switched themselves off for the session.
     */
    public static void worldUnloaded() {
        try {
            if (look != null) look.close();
        } finally {
            look = null;
        }
        dev.elemore.vulkrow.gpu.depth.DepthSnapshots.worldUnloaded(); // before freeAll, also while a reader stays (temporal)
        try {
            if (shadows != null) shadows.close();
        } finally {
            shadows = null;
        }
        try {
            if (lightFrame != null) lightFrame.close();
        } finally {
            lightFrame = null;
        }
        try {
            if (waterFrame != null) waterFrame.close();
        } finally {
            waterFrame = null;
        }
        try {
            if (bloomFrame != null) bloomFrame.close();
        } finally {
            bloomFrame = null;
        }
        try {
            if (atmosFrame != null) atmosFrame.close();
        } finally {
            atmosFrame = null;
        }
        try {
            if (light != null) light.close();
        } finally {
            light = null;
        }
    }

    /**
     * game shutdown (Vulkan.cleanUp, device idle, BEFORE api 4 and the renderer go). Everything the No-RT tier made:
     * frame hooks, look and shadow passes (their raw render passes, framebuffers, pipelines), the render graph (now, not
     * deferred), and the G-buffer targets including the session-long render passes. Leaving the tier at runtime keeps the
     * passes (pipelines are cached per pass object); shutdown is the only place they are destroyed.
     */
    public static void shutdown() {
        if (hooks != null)
            for (VulkrowFrame.Registration r : hooks) r.close();
        hooks = null;
        wanted = false;
        try {
            dev.elemore.vulkrow.nav.NavRuntime.shutdown(); // immediate: the device is idle
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Vulkrow: No-RT render graph release at shutdown failed ({})", e.toString());
        }
        release();
        if (targets != null) targets.destroy();
        targets = null;
    }

    static ShadowFrame shadows() {
        if (shadows == null) shadows = new ShadowFrame();
        return shadows;
    }

    /** the coloured light volume (lazy; null-safe after a world unload) */
    static dev.elemore.vulkrow.nav.light.LightVoxels light() {
        if (light == null) light = new dev.elemore.vulkrow.nav.light.LightVoxels();
        return light;
    }

    static AtmosFrame atmosFrame() {
        if (atmosFrame == null) atmosFrame = new AtmosFrame();
        return atmosFrame;
    }

    static BloomFrame bloomFrame() {
        if (bloomFrame == null) bloomFrame = new BloomFrame();
        return bloomFrame;
    }

    static LightFrame lightFrame() {
        if (lightFrame == null) lightFrame = new LightFrame();
        return lightFrame;
    }

    /** the light apply's frame object if it exists (its own depth copies), else null */
    static LightFrame lightFrameIfAny() {
        return lightFrame;
    }

    static WaterFrame waterFrame() {
        if (waterFrame == null) waterFrame = new WaterFrame();
        return waterFrame;
    }

    /** this frame's light volume for the apply, or null */
    public static dev.elemore.vulkrow.nav.light.LightVoxels lightVoxels() {
        return light;
    }

    /** the look's elemental grade vector (8 floats used: weights, exposure, saturation, amount, strength) or null */
    public static float[] lookGrade() {
        LookPasses l = look;
        return l == null || (EFFECTS & E_GRADE) == 0 ? null : l.gradeVector();
    }

    static LookPasses look() {
        if (look == null) look = new LookPasses();
        return look;
    }

    /** -Dvulkrow.deferred effects / view, for the look passes */
    static int effects() {
        return EFFECTS;
    }

    // ---------------------------------------------------------------------------------------------------- frame hooks

    /** WorldRenderEvents.START (WorldStages), render thread: the G-buffer variants for this world frame, or not. */
    public static void worldStart() {
        lazyInit();
        frameGb = false;
        opaqueOpen = opaqueDone = transOpen = transWritten = false;
        if (!wanted) {
            if (PipelineManager.gbufferFrame()) PipelineManager.endGBufferFrame();
            return;
        }
        if (!GBUFFER || unsupported || failed) return;
        if (!(Renderer.getInstance().getMainPass() instanceof DefaultMainPass)) return;
        if (!formatsChecked()) return;
        if (targets == null) targets = new GBufferTargets(COMPACT);
        frameGb = PipelineManager.beginGBufferFrame(true, COMPACT);
    }

    private static boolean formatsChecked;

    private static boolean formatsChecked() {
        if (formatsChecked) return !unsupported;
        formatsChecked = true;
        String why = GBufferFormats.check(COMPACT);
        if (why != null) {
            unsupported = true;
            LOG.warn("Vulkrow: No-RT G-buffer off on this device ({}); the tier runs its look passes only", why);
        }
        return !unsupported;
    }

    /** WorldRenderer.renderSectionLayer, before the layer's pipeline bind (render thread). */
    public static void beforeLayer(TerrainRenderType type) {
        if (!frameGb || type == null) return;
        try {
            if (type == TerrainRenderType.TRANSLUCENT) {
                if (opaqueOpen) endOpaque();
                if (!transOpen && !net.minecraft.client.Minecraft.useShaderTransparency()) // Fabulous: translucents go to their own target
                    transOpen = mainPass().beginExtraPhase(targets.translucentPhase);
                if (transOpen) transWritten = true;
            } else if (!opaqueOpen && !opaqueDone && type.ordinal() <= TerrainRenderType.CUTOUT.ordinal()) {
                opaqueOpen = mainPass().beginExtraPhase(targets.opaquePhase);
            }
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /** WorldRenderer.renderSectionLayer, after the layer (render thread). */
    public static void afterLayer(TerrainRenderType type) {
        if (!frameGb || type == null) return;
        if (type == TerrainRenderType.TRANSLUCENT && transOpen) {
            transOpen = false;
            mainPass().endExtraPhase();
        }
    }

    /** WorldRenderEvents.BEFORE_ENTITIES (WorldStages): the opaque terrain is done; LODs and entities draw in the plain pass. */
    public static void afterOpaqueTerrain() {
        if (opaqueOpen) endOpaque();
    }

    private static void endOpaque() {
        opaqueOpen = false;
        opaqueDone = true;
        mainPass().endExtraPhase();
    }

    /** api 4 main join (VulkrowGpuDevice.beginMainRendering): close an open phase so the mod draws into the plain main pass. */
    public static void yieldToJoin() {
        if (!opaqueOpen && !transOpen) return;
        closePhases();
    }

    private static void closePhases() {
        if (opaqueOpen) {
            opaqueOpen = false;
            opaqueDone = true;
        }
        transOpen = false;
        if (Renderer.getInstance() != null && Renderer.getInstance().getMainPass() instanceof DefaultMainPass d && d.extraPhaseOpen())
            d.endExtraPhase();
    }

    private static void worldEnd(dev.elemore.vulkrow.api.FrameContext c) {
        closePhases();
        PipelineManager.endGBufferFrame();
        boolean gb = frameGb;
        frameGb = false;
        if (gb && VIEW != 0 && VIEW < VIEW_SHADOW) readForView();
        look().worldEnd(c, gb);
    }

    /**
     * Debug view only (production does not sample the G-buffer): both images to SHADER_READ_ONLY in one pass
     * break, so the api 4 draw that samples them inside the joined main pass finds them readable. The next phase begin transitions them back.
     */
    private static void readForView() {
        GBufferTargets t = targets;
        if (t == null || t.opaque(0) == null) return;
        net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(() -> {
            try (org.lwjgl.system.MemoryStack st = org.lwjgl.system.MemoryStack.stackPush()) {
                var cb = Renderer.getCommandBuffer();
                for (VulkanImage img : t.images())
                    if (img != null && img.getCurrentLayout() != org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        VulkanImage.transitionLayout(st, cb, img, img.getCurrentLayout(), org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, org.lwjgl.vulkan.VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT);
            }
        });
    }

    private static DefaultMainPass mainPass() {
        return (DefaultMainPass) Renderer.getInstance().getMainPass();
    }

    private static void fail(RuntimeException e) {
        failed = true;
        closePhases();
        PipelineManager.endGBufferFrame();
        frameGb = false;
        LOG.warn("Vulkrow: No-RT G-buffer off for this session ({}); the tier keeps its look passes", e.toString());
    }

    /** the api 4 external texture keys of the compact words w1 / w2 ({@code vulkrow:gbuffer} is w0 or the wide texel) */
    public static final String KEY_OPAQUE = "vulkrow:gbuffer", KEY_W1 = "vulkrow:gbuffer1", KEY_W2 = "vulkrow:gbuffer2", KEY_TRANSLUCENT = "vulkrow:gbuffer_translucent";

    /**
     * api 4 external textures {@code vulkrow:gbuffer} (wide texel / compact w0), {@code vulkrow:gbuffer1} / {@code vulkrow:gbuffer2}
     * (compact w1 / w2), {@code vulkrow:gbuffer_translucent}: null when not allocated (or a compact key on the wide layout).
     */
    public static VulkanImage gbufferImage(String key) {
        GBufferTargets t = targets;
        if (t == null) return null;
        return switch (key) {
            case KEY_OPAQUE -> t.opaque(0);
            case KEY_W1 -> t.compact ? t.opaque(1) : null;
            case KEY_W2 -> t.compact ? t.opaque(2) : null;
            case KEY_TRANSLUCENT -> t.translucent();
            default -> null;
        };
    }

    /** the opaque G-buffer images (1 wide, 3 compact words), empty when not allocated */
    public static VulkanImage[] gbufferOpaque() {
        GBufferTargets t = targets;
        if (t == null || t.opaque(0) == null) return new VulkanImage[0];
        VulkanImage[] o = new VulkanImage[t.opaqueWords()];
        for (int i = 0; i < o.length; i++) o[i] = t.opaque(i);
        return o;
    }

    public static boolean active() {
        return wanted;
    }

    // ------------------------------------------------------------------------------------------------ (nav.NortWorld)

    /** this world frame draws the G-buffer (the opaque phase writes the compact words) */
    public static boolean gbufferFrame() {
        return frameGb;
    }

    /** the legacy shadow pass of the current quality (its api 4 maps), whatever the frame; null without one */
    public static ShadowPass shadowPassAny() {
        ShadowFrame s = shadows;
        return s == null ? null : s.current();
    }

    /** the legacy shadow pass whose maps hold THIS frame's shadows (drawn, entity casters in, apply ran), else null */
    public static ShadowPass shadowPass(long frame) {
        ShadowFrame s = shadows;
        return s == null ? null : s.pass(frame);
    }

    /** the light direction the shadow maps were fitted along this frame (read only; meaningful with {@link #shadowPass}) */
    public static double[] shadowLight() {
        ShadowFrame s = shadows;
        return s == null ? null : s.light();
    }

    /** the graph path's atmosphere settings this frame (AtmosFrame.fillGraph); true = the look's mist is in them */
    /** the atmosphere stats line for a frame the main frame graph drew (AtmosFrame.graphStats) */
    public static void atmosGraphStats(dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings s) {
        atmosFrame().graphStats(s);
    }

    public static boolean atmosFill(dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings s, long frame, float pt, double cx, double cy, double cz,
                                    boolean shadowsOn, boolean volumeOn, int[] cs) {
        return atmosFrame().fillGraph(s, frame, pt, cx, cy, cz, shadowsOn, volumeOn, cs);
    }

    /** the graph's atmosphere drew the mountain fog this frame: the look's mist steps aside */
    public static void atmosMistDrawn(long frame) {
        look().atmosMistFrame = frame;
    }

    /** the water re-shade's water material bitset (null before the first G-buffer frame) */
    public static dev.elemore.vulkrow.api.GpuBuffer waterMaterials() {
        WaterFrame w = waterFrame;
        return w == null ? null : w.materials();
    }

    public static long gbufferBytes() {
        GBufferTargets t = targets;
        return t == null ? 0 : t.bytes();
    }
}
