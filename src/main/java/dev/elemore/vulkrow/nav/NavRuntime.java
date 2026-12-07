package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.gpu.VkGpuDevice;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.GraphVerifier;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.nav.post.PostChain;
import dev.elemore.vulkrow.nav.sky.SkyChain;
import dev.elemore.vulkrow.nav.sky.SkyModel;
import net.minecraft.resources.ResourceLocation;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.lwjgl.vulkan.VK13.*;

/**
 * the No-RT tier's render graph in the game frame. This is the compute post chain segment at BEFORE_HUD
 * (after the upscaler and the look's grade), behind {@code -Dvulkrow.nav.post=on}: the chain's settings are identity until
 * brings Navidson's tone map / bloom / sharpen, so the switch proves the framework in game (picture unchanged, per-pass
 * GPU times, validation) without changing the look. Later rungs add segments (sky, light, water, atmosphere) the same way.
 * <ul>
 *   <li>Device paths: DeviceProfile.game() (sync2, dynamic rendering and bindless are the Vulkan 1.4 baseline;
 *       GPL where offered).</li>
 *   <li>The scene colour is imported in the layout the VulkanImage tracker says and left in it (the tracker stays true).</li>
 *   <li>Pipelines: all permutations prewarmed once into the one pipeline cache (config/vulkrow/cache), so no option change
 *       compiles on the render thread.</li>
 *   <li>{@code -Dvulkrow.nav.timing=true}: one "[vulkrow-nav-pass]" line per pass every 5 s (per-pass compare);
 *       {@code -Dvulkrow.nav.graph.verify=true}: GraphVerifier on every compile (logs any finding).</li>
 * </ul>
 * Any failure turns the segment off for the session with one log line (the frame continues without it).
 */
public final class NavRuntime {
    private NavRuntime() {}

    static final Logger LOG = LoggerFactory.getLogger("Vulkrow");
    public static final boolean POST = "on".equals(System.getProperty("vulkrow.nav.post")) || Boolean.getBoolean("vulkrow.nav.post");
    static final boolean TIMING = Boolean.getBoolean("vulkrow.nav.timing");
    static final boolean VERIFY = Boolean.getBoolean("vulkrow.nav.graph.verify");
    /** the sky segment (AFTER_SKY) runs with the graph unless {@code -Dvulkrow.nav.sky=off} */
    public static final boolean SKY = POST && !"off".equals(System.getProperty("vulkrow.nav.sky"));
    /** the coloured light volume (and later its apply) runs with the graph unless {@code -Dvulkrow.nav.light=off} */
    public static final boolean LIGHT = POST && !"off".equals(System.getProperty("vulkrow.nav.light"));
    /** the water surface re-shade (WaterFrame), opt-in with the graph; -Dvulkrow.nav.water=off kills it */
    public static final boolean WATER = POST && !"off".equals(System.getProperty("vulkrow.nav.water"));

    // the half-res source deferred.BloomFrame wrote at WORLD_END (api-4 target, GENERAL layout), imported by the pyramid
    private static volatile long bloomImage, bloomView, bloomFrame = -1;
    private static volatile int bloomW, bloomH;
    private static volatile float bloomNight;
    private static Resource bloomRes;
    private static int builtBloomW = -1, builtBloomH = -1;
    /** composite strength at 100 % ({@code noRtBloom}); tuned by eye (-Dvulkrow.nav.bloom.strength) */
    public static final float BLOOM_STRENGTH = Float.parseFloat(System.getProperty("vulkrow.nav.bloom.strength", "1.0"));
    static final boolean BLOOM = POST && !"off".equals(System.getProperty("vulkrow.nav.bloom"));
    /** the elemental grade moves from the look's BEFORE_HUD copy + draw into post.toneGrade; -Dvulkrow.nav.grade=off keeps the look's */
    static final boolean GRADE = POST && !"off".equals(System.getProperty("vulkrow.nav.grade"));
    /** the tone stage (AgX / auto exposure); -Dvulkrow.nav.tone=off keeps the pre-lane chain exactly */
    static final boolean TONE = POST && !"off".equals(System.getProperty("vulkrow.nav.tone"));
    /** Karis-weighted first bloom downsample; -Dvulkrow.nav.bloom.karis=off for the plain mean */
    static final boolean KARIS = !"off".equals(System.getProperty("vulkrow.nav.bloom.karis"));
    private static long lastPostNs;
    private static boolean builtTone, builtAuto, builtSharpen;
    /** tone-stage debug view, -Dvulkrow.nav.view=ev|clip|meter (ToneModel.viewId) */
    static final int VIEW = dev.elemore.vulkrow.nav.post.ToneModel.viewId(System.getProperty("vulkrow.nav.view", ""));

    /** the post segment grades this session (LookPasses' grade steps aside); false once the segment died */
    public static boolean gradesInPost() {
        return GRADE && !dead;
    }

    /** this frame's bloom source; image 0 = none (source off / closed) */
    public static void bloomSource(long image, long view, int w, int h, long frame, float night) {
        bloomImage = image;
        bloomView = view;
        bloomW = w;
        bloomH = h;
        bloomFrame = frame;
        bloomNight = night;
    }

