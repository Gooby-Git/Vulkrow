package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.deferred.DeferredRuntime;
import dev.elemore.vulkrow.deferred.ShadowMath;
import dev.elemore.vulkrow.deferred.ShadowPass;
import dev.elemore.vulkrow.deferred.ShadowSettings;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.Rw;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.MainFrame;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.gpu.VkGpuDevice;
import dev.elemore.vulkrow.nav.light.LightChain;
import dev.elemore.vulkrow.nav.light.LightVoxels;
import dev.elemore.vulkrow.nav.shadow.ShadowChain;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;

/**
 * the game side of {@link NortChain}, the No-RT
 * world light as passes of the main frame graph. Part {@code nort} ({@link Rw#NORT}, default legacy): only an explicit
 * {@code -Dvulkrow.rw.nort=graph} (or {@code Rw.set("nort", true)}) turns it on.
 * <ul>
 *   <li>{@link #key} (frame start, through NavRuntime's contributor): the chain's declaration key while part nort is graph,
 *       the No-RT tier draws the compact G-buffer at the scene's size (no render scale), the light volume runs and the
 *       hooks ran within {@value #KEEP} frames; the same instance while nothing changed. Shadows: the legacy ShadowPass's
 *       cascades (count, format, size); water: the sky chain is declared, the water re-shade has its material set, the
 *       camera is not under water and Fabulous is off.</li>
 *   <li>{@link #bind}: the G-buffer words (VulkanMod images: their trackers are the imports' ImageStates), the legacy
 *       cascades (api 4: GENERAL), the volume / tags / water set buffers.</li>
 *   <li>{@link #opaque} (AFTER_OPAQUE_TERRAIN 499, before ShadowFrame): enters the slot (the depth snapshot) and ARMS the
 *       frame when the snapshot ran and this frame's G-buffer is the bound one: {@link #ranFrame} then makes LightFrame
 *       (both hooks) and WaterFrame's re-shade step aside, and ShadowFrame fit NAVIDSON as one undistorted cascade.</li>
 *   <li>{@link #translucent} (AFTER_TRANSLUCENT -10): enters the slot; the first armed body runs {@link #prep} (camera,
 *       light energies, the legacy cascades' matrices this frame, the light buffer of this frame's flood step).</li>
 * </ul>
 * Still legacy in a nort frame: the cascade rasters and the entity shadow apply (ShadowFrame / ShadowPass.apply), entity
 * lighting, wetness, the atmosphere (AtmosFrame), bloom source. Any failure: the key goes null for the session, one line.
 */
public final class NortWorld {
    private NortWorld() {}

    /** the hooks exist (the No-RT graph with the light volume and the compact G-buffer); part nort is read inside them */
    public static final boolean HOOKED = NavRuntime.POST && NavRuntime.LIGHT && DeferredRuntime.COMPACT;
    /** frames the key stays after the hooks last ran (as NavRuntime's chains) */
    static final int KEEP = 120;
    /** the sun / sky energies live in nav.light.Daylight (shared with the offline look bench) */

    /**
     * {@code -Dvulkrow.rw.nort.casters=graph} draws the shadow cascades in the main plan (NortChain.Key.casters:
     * shadow.cull + shadow.c0..cN at AFTER_OPAQUE_TERRAIN, cached cascades skipped through MainFrame.skip); default legacy =
     * deferred.ShadowFrame's api-4 cascades (the oracle). Still legacy in caster frames: coloured translucent shadows (tint maps)
     * and entity shadows (ShadowPass.apply steps aside: no entity receive until the graph has it).
     */
    public static final boolean CASTERS = "graph".equals(System.getProperty("vulkrow.rw.nort.casters", "legacy"));
    /**
     * {@code -Dvulkrow.rw.nort.entities=legacy} keeps the entities on deferred.LightFrame's entity draws and (with graph
     * casters) without entity shadows; default graph = entity casters in the graph cascades (with CASTERS) and the entity light
     * of the main plan (nort.entity: sun visibility with graph casters, the volume's hued block light, sky light).
     */
    public static final boolean ENTITIES = !"legacy".equals(System.getProperty("vulkrow.rw.nort.entities", "graph"));

    private static NortChain chain;
    private static long castersIndex = -1;
    private static boolean loggedCasters;
    private static GraphExecutor exec;
    private static boolean dead;
    private static long want = Long.MIN_VALUE / 2, armedIndex = -1, atmosIndex = -1;
    /** the WORLD_END atmosphere would change the picture (last armed frame's settings): the next key declares it */
    private static boolean atmosWant, mapsDrawn, atmosMaps;
    private static boolean loggedAt;

