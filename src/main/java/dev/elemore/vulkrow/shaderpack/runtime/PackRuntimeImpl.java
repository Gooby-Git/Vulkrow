package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.apiimpl.FrameHooks;
import dev.elemore.vulkrow.debug.DebugSwitches;
import dev.elemore.vulkrow.shaderpack.FrontEnd;
import dev.elemore.vulkrow.shaderpack.Json;
import dev.elemore.vulkrow.shaderpack.PackCapability;
import dev.elemore.vulkrow.shaderpack.PackSource;
import dev.elemore.vulkrow.shaderpack.StandardMacros;
import dev.elemore.vulkrow.shaderpack.graph.PackData;
import dev.elemore.vulkrow.shaderpack.graph.PackPlan;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.SceneTarget;
import net.vulkanmod.vulkan.texture.VulkanImage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Game-side work of the pack path (POST mode): loads Navidson off the render thread (front end + plan into
 * {@code <gameDir>/.vulkrow/pack/}), and at WORLD_END runs the plan's deferred/composite/final chain over the raster
 * picture on {@link VulkrowVkBackend}, inside {@link VulkanImage#endPassRunResume}. Any failure (memory refusal, a
 * Vulkan error, an exception) switches the path off for the session with ONE log line; the raster path continues.
 * Render thread only, except loading. UNVERIFIED until the game runs it.
 */
final class PackRuntimeImpl {

    /** {@code bound} = the pack's terrain displacement class (installed at join, render thread) */
    /** savedOptions + env go into every capture's meta, so an offline replay builds the pack as the game did */
    private record Loaded(PackData data, PackPlan plan, net.vulkanmod.render.chunk.cull.PackDisplacement.Bound bound, String savedOptions,
                          StandardMacros.Env env) {}

    /** the loaded pack's LOD program set (NONE: Vulkrow composites its own LOD shading after the pack) */
    static volatile StandardMacros.LodPath lodPath = StandardMacros.LodPath.NONE;

    private volatile CompletableFuture<Loaded> loading;
    private volatile Loaded loaded;
    private volatile boolean failed;
    private VulkrowVkBackend gpu;
    private PackLifecycle lc;
    private final GameInputs inputs = new GameInputs();
    private VulkanImage importedColour, importedDepth;
    private int hColour = -1, hDepth = -1;
    private volatile Path captureDir;
    private volatile boolean capturing;
    private String lastFolder;
    private Object lastDim;

    static void log(String s) {
        Initializer.LOGGER.info("Vulkrow pack: " + s);
    }