    /** the overworld-like sky (sun and moon lobes in the bloom source) */
    public static boolean overworldLike(net.minecraft.client.multiplayer.ClientLevel level) {
        return overworldSky(level);
    }

    private static NavDevice navDev;
    private static GraphExecutor exec;
    private static NavPipelines pipes;
    private static final PostChain.Settings settings = new PostChain.Settings();
    private static Resource scene;
    private static int builtW = -1, builtH = -1, builtLayout = -1;
    private static boolean dead;
    private static long lastTiming;
    // sky segment: its own executor (own transients, timestamps and descriptor pools; pipelines shared)
    private static GraphExecutor skyExec;
    private static final SkyChain.Settings sky = new SkyChain.Settings();
    private static Resource skyScene, skySun, skyMoon;
    /** what the sky graph was built for (any change rebuilds it) */
    private record SkyKey(int w, int h, int format, int layout, int sunW, int sunH, int moonW, int moonH) {}
    private static SkyKey skyKey;
    private static boolean skyDead;
    private static long skyFrame = -1;
    /** the segment draws the sky (and so the clouds); VulkrowSky cloud suppressor while true */
    private static volatile boolean skyActive;
    private static dev.elemore.vulkrow.api.VulkrowFrame.Registration cloudsOff;
    /** the cloud field wraps every 96 * 1024 blocks (one seam per ~98 km of travel; float precision stays sub-block) */
    static final double CLOUD_WRAP = 96.0 * 1024.0;
    private static final ResourceLocation SUN = ResourceLocation.withDefaultNamespace("textures/environment/sun.png"),
            MOON = ResourceLocation.withDefaultNamespace("textures/environment/moon_phases.png");

    /** BEFORE_HUD (render thread), only registered when {@link #POST} is on */
    public static void post(FrameContext c) {
        if (dead) return;
        try {
            var att = Renderer.getInstance().getMainPass().getColorAttachment();
            VulkanImage img = att == null ? null : att.getVulkanImage();
            if (img == null) return;
            GpuCore core = GpuCore.get();
            if (!(core.device instanceof VkGpuDevice vk)) return;
            if (navDev == null) init(vk, core);
            // the chain's passes in the main frame graph (slot NAV_POST) when this frame's plan has them
            if (graphPost(c, img, vk)) {
                timing(core);
                return;
            }
            core.runOutsideMainPass(() -> {
                // the layout AFTER the main pass ended (its end may transition the image): what the graph imports
                int layout = img.getCurrentLayout();
                if (layout == org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED) return;
                int bw = postBloomW(), bh = postBloomH();
                postDeclSettings();
                if (img.width != builtW || img.height != builtH || layout != builtLayout || bw != builtBloomW || bh != builtBloomH
                        || settings.tone != builtTone || settings.autoExposure != builtAuto || settings.sharpen != builtSharpen)
                    build(img.width, img.height, img.format, layout, bw, bh);
                exec.bindImport(scene, img.getId(), img.getImageView(), img.width, img.height);
                if (bloomRes != null) exec.bindImport(bloomRes, bloomImage, bloomView, bloomW, bloomH);
                postSettings(c, bloomRes != null);
                exec.record(vk.rawCommandBuffer(), core.frameSlot());
                vk.rawPipelineBound(); // our pipelines and descriptor sets: Renderer re-binds and re-sets its state
            });
            timing(core);
        } catch (RuntimeException | LinkageError e) {
            dead = true;
            LOG.warn("Vulkrow: No-RT render graph (post segment) off for this session ({})", e.toString());
            release();
        }
    }

    /** the bloom source size the post chain declares with this frame (0: no pyramid) */
    private static int postBloomW() {
        return BLOOM && dev.elemore.vulkrow.config.VulkrowOptions.config().noRtBloom > 0 && bloomImage != 0 ? bloomW : 0;
    }

    private static int postBloomH() {
        return postBloomW() != 0 ? bloomH : 0;
    }

    /**
     * the flags PostChain.declare reads (graph shape: a change rebuilds the legacy executor / selects another main
     * plan). Tone stage on unless the config asks for the exact pre-lane picture (classic, fixed, 0 EV); RCAS only with it.
     */
    private static void postDeclSettings() {
        var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
        var tm = dev.elemore.vulkrow.nav.post.ToneModel.ToneMap.parse(cfg.noRtToneMap);
        boolean auto = dev.elemore.vulkrow.nav.post.ToneModel.Exposure.parse(cfg.noRtExposure) == dev.elemore.vulkrow.nav.post.ToneModel.Exposure.AUTO;
        boolean tone = TONE && (tm == dev.elemore.vulkrow.nav.post.ToneModel.ToneMap.AGX || auto || cfg.noRtExposureBias != 0);
        settings.tone = tone;
        settings.autoExposure = tone && auto;
        settings.sharpen = tone && cfg.noRtSharpness > 0;
        settings.apply(cfg); // the preset's ceiling (RCAS)
        settings.rcas = true;
        settings.karis = KARIS;
        settings.view = VIEW;
    }

