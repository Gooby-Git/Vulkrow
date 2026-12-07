package dev.elemore.vulkrow.frame;

/**
 * REWRITE workflow v2: every rewritten path keeps the old one behind a switch as a reference oracle
 * until the deletion sweep. {@code -Dvulkrow.rw=graph|legacy} picks the default
 * for every part; {@code -Dvulkrow.rw.<part>=graph|legacy} overrides one part (cheap per-pass granularity). The launch value is read
 * once at class load (never a per-frame property read); {@link #set} flips a part at runtime for the oracle compare.
 * <p>
 * Parts so far: {@code nort} (wiring v1 of the No-RT world passes, {@link #NORT}; NOT flipped by the global
 * switch), {@code lod} ({@link #LOD}), {@code ext} (api-4 work as slot extension passes, {@link #EXT}), {@code slots} (segment slots, see {@link #SLOTS}), {@code main} (the frame owner, scene + swapchain imports, the Blaze3D immediate pass, the
 * present copy on the graph; legacy = DefaultMainPass's own CLEAR pass and swapchain copy).
 */
public final class Rw {
    private Rw() {}

    /**
     * the frame is begun and ended by the frame graph ({@code frame.vk.MainFrame}). Read once per frame at its
     * start; {@link #set} flips it between frames.
     */
    public static volatile boolean MAIN = graph("main");

    /**
     * segment slots. Vulkrow's own out-of-pass work at a world stage (its FrameHooks subscribers, the GPU terrain
     * cull's two WorldRenderer points) records in the slot's graph segment: one suspend / resume of the foreign scope per slot
     * (render.MainSlots). Legacy: every subscriber and cull point breaks the scope itself. Needs {@link #MAIN}.
     */
    public static volatile boolean SLOTS = graph("slots");

    /**
     * api-4 out-of-pass work ({@code VulkrowGpuDevice.runOutsideMainPass}, its main colour copy) made by a MOD's hook
     * at a world stage records in that stage's graph slot, as the slot's EXTENSION pass {@code ext@<slot>} when it is the
     * slot's first out-of-pass work (Vulkrow's own subscribers' first outside part too). Hook order and the api-4 upload routes
     * are unchanged. Legacy: a mod's runOutsideMainPass breaks the scope itself, and the slot's first work records after the
     * slot's entry instead of as its extension pass (same command stream). Needs {@link #SLOTS}.
     */
    public static volatile boolean EXT = graph("ext");

    /**
     * the shader-pack executor's out-of-pass segments (PackRuntimeImpl through shaderpack.runtime.PackSlots)
     * record in the graph slot of their world stage. Legacy: each segment breaks the scope itself. Needs {@link #SLOTS}.
     */
    public static volatile boolean PACK = graph("pack");

    /**
     * executor switch: the shader pack's composite-style chains (consecutive fullscreen passes of one stage) run
     * through the frame graph executor (shaderpack.runtime.PackChainGraph: graph barriers, the graph opens each pass's scope).
     * Legacy (the oracle, and the DEFAULT until a train flips it): FrameExecutor's own SyncPlan barriers and backend scopes.
     * Only {@code -Dvulkrow.rw.packexec=graph} turns it on (the global {@code -Dvulkrow.rw} does not).
     */
    public static volatile boolean PACK_EXEC = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.packexec", "legacy").trim());

    /**
     * the No-RT tier's sky and post chains (nav.NavRuntime) are passes of the main frame graph (slots NAV_SKY /
     * NAV_POST: one executor, one timestamp service, plan cached with the main plan). Legacy: their own executors, recorded
     * through runOutsideMainPass. Needs {@link #SLOTS}.
     */
    public static volatile boolean NAV = graph("nav");
    /**
     * the UI split (MainGraph ui / ui.composite). When a consumer needs a UI-free world picture (frame generation,
     * HDR output; {@code -Dvulkrow.ui.split=on} forces it for tests) the GUI from the hotbar layer on draws into {@code ui.color} and
     * one composite puts it over the scene colour. Legacy: never split (the GUI always draws onto the scene colour, the direct
     * path, which is also the graph's choice while nothing needs the split). Needs {@link #MAIN}.
     */
    public static volatile boolean UI = graph("ui");
    /** consumers that need the split this frame (FG / HDR register here); forced on by -Dvulkrow.ui.split=on */
    public static volatile int uiSplitConsumers = "on".equalsIgnoreCase(System.getProperty("vulkrow.ui.split", "off").trim()) ? 1 : 0;