    String enable() {
        failed = false;
        if (loaded != null || loading != null)
            return "ok";
        Path pack = packPath();
        try {
            PackSource src = PackSource.open(pack);
            String refusal = PackCapability.preCheck(src); // only the Navidson-only safety switch refuses before the front end
            if (refusal != null) {
                failed = true;
                log(refusal);
                return "refused: " + refusal;
            }
            Path dump = Minecraft.getInstance().gameDirectory.toPath().resolve(".vulkrow/pack").resolve(pack.getFileName().toString());
            Path opt = pack.resolveSibling(pack.getFileName() + ".txt");
            // MC_MIPMAP_LEVEL is Minecraft's mipmap option when the pack is built (Iris reads it in its pipeline build)
            StandardMacros.Env.gameMipmap = Minecraft.getInstance().options.mipmapLevels().get();
            loading = CompletableFuture.supplyAsync(() -> {
                try {
                    String saved = Files.isRegularFile(opt) ? Files.readString(opt, StandardCharsets.UTF_8) : null;
                    long t0 = System.nanoTime();
                    // LOD programs (vista_* or dh_*) only while Vulkrow's LODs are on; -Dvulkrow.pack.lodPath=auto|dh|vista|none
                    StandardMacros.Env env = StandardMacros.Env.current().withLod(dev.elemore.vulkrow.lod.LodFeature.active(),
                            System.getProperty("vulkrow.pack.lodPath", "auto"));
                    log("macro environment " + env.gl().describe() + ", MC_MIPMAP_LEVEL " + env.mipmapLevel());
                    FrontEnd.PackResult r = FrontEnd.run(src, new FrontEnd.Config(env, saved, true, dump));
                    // the displacement class the GPU terrain cull reads under FULL (unknown pack = CPU path)
                    var bound = net.vulkanmod.render.chunk.cull.PackDisplacement.classify(src.name(), r.options == null ? null : r.options.values());
                    log(src.name() + ": terrain displacement " + bound.family() + " (" + bound.why() + ", curvature " + bound.curvature()
                            + ", bound " + bound.blocks() + " blocks, jitter " + bound.jitterPx() + " px)");
                    PackCapability.Verdict verdict = PackCapability.assess(src, r);
                    if (!verdict.loads())
                        throw new IllegalStateException("pack refused (" + src.name() + "): " + verdict.summary());
                    if (!verdict.warnings().isEmpty())
                        log(src.name() + ": loads with warnings: " + String.join("; ", verdict.warnings()));
                    PackData d = PackData.load(dump);
                    PackPlan p = PackPlan.build(d);
                    log("loaded " + d.name + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms, folders " + p.frames.keySet()
                            + ", " + p.errors() + " plan errors, LOD programs " + r.lodPath);
                    lodPath = r.lodPath;
                    return new Loaded(d, p, bound, saved, env);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, r -> {
                Thread t = new Thread(r, "Vulkrow pack loader");
                t.setDaemon(true);
                t.start();
            });
            log("loading " + pack + " (options " + (Files.isRegularFile(opt) ? opt.getFileName() : "defaults") + ")");
            return "ok";
        } catch (Exception e) {
            failed = true;
            log("cannot open " + pack + ": " + e);
            return "error: " + e;
        }
    }

    /**
     * forget the loaded (or loading) pack so the next {@link #enable} reads {@link #packPath} again.
     * A load still running finishes on its thread and is ignored (ensureLoaded only joins the current future).
     */
    void dropLoaded() {
        net.vulkanmod.render.chunk.cull.PackCullPolicy.packBound = null;
        loaded = null;
        loading = null;
    }

    static Path packPath() {
        String p = DebugSwitches.getOr(PackSwitches.PATH, "");
        if (!p.isBlank())
            return Path.of(p);
        return Minecraft.getInstance().gameDirectory.toPath().resolve("shaderpacks/Navidson");
    }

    boolean usable() {
        return !failed;
    }

    /** the pack has loaded (its block ids exist): the format may follow it */
    boolean loadedNow() {
        return loaded != null;
    }

    /**
     * the executor was built for the other mode
     * (FULL: terrain pipelines + expected geometry; post: neither) and the world pass imported the old terrain buffers:
     * drop both (as a world change does); the next pack frame rebuilds them for the new mode.
     */
    void formatChanged() {
        fullRanThisFrame = false;
        unload();
    }

    /** full mode can run this frame (startup format, loaded, healthy, terrain sub-switch on) */
    boolean fullReady() {
        return PackStartup.FULL && !failed && ensureLoaded() && DebugSwitches.on(PackSwitches.FULL_TERRAIN)
                && net.vulkanmod.vulkan.device.IndirectDrawCaps.useTerrainIndirect(); // FULL writes firstInstance indirect commands
    }

    private boolean fullRanThisFrame;

    void worldEnd() {
        if (worldFrame) { // the world pass's last segment
            worldEndFrame();
            return;
        }
        if (fullRanThisFrame) { // the full frame already presented before entities
            fullRanThisFrame = false;
            return;
        }
        frame(false);
    }

    void fullFrame() {
        fullRanThisFrame = frame(true);
    }

    private boolean ensureLoaded() {
        if (loaded != null)
            return true;
        CompletableFuture<Loaded> f = loading;
        if (f == null || !f.isDone())
            return false;
        try {
            Loaded joined = f.join();
            loaded = joined;
            net.vulkanmod.render.chunk.cull.PackCullPolicy.packBound = joined.bound(); // (a stale loader's result never gets here)
            PackIdMaps idMaps = PackIdMaps.of(loaded.data());
            PackStartup.blockIds = idMaps;
            // oldLighting / separateAo / block.properties layer.* (Iris WorldRenderingSettings): installed with
            // the ids, before the remesh below (or the format switch's) so every section is meshed with them
            PackMeshSettings.current = PackMeshSettings.of(loaded.data().pack).withAoLevel(aoLevelOf(currentDimension()));
            log("mesh settings: " + PackMeshSettings.current);
            DrawIds.entityIds = idMaps::entity; // was never installed (entityId -1 for every entity)
            DrawIds.itemIds = idMaps::item; // currentRenderedItemId (Iris WorldRenderingSettings.setItemIds)
            DrawIds.villagerConversionId = idMaps.entity("minecraft:zombie_villager_converting") != -1;
            cloudsOff = "off".equals(PackRuntime.cloudSetting(loaded.data().flag("clouds"))); // Iris: exact "off"
            if (cloudsReg == null) // Iris skips vanilla clouds under clouds=off (the pack draws its own)
                cloudsReg = dev.elemore.vulkrow.api.VulkrowSky.setCloudsSuppressed(l -> cloudsOff && PackRuntime.active());
            if (PackStartup.wantFullNow(true) != PackStartup.FULL) {
                // the pack runs in the other format (switched on mid-session, or the mode changed while it loaded):
                // switch at the next task drain (pipelines, statics, remesh with the ids just installed)
                log("block ids loaded (" + idMaps.size("block") + "): section format switch queued");
                PackRuntime.requestFormat();
            } else if (PackStartup.FULL) {
                // sections meshed before the ids existed carry mc_Entity -1: mesh everything again once
                log("block ids loaded (" + idMaps.size("block") + "): rebuilding sections");
                Minecraft.getInstance().execute(() -> Minecraft.getInstance().levelRenderer.allChanged());
            }
            return true;
        } catch (RuntimeException e) {
            fail("loading failed: " + (e.getCause() != null ? e.getCause() : e));
            return false;
        }
    }

    /** the dimension the game shows now ("minecraft:overworld" without a level) */
    private static String currentDimension() {
        var level = Minecraft.getInstance().level;
        return level != null ? level.dimension().location().toString() : "minecraft:overworld";
    }

    /** Iris ambientOcclusionLevel of the folder a dimension draws with (pack folder override ignored) */
    private float aoLevelOf(String dimension) {
        var plan = loaded.plan();
        var f = plan.frames.get(PackLifecycle.folderFor(plan, dimension));
        return f == null ? 1.0F : PackMeshSettings.aoLevel(f.directives);
    }

    /**
     * a folder with another ambientOcclusionLevel than the sections were meshed with (dimension
     * change, or the FOLDER debug switch): install it and mesh again, as Iris's WorldRenderingSettings change does
     * (IrisRenderingPipeline sets it per dimension; a changed value marks reloadRequired -> allChanged).
     */
    private void meshAoLevel(float level) {
        PackMeshSettings s = PackMeshSettings.current;
        if (s == null || s.aoLevel == level)
            return;
        PackMeshSettings.current = s.withAoLevel(level);
        log("mesh settings: " + PackMeshSettings.current);
        if (PackStartup.FULL)
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().levelRenderer.allChanged());
    }

    private Object itemIdsFor;
    /** on by default with the renderStage fix (see shadowWrites); -Dvulkrow.pack.voxelShadowEveryFrame=false = old reuse */
    static final boolean VOXEL_SHADOW_EVERY_FRAME = !"false".equals(System.getProperty("vulkrow.pack.voxelShadowEveryFrame"));
    private final Map<String, Boolean> shadowWrites = new java.util.HashMap<>();
    private Object shadowWritesFor;

    /**
     * a shadow program with storage images or SSBOs (Complementary's colored-light voxel_img, its world-space
     * reflection wsr_img, both cleared each frame) writes per-frame data in the shadow pass; reusing last frame's shadow
     * maps would skip those writes and leave the volumes empty (Iris: "packHasVoxelization", shadows rendered each frame).
     */
    private boolean shadowWrites(String folder) {
        if (shadowWritesFor != loaded) {
            shadowWritesFor = loaded;
            shadowWrites.clear();
        }
        return shadowWrites.computeIfAbsent(folder, f -> {
            for (var p : loaded.plan().frames.get(f).passes) {
                if (!"shadow".equals(p.stage) || p.unit == null)
                    continue;
                var u = loaded.data().units.get(p.unit);
                if (u == null)
                    continue;
                var r = u.reflection();
                if (!u.images().isEmpty() || (r.has("buffers") && r.getAsJsonArray("buffers").size() > 0))
                    return true;
            }
            return false;
        });
    }
    /** -Dvulkrow.pack.shadowReuseInputs=false = the matrix-only reuse rule (shadow maps reused while time moves) */
    static final boolean SHADOW_REUSE_INPUTS = !"false".equals(System.getProperty("vulkrow.pack.shadowReuseInputs"));
    private static final String[] NO_INPUTS = new String[0];
    private final Map<String, String[]> shadowInputs = new java.util.HashMap<>();
    private Object shadowInputsFor;

    /**
     * the uniforms the shadow and shadowcomp programs reference (reflection "referenced" members), minus the
     * shadow matrices the planner compares with its tolerance and the executor's per-draw values. Solas: shadow reads
     * frameTimeCounter (waving), shadowcomp frameCounter: rendered every frame, as Iris. Iris draws the shadow pass every frame; reusing a map whose
     * programs read a moved input (frameTimeCounter for waving leaves, caustics) shows an older frame. Cached per folder.
     */
    private String[] shadowInputs(String folder) {
        if (!SHADOW_REUSE_INPUTS)
            return NO_INPUTS;
        if (shadowInputsFor != loaded) {
            shadowInputsFor = loaded;
            shadowInputs.clear();
        }
        return shadowInputs.computeIfAbsent(folder, f -> {
            java.util.Set<String> names = new java.util.TreeSet<>();
            for (var p : loaded.plan().frames.get(f).passes) {
                if (!("shadow".equals(p.stage) || "shadowcomp".equals(p.stage)) || p.unit == null)
                    continue;
                var un = loaded.data().units.get(p.unit);
                if (un == null || !un.reflection().has("uniformBlock"))
                    continue;
                for (var e : un.reflection().getAsJsonObject("uniformBlock").getAsJsonArray("members")) {
                    var m = e.getAsJsonObject();
                    String n = m.get("name").getAsString();
                    // vulkrow_* (draw matrices, vertex decode, alpha test) and renderStage are per-draw executor values, not frame inputs
                    if (m.has("referenced") && m.get("referenced").getAsBoolean() && !n.startsWith("vulkrow_") && !n.equals("renderStage"))
                        names.add(n);
                }
            }
            names.removeAll(java.util.List.of("shadowModelView", "shadowModelViewInverse", "shadowProjection", "shadowProjectionInverse"));
            return names.toArray(String[]::new);
        });
    }

    /**
     * Iris builds its ShadowRenderer from the resolved ShadowSolid program (shadow_solid, else shadow): no such
     * program = a null source, culling state DEFAULT whatever {@code shadow.culling} says, no "voxelization"; with one,
     * "voxelization" = it has a geometry stage (setUsesImages has no caller in 12ea3bf). Returns {program found, geometry}.
     * Cached per folder.
     */
    private boolean[] shadowSolidSource(String folder) {
        if (shadowSourceFor != loaded) {
            shadowSourceFor = loaded;
            shadowSource.clear();
        }
        return shadowSource.computeIfAbsent(folder, f -> {
            String dir = f == null || f.equals("<root>") ? "" : f;
            for (String prog : new String[]{"shadow_solid", "shadow"}) {
                var u = loaded.data().raster(dir, prog);
                if (u != null && u.enabled && u.passed)
                    return new boolean[]{true, u.json.has("files") && u.json.getAsJsonObject("files").has("geometry")};
            }
            return new boolean[]{false, false};
        });
    }

    private final Map<String, boolean[]> shadowSource = new java.util.HashMap<>();
    private Object shadowSourceFor;
    private PackWorldExtras.CasterSwitches casterSwitches = PackWorldExtras.CasterSwitches.of(null, null, null, null);
    private double entityShadowMul = 1;
    /** this frame's terrain shadow cull (the entity casters reuse it when entityShadowDistanceMul is 1 or < 0) */
    private ShadowCull frameShadowCull;
    private String shadowCullFlag;
    private double shadowVoxelDistance, shadowRenderMul = -1;
    private boolean shadowGeometryStage;
    private final ShadowPlanner shadowPlanner = new ShadowPlanner();
    private int lastPlannedRebuilds = -1;
    private VulkanImage importedAtlas;
    private int hAtlas = -1;
    /** the import name of the block atlas (VulkrowVkBackend samples it mipmapped, as the reference setup draws terrain) */
    static final String BLOCK_ATLAS = "block atlas";

    private SceneTarget st;
    private String folder;
    private long cpu0;

    /** @return true when a frame was recorded */
    private boolean frame(boolean full) {
        String f0 = setup(full, false);
        if (f0 == null)
            return false;
        return rest(full, f0);
    }

    /** shared setup of every pack frame (imports, folder, copies/clears, inputs.update); null = no frame */
    private String setup(boolean full, boolean world) {
        if (failed)
            return null;
        if (!ensureLoaded())
            return null;
        if (PackRuntime.formatQueued) // a format switch lands at the next task drain: no post-mode frame for one frame
            return null;
        Renderer r = Renderer.getInstance();
        st = r.getMainPass().getSceneTarget();
        if (st == null) {
            fail("no scene target (main pass without one)");
            return null;
        }
        if (gpu == null) {
            gpu = new VulkrowVkBackend();
            VulkrowVkBackend g = gpu;
            dev.elemore.vulkrow.apiimpl.FrameProfiler.EXTRA = () -> g.times.last() + " | " + stats.last;
            lc = new PackLifecycle(gpu, (name, bytes) -> true); // MemoryGuard is asked per image inside VulkrowVkBackend
            lc.enable(loaded.data(), loaded.plan());
            lc.tracing = DebugSwitches.on(PackSwitches.LOG);
            lc.expectGeometry = PackStartup.FULL; // terrain pipelines even when a frame starts before its batches
        }
        VulkanImage colour = st.getColorAttachment(), depth = st.getDepthAttachment();
        if (colour != importedColour) {
            if (hColour >= 0)
                gpu.freeImage(hColour);
            hColour = gpu.importImage(colour, "scene colour");
            importedColour = colour;
        }
        if (depth != importedDepth) {
            if (hDepth >= 0)
                gpu.freeImage(hDepth);
            hDepth = gpu.importImage(depth, "scene depth");
            importedDepth = depth;
        }
        Minecraft mc = Minecraft.getInstance();
        String folder = DebugSwitches.getOr(PackSwitches.FOLDER, "auto");
        if (folder.equals("auto"))
            folder = lc.folderFor(mc.level != null ? mc.level.dimension().location().toString() : "minecraft:overworld");
        if (!loaded.plan().frames.containsKey(folder)) {
            fail("no program folder " + folder);
            return null;
        }
        // also log the dimension. A pack without a folder for a dimension (Solas has no world0, the overworld runs the root
        // programs) logs "folder <root>", which tells the test harness's lavapipe ledger nothing; the dimension id does. Keyed on both so a
        // dimension change that keeps the same folder still logs.
        Object dimLoc = mc.level != null ? mc.level.dimension().location() : null;
        if (!folder.equals(lastFolder) || dimLoc != lastDim) { // the ResourceLocation instance is stable per dimension: no per-frame string building
            log("folder " + folder + " dimension " + (dimLoc != null ? dimLoc : "minecraft:overworld"));
            if (lastDim != null && dimLoc != lastDim) { // Iris rebuilds its pipeline on a dimension change
                inputs.newPipeline();
                lc.newPipeline(); // render targets too, also when the folder stays the same
            }
            lastFolder = folder;
            lastDim = dimLoc;
            meshAoLevel(PackMeshSettings.aoLevel(loaded.plan().frames.get(folder).directives));
        }
        copies.clear();
        clears.clear();
        inputs.full = full;
        if (full) {
            // FULL: geometry + shadow + chain; the raster sky (already in the scene colour, terrain skipped) is the
            // background in colortex0; depthtex0 goes back into the scene depth for the raster draws after this
            if (DebugSwitches.on(PackSwitches.FULL_RASTER_SKY) && !world) // world pass: the sky is drawn later in the frame
                copies.put("colortex0", hColour);
            inputs.depthTo = DebugSwitches.on(PackSwitches.FULL_DEPTH_BACK) ? hDepth : -1;
            VulkanImage atlas = blockAtlas();
            if (atlas != null && atlas != importedAtlas) {
                if (hAtlas >= 0)
                    gpu.freeImage(hAtlas);
                hAtlas = gpu.importImage(atlas, BLOCK_ATLAS);
                importedAtlas = atlas;
            }
            inputs.geoImages.clear();
            if (hAtlas >= 0)
                inputs.geoImages.put("geo:tex", hAtlas);
        }
        supplyDynamicTextures(folder);
        if (!full && DebugSwitches.on(PackSwitches.POST_SCENE))
            copies.put("colortex0", hColour);
        if (!full && DebugSwitches.on(PackSwitches.POST_DEPTH))
            for (String dt : new String[]{"depthtex0", "depthtex1", "depthtex2"})
                copies.put(dt, hDepth);
        if (!full) {
            if (PackStartup.navidsonLayout(loaded.data().name)) { // these two are NAVIDSON's gbuffer layout (other packs get the plan's Iris clears)
                clears.put("colortex6", FLAT_MATERIAL);  // flat material: smooth 0, mask 0, full sky light
                clears.put("colortex4", FLAT_NORMAL);    // flat normal up
            }
            clears.put("shadowtex0", ONE);           // no shadow pass in post mode: everything lit
            clears.put("shadowtex1", ONE);
        }
        if (!full && !DebugSwitches.on(PackSwitches.POST_DEPTH))
            for (String dt : new String[]{"depthtex0", "depthtex1", "depthtex2"})
                clears.put(dt, ONE);
        double sunPath = 0;
        try {
            sunPath = Double.parseDouble(loaded.plan().frames.get(folder).directives.getOrDefault("sunPathRotation", "0").replaceAll("[fF]$", ""));
        } catch (NumberFormatException ignored) {
        }
        inputs.setCustom(loaded.data().pack.getAsJsonArray("customUniforms"));
        var dir = loaded.plan().frames.get(folder).directives;
        inputs.shadowDistance = SyntheticFullScene.parse(dir.get("shadowDistance"), IrisShadowMatrices.DEFAULT_DISTANCE);
        // the shadow camera (planes incl. Iris's -1 -> -/+ dhRenderDistance x 16) comes from Iris's MatrixUniforms
        // port only (IrisInputs.Directives via PackRuntime.irisDirectives); the old raw-plane copies here were never read
        // REVERSED_CULLING / CAN_DISABLE_WEATHER behaviour
        // Iris' shadow section culling (ShadowCull), built per frame in collectTerrain from these
        boolean[] src = shadowSolidSource(folder);
        shadowCullFlag = src[0] ? loaded.data().flag("shadow.culling") : null;
        shadowVoxelDistance = SyntheticFullScene.parse(dir.get("voxelDistance"), 0);
        shadowRenderMul = SyntheticFullScene.parse(dir.get("shadowDistanceRenderMul"), -1);
        shadowGeometryStage = src[1];
        boolean[] wx = PackRuntime.weatherSwitches(loaded.data().flag("weather"));
        PackRuntime.weatherOff = !wx[0];
        PackRuntime.weatherParticlesOff = !wx[1];
        PackRuntime.packVignette = PackRuntime.booleanDirective(loaded.data().flag("vignette"), false);
        PackRuntime.packUnderwaterOverlay = PackRuntime.booleanDirective(loaded.data().flag("underwaterOverlay"), false);
        // Iris PackDirectives sun / moon / stars / sky (default true) and clouds (MixinLevelRenderer_SunMoonToggle,
        // MixinOptions_CloudsOverride)
        PackRuntime.packSun = PackRuntime.booleanDirective(loaded.data().flag("sun"), true);
        PackRuntime.packSunPathRotation = (float) sunPath; // VulkrowPackSkyToggleM tilts vanilla's sun / moon / stars
        PackRuntime.packMoon = PackRuntime.booleanDirective(loaded.data().flag("moon"), true);
        PackRuntime.packStars = PackRuntime.booleanDirective(loaded.data().flag("stars"), true);
        PackRuntime.packSkyDisc = PackRuntime.booleanDirective(loaded.data().flag("sky"), true);
        PackRuntime.packClouds = PackRuntime.cloudSetting(loaded.data().flag("clouds"));
        PackRuntime.packFrustumCulling = PackRuntime.booleanDirective(loaded.data().flag("frustum.culling"), true);
        PackRuntime.packOcclusionCulling = PackRuntime.booleanDirective(loaded.data().flag("occlusion.culling"), true);
        // shadow casters (entities / block entities) and the vanilla blob shadows
        casterSwitches = PackWorldExtras.CasterSwitches.of(loaded.data().flag("shadowEntities"), loaded.data().flag("shadowPlayer"),
                // diagnostic (default unset = the pack's value): -Dvulkrow.pack.diag.shadowBlockEntities=false emulates the
                // gate's Iris 1.8.14-beta.1, which drew no block entities into the shadow map (fixed upstream in Iris 12ea3bf / #3403)
                System.getProperty("vulkrow.pack.diag.shadowBlockEntities", loaded.data().flag("shadowBlockEntities")),
                loaded.data().flag("shadowLightBlockEntities"));
        entityShadowMul = SyntheticFullScene.parse(dir.get("entityShadowDistanceMul"), 1);
        boolean hasShadow = false;
        for (var p0 : loaded.plan().frames.get(folder).passes)
            if (p0.id.startsWith("shadow:")) {
                hasShadow = true;
                break;
            }
        PackRuntime.packHasShadowPass = hasShadow;
        particleOrdering = dev.elemore.vulkrow.shaderpack.graph.PassGraph.particleOrdering(loaded.data()); // MIXED/BEFORE early particles
        inputs.shadowInterval = SyntheticFullScene.parse(dir.get("shadowIntervalSize"), 2);
        inputs.irisDirectives = PackRuntime.irisDirectives(dir, loaded.data().flag("oldHandLight")); // Iris's providers read them
        if (itemIdsFor != loaded) {
            itemIdsFor = loaded;
            PackIdMaps ids = PackIdMaps.of(loaded.data());
            inputs.itemIds = ids::item;
        }
        cpu0 = System.nanoTime();
        inputs.update(FrameHooks.context(), st.getWidth(), st.getHeight(), copies, clears, sunPath);
        this.folder = folder;
        return folder;
    }

    /** FULL terrain collection (+ shadow reuse planning) into inputs.geometry */
    private void collectTerrain() {
        {
            inputs.geometry.clear();
            inputs.geometryVersion++; // the list object is reused: tell the executor its content changed
            var c = FrameHooks.context().cameraPos();
            boolean shadow = DebugSwitches.on(PackSwitches.FULL_SHADOW);
            // C: reuse last frame's shadow maps while the shadow camera barely moved (bounded staleness)
            int maxStale = 0;
            try {
                maxStale = Integer.parseInt(DebugSwitches.getOr(PackSwitches.FULL_SHADOW_REUSE, "3").trim());
            } catch (NumberFormatException ignored) {
            }
            // a voxelising shadow pass (image / SSBO stores, cleared each frame) runs every frame and draws
            // every facing bucket, as in Iris (shadowWrites). -Dvulkrow.pack.voxelShadowEveryFrame=false restores the reuse.
            boolean voxel = shadowWrites(folder);
            ShadowPlanner.allFacings = voxel && VOXEL_SHADOW_EVERY_FRAME;
            if (voxel && VOXEL_SHADOW_EVERY_FRAME)
                maxStale = 0;
            // the ADVANCED / SAFE_ZONE section set follows the camera's view frustum, which the
            // reuse test (shadow matrices only) does not see: re-render every frame as Iris does
            ShadowCull cull = null;
            if (shadow) {
                Map<String, double[]> u = inputs.uniforms();
                double[] sv = u.get("shadowModelView"), gp = u.get("gbufferProjection"), gv = u.get("gbufferModelView");
                if (sv != null && gp != null && gv != null)
                    cull = ShadowCull.of(shadowCullFlag, shadowGeometryStage, inputs.shadowDistance, shadowVoxelDistance, shadowRenderMul,
                            ShadowCull.DEFAULT_USER_SHADOW_CHUNKS, net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0,
                            Mat.mul(gp, gv), ShadowPlanner.lightDir(sv));
                if (cull != null && (cull.mode == ShadowCull.Mode.ADVANCED || cull.mode == ShadowCull.Mode.SAFE_ZONE))
                    maxStale = 0;
            }
            boolean reuse = false;
            if (shadow) {
                Map<String, double[]> u = inputs.uniforms();
                // also re-render when a uniform the shadow programs read moved (time-driven waving / caustics)
                double[][] d = shadowPlanner.decide(u.get("shadowModelView"), u.get("shadowProjection"), maxStale, 2e-3,
                        lc.executor() == null || lc.rebuilds != lastPlannedRebuilds, u, shadowInputs(folder));
                lastPlannedRebuilds = lc.rebuilds;
                reuse = d[2][0] == 1;
                if (reuse) {
                    u.put("shadowModelView", d[0]);
                    u.put("shadowModelViewInverse", Mat.invert(d[0]));
                    u.put("shadowProjection", d[1]);
                    u.put("shadowProjectionInverse", Mat.invert(d[1]));
                }
            }
            if (lc.executor() != null)
                lc.executor().reuseShadow = reuse;
            frameShadowReuse = reuse && lc.executor() != null; // (packCull)
            net.vulkanmod.render.chunk.WorldRenderer wr = net.vulkanmod.render.chunk.WorldRenderer.getInstance();
            if (shadow && !reuse)
                net.vulkanmod.render.chunk.WorldRenderer.packShadowCull = cull;
            frameShadowCull = cull;
            wr.collectPackTerrain(inputs.geometry, c.x(), c.y(), c.z(), shadow && !reuse ? inputs.uniforms().get("shadowModelView") : null,
                    inputs.uniforms().get("shadowProjection"), inputs.shadowDistance);
            stats.mainDraws = wr.packMainDraws;
            stats.shadowSections = shadow && !reuse ? wr.packShadowSections : 0;
            stats.shadowReused = shadowPlanner.reused;
            stats.shadowDraws = shadow ? wr.packShadowDraws : 0;
            stats.batches = inputs.geometry.size();
        }
    }

    /**
     * the GPU cull of the main view's opaque terrain batches collectTerrain handed to the pack cull
     * (WorldRenderer.recordPackCull: records the dispatch and, only if that worked, points the batches at its output). The
     * pack's unjittered gbuffer matrices; the view size its jitter is measured in (the scene target, as inputs.update).
     */
    private final double[] packCullMvp = new double[16];
    /** this frame's shadow maps are reused (the executor skips the shadow passes) */
    private boolean frameShadowReuse;

    private void packCull() {
        // review: the default path does nothing here; nor does rw.cull=graph while the wiring is off
        if (!dev.elemore.vulkrow.frame.Rw.CULL || !net.vulkanmod.render.chunk.WorldRenderer.PACK_CULL_WIRED) return;
        Map<String, double[]> u = inputs.uniforms();
        double[] gp = u.get("gbufferProjection"), gv = u.get("gbufferModelView");
        var c = FrameHooks.context().cameraPos();
        net.vulkanmod.render.chunk.WorldRenderer.getInstance().recordPackCull(inputs.geometry, gp != null && gv != null ? Mat.mul(gp, gv, packCullMvp) : null,
                c.x(), c.y(), c.z(), st.getWidth(), st.getHeight(),
                // review: a shadow pass with no shadow: list of its own draws the MAIN terrain batches (FrameExecutor.batchesFor):
                // they must stay uncut whenever a shadow pass renders this frame
                DebugSwitches.on(PackSwitches.FULL_SHADOW) && !frameShadowReuse);
    }

    private void fillSkip(boolean full, String folder) {
        skip.clear();
        for (String s : DebugSwitches.getOr(PackSwitches.SKIP, "").split(","))
            if (!s.isBlank())
                skip.add(s.trim());
        if (full && !DebugSwitches.on(PackSwitches.FULL_SHADOW))
            for (var p0 : loaded.plan().frames.get(folder).passes)
                if (p0.id.startsWith("shadow:"))
                    skip.add(p0.id);
        if (full && !DebugSwitches.on(PackSwitches.FULL_TRANSLUCENT))
            skip.add("gbuffers_water:translucent");
    }

    private boolean rest(boolean full, String folder) {
        if (full)
            collectTerrain();
        fillSkip(full, folder);
        int present = DebugSwitches.on(PackSwitches.PRESENT) ? hColour : -1;
        String f = folder;
        if (stagesMode && captureDir != null) { // a stage set needs the world pass (its segments carry the hooks)
            log("capture refused: @stages needs the world pass (" + captureDir + ")");
            captureDir = null;
            dropCompanion("its stage set needs the world pass");
        }
        Path cap = captureDir;
        int rebuildsBefore = lc.rebuilds;
        boolean[] ok = {false};
        PackSlots.run(full ? dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_TERRAIN : dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_END, () -> {
            if (cap != null && lc.executor() != null)
                if (full)
                    lc.executor().onStage = st0 -> {
                        if (st0.equals(captureStage) && lc.executor().onStage != null) {
                            lc.executor().onStage = null;
                            startCapture(cap, f, true);
                        }
                    };
                else
                    lc.executor().afterInputs = () -> startCapture(cap, f, false);
            prepImported();
            if (full) packCull(); // outside any rendering scope, before the executor records the pack's draws
            ok[0] = lc.frame(inputs, f, present, skip);
            if (lc.executor() != null) {
                lc.executor().afterInputs = null;
                lc.executor().onStage = null;
            }
        });
        if (cap != null && lc.rebuilds == rebuildsBefore)
            captureDir = null;
        if (lc.rebuilds != rebuildsBefore && DebugSwitches.on(PackSwitches.LOG))
            log("built " + f + " at " + st.getWidth() + "x" + st.getHeight() + " (" + lc.executor().images.size() + " images)");
        stats.cpuNs += System.nanoTime() - cpu0;
        stats.frames++;
        stats.maybeLog(full);
        if (lc.state() == PackLifecycle.State.FAILED) {
            fail(lc.failure);
            return false;
        }
        return ok[0];
    }

    // ------------------------------------------------------------------------------------------------ world pass

    private WorldPass world;
    private WorldPassGame worldGame;
    private boolean worldFrame;
    private String worldFailed;
    private boolean worldSubst;
    private boolean worldScaleLogged;
    private static final float[] TRANSPARENT = {0, 0, 0, 0};
    private long worldLogNs;

    /** the world pass is wanted this frame: full mode ready, vulkrow.pack.world.split on, not failed, not Fabulous */
    private boolean worldWanted() {
        return worldFailed == null && DebugSwitches.on(PackSwitches.WORLD_SPLIT) && fullReady()
                && !Minecraft.useShaderTransparency(); // UNVERIFIED: check in G3b (Fabulous' own targets are not composed with the world pass)
    }

    /** WorldRenderEvents.START: segment 0 (clears + inputs) and the hooks go live; false = not a world-pass frame */
    boolean worldBegin() {
        worldFrame = false;
        if (world != null && world.failure() != null) // failed outside worldEndFrame (e.g. frame ended inside it)
            failWorld(world.failure());
        if (!worldWanted())
            return false;
        // interaction matrix rule 1: never together with render scale's world phase (render scale runs under packs, split is refused);
        // rule 8: never while ray tracing runs (only reached when the pack path is active)
        String refuse = dev.elemore.vulkrow.render.MainPassArbiter.worldPassRefusal(
                net.vulkanmod.vulkan.Renderer.getInstance().getMainPass() instanceof net.vulkanmod.vulkan.pass.DefaultMainPass d && d.inWorldPhase(),
                dev.elemore.vulkrow.rt.game.RtSwitch.ON);
        if (refuse != null) {
            if (dev.elemore.vulkrow.rt.game.RtSwitch.ON) {
                failWorld(refuse);
                return false;
            }
            // an open render-scale world phase only skips the world pass for THIS frame (one log line):
            // the phase follows the pack render scale and the first frames after a pack starts, so the pass comes back as
            // soon as the scale is Native instead of staying off for the whole session
            if (!worldScaleLogged) {
                worldScaleLogged = true;
                log(refuse + "; the world pass waits for render scale Native");
            }
            Substitution.setBit(Substitution.WORLD, false);
            return false;
        }
        String f = setup(true, true);
        if (f == null)
            return false;
        inputs.geometry.clear();
        inputs.geometryVersion++;
        inputs.depthTo = DebugSwitches.on(PackSwitches.FULL_DEPTH_BACK) ? hDepth : -1;
        fillSkip(true, f);
        // lc.begin
        // REBUILDS the executor on a size / folder change, and prepare() creates every pack image (creation barrier +
        // zeroing clear) and uploads its textures into the frame command buffer. It ran here with Vulkrow's main pass bound.
        // Now the rebuild, the world pass (re)creation and segment 0 share ONE endPassRunResume (no extra pass break).
        int present = DebugSwitches.on(PackSwitches.PRESENT) ? hColour : -1;
        boolean subst = DebugSwitches.on(PackSwitches.WORLD_SUBSTITUTE);
        int[] res = {0}; // 0 ok, 1 lifecycle refused, 2 world pass failed (reason in why[0]), 3 segment failed
        String[] why = {null};
        PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_START, () -> {
            FrameExecutor ex = lc.begin(inputs, f, present, skip);
            if (ex == null) {
                res[0] = 1;
                return;
            }
            if (world == null || world.executor() != ex || subst != worldSubst) {
                try {
                    dev.elemore.vulkrow.diag.FeatureFailures.inject("worldPass"); // test seam
                    if (worldGame == null)
                        worldGame = new WorldPassGame(gpu);
                    if (world != null) // the old world pass's imported draw textures are forgotten, not kept per rebuild
                        world.forgetTextures();
                    world = new WorldPass(ex, gpu, worldGame, worldGame, SubstitutionHook.rasterMods(), subst);
                } catch (RuntimeException e) {
                    res[0] = 2;
                    why[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
                    return;
                }
                worldSubst = subst;
            }
            ex.rasterOver = hColour;
            armStages(ex, f);
            WorldPass w0 = world;
            if (!lc.segment(() -> {
                prepImported();
                w0.begin(inputs);
            }))
                res[0] = 3;
        });
        if (res[0] == 1) {
            if (lc.state() == PackLifecycle.State.FAILED)
                fail(lc.failure);
            return false;
        }
        if (res[0] == 2) {
            failWorld(why[0]);
            return false;
        }
        WorldPass w = world;
        if (res[0] == 3) {
            failWorld(lc.failure != null ? lc.failure : "begin failed");
            return false;
        }
        if (w.substitutedBinds == 0 && w.executor().substitutedPipelines() == 0 && subst) { // first frame of this executor
            long t0 = System.nanoTime();
            int n = w.warm();
            log("world pass: " + n + " pipeline permutations warmed in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        }
        worldFrame = true;
        PackWorldExtras.frameBegin();
        SubstitutionHook.active = w;
        Substitution.setBit(Substitution.WORLD, true);
        return true;
    }

    /**
     * Iris draws an octagonal horizon prism with the position shader (= gbuffers_skybasic, stage SKY) at the start
     * of every world frame, unless the pack's {@code sky} directive is false or the dimension has no normal sky
     * (IrisRenderingPipeline.beginLevelRendering). Without it the band between vanilla's sky disc rim and the terrain
     * kept the clear colour (a fog-coloured stripe under the horizon in Complementary).
     */
    void worldHorizon() {
        if (!worldFrame || !DebugSwitches.on(PackSwitches.HORIZON) || loaded == null)
            return;
        if (!PackRuntime.booleanDirective(loaded.data().flag("sky"), true)) // Iris shouldRenderSkyDisc ("false" / "0")
            return;
        var level = Minecraft.getInstance().level;
        if (level == null || !(level.effects().skyType() == net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.NORMAL
                || level.dimensionType().hasSkyLight()))
            return;
        var ctx = dev.elemore.vulkrow.apiimpl.FrameHooks.context();
        float[] fog = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        try {
            PackHorizon.draw(ctx.viewMatrix(), ctx.projectionMatrix(), fog);
        } catch (RuntimeException e) {
            log("horizon draw failed (horizon off for this session): " + e);
            DebugSwitches.set(PackSwitches.HORIZON, "off");
        }
    }

    /** renderLevel after FogRenderer.levelFogColor (GameInputs.levelFogColor) */
    void levelFogColor() {
        inputs.levelFogColor(); // no-op before the first inputs; a map refilled later this frame reads RenderSystem itself
    }

    /** AFTER_SETUP, the terrain fog state (GameInputs.afterTerrainFog) */
    void afterTerrainFog() {
        inputs.afterTerrainFog();
    }

    /** AFTER_SETUP: the sky is drawn; a raster sky (not substituted) goes into colortex0, then the scene colour is cleared transparent */
    void worldAfterSky() {
        if (!worldFrame)
            return;
        WorldPass w = world;
        boolean skySubst = w.perClass.containsKey("sky_basic") && w.perClass.get("sky_basic")[0] > 0;
        PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_SKY, () -> lc.segment(() -> {
            prepImported();
            w.afterSky();
            if (!skySubst && DebugSwitches.on(PackSwitches.FULL_RASTER_SKY))
                w.executor().blitIn(hColour, "colortex0");
            w.executor().clearExternal(hColour, TRANSPARENT); // raster draws of the world pass land over transparent black
        }));
    }

    /** BEFORE_ENTITIES: terrain lists, then shadow .. gbuffers-solid (captures held), depthtex0 back to the scene depth */
    void worldOpaque() {
        if (!worldFrame)
            return;
        collectTerrain(); // also decides shadow-map reuse for this frame (executor.reuseShadow)
        WorldPass w = world;
        boolean back = DebugSwitches.on(PackSwitches.FULL_DEPTH_BACK);
        // entity / block entity shadow casters between the opaque shadow pass and capture:shadowtex1 (Iris)
        boolean casters = SHADOW_CASTERS && worldSubst && frameShadowCull != null
                && (casterSwitches.anyEntities() || casterSwitches.anyBlockEntities());
        boolean[] split = new boolean[1];
        PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_TERRAIN, () -> lc.segment(() -> {
            prepImported();
            packCull(); // the default FULL route (world pass): before the shadow .. gbuffers-solid draws record
            split[0] = w.opaque(inputs, casters);
            if (back && !split[0])
                w.executor().blitOut("depthtex0", hDepth); // raster remainder draws occlude against terrain
        }));
        if (split[0]) {
            var c = FrameHooks.context().cameraPos();
            float pt = FrameHooks.context().partialTick();
            ShadowCull terrain = frameShadowCull, ent = terrain;
            if (entityShadowMul != 1 && entityShadowMul >= 0) { // Iris: its own entity frustum (renderMul x entityShadowDistanceMul)
                Map<String, double[]> u = inputs.uniforms();
                ent = ShadowCull.of(shadowCullFlag, shadowGeometryStage, inputs.shadowDistance, shadowVoxelDistance, shadowRenderMul * entityShadowMul,
                        ShadowCull.DEFAULT_USER_SHADOW_CHUNKS, net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0,
                        Mat.mul(u.get("gbufferProjection"), u.get("gbufferModelView")), ShadowPlanner.lightDir(u.get("shadowModelView")));
            }
            ShadowCull entCull = ent;
            PackWorldExtras.CasterSwitches sw = casterSwitches;
            try {
                w.shadowCasters(inputs, () -> PackWorldExtras.drawEntityCasters(entCull, sw, c.x(), c.y(), c.z(), pt),
                        () -> PackWorldExtras.drawBlockEntityCasters(sw, c.x(), c.y(), c.z(), pt));
            } catch (RuntimeException e) {
                w.failNow("shadow casters: " + e);
            }
            PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_TERRAIN, () -> lc.segment(() -> {
                prepImported();
                w.opaqueTail(inputs);
                if (back)
                    w.executor().blitOut("depthtex0", hDepth);
            }));
        }
        checkLc();
    }