    /** the post chain's per-frame settings (read by its pass bodies when they record); {@code bloom}: a pyramid is declared */
    private static void postSettings(FrameContext c, boolean bloom) {
        var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
        settings.bloom = bloom; // the declaring plan's (legacy executor and main graph plans share this object)
        // per-frame tone values (push constants / specs of prewarmed pipelines: no rebuild)
        settings.agx = dev.elemore.vulkrow.nav.post.ToneModel.ToneMap.parse(cfg.noRtToneMap) == dev.elemore.vulkrow.nav.post.ToneModel.ToneMap.AGX;
        settings.exposureBias = dev.elemore.vulkrow.nav.post.ToneModel.biasEv(cfg.noRtExposureBias);
        settings.sharpness = Math.max(0, Math.min(100, cfg.noRtSharpness)) / 100f;
        long nowNs = System.nanoTime();
        settings.dt = dev.elemore.vulkrow.frame.Rw.heldDt(lastPostNs == 0 ? 1f / 60f : Math.min(0.25f, (nowNs - lastPostNs) / 1e9f), 0.25f); // auto exposure
        lastPostNs = nowNs;
        // Navidson's elemental grade in post.toneGrade (spec GRADE; identity outside the regions: spec off there)
        float[] gv = GRADE ? dev.elemore.vulkrow.deferred.DeferredRuntime.lookGrade() : null;
        settings.grade = gv != null && gv[0] + gv[1] + gv[2] + gv[3] >= 0.002f;
        if (settings.grade) {
            System.arraycopy(gv, 0, settings.g0, 0, 4);
            System.arraycopy(gv, 4, settings.g1, 0, 4);
        }
        if (bloom) {
            boolean fresh = bloomFrame == c.frameIndex();
            settings.bloomStrength = fresh ? BLOOM_STRENGTH * cfg.noRtBloom / 100f * (1f + 0.5f * bloomNight) : 0f;
            settings.bloomRadius = cfg.noRtBloomRadius / 100f;
            // the same g and T deferred.BloomFrame handed to the source this frame (the composite takes s g A(lin) back)
            settings.bloomGlow = dev.elemore.vulkrow.nav.post.BloomModel.glowOf(cfg.noRtGlow);
            settings.bloomThreshold = dev.elemore.vulkrow.nav.post.BloomModel.thresholdOf(cfg.noRtBloomThreshold);
        } else {
            settings.bloomStrength = 0f;
            settings.bloomGlow = 0f;
        }
    }

    private static void timing(GpuCore core) {
        long now = System.nanoTime();
        if (!TIMING || now - lastTiming <= 5_000_000_000L) return;
        lastTiming = now;
        if (gFrame != null && gFrame.passLayout() == gLayout && gLayout != null) { // one executor, one timestamp service
            LOG.info("{} [main frame graph, nav, preset {}]", gFrame.executor().timingLine(core.frameSlot()),
                    NortPreset.of(dev.elemore.vulkrow.config.VulkrowOptions.config())); // which preset the ms belong to
            return;
        }
        if (exec != null) LOG.info("{} [{}]", exec.timingLine(core.frameSlot()), navDev.paths());
        if (skyExec != null && skyFrame >= 0) LOG.info("{} [sky]", skyExec.timingLine(core.frameSlot()));
    }

    // ------------------------------------------------------------------------------------------------

    /**
     * What the main plan's nav passes were declared for (part of MainGraph.Key: GraphCache keeps one plan per layout, so a
     * scene-layout change selects a cached plan instead of rebuilding a nav executor). {@code gen} changes when the nav
     * pipelines are recreated (cached plans hold bodies bound to the old ones). sky / post null: that chain is not declared.
     */
    record Layout(int gen, SkyTex sky, PostKey post, NortChain.Key nort) {}

    /** what the sky chain's declaration depends on: the celestial textures' formats and sizes (0: no celestial pass) */
    record SkyTex(int sunFormat, int moonFormat, int sunW, int sunH, int moonW, int moonH) {}

    /** what the post chain's declaration depends on (adds its declaration flags here) */
    record PostKey(int bloomW, int bloomH, boolean sharpen, boolean tone, boolean autoExposure, boolean rcas, boolean karis, int view) {
        /** the declaration flags in {@code s} are the ones this key was declared with */
        boolean same(int bw, int bh, PostChain.Settings s) {
            return bloomW == bw && bloomH == bh && sharpen == s.sharpen && tone == s.tone && autoExposure == s.autoExposure && rcas == s.rcas
                    && karis == s.karis && view == s.view;
        }
    }

    /** frames a chain stays declared after its hook last ran (as MainSlots.KEEP_FRAMES: no plan flip-flop) */
    private static final int KEEP = 120;
    private static dev.elemore.vulkrow.frame.vk.MainFrame gFrame;
    private static NavPipelines gPipes;
    private static int gGen, gFailures;
    private static boolean gDead;
    private static Layout gLayout;
    private static long gFrameNo, skyWant = Long.MIN_VALUE / 2, postWant = Long.MIN_VALUE / 2;
    // begin-time state the plan was declared / bound with (the hooks fall back to the legacy path for a frame that differs)
    private static VulkanImage gSun, gMoon;
    private static long gSunId, gMoonId, gBloomImage;
    private static CompiledGraph gBoundPlan;
    private static Resource gSunRes, gMoonRes, gBloomRes;

