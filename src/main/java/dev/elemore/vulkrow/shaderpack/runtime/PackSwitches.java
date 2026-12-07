package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.debug.DebugSwitches;
import dev.elemore.vulkrow.debug.DebugSwitches.Switch;

/**
 * The pack path's runtime switches. All default OFF / inert: with none of them set the jar behaves.
 * Each sub-step has its own switch so a test run can bisect inside one session (VulkrowDebug.set).
 */
public final class PackSwitches {

    public static final String ENABLED = "vulkrow.pack.enabled";
    public static final String MODE = "vulkrow.pack.mode";
    public static final String PATH = "vulkrow.pack.path";
    public static final String FOLDER = "vulkrow.pack.folder";
    public static final String POST_SCENE = "vulkrow.pack.post.scene";
    public static final String POST_DEPTH = "vulkrow.pack.post.depth";
    public static final String PRESENT = "vulkrow.pack.present";
    public static final String SKIP = "vulkrow.pack.skip";
    public static final String LOG = "vulkrow.pack.log";
    public static final String GPU_TIMES = "vulkrow.pack.gpuTimes";
    public static final String CPU = "vulkrow.pack.cpu";
    public static final String SUBST_OBSERVE = "vulkrow.pack.substitution.observe";
    public static final String SUBST_REPORT = "vulkrow.pack.substitution";
    public static final String RASTER_MODS = "vulkrow.pack.raster.mods";
    // world pass (both default on in FULL mode; substitute needs split; inert without a FULL pack)
    public static final String WORLD_SPLIT = "vulkrow.pack.world.split";
    public static final String WORLD_SUBSTITUTE = "vulkrow.pack.world.substitute";
    public static final String WORLD_REPORT = "vulkrow.pack.world";
    // FULL-mode sub-steps (bisecting; all runtime-safe)
    public static final String FULL_TERRAIN = "vulkrow.pack.full.terrain";
    public static final String FULL_SHADOW = "vulkrow.pack.full.shadow";
    public static final String FULL_TRANSLUCENT = "vulkrow.pack.full.translucent";
    public static final String FULL_RASTER_SKY = "vulkrow.pack.full.rasterSky";
    public static final String FULL_DEPTH_BACK = "vulkrow.pack.full.depthBack";
    public static final String FULL_SHADOW_REUSE = "vulkrow.pack.full.shadowReuse";
    public static final String HORIZON = "vulkrow.pack.horizon";
    /** a trigger (any new value): the pack pipeline is rebuilt like a dimension change rebuilds it (test harness only) */
    public static final String RESET_PIPELINE = "vulkrow.pack.resetPipeline";

    private static volatile boolean registered;

    private PackSwitches() {}