    /**
     * Distant Terrain draws through the LOD lane (lod.frame.LodLaneGraph: indirect-count draws, one shared Hi-Z,
     * one composite, meshing as graph passes) recorded in the AFTER_OPAQUE_TERRAIN slot; PACK mode hands the compacted lists
     * to the pack. Legacy: LodRenderer's api-4 path (the image oracle). A frame the lane cannot take (no D32F world depth,
     * a late composite, an error) falls back to legacy by itself.
     */
    public static volatile boolean LOD = graph("lod");

    /**
     * the No-RT tier's world light (shadow.resolve / up over the legacy cascades, gi, ssr,
     * light.resolve) plus nort.encode / nort.composite run as passes of the main frame graph at AFTER_OPAQUE_TERRAIN /
     * AFTER_TRANSLUCENT (nav.NortWorld), and the legacy terrain relight (LightFrame) and water re-shade (WaterFrame) step
     * aside for those frames. Legacy (DEFAULT until the train decides): the api-4 deferred frames only. Only an explicit
     * {@code -Dvulkrow.rw.nort=graph} (or {@link #set}) turns it on: the global {@code -Dvulkrow.rw} does not. Needs {@link #NAV}.
     */
    public static volatile boolean NORT = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.nort", "legacy").trim());

    /**
     * pipeline creation through the one pipeline service (gpu.pipe.PipelineService: one key, one shared
     * VkPipelineCache + versioned file per device, reference-counted pipelines and GPL parts, creation counters). Creators moved so
     * far: the No-RT / nav pipelines (frame.vk.NavPipelines). Read when a creator object is made (not per frame): a flip applies to
     * the next NavPipelines. Legacy (DEFAULT): each NavPipelines owns its own cache, file and pipelines. Only an explicit
     * {@code -Dvulkrow.rw.pipes=graph} (or {@link #set}) turns it on: the global {@code -Dvulkrow.rw} does not.
     */
    public static volatile boolean PIPES = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.pipes", "legacy").trim());

    /**
     * Blaze3D pipelines bind their one descriptor set as a push-descriptor set (net.vulkanmod.vulkan.shader.B3dBinds.Push:
     * vkCmdPushDescriptorSet per draw, UBO ring offsets in the descriptor) instead of VulkanMod's per-pipeline per-frame pools rewritten at draw
     * time (B3dBinds.Legacy). Read when a pipeline's set layout is made (not per frame); needs the device's pushDescriptor (1.4 core) and a set
     * within maxPushDescriptors, else that pipeline stays legacy. Legacy (DEFAULT). Only {@code -Dvulkrow.rw.binds=graph} turns it on: the global
     * {@code -Dvulkrow.rw} does not.
     */
    public static final boolean BINDS = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.binds", "legacy").trim());

    /**
     * the render-resolution world on the main graph (MainGraph {@code world} / {@code upscale} / {@code world.after}:
     * render and display size classes declared in the plan; the upscale node). Slice 1 covers the non-temporal frames (bilinear
     * upscale, no velocity, no shader pack); other frames keep the legacy world phase by themselves. Legacy (DEFAULT until a
     * train decides): DefaultMainPass.beginWorld / endWorld swap SceneTarget's image sets and TemporalRuntime records the upscale.
     * Only {@code -Dvulkrow.rw.scale=graph} (or {@link #set}) turns it on: the global {@code -Dvulkrow.rw} does not. Needs {@link #MAIN}.
     */
    public static volatile boolean SCALE = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.scale", "legacy").trim());