    private static final dev.elemore.vulkrow.frame.vk.MainFrame.Contributor CONTRIBUTOR = new dev.elemore.vulkrow.frame.vk.MainFrame.Contributor() {
        public Object layout() {
            return graphLayout();
        }

        public void bind(GraphExecutor ex, CompiledGraph plan) {
            graphBind(ex, plan);
        }

        public void declare(RenderGraph g, dev.elemore.vulkrow.frame.MainGraph.Slot s, Resource sceneColor, Resource sceneDepth) {
            graphDeclare(g, s, sceneColor);
            Layout l = gLayout; // the world passes at AFTER_OPAQUE_TERRAIN / AFTER_TRANSLUCENT
            if (l != null) NortWorld.declare(g, s, sceneColor, sceneDepth, l.nort);
        }

        public void failed(Throwable t) {
            gDead = true;
            LOG.warn("Vulkrow: No-RT chains leave the main frame graph for this session ({}); own executors from now on", t.toString());
        }
    };

    private static final java.util.function.Consumer<Runnable> BRACKET = r -> GpuCore.get().outsideBracket(r);

    /** frame start (MainFrame.begin): this frame's layout, the same instance while nothing changed (no allocation) */
    private static Layout graphLayout() {
        gFrameNo++;
        if (gDead || dead || !dev.elemore.vulkrow.frame.Rw.NAV || !dev.elemore.vulkrow.frame.Rw.SLOTS || gPipes == null) return gLayout = null;
        SkyTex sk = null;
        if (SKY && !skyDead && gFrameNo - skyWant <= KEEP) {
            var mc = net.minecraft.client.Minecraft.getInstance();
            VulkanImage sun = texture(mc, SUN), moon = texture(mc, MOON);
            boolean cel = sun != null && moon != null;
            gSun = cel ? sun : null;
            gMoon = cel ? moon : null;
            SkyTex old = gLayout == null ? null : gLayout.sky;
            int sw = cel ? sun.width : 0, sh = cel ? sun.height : 0, mw = cel ? moon.width : 0, mh = cel ? moon.height : 0;
            int sf = cel ? sun.format : 0, mf = cel ? moon.format : 0;
            sk = old != null && old.sunW() == sw && old.sunH() == sh && old.moonW() == mw && old.moonH() == mh && old.sunFormat() == sf
                    && old.moonFormat() == mf ? old : new SkyTex(sf, mf, sw, sh, mw, mh); // the scene's size / format are the main key's
        }
        PostKey pk = null;
        if (POST && gFrameNo - postWant <= KEEP) {
            int bw = postBloomW(), bh = postBloomH();
            postDeclSettings();
            PostKey old = gLayout == null ? null : gLayout.post;
            pk = old != null && old.same(bw, bh, settings) ? old
                    : new PostKey(bw, bh, settings.sharpen, settings.tone, settings.autoExposure, settings.rcas, settings.karis, settings.view);
        }
        NortChain.Key nk = NortWorld.key(gLayout == null ? null : gLayout.nort, gFrameNo, sk != null);
        if (sk == null && pk == null && nk == null) return gLayout = null;
        if (gLayout != null && gLayout.gen == gGen && gLayout.sky == sk && gLayout.post == pk && gLayout.nort == nk) return gLayout;
        return gLayout = new Layout(gGen, sk, pk, nk);
    }

    private static void graphDeclare(RenderGraph g, dev.elemore.vulkrow.frame.MainGraph.Slot s, Resource scene) {
        Layout l = gLayout; // declared inside MainFrame.begin, right after graphLayout() returned it
        if (l == null) return;
        if (s == dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_SKY && l.sky != null) {
            Resource sun = l.sky.sunW() == 0 ? null : SkyChain.importTexture(g, "sky.sunTexture", l.sky.sunFormat(), l.sky.sunW(), l.sky.sunH());
            Resource moon = l.sky.sunW() == 0 ? null : SkyChain.importTexture(g, "sky.moonTexture", l.sky.moonFormat(), l.sky.moonW(), l.sky.moonH());
            // under render scale with the nort passes, the sky composes onto the render-size world set they work on
            SkyChain.declare(g, NortChain.skyTarget(g, scene, l.nort), sun, moon, sky, gPipes);
        } else if (s == dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_POST && l.post != null) {
            // the api-4 source target stays in GENERAL; written by BloomFrame's draw at WORLD_END (everything, conservatively)
            Resource bloom = l.post.bloomW() <= 0 ? null : g.importImage("bloom.source", VK_FORMAT_R16G16B16A16_SFLOAT, l.post.bloomW(), l.post.bloomH(),
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, false);
            PostChain.declare(g, scene, settings, gPipes, bloom, null);
        }
    }