    // the frame's inputs, captured at the opaque hook (prep runs inside a pass body: no FrameContext there)
    private static final Matrix4f proj = new Matrix4f(), view = new Matrix4f(), pv = new Matrix4f(), lastPv = new Matrix4f();
    /** scratch for the reversed projection (no allocation per frame) */
    private static final float[] projA = new float[16];
    private static final double[] cam = new double[3], lastCam = new double[3], fwd = new double[3], light = new double[3];
    private static boolean hasLast;
    private static float partialTick;
    private static final int[] cs = new int[3];
    private static NortChain.Key bound;
    private static final Runnable PREP = NortWorld::prep;
    private static final java.util.function.Consumer<Runnable> BRACKET = r -> GpuCore.get().outsideBracket(r);

    /** true when {@code frameIndex} (FrameContext.frameIndex) is a nort frame: the legacy relight / water re-shade step aside */
    public static boolean ranFrame(long frameIndex) {
        return armedIndex == frameIndex && armedIndex >= 0;
    }

    /** a nort frame whose plan lights the entities (deferred.LightFrame's entity draws step aside) */
    public static boolean entityLightFrame(long frameIndex) {
        NortChain ch = chain;
        return ranFrame(frameIndex) && ch != null && ch.entityLight;
    }

    /** a graph caster frame whose cascades take the entity casters (deferred.ShadowFrame captures the batches) */
    public static boolean entityCasterFrame(long frameIndex) {
        NortChain ch = chain;
        return castersRan(frameIndex) && ch != null && ch.entityCasters;
    }

    /**
     * true when this nort frame's light.resolve also shaded the water (the key has water): only then does the
     * legacy water re-shade step aside (under water, Fabulous, render scale: it shades over the graph-lit floor)
     */
    public static boolean waterRan(long frameIndex) {
        NortChain.Key k = bound;
        NortChain ch = chain;
        return ranFrame(frameIndex) && k != null && k.water() && ch != null && ch.planHasWater(); // the plan has them
    }

    /**
     * true when {@code imageId} is the render-size world colour the bound (scaled) nort key works on: the graph sky
     * composes onto it (NavRuntime.graphSky)
     */
    static boolean skyOnWorld(long imageId) {
        NortChain.Key k = bound;
        NortChain c = chain;
        return !dead && Rw.NORT && k != null && k.scaled() && c != null && imageId != 0 && c.frame.worldColorImage == imageId;
    }

    /** true when the graph's atmosphere passes recorded in {@code frameIndex}: deferred.AtmosFrame steps aside */
    public static boolean atmosRan(long frameIndex) {
        return atmosIndex == frameIndex && atmosIndex >= 0;
    }

    /**
     * true when this frame's main plan reads the legacy cascades in atmos.march (they leave GENERAL from the WORLD_END slot to
     * the frame end): AtmosFrame's api 4 fallback must not sample them this frame
     */
    public static boolean atmosMapsPlanned() {
        return atmosMaps;
    }