    public static void registerAll() {
        if (registered)
            return;
        synchronized (PackSwitches.class) {
            if (registered)
                return;
            DebugSwitches.register(new Switch(ENABLED, "off", "Navidson pack path on/off (default off: the raster path only)",
                    DebugSwitches.BOOL, v -> PackRuntime.setEnabled(DebugSwitches.on(ENABLED))));
            DebugSwitches.register(new Switch(MODE, "post", "post = the pack's deferred/composite/final over the raster picture; full = the pack draws the world (shadow + gbuffers, 36-byte sections); auto = full for a pack chosen in the options (Iris). Applied at runtime (sections remeshed), no restart",
                    DebugSwitches.oneOf("post", "full", "auto"), PackRuntime::modeChanged));
            DebugSwitches.register(new Switch(PATH, "", "pack folder (empty = <gameDir>/shaderpacks/Navidson); a change reloads the pack",
                    null, v -> PackRuntime.reload()));
            DebugSwitches.register(new Switch(FOLDER, "auto", "program folder: auto (from the dimension) or world0 / world-1 / world1 / world2 / <root>",
                    null, v -> "ok"));
            DebugSwitches.register(new Switch(POST_SCENE, "on", "post mode: raster scene colour -> colortex0 (off: colortex0 cleared to the fog colour)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(POST_DEPTH, "on", "post mode: raster scene depth -> depthtex0/1/2 (off: far plane)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(PRESENT, "on", "copy the pack output into the scene colour (off: the chain runs, the raster picture stays)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(SKIP, "", "comma-separated pass ids not executed (bisecting), e.g. composite6,composite7",
                    null, v -> "ok"));
            DebugSwitches.register(new Switch(LOG, "off", "one line per pack frame event (rebuilds, failures)", DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(GPU_TIMES, "no samples yet", "READ-ONLY: per-pass GPU ms/frame of the pack path, 2 s average (VulkrowDebug.get)",
                    v -> "read-only (published by the renderer)", null));
            DebugSwitches.register(new Switch(CPU, "no samples yet", "READ-ONLY: pack frame CPU ms and full-mode draw / shadow section counts, 2 s average",
                    v -> "read-only (published by the renderer)", null));
            DebugSwitches.register(new Switch(FULL_TERRAIN, "on", "full mode: terrain through Navidson (off: raster terrain + post mode for that frame on)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(FULL_SHADOW, "on", "full mode: the shadow pass (off: shadow maps stay cleared = lit)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(FULL_TRANSLUCENT, "on", "full mode: gbuffers_water for translucent terrain (off: no water/glass)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(FULL_RASTER_SKY, "on", "full mode: the raster sky is copied into colortex0 before gbuffers (off: the pack's clear colour)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(FULL_DEPTH_BACK, "on", "full mode: depthtex0 is copied into the scene depth so raster entities/particles/hand occlude correctly",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(FULL_SHADOW_REUSE, "3", "full mode: reuse the shadow maps up to N frames while the shadow camera barely moves (0 = render every frame)",
                    v -> v.trim().matches("\\d+") ? null : "a frame count", v -> "ok"));
            DebugSwitches.register(new Switch(HORIZON, "on", "Iris' horizon prism drawn with the pack's gbuffers_skybasic before the sky (off: the band under the horizon keeps the clear colour)",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(SUBST_OBSERVE, "off", "Count every pipeline bind by what program substitution would do (no rendering change); report in vulkrow.pack.substitution",
                    DebugSwitches.BOOL, v -> {
                        Substitution.setBit(Substitution.OBS, DebugSwitches.on(SUBST_OBSERVE));
                        if (!Substitution.OBSERVE)
                            Substitution.reset();
                        return "ok";
                    }));
            DebugSwitches.register(new Switch(SUBST_REPORT, "", "READ-ONLY: shader -> class [layout] x binds since observe was switched on (refreshed on get)",
                    v -> "read-only", null));
            DebugSwitches.register(new Switch(RASTER_MODS, "", "comma-separated mod namespaces whose draws stay raster (bisecting substitution)",
                    null, v -> "ok"));
            DebugSwitches.register(new Switch(WORLD_SPLIT, "on", "World pass step 1 (full mode; default on, as Iris the pack draws the whole world): the frame is recorded around vanilla's world draws (sky, terrain at BEFORE_ENTITIES, deferred at the translucent layer, composite/final at END); raster world draws are composited over the pack output",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(WORLD_SUBSTITUTE, "on", "World pass step 2 (default on) (needs " + WORLD_SPLIT + "): world draws whose class the pack serves are drawn by the pack's gbuffers program into its targets instead of the vanilla shader",
                    DebugSwitches.BOOL, v -> "ok"));
            DebugSwitches.register(new Switch(WORLD_REPORT, "no samples yet", "READ-ONLY: world pass per frame: binds substituted / raster, draws, attachment switches, pipelines, draws per class",
                    v -> "read-only (published by the renderer)", null));
            // per substituted draw / id run ids + renderStage as bound, for N world frames (inert unless armed)
            DebugSwitches.register(new Switch(DrawTrace.SWITCH, "0", "Record the next N (0..10) world frames' substituted draws and id runs: "
                    + "entityId / blockEntityId / currentRenderedItemId / renderStage / held* decoded from the bound uniform bytes; report in "
                    + DrawTrace.REPORT + " (a changed value re-arms)", null, DrawTrace::arm));
            DebugSwitches.register(new Switch(DrawTrace.REPORT, "off", "READ-ONLY: the last " + DrawTrace.SWITCH + " recording",
                    v -> "read-only (published by the renderer)", null));
            DebugSwitches.register(new Switch(RESET_PIPELINE, "", "Any new value rebuilds the pack pipeline exactly like a dimension change "
                    + "(executor closed: every pack image and SSBO freed, the next frame starts with Iris's full clear; custom uniforms, smoothing, Previous and the pack clock restart), "
                    + "Iris's PipelineManager.destroyPipeline + preparePipeline. Inert in play (nothing sets it)",
                    null, v -> PackRuntime.resetPipeline()));
            registered = true;
        }
    }
}