    /** switches (default on): -Dvulkrow.pack.shadowCasters=off / -Dvulkrow.pack.hand=off restore the old behaviour */
    static final boolean SHADOW_CASTERS = !"off".equals(System.getProperty("vulkrow.pack.shadowCasters")),
            PACK_HAND = !"off".equals(System.getProperty("vulkrow.pack.hand"));

    /**
     * the solid hand (Iris HandRenderer.renderSolid at beginTranslucents): depthtex2 := depth first (a segment),
     * then the hands through gbuffers_hand with Vulkrow's pass open. Called before deferred (translucent layer, or END when no
     * translucent layer came).
     */
    private void worldSolidHand(WorldPass w, dev.elemore.vulkrow.frame.MainGraph.Slot slot) {
        if (!PACK_HAND || !worldSubst || w.phase() != WorldPass.Phase.OPAQUE)
            return;
        PackSlots.run(slot, () -> lc.segment(() -> {
            prepImported();
            w.handCapture(inputs);
        }));
        try {
            float pt = FrameHooks.context().partialTick();
            w.hand(inputs, () -> PackWorldExtras.drawHands(true, pt));
        } catch (RuntimeException e) {
            w.failNow("hand: " + e);
        }
    }

    /** the translucent hand (Iris HandRenderer.renderTranslucent at the end of renderLevel, before final) */
    private void worldTranslucentHand(WorldPass w) {
        if (!PACK_HAND || !worldSubst || w.phase() != WorldPass.Phase.TRANSLUCENT)
            return;
        try {
            float pt = FrameHooks.context().partialTick();
            w.hand(inputs, () -> PackWorldExtras.drawHands(false, pt));
        } catch (RuntimeException e) {
            w.failNow("hand: " + e);
        }
    }