    /** frame start: the plan's own imports (sun / moon / bloom source) get this frame's handles before the executor begins */
    private static void graphBind(GraphExecutor ex, CompiledGraph plan) {
        if (plan != gBoundPlan) { // resources by name, once per plan (the cache keeps plans, not declarations)
            gBoundPlan = plan;
            gSunRes = gMoonRes = gBloomRes = null;
            for (Resource r : plan.resources)
                switch (r.name) {
                    case "sky.sunTexture" -> gSunRes = r;
                    case "sky.moonTexture" -> gMoonRes = r;
                    case "bloom.source" -> gBloomRes = r;
                    default -> {
                    }
                }
        }
        gSunId = gMoonId = gBloomImage = 0;
        if (gSunRes != null && gSun != null && gMoon != null) {
            ex.bindImport(gSunRes, gSun.getId(), gSun.getImageView(), gSun.width, gSun.height);
            ex.bindImport(gMoonRes, gMoon.getId(), gMoon.getImageView(), gMoon.width, gMoon.height);
            gSunId = gSun.getId();
            gMoonId = gMoon.getId();
        }
        if (gBloomRes != null) {
            ex.bindImport(gBloomRes, bloomImage, bloomView, bloomW, bloomH);
            gBloomImage = bloomImage;
        }
        Layout l = gLayout;
        if (l != null) NortWorld.bind(ex, plan, l.nort);
    }

    /** the frame counter of the main-graph layouts (NortWorld's keep window) */
    static long frameNo() {
        return gFrameNo;
    }

    /** {@code mf}'s current plan was declared with this frame's layout and it has the world passes */
    static boolean planHasNort(dev.elemore.vulkrow.frame.vk.MainFrame mf) {
        Layout l = gLayout;
        return l != null && l.nort != null && mf == gFrame && mf.passLayout() == l;
    }

    /** the main frame of this frame when the nav passes can run in it (contributor registered, pipelines on its executor) */
    private static dev.elemore.vulkrow.frame.vk.MainFrame graphReady() {
        if (gDead || !dev.elemore.vulkrow.frame.Rw.NAV || !dev.elemore.vulkrow.frame.Rw.SLOTS) {
            if (gFrame != null && gFrame.contributor() == CONTRIBUTOR) gFrame.contributor(null); // review: no empty-mask plans
            return null;
        }
        var mf = dev.elemore.vulkrow.render.MainSlots.graphFrame();
        if (mf == null) return null;
        if (mf != gFrame || gPipes == null) {
            if (gPipes != null) gPipes.close();
            gPipes = null;
            gGen++;
            gFrame = mf;
            GraphExecutor ex = mf.executor();
            NavPipelines p = new NavPipelines(ex.device(), ex.heap, dev.elemore.vulkrow.cache.DiskCache.dir());
            java.util.List<NavPipelines.Wanted> perms = new java.util.ArrayList<>(PostChain.permutations(net.vulkanmod.vulkan.framebuffer.SceneTarget.COLOR_FORMAT));
            if (SKY) perms.addAll(SkyChain.permutations(net.vulkanmod.vulkan.framebuffer.SceneTarget.COLOR_FORMAT));
            if (NortWorld.HOOKED && dev.elemore.vulkrow.frame.Rw.NORT) perms.addAll(NortChain.permutations(net.vulkanmod.vulkan.framebuffer.SceneTarget.COLOR_FORMAT)); // (flipped on later: compiled on first use)
            long ns = p.prewarm(perms, 2);
            gPipes = p;
            NortWorld.pipelines(ex.device(), p, GpuCore.get().framesInFlight());
            LOG.info("Vulkrow: No-RT chains on the main frame graph (rw nav=graph; {} pipelines prewarmed in {} ms)", p.pipelineCount(), ns / 1_000_000);
        }
        if (mf.contributor() != CONTRIBUTOR) mf.contributor(CONTRIBUTOR);
        return mf;
    }

    /** NAV_SKY: the sky chain's passes, when this frame's plan declared them for what the hook sees now */
    private static boolean graphSky(FrameContext c, VulkanImage img, VulkanImage sun, VulkanImage moon, VkGpuDevice vk) {
        var mf = graphReady();
        if (mf == null) return false;
        // the render-scale world set: graph sky only while the bound nort key is scaled on this very image, else legacy
        boolean onWorld = img.getId() != mf.colorImage();
        // a scaled main plan's world slots are on its own render-size world.color (the sky declared there)
        boolean mainWorld = onWorld && mf.worldImage() == img.getId();
        if (onWorld && !mainWorld && !NortWorld.skyOnWorld(img.getId())) return false;
        skyWant = gFrameNo;
        Layout l = gLayout;
        boolean cel = sun != null && moon != null;
        // planned: this layout's plan, composing onto this image set; bound: graphBind bound this frame's celestial textures
        // (a plan without NAV_SKY binds none: the gate wants the slot first)
        boolean planned = l != null && mf.passLayout() == l && (mainWorld || onWorld == (l.nort != null && l.nort.scaled()));
        boolean bound = l != null && l.sky != null && (cel ? l.sky.sunW() != 0 && sun.getId() == gSunId && moon.getId() == gMoonId : l.sky.sunW() == 0);
        if (NavSlotGate.gate(dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_SKY, l != null && l.sky != null, planned, bound) != NavSlotGate.Gate.ENTER)
            return false;
        int r = enter(mf, dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_SKY);
        if (r <= 0) return r < 0; // failed mid-entry: no second sky this frame (the look's sky draws)
        vk.rawPipelineBound();
        skyFrame = c.frameIndex();
        skyActive = true;
        return true;
    }