    /**
     * GPU culling of terrain section records as frame-graph passes (dev.elemore.vulkrow.cull: SectionCull's pass 1
     * against the previous Hi-Z pyramid, the pyramid build, the retest against this frame's depth; barriers come from the graph's
     * declared accesses). Slice 1 is the offline graph + replay ({@code sectionCullReplay}); no game path reads it yet. Legacy
     * (DEFAULT until a train decides): net.vulkanmod.render.chunk.cull.TerrainCull with its own barriers, the oracle.
     * Only {@code -Dvulkrow.rw.cull=graph} (or {@link #set}) turns it on: the global {@code -Dvulkrow.rw} does not.
     */
    public static volatile boolean CULL = "graph".equalsIgnoreCase(System.getProperty("vulkrow.rw.cull", "legacy").trim());

    /**
     * The oracle compare's time hold: two shots of one frozen pose must match, but per-frame time inputs kept moving them apart. While held:
     * <ul>
     * <li>shader packs: frameCounter / frameTimeCounter do not advance, frameTime is 1/60 s;</li>
     * <li>No-RT: the atmosphere's frame-index dither offset is 0 (legacy and graph), the nav sky wall clock (realTime) is 0, the
     * graph lighting's frame index (GI checkerboard + seed) is 0, the easings / adaptations step by their largest dt
     * ({@link #heldDt});</li>
     * <li>temporal upscaler: the jitter phase stays at index 0 (switching hold drops its history), FSR's frame time is its cap;</li>
     * <li>Distant Terrain: the shader clock is 0, the crossfade dither step is 0 (screen-stable);</li>
     * <li>vanilla: the real-time partial tick is 1.0 (VulkrowHoldPartialTickM), LevelRenderer.tick does nothing (VulkrowHoldLevelTicksM).</li>
     * </ul>
     * Default off: runtime switch {@link #HOLD_KEY}, launch {@code -Dvulkrow.rw.hold=on}. Never on in play.
     */
    public static volatile boolean HOLD = on(System.getProperty(Rw.HOLD_KEY, "off"));
    public static final String HOLD_KEY = "vulkrow.rw.hold";

    /**
     * a per-frame noise / dither index ({@code frame}): 0 while held. Under a temporal upscaler a stepping index
     * never lets the history settle (vulkrowrw-lod-vt No-RT pose: 4444 px graph-vs-graph from the LOD crossfade dither alone).
     */
    public static long heldFrame(long frame) {
        return HOLD ? 0L : frame;
    }

    /**
     * the step of a wall-clock easing / adaptation (auto exposure, eye brightness, eased weather, FSR's frame
     * time): while held a fixed {@code heldSeconds} (the caller's clamp, so a held pose still converges fast), else the measured
     * {@code dtSeconds}. The settled value is then a function of the frame count, not of how long each frame took (a shot frame
     * on lavapipe takes seconds).
     */
    public static float heldDt(float dtSeconds, float heldSeconds) {
        return HOLD ? heldSeconds : dtSeconds;
    }

    private static boolean on(String v) {
        v = v.trim();
        return v.equals("on") || v.equals("true") || v.equals("1");
    }

    private static volatile boolean switchesRegistered;

    /** registers {@code vulkrow.rw.hold} with the runtime switch registry (VulkrowDebug.set / get / list call this) */
    public static void registerSwitches() {
        if (switchesRegistered) return;
        synchronized (Rw.class) {
            if (switchesRegistered) return;
            dev.elemore.vulkrow.debug.DebugSwitches.register(new dev.elemore.vulkrow.debug.DebugSwitches.Switch(HOLD_KEY, HOLD ? "on" : "off",
                    "REWRITE oracle compare: hold per-frame time inputs still (pack frameCounter/frameTime/frameTimeCounter, atmosphere dither) so two frames of a frozen pose match",
                    dev.elemore.vulkrow.debug.DebugSwitches.BOOL, v -> {
                        boolean was = HOLD;
                        HOLD = on(v);
                        if (was != HOLD) dev.elemore.vulkrow.temporal.TemporalFrame.invalidateHistory(); // the jitter phase jumps; no history from the other phase
                        return "ok";
                    }));
            switchesRegistered = true;
        }
    }