    /** NavRuntime made new pipelines for the main frame graph (a new MainFrame or a tier re-entry): a chain on them */
    static void pipelines(dev.elemore.vulkrow.frame.vk.NavDevice dev, NavPipelines p, int framesInFlight) {
        release();
        if (dead || !HOOKED) return;
        try {
            chain = new NortChain(dev, Math.max(1, framesInFlight), p);
            chain.prep = PREP;
            if (CASTERS) chain.casters = GameCasters.INSTANCE;
            chain.entityCasters = CASTERS && ENTITIES;
            chain.entityLight = ENTITIES;
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    /** NavRuntime.release / pipelines gone: the chain after frames in flight */
    static void release() {
        if (chain != null) chain.close();
        chain = null;
        exec = null;
        bound = null;
        GameCasters.INSTANCE.release();
        armedIndex = atmosIndex = castersIndex = -1;
        atmosMaps = false;
        hasLast = false;
        want = Long.MIN_VALUE / 2;
    }

    private static void fail(Throwable e) {
        dead = true;
        armedIndex = -1;
        if (chain != null) chain.armed = false;
        NavRuntime.LOG.warn("Vulkrow: No-RT world passes leave the main frame graph for this session ({}); the legacy deferred frames draw", e.toString());
    }

    // ------------------------------------------------------------------------------------------------ frame start

    /** the declaration key this frame (NavRuntime.graphLayout), {@code old} when unchanged; null = no nort passes */
    static NortChain.Key key(NortChain.Key old, long frameNo, boolean skyDeclared) {
        if (dead || chain == null || !Rw.NORT || frameNo - want > KEEP) return null;
        try {
            var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
            LightChain.Settings ls = chain.light;
            ls.apply(cfg); // gi / ssr / shadow flags (no allocation)
            VulkanImage w0 = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_OPAQUE), w1 = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_W1),
                    w2 = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_W2), tr = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_TRANSLUCENT);
            if (!DeferredRuntime.active() || w0 == null || w1 == null || w2 == null || tr == null) return null;
            var att = net.vulkanmod.vulkan.Renderer.getInstance().getMainPass().getColorAttachment();
            VulkanImage scene = att == null ? null : att.getVulkanImage();
            if (scene == null) return null;
            // render scale: the G-buffer is render-sized and the world phase draws into SceneTarget's world set; the
            // passes then run on that set (NortChain.WORLD_COLOR / WORLD_DEPTH, RenderGraph.extent at the render size)
            int ww = 0, wh = 0;
            if (scene.width != w0.width || scene.height != w0.height) {
                VulkanImage wc = worldColor(), wd = worldDepth();
                if (!dev.elemore.vulkrow.temporal.TemporalFrame.ACTIVE || wc == null || wd == null || wc.width != w0.width || wc.height != w0.height
                        || wd.width != w0.width || wd.height != w0.height) return null; // a size the G-buffer does not match: legacy
                ww = wc.width;
                wh = wc.height;
            }
            LightVoxels lv = DeferredRuntime.lightVoxels();
            if (lv == null || lv.volume() == null) return null;
            var mc = net.minecraft.client.Minecraft.getInstance();
            // the graph cascades take their shape from ShadowChain.Settings (the same apply the cull prep runs)
            boolean cast = CASTERS && ls.shadow && mc.level != null && dev.elemore.vulkrow.deferred.ShadowFrame.shadowDimension(mc.level);
            ShadowChain.Settings ss = chain.shadow;
            if (cast) {
                ss.apply(cfg, dev.elemore.vulkrow.lod.LodFeature.active(), net.vulkanmod.render.chunk.WorldRenderer.getInstance().getRenderDistance() * 16);
                cast = ss.enabled;
            }
            ShadowPass sp = ls.shadow && !cast ? DeferredRuntime.shadowPassAny() : null;
            int cascades = cast ? ss.cascades : sp == null ? 0 : sp.cascadeCount(), mapFormat = cast ? ShadowChain.DEPTH_FORMAT : sp == null ? 0 : sp.format.vkFormat,
                    mapSize = cast ? ss.size : sp == null ? 0 : sp.size;
            Object hooks = null;
            if (cast) { // keep the old list while the hooks' layout is unchanged (no allocation); a change rebuilds the plan
                Object oh = old == null ? null : old.hooks();
                @SuppressWarnings("unchecked") java.util.List<Object> ol = oh instanceof java.util.List<?> l ? (java.util.List<Object>) l : null;
                hooks = ol != null && dev.elemore.vulkrow.frame.ShadowCasters.sameLayout(ol) ? ol : dev.elemore.vulkrow.frame.ShadowCasters.layout();
            }
            // camera under water: no water composite (the shader has no under-water path yet); the eye's fluid set is a field
            // read (Camera.getFluidInCamera builds a near plane and a list per call)
            boolean under = mc.player != null && mc.player.isEyeInFluid(net.minecraft.tags.FluidTags.WATER);
            // render scale: the sky chain composes onto the world set (NortChain.skyTarget), its octa map is this frame's
            boolean water = NavRuntime.WATER && skyDeclared && DeferredRuntime.waterMaterials() != null && !under
                    && !net.minecraft.client.Minecraft.useShaderTransparency();
            boolean gi = ls.gi, ssr = water && ls.ssr;
            // the atmosphere (lane/NORT-atmos): while it changes the picture, never with the camera in a fluid (AtmosFrame's rule)
            boolean atmos = atmosWant && ch().atmos.enabled && NavRuntime.POST && mc.player != null
                    && !mc.player.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) && !mc.player.isEyeInFluid(net.minecraft.tags.FluidTags.LAVA);
            int tints = cast ? ss.tintCascades : 0; // coloured translucent shadows (preset: LOW 0 .. ULTRA 3)
            if (old != null && old.same(cascades, mapFormat, mapSize, gi, water, ssr, atmos, ww, wh, cast, hooks, tints)) return old;
            return new NortChain.Key(cascades, mapFormat, mapSize, gi, water, ssr, atmos, ww, wh, cast, hooks).withTints(tints);
        } catch (RuntimeException | LinkageError e) {
            fail(e);
            return null;
        }
    }

    private static net.vulkanmod.vulkan.framebuffer.SceneTarget sceneTarget() {
        return net.vulkanmod.vulkan.Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass d ? d.getSceneTarget() : null;
    }

    private static VulkanImage worldColor() {
        var t = sceneTarget();
        return t == null ? null : t.getWorldColor();
    }

    private static VulkanImage worldDepth() {
        var t = sceneTarget();
        return t == null ? null : t.getWorldDepth();
    }

    private static NortChain ch() {
        return chain;
    }

    /** NavRuntime.graphDeclare at AFTER_OPAQUE_TERRAIN / AFTER_TRANSLUCENT / WORLD_END */
    static void declare(RenderGraph g, MainGraph.Slot s, Resource color, Resource depth, NortChain.Key k) {
        if (chain != null && k != null) chain.declare(g, s, color, depth, k);
    }

    /** NavRuntime.graphBind: this frame's handles (no allocation) */
    static void bind(GraphExecutor ex, CompiledGraph plan, NortChain.Key k) {
        NortChain c = chain;
        if (c == null || k == null) return;
        exec = ex;
        bound = k;
        NortChain.Frame f = c.frame;
        image(f, 0, DeferredRuntime.gbufferImage(DeferredRuntime.KEY_OPAQUE));
        image(f, 1, DeferredRuntime.gbufferImage(DeferredRuntime.KEY_W1));
        image(f, 2, DeferredRuntime.gbufferImage(DeferredRuntime.KEY_W2));
        image(f, 3, DeferredRuntime.gbufferImage(DeferredRuntime.KEY_TRANSLUCENT));
        VulkanImage wc = k.scaled() ? worldColor() : null, wd = k.scaled() ? worldDepth() : null;
        f.worldColorImage = wc == null ? 0 : wc.getId();
        f.worldColorView = wc == null ? 0 : wc.getImageView();
        f.worldColorState = wc == null ? null : wc.state();
        f.worldDepthImage = wd == null ? 0 : wd.getId();
        f.worldDepthView = wd == null ? 0 : wd.getImageView();
        f.worldDepthState = wd == null ? null : wd.state();
        GpuCore core = GpuCore.get();
        ShadowPass sp = k.cascades() > 0 && !k.casters() ? DeferredRuntime.shadowPassAny() : null;
        for (int i = 0; i < k.cascades() && !k.casters(); i++) {
            boolean ok = sp != null && i < sp.cascadeCount();
            VkGpuDevice.VkImg m = ok ? (VkGpuDevice.VkImg) core.nativeImage(sp.cascades[i]) : null;
            f.mapImage[i] = m == null ? 0 : m.image;
            f.mapView[i] = m == null ? 0 : m.sampleView;
        }
        buffers(f, core);
        c.bind(ex, plan);
        armedIndex = atmosIndex = -1;
        atmosMaps = k.atmos() && k.cascades() > 0 && c.planHasPasses();
    }

    private static void image(NortChain.Frame f, int i, VulkanImage img) {
        f.gbImage[i] = img == null ? 0 : img.getId();
        f.gbView[i] = img == null ? 0 : img.getImageView();
        f.gbState[i] = img == null ? null : img.state();
        if (i == 0 && img != null) {
            f.gbWidth = img.width;
            f.gbHeight = img.height;
        }
    }

    private static void buffers(NortChain.Frame f, GpuCore core) {
        LightVoxels lv = DeferredRuntime.lightVoxels();
        var vol = lv == null ? null : lv.volume();
        f.volume = vol == null ? 0 : core.vkBuffer(vol.current());
        f.tags = vol == null ? 0 : core.vkBuffer(vol.tags);
        var ws = DeferredRuntime.waterMaterials();
        f.waterSet = ws == null ? 0 : core.vkBuffer(ws);
    }

    // ------------------------------------------------------------------------------------------------ hooks

    /** AFTER_OPAQUE_TERRAIN, priority 499 (before ShadowFrame): the depth snapshot, then the frame is armed or not */
    public static void opaque(FrameContext c) {
        if (!Rw.NORT || dead) return;
        NortChain ch = chain;
        if (ch == null) return;
        want = NavRuntime.frameNo(); // a world frame of the No-RT tier: keep the passes declared
        armedIndex = -1;
        try {
            NortChain.Key k = bound;
            MainFrame mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
            if (k == null || mf == null || !ch.planHasPasses() || !NavRuntime.planHasNort(mf)) return;
            if (!DeferredRuntime.gbufferFrame() || !sameGbuffer(ch.frame)) return; // the G-buffer of this frame is the bound one
            if (k.water() && !NavRuntime.skyDrawn(c.frameIndex())) return; // the octa map the water reads is this frame's
            boolean entered = dev.elemore.vulkrow.render.MainSlots.enterPasses(MainGraph.Slot.AFTER_OPAQUE_TERRAIN, BRACKET)
                    || mf.open() && mf.slotPassed(MainGraph.Slot.AFTER_OPAQUE_TERRAIN); // entered earlier this frame (LodHost)
            if (GpuCore.get().device instanceof VkGpuDevice vk) vk.rawPipelineBound();
            if (!entered) return;
            if (k.casters() && !ch.castersRan()) { // the graph cascades were not drawn this frame: legacy (ShadowFrame) frame
                Throwable e = ch.casterError;
                if (e != null && !loggedCasters) {
                    loggedCasters = true;
                    NavRuntime.LOG.warn("Vulkrow: No-RT graph shadow cascades off for this session ({}); legacy cascades", e.toString());
                }
                return;
            }
            proj.set(dev.elemore.vulkrow.temporal.TemporalFrame.gpuProjection(c.projectionMatrix())); // the main pass's (FSR jitter included)
            // the world depth's convention (-Dvulkrow.rw.depth=reversed): the depth the passes read was written
            // with the GPU's reversed infinite projection, so invViewProj / viewProj use that one (d = near / w); sky = 0
            boolean rev = dev.elemore.vulkrow.gpu.depth.DepthPhase.worldReversed;
            if (rev) proj.set(dev.elemore.vulkrow.gpu.depth.DepthMath.reversedInfinite(proj.get(projA), projA));
            ch.shadow.skyDepth = ch.atmos.skyDepth = ch.light.skyDepth = rev ? 0f : 1f;
            view.set(c.viewMatrix());
            var cp = c.cameraPos();
            cam[0] = cp.x();
            cam[1] = cp.y();
            cam[2] = cp.z();
            double fx = -view.m02(), fy = -view.m12(), fz = -view.m22(), fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
            fwd[0] = fx / fl;
            fwd[1] = fy / fl;
            fwd[2] = fz / fl;
            partialTick = c.partialTick();
            ch.armed = true;
            armedIndex = c.frameIndex();
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    private static boolean sameGbuffer(NortChain.Frame f) {
        VulkanImage w0 = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_OPAQUE), tr = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_TRANSLUCENT);
        return w0 != null && tr != null && w0.getId() == f.gbImage[0] && tr.getId() == f.gbImage[3];
    }

    /**
     * AFTER_ENTITIES, priority 15 (after ShadowFrame 0 and LightFrame's entity draws 10, before WaterFrame's wet
     * pass 20, which then darkens / reflects on the relit terrain): the terrain relight, encode and composite of an armed frame
     * (entities keep their colour; glass and water draw over the relit terrain), plus the water floor snapshot (taken before the
     * wet pass: the floor under water is not rained on)
     */
    public static void entities(FrameContext c) {
        enter(c, MainGraph.Slot.AFTER_ENTITIES);
    }

    /** AFTER_TRANSLUCENT, priority -10 (before WaterFrame): the water passes of an armed frame whose key has water */
    public static void translucent(FrameContext c) {
        NortChain.Key k = bound;
        NortChain ch = chain;
        if (k != null && k.water() && ch != null && ch.planHasWater()) enter(c, MainGraph.Slot.AFTER_TRANSLUCENT);
    }

    private static void enter(FrameContext c, MainGraph.Slot slot) {
        if (!ranFrame(c.frameIndex())) return;
        try {
            MainFrame mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
            boolean ok = dev.elemore.vulkrow.render.MainSlots.enterPasses(slot, BRACKET) || mf != null && mf.slotPassed(slot);
            if (GpuCore.get().device instanceof VkGpuDevice vk) vk.rawPipelineBound();
            if (!ok) { // the passes never ran: the legacy water re-shade at least (the terrain relight is lost for this frame)
                armedIndex = -1;
                NortChain ch = chain; // later slots' bodies (AT water over the AE snapshot, WORLD_END) must not record either
                if (ch != null) ch.armed = false;
                if (!loggedAt) {
                    loggedAt = true;
                    NavRuntime.LOG.warn("Vulkrow: No-RT world passes: {} could not be entered in an armed frame (logged once)", slot);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    /**
     * WORLD_END, priority 870 (before AtmosFrame 880), armed frames only: this frame's atmosphere settings (AtmosFrame.fillGraph:
     * the same rules, no allocation); while they change the picture and the plan has the passes, enters the slot. When the
     * passes recorded, AtmosFrame steps aside ({@link #atmosRan}); a slot entered earlier by another hook (the LOD late
     * composite at WORLD_END 0) ran them gated: AtmosFrame draws as before.
     */
    public static void worldEndFill(FrameContext c) {
        long fi = c.frameIndex();
        fillMist = false;
        if (!ranFrame(fi) || dead) return;
        NortChain ch = chain;
        if (ch == null) return;
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.player == null || mc.player.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) || mc.player.isEyeInFluid(net.minecraft.tags.FluidTags.LAVA)) {
                atmosWant = false;
                return;
            }
            var s = ch.atmos;
            s.apply(dev.elemore.vulkrow.config.VulkrowOptions.config());
            NortChain.Key key = bound;
            LightVoxels lv = DeferredRuntime.lightVoxels();
            boolean volumeOn = lv != null && lv.volume() != null;
            boolean mist = DeferredRuntime.atmosFill(s, fi, partialTick, cam[0], cam[1], cam[2], key != null && key.cascades() > 0 && mapsDrawn, volumeOn, cs);
            s.invViewProj.set(ch.light.invViewProj);
            for (int i = 0; i < 3; i++) s.viewFwd[i] = (float) fwd[i];
            boolean active = s.active();
            atmosWant = active;
            if (!active || key == null || !key.atmos()) return; // not declared this frame: AtmosFrame (idle when inactive)
            MainFrame mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
            if (mf == null || mf.slotPassed(MainGraph.Slot.WORLD_END)) return;
            ch.atmosOn = true; // whoever enters WORLD_END first now (the LOD late composite at 0, else worldEnd) records them
            fillMist = mist;
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    private static boolean fillMist;

    /**
     * WORLD_END, priority 870 (before AtmosFrame 880): enters the slot when no earlier hook did; when this frame's atmosphere
     * passes recorded (here, or after the ext@ pass that hosted the LOD late composite:), AtmosFrame steps aside.
     */
    public static void worldEnd(FrameContext c) {
        long fi = c.frameIndex();
        NortChain ch = chain;
        if (!ranFrame(fi) || dead || ch == null) return;
        try {
            if (ch.atmosOn) {
                MainFrame mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
                if (mf != null && !mf.slotPassed(MainGraph.Slot.WORLD_END)) {
                    dev.elemore.vulkrow.render.MainSlots.enterPasses(MainGraph.Slot.WORLD_END, BRACKET);
                    if (GpuCore.get().device instanceof VkGpuDevice vk) vk.rawPipelineBound();
                }
            }
            ch.atmosOn = false;
            if (ch.atmosRecorded()) {
                atmosIndex = fi;
                if (fillMist) DeferredRuntime.atmosMistDrawn(fi); // the look's mist steps aside: the graph drew the mountain fog
                DeferredRuntime.atmosGraphStats(ch.atmos); // AtmosFrame's stats line (it steps aside this frame)
            }
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    // ------------------------------------------------------------------------------------------------ prep (inside the first armed body)

    /** the frame's light and shadow settings, in place (no allocation) */
    private static void prep() {
        NortChain ch = chain;
        try {
            long frame = armedIndex;
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (ch == null || level == null) {
                if (ch != null) ch.armed = false;
                return;
            }
            float pt = partialTick;
            mapsDrawn = false;
            LightChain.Settings ls = ch.light;
            pv.set(proj).mul(view);
            ls.viewProj.set(pv);
            pv.invert(ls.invViewProj);
            if (hasLast) // last frame's clip of today's camera-relative positions: M_prev x T(cam_now - cam_prev)
                lastPv.translate((float) (cam[0] - lastCam[0]), (float) (cam[1] - lastCam[1]), (float) (cam[2] - lastCam[2]), ls.prevViewProj);
            else ls.prevViewProj.set(pv);
            lastPv.set(pv);
            System.arraycopy(cam, 0, lastCam, 0, 3);
            hasLast = true;
            for (int i = 0; i < 3; i++) {
                double b = Math.floor(cam[i]);
                ls.camBlock[i] = (int) b;
                ls.camFrac[i] = (float) (cam[i] - b);
            }
            LightVoxels lv = DeferredRuntime.lightVoxels();
            if (lv != null) lv.cameraSection(cs);
            System.arraycopy(cs, 0, ls.cs, 0, 3);
            // the light: the one the legacy maps were fitted along this frame, else the tilted sun / moon of the sky
            ShadowPass sp = DeferredRuntime.shadowPass(frame);
            double[] sl = DeferredRuntime.shadowLight();
            boolean sun = ShadowMath.lightDirTilted(level.getTimeOfDay(pt), 0, ShadowSettings.NAV_SUN_PATH_ROTATION, light);
            if (sp != null && sl != null) System.arraycopy(sl, 0, light, 0, 3); // the direction the maps were drawn along (stepped)
            float k = level.dimensionType().hasSkyLight() ? ShadowMath.strength(light[1], sun ? ShadowSettings.SUN_SHARE : ShadowSettings.MOON_SHARE,
                    level.getRainLevel(pt), level.getThunderLevel(pt)) : 0f;
            float sunScale = k / ShadowSettings.SUN_SHARE, skyScale = level.dimensionType().hasSkyLight() ? level.getSkyDarken(pt) : 0f;
            for (int i = 0; i < 3; i++) ls.sunDir[i] = (float) light[i];
            dev.elemore.vulkrow.nav.light.Daylight.energies((float) light[1], sunScale, skyScale, sun, ls.sunE, ls.skyE); // shared with the look bench
            ls.seconds = (level.getGameTime() + pt) / 20.0;
            ls.frame = (int) dev.elemore.vulkrow.frame.Rw.heldFrame(ls.frame + 1L); // GI checkerboard + seed stand still under the hold
            // the shadow resolve over the legacy maps: their matrices of THIS frame (no camera-move correction needed)
            ShadowChain.Settings ss = ch.shadow;
            NortChain.Key key = bound;
            if (key != null && key.cascades() > 0 && key.casters()) { // planned by shadow.cull this frame (fits, samples, light)
                ss.viewProj.set(pv);
                ss.invViewProj.set(ls.invViewProj);
                for (int i = 0; i < 3; i++) {
                    ss.viewFwd[i] = (float) fwd[i];
                    ls.sunDir[i] = ss.sunDir[i] = (float) GameCasters.INSTANCE.light[i];
                }
                ss.sunUp = GameCasters.INSTANCE.strength > 1e-3f;
                mapsDrawn = true;
            } else if (key != null && key.cascades() > 0) {
                var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
                ss.apply(cfg, dev.elemore.vulkrow.lod.LodFeature.active(), net.vulkanmod.render.chunk.WorldRenderer.getInstance().getRenderDistance() * 16);
                ss.cascades = key.cascades(); // declared with the legacy pass's shape
                ss.size = key.mapSize();
                ss.viewProj.set(pv);
                ss.invViewProj.set(ls.invViewProj);
                for (int i = 0; i < 3; i++) {
                    ss.viewFwd[i] = (float) fwd[i];
                    ss.sunDir[i] = (float) light[i];
                }
                boolean drawn = sp != null && sp.cascadeCount() == key.cascades() && sp.size == key.mapSize() && sameMaps(ch.frame, sp, key.cascades());
                ss.sunUp = drawn && k > 1e-3f;
                mapsDrawn = drawn;
                if (drawn)
                    for (int c = 0; c < key.cascades(); c++) {
                        System.arraycopy(sp.viewProj[c], 0, ss.sample[c], 0, 16);
                        ss.texel[c] = (float) sp.fit[c].texelWorld;
                        ss.range[c] = (float) sp.fit[c].depthRange;
                        ss.split[c] = sp.splits[c];
                    }
            }
            GpuCore core = GpuCore.get();
            buffers(ch.frame, core); // the light buffer this frame's flood step wrote
            if (exec != null) ch.bindBuffers(exec);
        } catch (RuntimeException | LinkageError e) {
            if (ch != null) ch.armed = false;
            fail(e);
        }
    }

    /** true when this frame's shadow cascades are the graph's (deferred.ShadowFrame draws none, applies none) */
    public static boolean castersRan(long frameIndex) {
        return castersIndex == frameIndex && castersIndex >= 0;
    }

    /**
     * the game's casters of the graph cascades. prep (inside shadow.cull, the first AFTER_OPAQUE_TERRAIN hook that
     * enters the slot: LodHost at 0 or NortWorld.opaque at 499): ShadowFrame's rules (shadow dimension, enough light, stepped
     * tilted sun) and ShadowChain.Settings.plan with the caster generation (section uploads); cull: WorldRenderer.cullShadow;
     * draw: WorldRenderer.drawShadowCascade through a D32 ShadowRaster (the world-arena caster pipelines).
     */
    static final class GameCasters implements NortChain.CasterSource {
        static final GameCasters INSTANCE = new GameCasters();
        final double[] light = new double[3], cam = new double[3], fwd = new double[3];
        final float[][] mats = new float[4][];
        float strength;
        private dev.elemore.vulkrow.deferred.ShadowRaster raster;
        private org.lwjgl.vulkan.VkCommandBuffer cb;
        private boolean cutoutOk;
        private long atlasView;
        private int lightMask;
        private final net.vulkanmod.render.chunk.WorldRenderer.ShadowWorldSink sink = new net.vulkanmod.render.chunk.WorldRenderer.ShadowWorldSink() {
            @Override
            public void cascade(int c) {
            }

            @Override
            public boolean layer(int c, net.vulkanmod.render.vertex.TerrainRenderType t, float ox, float oy, float oz) {
                boolean cut = t.alphaCutout > 0f && cutoutOk;
                if (!raster.bindTerrainWorld(cb, cut, atlasView, org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) {
                    cut = false;
                    raster.bindTerrainWorld(cb, false, 0L, 0);
                }
                raster.push(cb, mats[c], ox, oy, oz, cut ? t.alphaCutout : 0f);
                return true;
            }

            @Override
            public int translucentCascades() { // cullShadow collects the translucent casters for the tint maps
                NortChain.Key k = bound;
                return k == null ? 0 : k.tints();
            }

            @Override
            public boolean translucentLayer(int c, float ox, float oy, float oz) {
                if (!cutoutOk || !raster.bindTranslucent(cb, true, atlasView, org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) return false;
                raster.waterMark = 1f; // the graph's tint maps flag water (shadow_translucent.frag)
                raster.push(cb, mats[c], ox, oy, oz, 0f);
                raster.waterMark = 0f;
                return true;
            }
        };

        void release() {
            dev.elemore.vulkrow.deferred.ShadowRaster r = raster;
            raster = null;
            if (r != null && GpuCore.get().device instanceof VkGpuDevice vk) vk.rawDeferFree(r::close);
        }

        @Override
        public boolean prep(ShadowChain.Settings s) {
            NortChain.Key k = bound;
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (dead || !Rw.NORT || k == null || !k.casters() || level == null || !DeferredRuntime.gbufferFrame()
                    || !dev.elemore.vulkrow.deferred.ShadowFrame.shadowDimension(level)) return false;
            FrameContext c = dev.elemore.vulkrow.apiimpl.FrameHooks.context();
            if (c == null || !c.inWorld()) return false;
            var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
            var wr = net.vulkanmod.render.chunk.WorldRenderer.getInstance();
            s.apply(cfg, dev.elemore.vulkrow.lod.LodFeature.active(), wr.getRenderDistance() * 16);
            if (!s.enabled || s.cascades != k.cascades() || s.size != k.mapSize()) return false; // the key follows next frame
            float pt = c.partialTick();
            boolean sun = ShadowMath.lightDirTilted(level.getTimeOfDay(pt), s.navidson ? 0 : ShadowMath.SUN_STEP_DEG,
                    ShadowSettings.NAV_SUN_PATH_ROTATION, light);
            strength = ShadowMath.strength(light[1], sun ? ShadowSettings.SUN_SHARE : ShadowSettings.MOON_SHARE, level.getRainLevel(pt), level.getThunderLevel(pt));
            if (strength <= 1e-3f) return false; // nothing to darken: ShadowFrame's rule
            var cp = c.cameraPos();
            cam[0] = cp.x();
            cam[1] = cp.y();
            cam[2] = cp.z();
            org.joml.Matrix4fc v = c.viewMatrix(), p = c.projectionMatrix();
            invView.set(v).invert(); // the entity casters' model-view carries this rotation
            double fx = -v.m02(), fy = -v.m12(), fz = -v.m22(), fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
            fwd[0] = fx / fl;
            fwd[1] = fy / fl;
            fwd[2] = fz / fl;
            if (raster == null) {
                GpuCore core = GpuCore.get();
                if (!(core.device instanceof VkGpuDevice d)) return false;
                raster = new dev.elemore.vulkrow.deferred.ShadowRaster(d.rawDevice(), ShadowChain.DEPTH_FORMAT, Math.max(1, core.framesInFlight()));
            }
            // the LOD casters' epoch reaches the farthest cascade only (the hook declares there)
            s.plan(cam, fwd, 1.0 / Math.abs(p.m00()), 1.0 / Math.abs(p.m11()), light, net.vulkanmod.render.chunk.WorldRenderer.sectionGen,
                    dev.elemore.vulkrow.lod.render.LodHost.shadowEpoch());
            for (int i = 0; i < s.cascades; i++) mats[i] = s.renderedMatrix(i);
            raster.beginFrame(GpuCore.get().frameSlot());
            var atlas = dev.elemore.vulkrow.deferred.ShadowFrame.blockAtlas();
            cutoutOk = atlas != null && atlas.getCurrentLayout() == org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            atlasView = atlas == null ? 0L : atlas.getImageView();
            lightMask = ShadowMath.lightFacingMask(light);
            castersIndex = c.frameIndex();
            return true;
        }

        @Override
        public void cull(GraphExecutor.PassContext c, ShadowChain.Settings s) {
            net.vulkanmod.render.chunk.WorldRenderer.getInstance().cullShadow(c.cb, mats, s.cascades, cam[0], cam[1], cam[2], lightMask, sink);
        }

        @Override
        public void draw(GraphExecutor.PassContext c, int cascade, float[] viewProj) {
            cb = c.cb;
            net.vulkanmod.render.chunk.WorldRenderer.getInstance().drawShadowCascade(c.cb, cascade, sink);
        }

        @Override
        public void drawTranslucent(GraphExecutor.PassContext c, int cascade, float[] viewProj) {
            cb = c.cb;
            net.vulkanmod.render.chunk.WorldRenderer.getInstance().drawShadowTranslucent(c.cb, cascade, sink);
        }

        /** this frame's inverse view (the captured batches' model-view carries the camera rotation) */
        private final Matrix4f invView = new Matrix4f(), vpInv = new Matrix4f();

        @Override
        public long entitySignature() {
            return dev.elemore.vulkrow.deferred.ShadowCasters.signature(invView);
        }

        @Override
        public void drawEntities(GraphExecutor.PassContext c, int cascade, float[] viewProj) {
            vpInv.set(viewProj).mul(invView);
            dev.elemore.vulkrow.deferred.ShadowCasters.drawInto(raster, c.cb, vpInv);
        }
    }

    private static boolean sameMaps(NortChain.Frame f, ShadowPass sp, int n) {
        GpuCore core = GpuCore.get();
        for (int i = 0; i < n; i++) {
            VkGpuDevice.VkImg m = (VkGpuDevice.VkImg) core.nativeImage(sp.cascades[i]);
            if (m.image != f.mapImage[i]) return false;
        }
        return true;
    }
}