    /** NAV_POST: the post chain's passes, as {@link #graphSky} */
    private static boolean graphPost(FrameContext c, VulkanImage img, VkGpuDevice vk) {
        var mf = graphReady();
        if (mf == null || img.getId() != mf.colorImage()) return false;
        postWant = gFrameNo;
        Layout l = gLayout;
        // bound: graphBind bound this frame's bloom source (a plan without NAV_POST binds none: the gate wants the slot first)
        boolean bound = l != null && l.post != null && l.post.bloomW() == postBloomW() && l.post.bloomH() == postBloomH()
                && (l.post.bloomW() == 0 || bloomImage == gBloomImage);
        if (NavSlotGate.gate(dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_POST, l != null && l.post != null, l != null && mf.passLayout() == l, bound)
                != NavSlotGate.Gate.ENTER) return false;
        postDeclSettings(); // an option changed since begin: legacy path this frame, the next plan has the new flags
        if (!l.post.same(l.post.bloomW(), l.post.bloomH(), settings)) return false;
        postSettings(c, l.post.bloomW() != 0);
        int r = enter(mf, dev.elemore.vulkrow.frame.MainGraph.Slot.NAV_POST);
        if (r <= 0) return r < 0; // failed mid-entry: some passes may have recorded, never the legacy chain on top
        vk.rawPipelineBound();
        return true;
    }

    /** 1: entered; 0: slot not ahead (the legacy chain records); -1: the graph failed mid-entry (skip the chain this frame) */
    private static int enter(dev.elemore.vulkrow.frame.vk.MainFrame mf, dev.elemore.vulkrow.frame.MainGraph.Slot s) {
        if (dev.elemore.vulkrow.render.MainSlots.enterPasses(s, BRACKET)) return 1;
        if (mf.open()) return 0;
        if (++gFailures >= 3) { // the graph failed entering (logged by MainSlots): the legacy chains from now on
            gDead = true;
            mf.contributor(null);
            LOG.warn("Vulkrow: No-RT chains leave the main frame graph for this session (slot {} failed {} times); own executors from now on", s, gFailures);
        }
        return -1;
    }

    /** true when the sky segment drew this frame's sky (LookPasses' look sky then steps aside) */
    public static boolean skyDrawn(long frameIndex) {
        return skyFrame == frameIndex;
    }