    // Rw.set used to write the part flags directly, but SLOTS / EXT / PACK / NAV / UI / LOD / NORT are
    // read many times inside one frame (MainSlots arm vs dispatch, PackSlots, NavRuntime): a flip landing mid-frame mixed both
    // paths in one frame. set() now writes these pending values and frameStart() (render thread, Renderer.beginFrame) publishes them.
    private static volatile boolean pMain = MAIN, pSlots = SLOTS, pExt = EXT, pPack = PACK, pPackExec = PACK_EXEC, pNav = NAV, pUi = UI, pLod = LOD, pNort = NORT, pPipes = PIPES,
            pScale = SCALE, pCull = CULL;

    /** render thread, once at the start of every frame (Renderer.beginFrame): a pending {@link #set} takes effect here */
    public static void frameStart() {
        MAIN = pMain;
        SLOTS = pSlots;
        EXT = pExt;
        PACK = pPack;
        PACK_EXEC = pPackExec; // read by every runStages of a frame
        NAV = pNav;
        UI = pUi;
        LOD = pLod;
        NORT = pNort;
        PIPES = pPipes;
        SCALE = pScale;
        CULL = pCull;
    }

    /** runtime flip of one part (any thread; takes effect at the next frame start, {@link #frameStart}) */
    public static String set(String part, boolean graph) {
        switch (part) {
            case "main" -> pMain = graph;
            case "slots" -> pSlots = graph;
            case "ext" -> pExt = graph;
            case "pack" -> pPack = graph;
            case "packexec" -> pPackExec = graph;
            case "nav" -> pNav = graph;
            case "lod" -> pLod = graph;
            case "nort" -> pNort = graph;
            case "pipes" -> pPipes = graph;
            case "scale" -> pScale = graph;
            case "ui" -> pUi = graph;
            case "cull" -> pCull = graph;
            default -> {
                return "unknown rewrite part " + part + " (parts: main, slots, ext, pack, packexec, nav, lod, ui, nort, pipes, scale, cull)";
            }
        }
        return "ok " + describe(pMain, pSlots, pExt, pPack, pPackExec, pNav, pLod, pUi, pNort, pPipes, pScale) + (pCull ? " cull=graph" : "");
    }

    /** true when {@code part} runs on the graph (default), false for the legacy oracle path */
    public static boolean graph(String part) {
        String v = System.getProperty("vulkrow.rw." + part);
        if (v == null) v = System.getProperty("vulkrow.rw", "graph");
        return !"legacy".equalsIgnoreCase(v.trim());
    }

    /** one line for the startup report */
    public static String describe() {
        return describe(MAIN, SLOTS, EXT, PACK, PACK_EXEC, NAV, LOD, UI, NORT, PIPES, SCALE) + (CULL ? " cull=graph" : ""); // only when on (default line unchanged)
    }

    private static String describe(boolean main, boolean slots, boolean ext, boolean pack, boolean packExec, boolean nav, boolean lod, boolean ui, boolean nort,
                                   boolean pipes, boolean scale) {
        return "rw main=" + (main ? "graph" : "legacy") + " slots=" + (slots ? "graph" : "legacy") + " ext=" + (ext ? "graph" : "legacy") + " pack=" + (pack ? "graph" : "legacy")
                + " packexec=" + (packExec ? "graph" : "legacy") + " nav=" + (nav ? "graph" : "legacy") + " lod=" + (lod ? "graph" : "legacy")
                + " ui=" + (ui ? "graph" : "legacy") + (uiSplitConsumers > 0 ? "(split)" : "")
                + " nort=" + (nort ? "graph" : "legacy") + " pipes=" + (pipes ? "graph" : "legacy") + " scale=" + (scale ? "graph" : "legacy") + (HOLD ? " hold" : "");
    }
}