    /** the first translucent terrain layer: held captures, deferred, gbuffers-translucent; later draws use translucent programs */
    void worldTranslucent() {
        if (!worldFrame || world.phase() != WorldPass.Phase.OPAQUE)
            return;
        WorldPass w = world;
        worldSolidHand(w, dev.elemore.vulkrow.frame.MainGraph.Slot.TRANSLUCENT_TERRAIN);
        // a capture request is taken here too (deferred runs in this segment, composite in worldEndFrame).
        // With the world pass on by default in FULL mode, only rest() (no world pass) consumed
        // captureDir: every capture answered "ok" and was never written, and the next request was refused.
        Path cap = captureDir;
        PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.TRANSLUCENT_TERRAIN, () -> lc.segment(() -> {
            prepImported();
            FrameExecutor ex = armCapture(w, cap);
            try {
                w.translucent(inputs);
            } finally {
                if (stageRun == null)
                    ex.onStage = null;
            }
        }));
        checkLc();
    }

    /** the stage a capture is taken at (-Dvulkrow.pack.captureStage, default deferred; composite = after water) */
    static final String CAPTURE_STAGE = System.getProperty("vulkrow.pack.captureStage", "deferred");

    /** world-pass segments: take a pending capture when {@link #CAPTURE_STAGE} begins in this segment */
    private FrameExecutor armCapture(WorldPass w, Path cap) {
        FrameExecutor ex = w.executor();
        String f = folder;
        if (cap != null && stageRun == null && !stagesMode)
            ex.onStage = st0 -> {
                if (st0.equals(captureStage) && ex.onStage != null && captureDir == cap) {
                    ex.onStage = null;
                    startCapture(cap, f, true);
                }
            };
        return ex;
    }

    /** END: composite, final, raster-over, present; hooks off */
    void worldEndFrame() {
        if (!worldFrame)
            return;
        WorldPass w = world;
        if (w.phase() == WorldPass.Phase.OPAQUE) // no translucent layer this frame: the solid hand before end()'s deferred
            worldSolidHand(w, dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_END);
        worldTranslucentHand(w);
        Path cap = captureDir;
        PackSlots.run(dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_END, () -> lc.segment(() -> {
            prepImported();
            FrameExecutor ex = armCapture(w, cap);
            try {
                w.end(inputs);
                if (stageRun != null) // the state after final, then the set's manifest
                    stagesEnd(ex);
            } finally {
                if (stageRun == null)
                    ex.onStage = null;
            }
        }));
        if (cap != null && captureDir == cap && !stagesMode) // the stage never came this frame: drop the request, do not wedge
            captureDir = null;
        worldFrame = false;
        SubstitutionHook.active = null;
        Substitution.setBit(Substitution.WORLD, false);
        DrawIds.weather = false;
        DrawIds.reset();
        stats.cpuNs += System.nanoTime() - cpu0;
        stats.frames++;
        stats.maybeLog(true);
        long now = System.nanoTime();
        if (now - worldLogNs > 2_000_000_000L) {
            worldLogNs = now;
            DebugSwitches.publish(PackSwitches.WORLD_REPORT, w.report());
        }
        checkLc();
        if (w.failure() != null)
            failWorld(w.failure());
    }

    boolean worldFrameActive() {
        return worldFrame;
    }

    /** the loaded pack's particle ordering (PassGraph.particleOrdering), AFTER until a pack frame was set up */
    String particleOrdering = "AFTER";

    private void checkLc() {
        if (lc != null && lc.state() == PackLifecycle.State.FAILED) {
            worldFrame = false;
            SubstitutionHook.active = null;
            Substitution.setBit(Substitution.WORLD, false);
            fail(lc.failure);
        }
    }

    /** degraded mode: the world pass is off for the session, full mode continues terrain-only (order); ONE log line */
    private void failWorld(String why) {
        if (worldFailed != null)
            return;
        worldFailed = why;
        if (world != null)
            world.abort();
        worldFrame = false;
        SubstitutionHook.active = null;
        Substitution.setBit(Substitution.WORLD, false);
        // ONE line in the feature-failure format (grep "Vulkrow: .* failed (" finds it; listed in failures{})
        dev.elemore.vulkrow.diag.FeatureFailures.record("worldPass", new IllegalStateException(why),
                "world pass OFF for this session, terrain-only full mode continues");
    }

    // reused per frame (no per-frame maps in the hook)
    private final Map<String, Integer> copies = new LinkedHashMap<>();
    private final Map<String, float[]> clears = new LinkedHashMap<>();
    private final Set<String> skip = new HashSet<>();
    private static final float[] FLAT_MATERIAL = {0, 0, 1, 0}, FLAT_NORMAL = {0, 1, 0, 0}, ONE = {1, 1, 1, 1};
    final FrameStats stats = new FrameStats();

    /** CPU cost of the pack frame and the terrain/shadow counts, published every 2 s (vulkrow.pack.cpu) and in -Dvulkrow.profile */
    static final class FrameStats {
        long cpuNs, frames, lastLog = System.nanoTime();
        int mainDraws, shadowSections, shadowDraws, batches, shadowReused;
        String last = "no samples yet";

        void maybeLog(boolean full) {
            long now = System.nanoTime();
            if (now - lastLog < 2_000_000_000L || frames == 0)
                return;
            last = String.format("pack cpu ms/frame %.3f (%s, %d frames)%s", cpuNs / 1e6 / frames, full ? "full" : "post", frames,
                    full ? String.format(" terrain draws %d, shadow sections %d draws %d, batches %d, shadow maps reused %d", mainDraws, shadowSections,
                            shadowDraws, batches, shadowReused) : "");
            String pcl = full && dev.elemore.vulkrow.frame.Rw.CULL ? net.vulkanmod.render.chunk.WorldRenderer.getInstance().packCullLine() : null;
            if (pcl != null) last += ", " + pcl;
            DebugSwitches.publish(PackSwitches.CPU, last);
            cpuNs = 0;
            frames = 0;
            lastLog = now;
        }
    }

    static VulkanImage blockAtlas() {
        try {
            var tex = Minecraft.getInstance().getTextureManager().getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS);
            var gl = net.vulkanmod.gl.VkGlTexture.getTexture(tex.getId());
            return gl == null ? null : gl.getVulkanImage();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * the block atlas (imported, sampled by the pack's terrain and substituted programs) in a sampling
     * layout before a segment records descriptors naming it: an atlas upload earlier in the frame leaves it in
     * TRANSFER_DST (compare-and-skip when it is already SHADER_READ_ONLY). Segments run inside endPassRunResume with the
     * world pass's attachments closed: outside every render pass.
     */
    private void prepImported() {
        if (gpu != null && hAtlas >= 0)
            gpu.prepareSample(hAtlas);
        if (gpu != null) // a mod's dynamic texture may have been uploaded (TRANSFER_DST) earlier in the frame
            for (int[] d : dynImported.values())
                gpu.prepareSample(d[0]);
        if (lc != null && lc.executor() != null)
            lc.executor().dynamicSamplers = dynSamplers;
    }

    // ------------------------------------------------------------------------------------------------ dynamic textures

    /** plan folder -> the mod textures (customTexture.x = ns:dynamic/...) its passes sample */
    private final Map<String, List<String>> dynFor = new HashMap<>();
    /** resource -> {backend handle, identity hash of the imported VulkanImage} */
    private final Map<String, int[]> dynImported = new HashMap<>();
    private final Set<String> dynConsumers = new HashSet<>();
    private Loaded dynLoaded;

    /**
     * (lead: Navidson's Tempest clouds, haze, storm gloom and snow cover never reached Vulkrow's pack path):
     * Iris binds {@code customTexture.<s> = <ns>:dynamic/<name>} to the texture the mod registered in the texture manager.
     * Vulkrow's VulkrowTextures only create the GPU image once something consumes it, and the pack path never registered as a
     * consumer, so every such sampler read the neutral 1x1 (Navidson: nvTempestOn = 0). Now: a consumer per sampled id
     * while the pack is loaded, the image imported into the backend ("dyn:<id>" in the inputs), and an executor rebuild
     * when an id first appears or its image is recreated (passes cache their descriptor bindings).
     */
    private void supplyDynamicTextures(String folder) {
        if (loaded == null || gpu == null)
            return;
        if (dynLoaded != loaded) {
            releaseDynamicTextures();
            dynLoaded = loaded;
        }
        List<String> ids = dynFor.computeIfAbsent(folder, f -> {
            List<String> l = new ArrayList<>();
            var fr = loaded.plan().frames.get(f);
            if (fr != null)
                for (var p : fr.passes)
                    for (Map<String, Object> r : p.reads)
                        if ("dynamic".equals(r.get("kind")) && r.get("resource") instanceof String res && !l.contains(res))
                            l.add(res);
            return l;
        });
        boolean changed = false;
        for (String res : ids) {
            net.minecraft.resources.ResourceLocation rl = net.minecraft.resources.ResourceLocation.tryParse(res);
            if (rl == null)
                continue;
            if (!dynConsumers.contains(res) && dev.elemore.vulkrow.apiimpl.DynamicTextures.addConsumer(rl, 1))
                dynConsumers.add(res); // the mod may register its texture after the pack loaded: retried every frame
            VulkanImage vi = dev.elemore.vulkrow.apiimpl.DynamicTextures.image(rl);
            int[] have = dynImported.get(res);
            if (vi == null) {
                if (have != null) {
                    gpu.freeImage(have[0]);
                    dynImported.remove(res);
                    changed = true;
                }
                continue;
            }
            int id = System.identityHashCode(vi);
            if (have != null && have[1] == id)
                continue;
            if (have != null)
                gpu.freeImage(have[0]);
            dynImported.put(res, new int[]{gpu.importImage(vi, "dynamic " + res), id});
            String sk = dev.elemore.vulkrow.apiimpl.DynamicTextures.samplerKind(rl);
            if (sk != null)
                dynSamplers.put(res, sk);
            changed = true;
        }
        for (Map.Entry<String, int[]> e : dynImported.entrySet())
            inputs.geoImages.put("dyn:" + e.getKey(), e.getValue()[0]);
        if (changed && lc != null && lc.executor() != null) { // descriptor bindings are cached per pass: build them again
            log("dynamic textures now " + dynImported.keySet() + ": pack executor rebuilt to bind them");
            lc.unload();
        }
    }

    /** sampler kind per imported dynamic texture, handed to every executor (prepImported) */
    private final Map<String, String> dynSamplers = new HashMap<>();

    private void releaseDynamicTextures() {
        for (String res : dynConsumers) {
            var rl = net.minecraft.resources.ResourceLocation.tryParse(res);
            if (rl != null)
                dev.elemore.vulkrow.apiimpl.DynamicTextures.addConsumer(rl, -1);
        }
        dynConsumers.clear();
        if (gpu != null)
            for (int[] d : dynImported.values())
                gpu.freeImage(d[0]);
        // the inputs outlive the backend (pack A -> B reload, off -> on): a stale "dyn:" handle must not reach the
        // next pack's executor before its own import (a handle of the closed backend, or another image's in the new one)
        inputs.geoImages.keySet().removeIf(k -> k.startsWith("dyn:"));
        dynImported.clear();
        dynSamplers.clear();
        dynFor.clear();
        dynLoaded = null;
    }

    private void fail(String why) {
        failed = true;
        worldFrame = false;
        SubstitutionHook.active = null;
        Substitution.setBit(Substitution.WORLD, false);
        PackRuntime.deactivate();
        log("pack path OFF for this session: " + why);
        if (lc != null)
            lc.disable();
        PackRuntime.requestFormat(); // no 36-byte sections without a running pack (mid-frame here: queued)
    }

    private int pipelineResets;

    /**
     * what a dimension change does to the pack (Iris rebuilds the whole pipeline,
     * Vulkrow {@link #unload} + {@link GameInputs#newPipeline}), without a dimension change. Render thread, between frames.
     */
    String resetPipeline() {
        unload();
        inputs.newPipeline();
        pipelineResets++;
        log("pipeline reset " + pipelineResets + " (executor closed, uniform side restarted)");
        return "ok reset " + pipelineResets;
    }

    void unload() {
        if (world != null) {
            world.abort();
            world.forgetTextures();
        }
        world = null;
        worldFrame = false;
        SubstitutionHook.active = null;
        Substitution.setBit(Substitution.WORLD, false);
        if (lc != null)
            lc.unload();
        if (gpu != null) {
            if (hColour >= 0)
                gpu.freeImage(hColour);
            if (hDepth >= 0)
                gpu.freeImage(hDepth);
        }
        hColour = hDepth = -1;
        importedColour = importedDepth = null;
    }

    /** Vulkan.cleanUp (device idle; the frame command buffer may be gone): release everything, record nothing */
    void shutdown() {
        if (world != null)
            world.dropForShutdown();
        disable();
    }

    void disable() {
        try {
            unload();
        } finally { // review #1: a failing unload must not skip the executor and backend release
            disableRest();
        }
    }

    /** shaders.properties clouds=off of the loaded pack (vanilla clouds suppressed while the pack runs) */
    private static volatile boolean cloudsOff;
    private static Object cloudsReg;

    private void disableRest() {
        cloudsOff = false;
        PackRuntime.packClouds = null; // the player's cloud mode again
        if (lc != null)
            lc.disable();
        if (gpu != null)
            gpu.close();
        dev.elemore.vulkrow.apiimpl.FrameProfiler.EXTRA = null;
        gpu = null;
        lc = null;
        // handles of the closed backend: a reload made a new backend but kept the atlas handle (no re-import:
        // same VulkanImage) and WorldPassGame imported draw textures into the OLD backend
        hAtlas = -1;
        importedAtlas = null;
        worldGame = null;
        lastFolder = null;
        lastDim = null;
        PackHorizon.close();
        releaseDynamicTextures();
        log("disabled: pack images, pipelines and buffers freed (deferred)");
        if (dev.elemore.vulkrow.diag.ImageTrace.ON) // the frees land when the frame slots come round: report then
            net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addFrameOp(() -> net.vulkanmod.vulkan.memory.MemoryManager.getInstance()
                    .addFrameOp(() -> log("after disable: " + dev.elemore.vulkrow.diag.ImageTrace.report())));
    }

    // ------------------------------------------------------------------------------------------------ capture

    synchronized String requestCapture(Path dir) {
        // a per-request stage in the directory name, "<name>@<stage>.vulkrowframe" (e.g. @gbuffers-translucent =
        // after deferred, before the water / translucent gbuffers; @composite = after them); else -Dvulkrow.pack.captureStage
        String fn = dir.getFileName() == null ? "" : dir.getFileName().toString();
        int at = fn.lastIndexOf('@');
        String st = at < 0 ? CAPTURE_STAGE : fn.substring(at + 1).replace(".vulkrowframe", "");
        // "<name>@<stage>+<img>,<img>.vulkrowframe" captures only those images (a key equal to <img> or <img>#<half>,
        // or starting with <img> when it ends in '*'): a FULL capture of Complementary at 1280x720 is over the 512 MiB bound
        String only = "";
        int plus = st.indexOf('+');
        if (plus >= 0) {
            only = st.substring(plus + 1);
            st = st.substring(0, plus);
        }
        boolean multi = st.equals("stages"); // every stage boundary of ONE frame into one stage set
        if (!multi && !FrameExecutor.STAGES.contains(st))
            return "refused: unknown stage '" + st + "' (one of " + FrameExecutor.STAGES + " or stages)";
        List<String> onlyList = only.isEmpty() ? List.of() : List.of(only.split(","));
        // ONE stage set and ONE single-stage capture of the SAME frame (the test harness pins the gate shot's stage set and
        // its probe capture to one pack frame): the second request joins the pending first as its companion; the stage set's
        // hook takes the single capture at its stage (same state the single request would have read), its bytes counted in the
        // stage set's budget. Anything else while a request is pending or running is refused as before.
        if (!capturing && !companionBusy && captureDir != null && companionDir == null && stagesMode != multi) {
            if (multi) { // the pending single becomes the companion, the stage set the request
                companionDir = captureDir;
                companionStage = captureStage;
                companionOnly = captureOnly;
                stagesMode = true;
                captureStage = CAPTURE_STAGE;
                captureOnly = onlyList;
                captureDir = dir;
            } else {
                companionDir = dir;
                companionStage = st;
                companionOnly = onlyList;
            }
            return "ok (same frame as the pending " + (multi ? "single capture" : "stage set") + ")";
        }
        if (capturing || captureDir != null || companionBusy)
            return "refused: a capture is in progress";
        stagesMode = multi;
        captureStage = multi ? CAPTURE_STAGE : st;
        captureOnly = onlyList;
        captureDir = dir;
        return "ok";
    }

    /** a single capture taken by the stage set of the same frame (null: none pending) */
    private volatile Path companionDir;
    private volatile String companionStage = CAPTURE_STAGE;
    private volatile List<String> companionOnly = List.of();
    /** a companion capture's readback / writer is still running (the next request waits for it) */
    private volatile boolean companionBusy;

    /** the pending companion was not taken (no world pass, stage set refused): forget it, say so */
    private void dropCompanion(String why) {
        Path c = companionDir;
        if (c != null) {
            companionDir = null;
            log("capture dropped: " + c + " (" + why + ")");
        }
    }

    /** the stage the pending capture is taken at */
    private volatile String captureStage = CAPTURE_STAGE;
    /** the images the pending capture keeps (empty = all) */
    private volatile List<String> captureOnly = List.of();

    /** {@code key} is one of the requested images (exact, a "#half" of it, or a prefix ending in '*'); empty = all */
    static boolean captureWants(List<String> only, String key) {
        if (only.isEmpty())
            return true;
        for (String o : only) {
            if (o.endsWith("*") ? key.startsWith(o.substring(0, o.length() - 1)) : key.equals(o) || key.startsWith(o + "#"))
                return true;
        }
        return false;
    }

    /**
     * what an offline replay needs to build the pack exactly as the game did (packReplay reads
     * these): the options text, the macro environment, the executor, the jar (name + sha256: identifies the capturing build for
     * the replay floor). Runs on the capture writer thread.
     */
    static void captureMeta(Map<String, String> meta, Loaded lo, Path dir) {
        if (lo != null) {
            if (lo.savedOptions() != null)
                meta.put("packOptions", lo.savedOptions());
            if (lo.env() != null) {
                meta.put("env.gl", lo.env().gl().id());
                meta.put("env.lod", String.valueOf(lo.env().vista()));
                meta.put("env.lodPrefer", lo.env().lodPrefer());
                meta.put("env.mipmap", String.valueOf(lo.env().mipmapLevel()));
            }
        }
        meta.put("executor", dev.elemore.vulkrow.frame.Rw.PACK_EXEC ? "graph" : "legacy");
        String fn = dir.getFileName() == null ? "" : dir.getFileName().toString();
        meta.put("label", fn.replaceAll("[@.].*$", ""));
        try {
            Path jar = Path.of(PackRuntimeImpl.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            meta.put("jar", jar.getFileName().toString());
            if (Files.isRegularFile(jar)) {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                try (var in = Files.newInputStream(jar)) {
                    byte[] b = new byte[1 << 16];
                    for (int r; (r = in.read(b)) > 0; )
                        md.update(b, 0, r);
                }
                meta.put("jarSha256", java.util.HexFormat.of().formatHex(md.digest()));
            }
        } catch (Exception | LinkageError e) {
            meta.put("jar", "unknown (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** reads back the images the chain starts from (after copies and clears) and writes one .vulkrowframe, off-thread */
    private void startCapture(Path dir, String folder, boolean full) {
        FrameExecutor ex = lc.executor();
        String stage = captureStage;
        capturing = true;
        gpu.barrier(0, "TRANSFER_WRITE", "TRANSFER_READ"); // the copies and clears just recorded finish before the readback
        captureDir = null;
        Map<String, Integer> want = captureSet(ex, full, captureOnly);
        long bytes = captureBytes(want);
        if (bytes > FrameCapture.MAX_BYTES) {
            log("capture refused: " + (bytes >> 20) + " MiB exceeds " + (FrameCapture.MAX_BYTES >> 20) + " MiB");
            capturing = false;
            return;
        }
        captureImages(ex, dir, folder, full, stage, want, () -> capturing = false);
    }

    /** the images one single capture reads (FULL: every target half + image volumes the request wants; post: the fixed set) */
    private static Map<String, Integer> captureSet(FrameExecutor ex, boolean full, List<String> only) {
        Map<String, Integer> want = new LinkedHashMap<>();
        if (full) {
            // FULL mode, before "deferred": every target the gbuffers/shadow passes produced, in the half a replay from
            // "deferred" uploads into, so packReplay -Pcapture re-runs the deferred + composite chain on REAL gbuffers
            // every target half under its exact key (a pair's other half holds last frame's history) + image.* volumes
            for (String k : new java.util.TreeSet<>(ex.images.keySet()))
                if (!k.startsWith("dummy:") && !k.startsWith("custom:") && !k.startsWith("geo:") && !k.equals("output")
                        && captureWants(only, k))
                    want.put(k, ex.images.get(k));
        } else
            for (String n : new String[]{"colortex0", "colortex3", "colortex4", "colortex6", "depthtex0", "depthtex1", "depthtex2", "shadowtex0", "shadowtex1"}) {
                Integer h = ex.images.get(n + "#main");
                if (h == null)
                    h = ex.images.get(n);
                if (h != null)
                    want.put(n, h);
            }
        return want;
    }

    /** decoded bytes (16 per texel) of a capture set */
    private long captureBytes(Map<String, Integer> want) {
        long bytes = 0;
        for (Integer h : want.values()) {
            var d = gpu.desc(h);
            bytes += 16L * d.width() * d.height() * d.depth();
        }
        return bytes;
    }

    /** reads {@code want} back now (the caller recorded the barrier) and writes one .vulkrowframe off-thread; {@code done} at the end */
    private void captureImages(FrameExecutor ex, Path dir, String folder, boolean full, String stage, Map<String, Integer> want,
                               Runnable done) {
        Map<String, float[]> images = new java.util.concurrent.ConcurrentHashMap<>();
        Map<String, int[]> extents = new LinkedHashMap<>();
        Map<String, double[]> uniforms = inputs.uniformSnapshot();
        Map<String, Map<String, double[]>> batchBlocks = full ? ex.batchUniformDump() : Map.of(); // diagnostic
        AtomicInteger left = new AtomicInteger(want.size());
        int w = inputs.width(), h = inputs.height();
        String packName = loaded.data().name;
        Loaded lo = loaded;
        for (Map.Entry<String, Integer> e : want.entrySet()) {
            var d = gpu.desc(e.getValue());
            extents.put(e.getKey(), new int[]{d.width(), d.height(), d.depth()});
            gpu.readbackAsync(e.getValue(), px -> {
                images.put(e.getKey(), px);
                if (left.decrementAndGet() == 0) {
                    Thread t = new Thread(() -> {
                        try {
                            FrameCapture fc = new FrameCapture(packName, folder, "game", full
                                    ? "VulkrowDebug.capturePackFrame, FULL mode: real targets before " + stage
                                    : "VulkrowDebug.capturePackFrame, post mode (raster colour/depth, flat material)",
                                    w, h, full ? stage : "deferred", inputs.frameSeconds(), uniforms, images, extents);
                            captureMeta(fc.meta, lo, dir);
                            fc.write(dir);
                            if (!batchBlocks.isEmpty()) { // the first batch's uniform block per geometry pass, as the GPU reads it
                                StringBuilder sb = new StringBuilder("{");
                                batchBlocks.forEach((pid, mm) -> {
                                    if (sb.length() > 1) sb.append(',');
                                    sb.append('"').append(pid.replace("\"", "'")).append("\":{");
                                    int[] n = {0};
                                    mm.forEach((k, v) -> {
                                        if (n[0]++ > 0) sb.append(',');
                                        sb.append('"').append(k).append("\":").append(java.util.Arrays.toString(v));
                                    });
                                    sb.append('}');
                                });
                                java.nio.file.Files.writeString(dir.resolve("batch-uniforms.json"), sb.append('}').toString());
                            }
                            log("capture written: " + dir);
                        } catch (Exception ex2) {
                            log("capture failed: " + ex2);
                        } finally {
                            done.run();
                        }
                    }, "Vulkrow pack capture");
                    t.setDaemon(true);
                    t.start();
                }
            });
        }
        if (want.isEmpty())
            done.run();
    }

    // ------------------------------------------------------------------------------------------------ sets

    /** the pending request is a stage set ("<name>@stages[+img,...]") */
    private volatile boolean stagesMode;
    /** the stage set being recorded this frame (render thread; null between sets) */
    private StageRun stageRun;
    /** decoded bytes (16 per texel) one stage set may hold: 2 x the single-capture bound (default 1024 MiB); the rest is "skipped" */
    static final long STAGES_MAX_BYTES = 2 * FrameCapture.MAX_BYTES;

    /** one frame's stage set (stages.json) */
    private static final class StageRun {
        final Path dir;
        final String folder, pack;
        final List<String> only;
        final List<Map<String, Object>> events = new ArrayList<>(), skipped = new ArrayList<>();
        final Map<String, Object> targets = new java.util.TreeMap<>();
        List<Map<String, Object>> passes = List.of();
        final java.util.concurrent.ExecutorService writer = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Vulkrow stage capture");
            t.setDaemon(true);
            return t;
        });
        int seq, prev = -1, outstanding, width, height;
        long used;
        boolean ended, done;
        String failure;
        /** the single capture of the same frame, taken at {@link #companionStage} (null: none / taken) */
        Path companion;
        String companionStage;
        List<String> companionOnly = List.of();

        StageRun(Path dir, String folder, String pack, List<String> only) {
            this.dir = dir;
            this.folder = folder;
            this.pack = pack;
            this.only = only;
        }
    }

    /** world frame start: a pending @stages request starts recording on this executor (every stage change is an event) */
    private void armStages(FrameExecutor ex, String folder) {
        if (stageRun != null) { // the last set's frame never reached the end segment: close it as it is
            StageRun old = stageRun;
            stageRun = null;
            synchronized (old) {
                old.failure = "frame ended before the end segment";
                old.ended = true;
                finishStages(old);
            }
        }
        Path cap = captureDir;
        if (cap == null || !stagesMode || capturing)
            return;
        captureDir = null;
        capturing = true;
        StageRun r = new StageRun(cap, folder, loaded.data().name, captureOnly);
        r.width = inputs.width();
        r.height = inputs.height();
        if (companionDir != null) { // the single capture of this frame rides on the set's stage hook
            r.companion = companionDir;
            r.companionStage = companionStage;
            r.companionOnly = companionOnly;
            companionDir = null;
            companionBusy = true;
        }
        stageRun = r;
        ex.onStage = st -> stageEvent(ex, r, st);
    }

    /** the frame's last event ("end" = after final) and the manifest once every image is written */
    private void stagesEnd(FrameExecutor ex) {
        StageRun r = stageRun;
        stageRun = null;
        ex.onStage = null;
        stageEvent(ex, r, "end");
        synchronized (r) {
            r.passes = ex.passWrites();
            r.ended = true;
            finishStages(r);
        }
    }

    /**
     * one event = the state BEFORE {@code stage} ("end": after final). The first event of the frame holds every target half
     * and depth image (the frame's inputs: last frame's history), later events only what the passes since the previous event
     * may have written ({@link FrameExecutor#keysWritten}). Copies are recorded in-stream between a full barrier before (the
     * last pass's writes visible) and one after (the next pass's writes wait for the copy); decoded off the render thread.
     */
    private void stageEvent(FrameExecutor ex, StageRun r, String stage) {
        if (r.ended) // a set closed early (armStages): its hook may still sit on an executor
            return;
        if (r.companion != null && stage.equals(r.companionStage))
            companionCapture(ex, r);
        int si = stage.equals("end") ? FrameExecutor.STAGES.size() : FrameExecutor.STAGES.indexOf(stage);
        Set<String> keys = new java.util.TreeSet<>();
        if (r.prev < 0) {
            for (String k : ex.images.keySet())
                if (!k.startsWith("dummy:") && !k.startsWith("custom:") && !k.startsWith("geo:") && !k.equals("output")
                        && !k.startsWith("shadow")) // shadow maps: last frame's, captured after the shadow stage instead
                    keys.add(k);
        } else
            keys.addAll(ex.keysWritten(r.prev, si));
        keys.removeIf(k -> !captureWants(r.only, k));
        r.prev = si;
        String sub = String.format(java.util.Locale.ROOT, "%03d-%s", r.seq, stage);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("seq", r.seq++);
        ev.put("name", stage);
        ev.put("dir", sub);
        Map<String, Integer> want = new LinkedHashMap<>();
        for (String k : keys) {
            Integer h = ex.images.get(k);
            if (h == null)
                continue;
            var d = gpu.desc(h);
            long b = 16L * d.width() * d.height() * d.depth();
            if (r.used + b > STAGES_MAX_BYTES) {
                r.skipped.add(Json.obj("event", stage, "image", k, "reason", "budget " + (STAGES_MAX_BYTES >> 20) + " MiB"));
                continue;
            }
            r.used += b;
            want.put(k, h);
            r.targets.putIfAbsent(k.split("#", 2)[0], Json.obj("format", d.vkFormat(), "w", d.width(), "h", d.height(),
                    "mips", d.mips() > 1));
        }
        ev.put("images", new ArrayList<>(want.keySet()));
        Map<String, double[]> uniforms = inputs.uniformSnapshot();
        int w = inputs.width(), h0 = inputs.height();
        double fs = inputs.frameSeconds();
        Map<String, float[]> images = new java.util.concurrent.ConcurrentHashMap<>();
        Map<String, int[]> extents = new LinkedHashMap<>();
        synchronized (r) {
            r.events.add(ev);
            r.outstanding++;
        }
        Runnable write = () -> r.writer.submit(() -> {
            try {
                new FrameCapture(r.pack, r.folder, "game", "stage set event: state before " + stage, w, h0, stage, fs,
                        uniforms, images, extents).write(r.dir.resolve(sub));
            } catch (Exception e) {
                synchronized (r) {
                    r.failure = sub + ": " + e;
                }
            }
            synchronized (r) {
                r.outstanding--;
                finishStages(r);
            }
        });
        if (want.isEmpty()) {
            write.run();
            return;
        }
        gpu.barrier(0, "ANY", "ANY");
        AtomicInteger left = new AtomicInteger(want.size());
        for (Map.Entry<String, Integer> e : want.entrySet()) {
            var d = gpu.desc(e.getValue());
            extents.put(e.getKey(), new int[]{d.width(), d.height(), d.depth()});
            gpu.readbackAsync(e.getValue(), px -> {
                images.put(e.getKey(), px);
                if (left.decrementAndGet() == 0)
                    write.run();
            });
        }
        gpu.barrier(0, "ANY", "ANY");
    }

    /**
     * the companion single capture at the state before its stage (what a single request at that stage reads), in
     * the same frame as the set; its bytes count against the set's budget ({@link #STAGES_MAX_BYTES}), so the frame's capture
     * cost stays bounded; over budget = not written (logged; the waiter reports the missing frame.json).
     */
    private void companionCapture(FrameExecutor ex, StageRun r) {
        Path dir = r.companion;
        String stage = r.companionStage;
        r.companion = null;
        Map<String, Integer> want = captureSet(ex, true, r.companionOnly);
        long bytes = captureBytes(want);
        if (bytes > FrameCapture.MAX_BYTES || r.used + bytes > STAGES_MAX_BYTES) {
            log("capture refused: " + dir + " " + (bytes >> 20) + " MiB over the bound (single " + (FrameCapture.MAX_BYTES >> 20)
                    + " MiB, stage set " + (STAGES_MAX_BYTES >> 20) + " MiB with " + (r.used >> 20) + " MiB used)");
            companionBusy = false;
            return;
        }
        r.used += bytes;
        gpu.barrier(0, "ANY", "ANY");
        captureImages(ex, dir, r.folder, true, stage, want, () -> companionBusy = false);
        gpu.barrier(0, "ANY", "ANY");
    }

    /** writes stages.json once the frame ended and every event is on disk (caller holds r's lock) */
    private void finishStages(StageRun r) {
        if (r.ended && r.companion != null) { // its stage never ran in this frame
            log("capture dropped: " + r.companion + " (stage " + r.companionStage + " did not run in the stage set's frame)");
            r.companion = null;
            companionBusy = false;
        }
        if (!r.ended || r.outstanding > 0 || r.done)
            return;
        r.done = true;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema", "vulkrow.stages.v1");
        m.put("side", "vulkrow");
        m.put("pack", r.pack);
        m.put("folder", r.folder);
        m.put("width", r.width);
        m.put("height", r.height);
        m.put("events", r.events);
        m.put("targets", r.targets);
        m.put("passes", r.passes);
        m.put("skipped", r.skipped);
        m.put("budgetMiB", STAGES_MAX_BYTES >> 20);
        if (r.failure != null)
            m.put("failure", r.failure);
        try {
            Files.createDirectories(r.dir);
            Files.writeString(r.dir.resolve("stages.json"), Json.write(m), StandardCharsets.UTF_8);
            log("stage set written: " + r.dir + " (" + r.events.size() + " events, " + (r.used >> 20) + " MiB, " + r.skipped.size()
                    + " skipped" + (r.failure != null ? ", " + r.failure : "") + ")");
        } catch (Exception e) {
            log("stage set failed: " + e);
        } finally {
            r.writer.shutdown();
            capturing = false;
        }
    }
}
