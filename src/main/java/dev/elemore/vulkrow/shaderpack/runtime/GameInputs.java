package dev.elemore.vulkrow.shaderpack.runtime;

import com.google.gson.JsonArray;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.shaderpack.UniformCatalog;
import dev.elemore.vulkrow.shaderpack.IrisCustomEval;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.joml.Matrix4f;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Post-mode frame inputs from the running game: the uniform rows of UniformSupply that Vulkrow has today (camera,
 * matrices + previous frame's, time, weather, eye light, fog/sky colour, player effects, screen) plus the pack's custom
 * uniforms through Iris's own evaluator ({@link IrisCustomEval}) once per frame; the raster scene colour / depth as copy sources; flat material
 * defaults as clear values. Rows marked NEW in UniformSupply that need new renderer work (shadow matrices, id maps,
 * renderStage, held light, Vista) are not supplied here: they read zero / their GLSL default.
 * UNVERIFIED until the game runs it.
 */
final class GameInputs implements PackFrameInputs {

    private final Map<String, double[]> u = new HashMap<>();
    private Map<String, Integer> copies = Map.of();
    private Map<String, float[]> clears = Map.of();
    private int w, h;
    private double dt;
    // state across frames
    private final CameraShift camShift = new CameraShift();
    /** gbufferModelView / gbufferProjection (+ previous) as Iris hands them */
    final PackCamera camera = new PackCamera();
    /** Minecraft's near plane (GameRenderer.getProjectionMatrix: 0.05) */
    static final double NEAR = 0.05;
    private IrisCustomEval custom;
    /** folder directives (shadow camera) */
    double shadowDistance = IrisShadowMatrices.DEFAULT_DISTANCE, shadowInterval = 2;
    /** item.properties ids for heldItemId / heldItemId2 (set when the pack loads) */
    java.util.function.ToIntFunction<String> itemIds = s -> -1;
    private JsonArray customSource;

    void setCustom(JsonArray decls) {
        if (decls != customSource) {
            customSource = decls;
            custom = new IrisCustomEval(decls);
        }
    }

    /**
     * the uniform side of a NEW Iris pipeline. Iris destroys and rebuilds its pipeline on every dimension change
     * (MixinMinecraft_PipelineManagement.iris$resetPipeline -> PipelineManager.destroyPipeline + preparePipeline, which resets
     * SystemTimeUniforms COUNTER and TIMER; Iris 1.8.14, LGPL logic): custom-uniform smooth() state, the providers' smoothing and
     * Previous values and the pack clock all restart. Vulkrow kept one runtime, so Photon's biome_temperature (smooth fade 1000 =
     * 100 s half-life) still read the overworld's value in the nether. Render targets are not cleared here.
     * Under Rw.HOLD the clock is left alone (the oracle compares hold it still on purpose).
     */
    void newPipeline() {
        custom = customSource != null ? new IrisCustomEval(customSource) : null;
        irisTable = null;
        if (!dev.elemore.vulkrow.frame.Rw.HOLD) {
            dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms.COUNTER.reset();
            dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms.TIMER.reset();
        }
    }

    /** test seam: the custom-uniform evaluator in use (a new one per pipeline) */
    IrisCustomEval customEval() {
        return custom;
    }

    void update(FrameContext ctx, int width, int height, Map<String, Integer> copySources, Map<String, float[]> clearValues,
                double sunPathRotationDeg) {
        w = width;
        h = height;
        copies = copySources;
        clears = clearValues;
        long now = System.nanoTime();
        u.clear();
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        float pt = ctx.partialTick();
        double[] vulkrowProj = mat(new Matrix4f(ctx.projectionMatrix()));
        // packs get Minecraft's GL projection with its finite far plane, as under Iris (Vulkrow's own one is infinite
        // and zero-to-one: the sky at depth 1.0 reconstructed upside down, Complementary's clouds never formed)
        // far = vanilla's GameRenderer.getDepthFar() (4 x render distance in blocks); Vulkrow overrides that method to infinity.
        // the game folds view bobbing / hurt tilt into its projection; packs get it in gbufferModelView, as from Iris
        camera.update(mat(new Matrix4f(ctx.viewMatrix())), vulkrowProj, NEAR, mc.options.getEffectiveRenderDistance() * 16.0 * 4.0);
        // gbuffer* matrices (+ Inverse, Previous) come from Iris's MatrixUniforms (irisProviders)
        double[] view = camera.modelView.clone(), proj = camera.projection.clone();
        double[] cam = {ctx.cameraPos().x(), ctx.cameraPos().y(), ctx.cameraPos().z()};
        camShift.update(cam);
        // shifted by multiples of 30000 on x/z as Iris; *Int/*Fract and eyePosition stay unshifted
        u.put("cameraPosition", camShift.current().clone());
        u.put("previousCameraPosition", camShift.previous().clone());
        u.put("cameraPositionInt", new double[]{Math.floor(cam[0]), Math.floor(cam[1]), Math.floor(cam[2])});
        u.put("cameraPositionFract", new double[]{cam[0] - Math.floor(cam[0]), cam[1] - Math.floor(cam[1]), cam[2] - Math.floor(cam[2])});
        double[] pc = camShift.previousRaw();
        u.put("previousCameraPositionInt", new double[]{Math.floor(pc[0]), Math.floor(pc[1]), Math.floor(pc[2])});
        u.put("previousCameraPositionFract", new double[]{pc[0] - Math.floor(pc[0]), pc[1] - Math.floor(pc[1]), pc[2] - Math.floor(pc[2])});
        u.put("near", new double[]{0.05});
        u.put("far", new double[]{mc.options.getEffectiveRenderDistance() * 16.0});
        PackLod.Source lodSource = PackLod.Hub.source; // dh* / vista* / vulkrow_Lod* values for every pass
        if (lodSource != null) {
            // the pure perspective (the pose is in gbufferModelView, which the pack's LOD programs draw with)
            // LODPACK: the planes the pack's own depth was written with (gbufferProjection: near, 4 x render distance), not the render
            // distance itself: the pack's LOD programs linearise depthtex0 with them (vistaRealNearFar)
            double[] rp = PackLod.planes(camera.projection);
            PackLod.Frame lf = lodSource.frame(cam, camera.pure.clone(), camera.prevPure.clone(), rp[0], rp[1]);
            if (lf != null)
                PackLod.frameUniforms(u, lf);
            u.put(dev.elemore.vulkrow.shaderpack.LodPull.FALLBACK, new double[]{lodSource.fallback() ? 1 : 0});
        }
        dhAbsent = !u.containsKey("dhFarPlane");
        if (dhAbsent) { // no LOD session (yet, or a server without one): neutral non-zero vista* values, never 0 planes
            double rd = mc.options.getEffectiveRenderDistance() * 16.0;
            PackLod.frameUniforms(u, new PackLod.Frame(cam[0], cam[1], cam[2], level != null ? level.getMinBuildHeight() : -64, 16, rd * 1.5 + 1024,
                    (int) rd, proj, camera.prevProjection.clone(), null, null, 0, 1f, 0, (int) Math.floor(cam[0]) >> 4,
                    (int) Math.floor(cam[2]) >> 4, 0f, 0, 300f, PackLod.planes(proj)[0], PackLod.planes(proj)[1]));
            // the dh* values are Iris's without Distant Horizons (irisProviders writes IrisUniformTable.dhAbsent:
            // planes 0.01, dhProjection = gbufferProjection); dhRenderDistance in CHUNKS feeds Iris's shadow planes (-1) too.
            // Was blocks (rd), so Photon's combined_far and the -1 shadow planes differed from Iris without LODs.
            u.put("dhRenderDistance", new double[]{mc.options.getEffectiveRenderDistance()});
        }
        // frameCounter / frameTime / frameTimeCounter (SystemTimeUniforms), weather, shadow matrices
        // (MatrixUniforms), sky colour, eye light, fluid, world info, player state, fog (FogUniforms), screenBrightness,
        // hideGUI, cloudHeight ... come from Iris's providers (irisProviders below)
        if (level != null)
            u.put("eyeAltitude", new double[]{cam[1]}); // CameraUniforms (Vulkrow's)
        // ROOT CAUSE of "emissive blocks dim, water grey" (V, code read): atlasSize was never supplied (0), so every
        // Complementary material that sizes a texel by absMidCoordPos * atlasSize (sea lantern emission, water waves,
        // coated textures, generated normals) divided by zero. Iris: the bound texture's size when it is the block atlas
        // (terrain passes); substituted world-pass draws override it per draw (WorldPassGame.ids).
        var atlas = blockAtlas();
        double[] as = atlas != null ? new double[]{atlas.width, atlas.height} : new double[2];
        u.put("atlasSize", as);
        u.put("gtextureSize", as);
        irisProviders(pt, cam, now);
        // gl_Fog (vulkrow_Fog) was never supplied: every component read 0 (Bliss normalize(gl_Fog.color) = NaN in
        // the Nether / End, Complementary's lava fog and End dragon test). Iris's iris_Fog over the RenderSystem state, which at
        // WorldRenderEvents.START is the one Iris's composite programs see (after setupNoFog); the terrain view comes from the
        // AFTER_SETUP capture (last frame's until this frame's arrives)
        float density = (float) u.getOrDefault("fogDensity", new double[]{0})[0];
        u.put(IrisFog.GL_FOG, IrisFog.glFog(com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor(), density,
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(), com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd()));
        if (terrainFog != null)
            putTerrainFog(density);
        if (custom != null) {
            try { // Iris's CustomUniforms over Vulkrow's standard values (BIOME_/CAT_/PPT_ were expanded by Iris's jcpp)
                custom.evaluate(u); // Iris's frame timer already advanced in irisProviders
            } catch (RuntimeException e) {
                // a custom uniform that cannot evaluate keeps its GLSL default (logged once by the caller's frame log)
            }
        }
    }

    /**
     * LevelRenderer.renderLevel right after FogRenderer.levelFogColor (this frame's fog
     * colour). Iris's fogColor / iris_FogColor are PER_FRAME, read at each program's first bind, and every program is bound
     * after this point (beginLevelRendering runs after the clear that follows it); the map was filled at
     * WorldRenderEvents.START with the previous frame's colour. gl_Fog keeps its start / end (the frame view: setupNoFog).
     */
    void levelFogColor() {
        if (u.isEmpty())
            return;
        float[] c = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        u.put("fogColor", new double[]{c[0], c[1], c[2]});
        double[] g = u.get(IrisFog.GL_FOG);
        if (g != null && g.length >= 4) {
            double[] n = g.clone();
            n[0] = c[0];
            n[1] = c[1];
            n[2] = c[2];
            n[3] = c[3];
            u.put(IrisFog.GL_FOG, n);
        }
    }

    /** RenderSystem fog colour rgba, start, end after FogRenderer.setupFog(FOG_TERRAIN) (null before the first) */
    private float[] terrainFog;

    /**
     * WorldRenderEvents.AFTER_SETUP (after setupFog(FOG_TERRAIN)): the fog state Iris's gbuffer and deferred programs are bound
     * under ({@link IrisFog}); into this frame's map at once, for the passes recorded after this point.
     */
    void afterTerrainFog() {
        float[] c = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        terrainFog = new float[]{c[0], c[1], c[2], c[3], com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(),
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd()};
        if (!u.isEmpty())
            putTerrainFog((float) u.getOrDefault("fogDensity", new double[]{0})[0]);
    }

    private void putTerrainFog(float density) {
        float[] t = terrainFog;
        u.put(IrisFog.TERRAIN_START, new double[]{t[4]});
        u.put(IrisFog.TERRAIN_END, new double[]{t[5]});
        u.put(IrisFog.TERRAIN_FOG, IrisFog.glFog(new float[]{t[0], t[1], t[2], t[3]}, density, t[4], t[5]));
    }

    private dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisUniformTable irisTable, irisDhAbsent;
    /** this frame has no LOD session standing in for Distant Horizons */
    private boolean dhAbsent;
    private dev.elemore.vulkrow.shaderpack.iris.uniforms.FrameUpdateNotifier irisNotifier;
    private String irisTableKey;
    /** the folder's Iris PackDirectives view (PackRuntime.irisDirectives), set when the pack frame starts */
    dev.elemore.vulkrow.shaderpack.iris.IrisInputs.Directives irisDirectives = dev.elemore.vulkrow.shaderpack.iris.IrisInputs.Directives.DEFAULTS;

    /**
     * slices (b) + (b2): Iris's own uniform providers fed through the IrisInputs seam ({@link GameIrisInputs}) from
     * this frame's state, in Iris's frame order: frame timer and counter, IrisTimeUniforms.updateTime, the frame-update
     * listeners (smoothed eye brightness / wetness, held items), then every value once. Replaces Vulkrow's own lines for all
     * of those names.
     */
    private void irisProviders(float pt, double[] cam, long now) {
        var directives = irisDirectives;
        String key = directives.getSunPathRotation() + "/" + directives.getEyeBrightnessHalfLife() + "/" + directives.getWetnessHalfLife() + "/"
                + directives.getDrynessHalfLife() + "/" + directives.isOldHandLight() + "/" + directives.getShadowIntervalSize() + "/"
                + directives.getShadowNearPlane() + "/" + directives.getShadowFarPlane() + "/" + directives.getShadowDistance() + "/"
                + System.identityHashCode(itemIds);
        if (irisTable == null || !key.equals(irisTableKey)) { // a new pipeline in Iris terms: smoothing and Previous restart
            irisNotifier = new dev.elemore.vulkrow.shaderpack.iris.uniforms.FrameUpdateNotifier();
            irisTable = dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisUniformTable.common(directives, id -> itemIds.applyAsInt(id.toString()), irisNotifier);
            irisTableKey = key;
            irisDhAbsent = null; // its dhPreviousProjection restarts with the pipeline, as in Iris
        }
        double[] dh = u.get("dhRenderDistance");
        dev.elemore.vulkrow.shaderpack.iris.IrisInputs.set(new GameIrisInputs(pt, camera.modelView, camera.projection, cam, w, h,
                dh == null ? 0 : (int) dh[0]));
        // Iris IrisRenderingPipeline.beginLevelRendering: timer and counter, then the frame-update notifier
        // Rw.HOLD holds Iris's frameCounter / frameTime / frameTimeCounter still (the oracle
        // compare of two frames of a frozen pose); the old Vulkrow counters this hold froze are Iris's timer and counter now
        if (!dev.elemore.vulkrow.frame.Rw.HOLD) {
            dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms.TIMER.beginFrame(now);
            dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms.COUNTER.beginFrame();
        }
        // the frame time Vulkrow's own smoothing (centerDepthSmooth) steps by is Iris's: the pack timer's lastFrameTime
        // (Iris CommonUniforms centerDepthSmooth = SmoothedFloat, which reads SystemTimeUniforms.TIMER.getLastFrameTime(); whole ms,
        // 0 on a new pipeline's first frame). Before: Vulkrow's own rounded wall-clock delta, so a pinned pack clock
        // still left this one smoothing on the wall clock. Under Rw.HOLD (timer not advanced) a fixed 1/60 s.
        dt = dev.elemore.vulkrow.frame.Rw.HOLD ? 1 / 60.0
                : Math.min(0.25, dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms.TIMER.getLastFrameTime());
        dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisTimeUniforms.updateTime();
        irisNotifier.onNewFrame();
        irisTable.writeTo(u);
        if (dhAbsent) { // Iris's DH-absent uniforms over the vista fallback's dh* values (one write per frame)
            if (irisDhAbsent == null)
                irisDhAbsent = dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisUniformTable.dhAbsent();
            irisDhAbsent.writeTo(u);
        }
        if (irisGbufferFog == null)
            irisGbufferFog = dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisUniformTable.gbufferFog();
        Map<String, double[]> gf = new HashMap<>();
        irisGbufferFog.writeTo(gf);
        u.put(FrameExecutor.GBUFFER_FOG_MODE, gf.get("fogMode"));
        u.put(FrameExecutor.GBUFFER_FOG_SHAPE, gf.get("fogShape"));
    }

    private dev.elemore.vulkrow.shaderpack.iris.uniforms.IrisUniformTable irisGbufferFog;

    /** the block atlas image (null before resources load) */
    static net.vulkanmod.vulkan.texture.VulkanImage blockAtlas() {
        try {
            var t = Minecraft.getInstance().getTextureManager().getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS, null);
            var g = t == null ? null : net.vulkanmod.gl.VkGlTexture.getTexture(t.getId());
            return g == null ? null : g.getVulkanImage();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static double[] mat(Matrix4f m) {
        float[] f = new float[16];
        m.get(f);
        double[] d = new double[16];
        for (int i = 0; i < 16; i++)
            d[i] = f[i];
        return d;
    }

    @Override
    public PackCamera camera() {
        return camera;
    }

    @Override
    public int width() {
        return w;
    }

    @Override
    public int height() {
        return h;
    }

    @Override
    public Map<String, double[]> uniforms() {
        return u;
    }

    @Override
    public Set<String> suppliedImages() {
        return Set.of();
    }

    @Override
    public float[] image(String name) {
        return null;
    }

    @Override
    public int[] extent(String name) {
        return null;
    }

    // ---- FULL mode (null / empty in post mode)
    final java.util.List<Geometry> geometry = new java.util.ArrayList<>();
    final Map<String, Integer> geoImages = new java.util.HashMap<>();
    boolean full;
    int depthTo = -1;

    long geometryVersion;

    @Override
    public long geometryVersion() {
        return geometryVersion;
    }

    @Override
    public java.util.List<Geometry> geometry() {
        return full ? geometry : java.util.List.of();
    }

    /** the LOD renderer's lists of this frame (full mode only; the pack's LOD programs draw them) */
    @Override
    public PackLod lod() {
        PackLod.Source s = PackLod.Hub.source;
        return full && s != null ? s.current() : null;
    }

    @Override
    public Map<String, Integer> geometryImages() {
        return geoImages;
    }

    @Override
    public int depthTo() {
        return full ? depthTo : -1;
    }

    @Override
    public String startStage() {
        return full ? "begin" : "deferred";
    }

    @Override
    public double frameSeconds() {
        return dt;
    }

    @Override
    public Map<String, Integer> copySources() {
        return copies;
    }

    @Override
    public Map<String, float[]> clearValues() {
        return clears;
    }

    Map<String, double[]> uniformSnapshot() {
        return new LinkedHashMap<>(u);
    }
}