    /**
     * , AFTER_SKY (priority -100: before every other AFTER_SKY hook), only registered when {@link #SKY} is on: the sky
     * segment writes every pixel of the scene colour (vanilla's sky under it is replaced; the terrain draws over it next).
     * Overworld-like skies only (other dimensions keep vanilla's / the look's).
     */
    public static void sky(FrameContext c) {
        if (skyDead || dead) return;
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (level == null || c.isShadowPass()) return;
            int dim = skyDimension(level);
            if (dim < 0) return;
            sky.dimension = dim;
            sky.fogStrength = dim == SkyChain.DIM_OVERWORLD ? 1f : 0f;
            var att = Renderer.getInstance().getMainPass().getColorAttachment();
            VulkanImage img = att == null ? null : att.getVulkanImage();
            if (img == null) return;
            GpuCore core = GpuCore.get();
            if (!(core.device instanceof VkGpuDevice vk)) return;
            if (navDev == null) init(vk, core);
            float pt = c.partialTick();
            SkyModel.sunDir(level.getTimeOfDay(pt), SkyModel.SUN_PATH_DEG, sky.sun);
            sky.rain = level.getRainLevel(pt);
            sky.thunder = level.getThunderLevel(pt);
            sky.time = (level.getGameTime() % 72000L + pt) / 20f;
            sky.moonPhase = level.getMoonPhase();
            sky.realTime = dev.elemore.vulkrow.frame.Rw.HOLD ? 0f : (float) ((System.nanoTime() / 1_000_000L) % 3_600_000L / 1000.0);
            sky.timeAngle = (level.getDayTime() % 24000L + pt) / 24000f;
            var cam = c.cameraPos();
            sky.auroraGate = sky.moonPhase == 0 ? snowy(level, cam) : 0f;
            double secs = (level.getGameTime() + pt) / 20.0; // unwrapped: the drifts must not pop when sky.time wraps
            sky.driftX = (float) ((cam.x() * 0.006 + secs * 0.03) % 4096.0);
            sky.driftZ = (float) (cam.z() * 0.006 % 4096.0);
            sky.camY = (float) cam.y();
            sky.cloudX = (float) ((cam.x() + secs * 0.6) % CLOUD_WRAP);
            sky.cloudZ = (float) (cam.z() % CLOUD_WRAP);
            if (cloudsOff == null) // the segment draws the clouds: vanilla's (and a cloud override's) step aside
                cloudsOff = dev.elemore.vulkrow.api.VulkrowSky.setCloudsSuppressed(l -> skyActive && overworldSky(l));
            float[] fc = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
            sky.fog[0] = fc[0];
            sky.fog[1] = fc[1];
            sky.fog[2] = fc[2];
            // the projection the main pass draws with (FSR jitter included), so the sky sits on the terrain's grid
            sky.proj.set(dev.elemore.vulkrow.temporal.TemporalFrame.gpuProjection(c.projectionMatrix()));
            sky.view.set(c.viewMatrix());
            VulkanImage sun = texture(mc, SUN), moon = texture(mc, MOON);
            if (graphSky(c, img, sun, moon, vk)) return; // the main frame graph's NAV_SKY passes
            core.runOutsideMainPass(() -> {
                int layout = img.getCurrentLayout();
                if (layout == org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED) return;
                boolean cel = sun != null && moon != null;
                SkyKey key = new SkyKey(img.width, img.height, img.format, layout, cel ? sun.width : 0, cel ? sun.height : 0, cel ? moon.width : 0, cel ? moon.height : 0);
                if (skyExec == null || !key.equals(skyKey)) buildSky(img.width, img.height, img.format, layout, cel ? sun : null, cel ? moon : null, key, core.framesInFlight());
                skyExec.bindImport(skyScene, img.getId(), img.getImageView(), img.width, img.height);
                if (skySun != null) {
                    skyExec.bindImport(skySun, sun.getId(), sun.getImageView(), sun.width, sun.height);
                    skyExec.bindImport(skyMoon, moon.getId(), moon.getImageView(), moon.width, moon.height);
                }
                skyExec.record(vk.rawCommandBuffer(), core.frameSlot());
                vk.rawPipelineBound();
                skyFrame = c.frameIndex();
                skyActive = true;
            });
        } catch (RuntimeException | LinkageError e) {
            skyDead = true;
            skyFrame = -1;
            skyActive = false;
            if (cloudsOff != null) cloudsOff.close(); // vanilla clouds come back with the vanilla / look sky
            cloudsOff = null;
            if (skyExec != null) skyExec.close();
            skyExec = null;
            skyKey = null;
            LOG.warn("Vulkrow: No-RT render graph (sky segment) off for this session ({})", e.toString());
        }
    }

    private static float snowyEase;
    private static long snowyConverge = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();

    /** how snowy the camera's biome is, eased over ~2 s (the pack's inSnowy uniform is smoothed the same way) */
    static float snowy(net.minecraft.client.multiplayer.ClientLevel level, org.joml.Vector3dc cam) {
        var pos = net.minecraft.core.BlockPos.containing(cam.x(), cam.y(), cam.z());
        boolean snow = level.getBiome(pos).value().getPrecipitationAt(pos) == net.minecraft.world.level.biome.Biome.Precipitation.SNOW;
        if (snowyConverge != dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch()) { // converge snaps to the target
            snowyConverge = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();
            snowyEase = snow ? 1f : 0f;
        }
        snowyEase += ((snow ? 1f : 0f) - snowyEase) * 0.02f;
        return snowyEase;
    }

    static final net.minecraft.resources.ResourceLocation OUTSIDE_OF_TIME = net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("citadels", "outside_of_time");

    /** which sky the segment draws here, -1 = none (the Nether keeps vanilla's: fog colour only; the End's own sky) */
    static int skyDimension(net.minecraft.client.multiplayer.ClientLevel level) {
        if (OUTSIDE_OF_TIME.equals(level.dimension().location())) return SkyChain.DIM_OUTSIDE_OF_TIME;
        if (level.effects().skyType() == net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.END) return SkyChain.DIM_END;
        return overworldSky(level) ? SkyChain.DIM_OVERWORLD : -1;
    }

    /** the overworld's normal sky; the Nether, the End and mod skies keep theirs */
    static boolean overworldSky(net.minecraft.client.multiplayer.ClientLevel level) {
        return level.effects().skyType() == net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.NORMAL
                && net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD_EFFECTS.equals(level.dimensionType().effectsLocation());
    }

    /** a vanilla texture's image when it is ready to sample, else null (the segment then draws no sun / moon) */
    private static VulkanImage texture(net.minecraft.client.Minecraft mc, ResourceLocation id) {
        var t = mc.getTextureManager().getTexture(id);
        var gl = t == null ? null : net.vulkanmod.gl.VkGlTexture.getTexture(t.getId());
        VulkanImage im = gl == null ? null : gl.getVulkanImage();
        if (im == null || im.getCurrentLayout() != org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) return null;
        return im;
    }

    private static void buildSky(int w, int h, int format, int layout, VulkanImage sun, VulkanImage moon, SkyKey key, int frames) {
        if (skyExec == null) skyExec = new GraphExecutor(navDev, Math.max(1, frames), null);
        RenderGraph g = new RenderGraph();
        // what ran before AFTER_SKY (vanilla's sky) is not known here: everything, conservatively
        skyScene = g.importImage("scene", format, w, h, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, layout, layout,
                VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, true);
        skySun = sun == null ? null : SkyChain.importTexture(g, "sky.sunTexture", sun.format, sun.width, sun.height);
        skyMoon = moon == null ? null : SkyChain.importTexture(g, "sky.moonTexture", moon.format, moon.width, moon.height);
        SkyChain.declare(g, skyScene, skySun, skyMoon, sky, pipes);
        CompiledGraph cg = g.compile(w, h);
        if (VERIFY) {
            var v = GraphVerifier.verify(cg);
            if (!v.isEmpty()) LOG.warn("Vulkrow: render graph verifier (sky): {}", v);
        }
        skyExec.build(cg);
        skyKey = key;
        LOG.info("Vulkrow: No-RT sky {}", cg.describe().lines().findFirst().orElse(""));
    }

    private static void init(VkGpuDevice vk, GpuCore core) {
        dev.elemore.vulkrow.vk.DeviceProfile caps = dev.elemore.vulkrow.vk.DeviceProfile.game();
        int family = net.vulkanmod.vulkan.queue.Queue.getQueueFamilies().graphicsFamily;
        navDev = new NavDevice(Vulkan.getVkDevice(), true, caps.bindless(), caps.gpl(), family,
                r -> {
                    if (immediate) r.run(); // shutdown: the device is idle and about to go
                    else vk.rawDeferFree(r);
                });
        exec = new GraphExecutor(navDev, Math.max(1, core.framesInFlight()), null);
        pipes = new NavPipelines(navDev, exec.heap, dev.elemore.vulkrow.cache.DiskCache.dir());
        java.util.List<NavPipelines.Wanted> perms = new java.util.ArrayList<>(PostChain.permutations(net.vulkanmod.vulkan.framebuffer.SceneTarget.COLOR_FORMAT));
        if (SKY) perms.addAll(SkyChain.permutations(net.vulkanmod.vulkan.framebuffer.SceneTarget.COLOR_FORMAT));
        long ns = pipes.prewarm(perms, 2);
        LOG.info("Vulkrow: No-RT render graph ready ({}; pipeline cache {}; {} pipelines prewarmed in {} ms, {} fast-linked; shaders {} baked / {} compiled)",
                navDev.paths(), pipes.cacheStatus, pipes.pipelineCount(), ns / 1_000_000, pipes.linked,
                dev.elemore.vulkrow.frame.vk.NavShaders.baked, dev.elemore.vulkrow.frame.vk.NavShaders.compiled);
    }

    private static void build(int w, int h, int format, int layout, int bloomW, int bloomH) {
        RenderGraph g = new RenderGraph();
        // what the frame did to the scene before BEFORE_HUD is not known here: everything, conservatively
        scene = g.importImage("scene", format, w, h, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT, layout, layout,
                VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, true);
        // the api-4 source target stays in GENERAL; written by BloomFrame's draw at WORLD_END (everything, conservatively)
        bloomRes = bloomW <= 0 ? null : g.importImage("bloom.source", VK_FORMAT_R16G16B16A16_SFLOAT, bloomW, bloomH, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK_ACCESS_2_MEMORY_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, false);
        PostChain.declare(g, scene, settings, pipes, bloomRes, null);
        if (bloomRes == null) settings.bloomStrength = 0f;
        CompiledGraph cg = g.compile(w, h);
        if (VERIFY) {
            var v = GraphVerifier.verify(cg);
            if (!v.isEmpty()) LOG.warn("Vulkrow: render graph verifier: {}", v);
        }
        exec.build(cg);
        builtW = w;
        builtH = h;
        builtBloomW = bloomW;
        builtBloomH = bloomH;
        builtLayout = layout;
        builtTone = settings.tone;
        builtAuto = settings.autoExposure;
        builtSharpen = settings.sharpen;
        LOG.info("Vulkrow: No-RT {}", cg.describe().lines().findFirst().orElse(""));
    }

    private static boolean immediate;

    /**
     * Game shutdown (GpuLifecycle.shutdown, before the device is destroyed): wait for the device, free everything now.
     * Deferred frees queued here would never run.
     */
    public static void shutdown() {
        if (navDev == null) return;
        net.vulkanmod.vulkan.queue.QueueLocks.deviceWaitIdle(navDev.device); // all queues externsync
        immediate = true;
        try {
            release();
        } finally {
            immediate = false;
        }
    }

    /** leaving the No-RT tier / failure: everything freed after frames in flight */
    public static void release() {
        if (gFrame != null && gFrame.contributor() == CONTRIBUTOR) gFrame.contributor(null); // next plan without the chains
        NortWorld.release(); // its parameter blocks after frames in flight
        if (gPipes != null) gPipes.close();
        gPipes = null;
        gFrame = null;
        gLayout = null;
        gBoundPlan = null;
        gGen++;
        gFailures = 0; // a tier leave / re-enter starts clean (gDead stays: a contributor failure is permanent)
        skyWant = postWant = Long.MIN_VALUE / 2;
        if (pipes != null) pipes.close();
        if (skyExec != null) skyExec.close();
        if (exec != null) exec.close();
        if (navDev != null) navDev.deferFree(navDev::close); // after the executor's own deferred frees
        pipes = null;
        exec = null;
        skyExec = null;
        skyKey = null;
        skyFrame = -1;
        skyActive = false;
        if (cloudsOff != null) cloudsOff.close();
        cloudsOff = null;
        navDev = null;
        builtW = builtH = builtLayout = -1;
        builtBloomW = builtBloomH = -1;
        bloomRes = null;
    }
}
