// the per-draw texture matrix follows Iris (LGPL-3.0-only) pipeline/transform/transformer/VanillaTransformer iris_TextureMat,
// located through Vitrail-Shaders (LGPL-3.0-only) NOTICE (glsl/GlslTranslator.java entry); behaviour matched, no code copied (see NOTICE).
package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.shaderpack.iris.pipeline.IrisShaderRouting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * (S) the in-game world pass, free of game and Vulkan classes so the whole frame order is tested on the recording
 * backend (worldPassTest). While the pack is in full mode with the world pass on, vanilla's world rendering IS the
 * gbuffers stage: a draw whose class the pack serves is drawn by the pack program of that class (compiled for the
 * draw's vanilla vertex layout and render state) into that program's DRAWBUFFERS targets + depthtex0, instead of the
 * translated vanilla core shader into the scene target. Everything else stays raster.
 * <p>Frame order (one executor frame recorded in segments, each outside Vulkrow's render pass):
 * <ol>
 *   <li>{@link #begin} at WorldRenderEvents.START: clears and inputs (no passes); phase OPAQUE. Sky draws follow and
 *       are substituted into colortex0 (gbuffers_skybasic / skytextured).</li>
 *   <li>{@link #afterSky} at AFTER_SETUP: nothing for the executor (the game side copies a raster sky into colortex0 if
 *       the sky was not substituted, then clears the scene colour to transparent for the raster remainder).</li>
 *   <li>{@link #opaque} at BEFORE_ENTITIES: shadow, shadowcomp, prepare, gbuffers-solid (terrain from Vulkrow's section
 *       lists); depth captures are HELD. Entities, block entities, crumbling, outline follow, substituted.</li>
 *   <li>{@link #translucent} at the first translucent terrain layer: held captures (depthtex1/2 now include entities),
 *       deferred, gbuffers-translucent (water from the section lists); phase TRANSLUCENT: later draws use the
 *       translucent programs (alt halves) or stay raster when their class has none.</li>
 *   <li>{@link #end} at END: composite, final, raster-over composite (raster draws of the world pass over the pack
 *       output), present into the scene colour; phase OFF. Hand, GUI and HUD then draw raster on top.</li>
 * </ol>
 * Pass switches: the open attachment set changes only when the program's DRAWBUFFERS set changes; every switch back to
 * Vulkrow's pass resumes it and drops Vulkrow's bound-pipeline cache and dynamic state (as PassResume does).
 * Degraded mode: a permutation or pass that cannot be built fails the world pass for the session with ONE log line
 * ({@link #failure}); the caller drops to terrain-only full mode.
 */
public final class WorldPass {

    /** Vulkrow's side of a pass switch (game: Renderer / MainPass; tests: a fake) */
    public interface Host {
        boolean vulkrowPassBound();

        void endVulkrowPass();

        void resumeVulkrowPass();

        /** forget the bound pipeline handle (the next Vulkrow bind must not be skipped) */
        void invalidateBoundState();

        /** viewport, scissor, depth bias, line width */
        void reapplyDynamicState();
    }

    /** what a substituted draw takes from the renderer at draw time (game: VRenderSystem, VTextureSelector, DrawIds) */
    public interface DrawSource {
        void modelView(double[] out16);

        void projection(double[] out16);

        /** the renderer's image bound to sampler 0, null = none */
        Object texture();

        /** a value that changes when {@code tex} is recreated in place (its view handle) */
        long textureKey(Object tex);

        /** backend handle for a renderer image (imported once per key) */
        int importTexture(Object tex);

        /** per-draw ids into reused arrays: entityId, blockEntityId, currentRenderedItemId, entityColor */
        void ids(Map<String, double[]> out);

        /** the fog state live at this draw (color rgba, start, end) into {@code out6}; false = unknown */
        default boolean drawFog(float[] out6) {
            return false;
        }
    }

    public enum Phase { OFF, OPAQUE, TRANSLUCENT }

    /**
     * a sub-mode inside a phase. SHADOW: the game re-renders entities / block entities from the shadow camera
     * (Iris ShadowRenderer) and their draws go to the shadow pass's program into the shadow map; draws with no shadow class
     * are dropped ({@link #drops}). HAND: the first-person hand (Iris HandRenderer): entity-type draws go to gbuffers_hand
     * (opaque phase) / gbuffers_hand_water (translucent phase) with the hand projection (depth x 0.125).
     */
    public enum Sub { NONE, SHADOW, HAND }

    /** VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST: the pack pipelines are triangle lists (vanilla QUADS / LINES-as-quads are indexed triangles) */
    public static final int TRIANGLE_LIST = 3;

    private final FrameExecutor ex;
    private final GpuBackend gpu;
    private final Host host;
    private DrawSource src;
    private final DrawSource realSrc;
    /** the frame's draw log while one is being recorded (null = off: one null check per world-pass call) */
    public DrawLog rec;
    private final DrawLog.Event[] recCur = new DrawLog.Event[1];
    private final Set<String> rasterMods;
    private final boolean substitute;
    private PackFrameInputs in;
    private Phase phase = Phase.OFF;
    private Sub sub = Sub.NONE;
    /** SHADOW sub-mode is drawing block entities (shadow_block_entities) rather than entities */
    private boolean shadowBlockEntities;
    /** first pass index of the opaque segment's tail after the shadow casters, -1 = no split pending */
    private int casterTail = -1;
    private final Map<Object, Decision> shadowDecisions = new IdentityHashMap<>(), shadowBeDecisions = new IdentityHashMap<>(),
            handDecisions = new IdentityHashMap<>();
    private final Map<Object, Boolean> dropCache = new IdentityHashMap<>();
    private FrameExecutor.SubstPass open;
    private boolean vulkrowEnded;
    // pending substituted bind (valid until the next bind decision; survives a foreign close: reopened at the draw)
    private FrameExecutor.SubstPass pendSp;
    private int pendPipe = -1;
    private String pendClass;
    private boolean pendVertexColour, skyAfterSun; // sky phase inputs
    private double[] pendAlpha; // the pending draw's Iris alpha test (null = by class)
    /** begin .. afterSky = vanilla renderSky (Iris' sky phases): position* shaders are SKY_* keys only here */
    private boolean sky;
    private final Map<Object, Decision> skyDecisions = new IdentityHashMap<>();
    /** decisions of draws flushed inside Iris's BLOCK_ENTITIES / ENTITIES phase (DrawIds.phase) */
    private final Map<Object, Decision> beDecisions = new IdentityHashMap<>(), entDecisions = new IdentityHashMap<>();
    /** the pending draw's phase stage (renderStage BLOCK_ENTITIES / ENTITIES), -1 = the class's stage */
    private int pendPhaseStage = -1;
    static final int BE_STAGE = dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf("BLOCK_ENTITIES"),
            ENT_STAGE = dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf("ENTITIES");
    /**
     * the pack's sun=false / moon=false skipped a celestial quad this frame (VulkrowPackSkyToggleM): the stars and
     * the dark disc after it are still STARS / VOID, as in Iris whose phases come from the call sites, not the draw order
     */
    public static volatile boolean celestialSkipped;
    private String failure;
    // stats (per frame, published by the caller)
    public int substitutedDraws, substitutedBinds, rasterBinds, passBegins;
    public final Map<String, int[]> perClass = new HashMap<>();
    private final List<int[]> counters = new ArrayList<>();

    private final Map<Object, Decision> decisions = new IdentityHashMap<>();
    private final Map<Object, long[]> textures = new IdentityHashMap<>(); // renderer image -> {handle, key}
    private GpuBackend.Bind[] texBinds = new GpuBackend.Bind[64]; // by backend handle (no boxing per draw)
    private final Map<FrameExecutor.SubstPass, Map<Integer, GpuBackend.Bind>[]> texSets = new IdentityHashMap<>(); // texSet0
    private final double[] mv = new double[16], pj = new double[16];
    private final Map<String, double[]> perDraw = new HashMap<>();

    public WorldPass(FrameExecutor ex, GpuBackend gpu, Host host, DrawSource src, Set<String> rasterMods, boolean substitute) {
        this.ex = ex;
        this.gpu = gpu;
        this.host = host;
        this.src = src;
        this.realSrc = src;
        this.rasterMods = rasterMods;
        this.substitute = substitute;
        perDraw.put("entityId", new double[]{-1});
        perDraw.put("blockEntityId", new double[]{-1});
        perDraw.put("currentRenderedItemId", new double[]{-1});
        perDraw.put("entityColor", new double[4]);
        perDraw.put("moon", new double[1]); // 1 while the moon texture is bound (sky_textured -> MOON stage)
        perDraw.put("shaderColor", new double[]{1, 1, 1, 1}); // RenderSystem's shader colour (stars vs void)
        perDraw.put(TEXTURE_MATRIX0, new double[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1});
        perDraw.put("glintAlpha", new double[]{1}); // RenderSystem's glint alpha (Iris: gl_Color.a of the glint program)
        perDraw.put("atlasSize", new double[2]); // bound texture size when it is the block atlas, else 0 (Iris)
        perDraw.put("gtextureSize", new double[2]); // bound texture size
        perDraw.put("blendFunc", new double[4]); // Iris blendFunc: the draw's GL blend state or the program's blend override
        perDraw.put(SKY_STAGE, new double[]{-1}); // sky_basic draw's render stage (SKY / SUNSET / STARS / VOID)
        perDraw.put(HAND_STAGE, new double[]{-1});
        perDraw.put(CUSTOM_SKY, new double[1]); // 1 when the dimension's sky is not vanilla's NORMAL sky (End)
        perDraw.put(IrisFog.DRAW_FOG, new double[IrisFog.STRUCT_FLOATS]); // a sky draw's gl_Fog (first bind)
        perDraw.put(IrisFog.DRAW_FOG_LIVE, new double[2]); // a sky draw's fogStart / fogEnd (live)
        perDraw.put(NEW_LINES, new double[1]); // 1 for a new-lines draw (layout flag flatnormal)
        perDraw.put(LINE_WIDTH, new double[]{1}); // RenderSystem's shader line width (Iris iris_LineWidth)
    }

    /** per-draw flag, the draw is Iris "new lines" (FrameExecutor applies VIEW_SCALE) */
    public static final String NEW_LINES = "newLines";
    /** per-draw RenderSystem.getShaderLineWidth() */
    public static final String LINE_WIDTH = "lineWidth";
    /** (Iris VanillaTransformer: gl_TextureMatrix[0] = iris_TextureMat = RenderSystem.getTextureMatrix() at the
     *  draw, ShaderInstance.setDefaultUniforms "TextureMat"): the draw's texture matrix, column-major (glint scroll + scale, the
     *  charged-creeper / wither armour energy swirl offset) */
    public static final String TEXTURE_MATRIX0 = "textureMatrix0";

    /** per-draw override of renderStage for sky_basic draws (-1 = the class's stage) */
    public static final String SKY_STAGE = "skyStage";
    /**
     * per-draw render stage inside the hand sub-pass, -1 outside. Iris's HandRenderer
     * sets HAND_SOLID / HAND_TRANSLUCENT for its whole pass and the hand's buffers are not wrapped by an entity shard, so every
     * draw in it (the item's glint too, which Vulkrow classes armor_glint = ENTITIES) reads the hand stage.
     * outside the hand the same per-draw value carries Iris's BLOCK_ENTITIES / ENTITIES phase of a wrapped draw
     * (PhaseRenderType): a block entity's glint reads BLOCK_ENTITIES, a falling block ENTITIES.
     */
    public static final String HAND_STAGE = "handStage";

    /** per-draw flag, the dimension's sky type is not NORMAL (the End sky box) */
    public static final String CUSTOM_SKY = "customSky";

    /**
     * the render stage of a sky draw as Iris's phase hooks give it (MixinLevelRenderer): CUSTOM_SKY from the
     * renderSky call until renderSky reaches FogRenderer.levelFogColor, which only the NORMAL sky type does; so every End sky
     * draw (renderEndSky, a textured box) is CUSTOM_SKY, not SUN. Otherwise sky_basic follows {@link #skyPhase}, sky_textured
     * keeps its class stage (SUN, MOON by texture). Null = the class's stage.
     */
    public static String skyStage(String cls, boolean customSky, boolean vertexColour, boolean afterSun, double[] shaderColor) {
        if (!"sky_basic".equals(cls) && !"sky_textured".equals(cls))
            return null;
        if (customSky)
            return "CUSTOM_SKY";
        return "sky_basic".equals(cls) ? skyPhase(vertexColour, afterSun, shaderColor) : null;
    }

    /**
     * Iris' sky phases for a sky_basic (position / position_color) draw, from vanilla's renderSky order: the sky
     * disc (POSITION, before the sun), the sunrise fan (POSITION_COLOR: SUNSET), then after the sun and moon the stars
     * (POSITION, shader colour = star brightness) and the dark void disc (POSITION, shader colour 0, 0, 0, 1).
     */
    public static String skyPhase(boolean vertexColour, boolean afterSun, double[] shaderColor) {
        if (vertexColour)
            return "SUNSET";
        if (!afterSun)
            return "SKY";
        boolean black = shaderColor[0] == 0 && shaderColor[1] == 0 && shaderColor[2] == 0;
        return black ? "VOID" : "STARS";
    }

    public FrameExecutor executor() {
        return ex;
    }

    public Phase phase() {
        return phase;
    }

    public boolean attachmentsOpen() {
        return open != null;
    }

    /**
     * a foreign close ({@link #closeForForeign}) would change the recording state: our attachments are open, or
     * Vulkrow's pass was ended for us and would be resumed. False = an out-of-pass recording can go in as things stand.
     */
    public boolean holdsRecording() {
        return open != null || vulkrowEnded;
    }

    /** null while healthy; the reason once the world pass failed (the caller drops to terrain-only full mode) */
    public String failure() {
        return failure;
    }

    // ------------------------------------------------------------------------------------------------ frame segments

    /**
     * record the next frame into {@code log} (null = stop). Set it before {@link #begin}; the game side adds the
     * vertex bytes of each substituted draw ({@link DrawLog#vertices}) and clears it after {@link #end}.
     */
    public void record(DrawLog log) {
        rec = log;
        src = log == null ? realSrc : log.source(realSrc, recCur);
    }

    public void begin(PackFrameInputs in) {
        if (rec != null) rec.call("begin", in, false);
        DrawTrace.frameStart(); // (inert unless armed)
        leave();
        this.in = in;
        substitutedDraws = substitutedBinds = rasterBinds = passBegins = 0;
        skyAfterSun = false;
        skyFirstBind.clear();
        sky = true;
        celestialSkipped = false;
        for (int i = 0; i < counters.size(); i++) // indexed: no iterator (zero allocation per frame)
            counters.get(i)[0] = 0;
        ex.expectGeometry = true;
        ex.frameBegin(in);
        phase = Phase.OPAQUE;
    }

    /** AFTER_SETUP: the sky is drawn; closes the sky's attachments (the game side then handles a raster sky) */
    public void afterSky() {
        if (rec != null) rec.call("afterSky");
        refreshFog(in); // (no-op once a sky draw did it)
        leave();
        sky = false;
    }

    public void opaque(PackFrameInputs in) {
        opaque(in, false);
    }

    /**
     * with {@code casters} and a shadow pass that draws entity casters this frame, only the head of the segment
     * runs (through {@link FrameExecutor#shadowCasterSplit()}); the game then calls {@link #shadowCasters} and
     * {@link #opaqueTail}. Returns true when it split.
     */
    public boolean opaque(PackFrameInputs in, boolean casters) {
        if (rec != null) rec.call("opaque", in, casters);
        refreshFog(in); // (no-op once the sky did it)
        leave();
        this.in = in;
        int split = casters && !ex.reuseShadow ? ex.shadowCasterSplit() : -1;
        if (split < 0) {
            casterTail = -1;
            ex.runStages(in, "begin", "deferred", true);
            return false;
        }
        ex.runStages(in, "begin", "deferred", true, 0, split + 1);
        casterTail = split + 1;
        return true;
    }

    /** the shadow casters, drawn by {@code draw} (game side, Vulkrow's pass open) between the opaque segment's halves */
    public void shadowCasters(PackFrameInputs in, Runnable draw, Runnable drawBlockEntities) {
        if (rec != null) rec.call("casters", in, false);
        if (casterTail < 0 || phase == Phase.OFF)
            return;
        if (rec != null) rec.call("casters-draw");
        this.in = in;
        ex.enterShadowCasterGap();
        sub = Sub.SHADOW;
        try {
            shadowBlockEntities = false;
            if (draw != null)
                draw.run();
            shadowBlockEntities = true;
            if (rec != null) rec.call("casters-be");
            if (drawBlockEntities != null)
                drawBlockEntities.run();
        } finally {
            if (rec != null) rec.call("casters}");
            sub = Sub.NONE;
            shadowBlockEntities = false;
            pendSp = null;
            leave();
        }
    }

    /** the rest of the opaque segment after {@link #shadowCasters} (no-op without a split) */
    public void opaqueTail(PackFrameInputs in) {
        if (rec != null) rec.call("opaqueTail", in, false);
        if (casterTail < 0)
            return;
        leave();
        this.in = in;
        int lo = casterTail;
        casterTail = -1;
        ex.runStages(in, "begin", "deferred", true, lo, Integer.MAX_VALUE);
    }

    /** outside every render pass (a segment): depthtex2 := depth before the solid hand (Iris beginHand) */
    public void handCapture(PackFrameInputs in) {
        if (rec != null) rec.call("handCapture", in, false);
        if (phase != Phase.OPAQUE)
            return;
        leave();
        this.in = in;
        ex.runHandCapture(in);
    }

    /**
     * the first-person hand drawn by {@code draw} (game side, Vulkrow's pass open): in the opaque phase (after
     * {@link #handCapture}) the solid hand, in the translucent phase the translucent hand.
     */
    public void hand(PackFrameInputs in, Runnable draw) {
        if (rec != null) rec.call("hand", in, false);
        if (phase == Phase.OFF || draw == null)
            return;
        this.in = in;
        sub = Sub.HAND;
        if (rec != null) rec.call("hand-draw");
        try {
            draw.run();
        } finally {
            if (rec != null) rec.call("hand}");
            sub = Sub.NONE;
            pendSp = null;
            leave();
        }
    }

    public Sub sub() {
        return sub;
    }

    public void translucent(PackFrameInputs in) {
        if (rec != null) rec.call("translucent", in, false);
        if (phase != Phase.OPAQUE)
            return;
        leave();
        this.in = in;
        ex.runHeldCaptures(in);
        ex.runStages(in, "deferred", "composite", false);
        phase = Phase.TRANSLUCENT;
        pendSp = null;
    }

    public void end(PackFrameInputs in) {
        if (rec != null) rec.call("end", in, false);
        if (phase == Phase.OFF)
            return;
        leave();
        this.in = in;
        if (phase == Phase.OPAQUE) { // no translucent layer this frame (nothing translucent in view): deferred now
            ex.runHeldCaptures(in);
            ex.runStages(in, "deferred", "composite", false);
        }
        ex.runStages(in, "composite", null, false);
        ex.frameEnd(in);
        phase = Phase.OFF;
        pendSp = null;
    }

    /** a frame abandoned midway (exception, world unload): closes the attachments, nothing else is recorded */
    public void abort() {
        leave();
        phase = Phase.OFF;
        pendSp = null;
    }

    // ------------------------------------------------------------------------------------------------ decision path

    /** one vanilla pipeline object's mapping (computed once per pipeline) */
    static final class Decision {
        String cls, layout;
        String opaquePass, translucentPass;
        String opaqueClass, translucentClass;
        /** Iris' alpha test of the draw's ShaderKey per phase (null = by class: mod shaders) */
        double[] opaqueAlpha, translucentAlpha;
        /** ExtendedVertexData kind of the layout (-1 = not yet looked up) */
        int auxKind = -1;
        final LongIntMap opaquePipes = new LongIntMap(), translucentPipes = new LongIntMap();
        FrameExecutor.SubstPass opaqueSp, translucentSp;
    }

    /**
     * Renderer.bindGraphicsPipeline's decision for one bind. {@code key} identifies the vanilla pipeline (cache key),
     * {@code shader}/{@code elements} its core shader name and vertex format element names, the rest Vulkrow's current
     * pipeline state. Returns true when the pack pipeline was bound in its place (the caller skips the vanilla bind).
     */
    public boolean onBind(Object key, String shader, List<String> elements, int topology, boolean depthTest, boolean depthWrite,
                          boolean cull, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, boolean inWorld) {
        return onBind(key, shader, elements, topology, depthTest, depthWrite, cull, blend, srcRgb, dstRgb, srcA, dstA, inWorld, DrawState.DEFAULT);
    }

    /**
     * the rest of the draw's GL state Iris keeps for a substituted draw (it only swaps the
     * program): depth compare (GL enum, standard Z: the pack's depth is never reversed), colour write mask (VK bits
     * B4 A8), polygon offset (GL factor = slope, units = constant; 0, 0 = off) and blend equation (VkBlendOp, colour and alpha).
     */
    public record DrawState(int glDepthFunc, int colorMask, float biasConstant, float biasSlope, int blendOp) {
        public static final DrawState DEFAULT = new DrawState(GL_LEQUAL, 0xF, 0f, 0f, 0);
    }

    /** GL_NEVER .. GL_ALWAYS (0x200 .. 0x207) are VkCompareOp NEVER .. ALWAYS in the same order */
    public static final int GL_LEQUAL = 0x203;

    public static int vkCompareOp(int glDepthFunc) {
        int op = glDepthFunc - 0x200;
        return op >= 0 && op <= 7 ? op : 3; // anything else: LESS_OR_EQUAL (GL's default is LESS, vanilla sets LEQUAL)
    }

    private static final List<float[]> BIASES = new ArrayList<>(List.of(new float[]{0f, 0f}));

    /** small index of a (constant, slope) polygon offset pair for the state key (0 = none); a handful exist in vanilla */
    static synchronized int biasIndex(float constant, float slope) {
        if (constant == 0f && slope == 0f)
            return 0;
        for (int i = 1; i < BIASES.size(); i++)
            if (BIASES.get(i)[0] == constant && BIASES.get(i)[1] == slope)
                return i;
        if (BIASES.size() >= 255)
            return 255; // never in practice; the pipeline key then keeps the first pair seen for 255
        BIASES.add(new float[]{constant, slope});
        return BIASES.size() - 1;
    }

    /**
     * The pipeline state key of a substituted draw. Bits 0-27 as before (depth test 1, depth write 2, cull 4, blend 8,
     * factors 5 bits each from bit 8); blend op (28-30), depth compare XOR LEQUAL (31-33), colour mask XOR
     * 0xF (34-37), polygon offset pair index (38-45). A draw with GL's usual state keeps its old key.
     */
    public static long stateKey(boolean depthTest, boolean depthWrite, boolean cull, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA,
                                DrawState ds) {
        long k = (depthTest ? 1 : 0) | (depthWrite ? 2 : 0) | (cull ? 4 : 0)
                | (blend ? 8L | ((long) srcRgb << 8) | ((long) dstRgb << 13) | ((long) srcA << 18) | ((long) dstA << 23) : 0);
        if (blend)
            k |= (long) (ds.blendOp() & 7) << 28;
        k |= (long) ((vkCompareOp(ds.glDepthFunc()) ^ 3) & 7) << 31;
        k |= (long) ((ds.colorMask() ^ 0xF) & 0xF) << 34;
        k |= (long) biasIndex(ds.biasConstant(), ds.biasSlope()) << 38;
        return k;
    }

    public boolean onBind(Object key, String shader, List<String> elements, int topology, boolean depthTest, boolean depthWrite,
                          boolean cull, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, boolean inWorld, DrawState ds) {
        boolean r = onBind0(key, shader, elements, topology, depthTest, depthWrite, cull, blend, srcRgb, dstRgb, srcA, dstA, inWorld, ds);
        if (rec != null)
            rec.bind(key, shader, elements, topology, depthTest, depthWrite, cull, blend, srcRgb, dstRgb, srcA, dstA, inWorld, ds, r);
        return r;
    }

    private boolean onBind0(Object key, String shader, List<String> elements, int topology, boolean depthTest, boolean depthWrite,
                            boolean cull, boolean blend, int srcRgb, int dstRgb, int srcA, int dstA, boolean inWorld, DrawState ds) {
        if (!substitute || failure != null || phase == Phase.OFF || !inWorld || topology != TRIANGLE_LIST) {
            raster();
            return false;
        }
        int ph = sub == Sub.NONE && !sky ? DrawIds.phase : 0; // Iris BLOCK_ENTITIES / ENTITIES phase of a wrapped type's draw
        Map<Object, Decision> dm = sub == Sub.SHADOW ? (shadowBlockEntities ? shadowBeDecisions : shadowDecisions)
                : sub == Sub.HAND ? handDecisions : sky ? skyDecisions
                : ph == Substitution.BLOCK_ENTITIES ? beDecisions : ph == Substitution.ENTITIES ? entDecisions : decisions;
        Decision d = dm.get(key);
        if (d == null) {
            d = sub == Sub.SHADOW ? decideShadow(shader, elements, inWorld, shadowBlockEntities)
                    : sub == Sub.HAND ? decideHand(shader, elements, inWorld) : decide(shader, elements, inWorld, sky ? Substitution.SKY : ph);
            dm.put(key, d);
        }
        boolean tr = phase == Phase.TRANSLUCENT && sub != Sub.SHADOW;
        if (sub == Sub.SHADOW)
            cull = false; // Iris ShadowRenderer: RenderSystem.disableCull() for the whole shadow pass
        String pass = tr ? d.translucentPass : d.opaquePass;
        if (pass == null) {
            raster();
            return false;
        }
        long state = stateKey(depthTest, depthWrite, cull, blend, srcRgb, dstRgb, srcA, dstA, ds); // no allocation per bind
        LongIntMap m = tr ? d.translucentPipes : d.opaquePipes;
        int pipe = m.get(state);
        if (pipe == LongIntMap.MISSING) {
            pipe = ex.substitutePipeline(pass, d.layout, state, depthTest, depthWrite, cull,
                    blend ? blendList(srcRgb, dstRgb, srcA, dstA, ds.blendOp()) : null, ds);
            m.put(state, pipe);
        }
        FrameExecutor.SubstPass sp = tr ? d.translucentSp : d.opaqueSp;
        if (sp == null && pipe >= 0) {
            // building a
            // SubstPass resolves its bindings and may CREATE images (dummies, geometry textures: creation barrier +
            // zeroing clear + upload). The first bind of a pass after an executor (re)build came here with Vulkrow's main
            // pass (or another attachment set) open; close everything first (enter() below would anyway).
            if (!oldBindOrderForTest && !ex.substPassBuilt(pass)) // another decision may already have built (and opened) it
                suspend();
            sp = ex.substPass(pass, in);
            if (tr)
                d.translucentSp = sp;
            else
                d.opaqueSp = sp;
        }
        if (pipe < 0 || sp == null) {
            fail("cannot build " + pass + " for " + shader + " " + d.layout + (pipe < 0 ? " (pipeline)" : " (attachments)"));
            raster();
            return false;
        }
        pendSp = sp;
        lastPassForTest = pass;
        pendPipe = pipe;
        pendClass = tr ? d.translucentClass : d.opaqueClass;
        pendLayout = d.layout;
        pendNewLines = VanillaLayout.is(d.layout) && VanillaLayout.of(d.layout).flatNormal;
        if (d.auxKind < 0)
            d.auxKind = VanillaLayout.is(d.layout) ? VanillaLayout.of(d.layout).auxKind : ExtendedVertexData.NONE;
        pendAux = d.auxKind != ExtendedVertexData.NONE && gpu.pipelineAux(pipe) ? d.auxKind : ExtendedVertexData.NONE;
        pendMovingBlock = pendAux == ExtendedVertexData.TERRAIN && Substitution.chunkLayer(shader);
        IrisBlendFunc.draw(sp.pass, blend, srcRgb, dstRgb, srcA, dstA, perDraw.get("blendFunc")); // Iris blendFunc
        pendAlpha = tr ? d.translucentAlpha : d.opaqueAlpha;
        pendPhaseStage = ph == Substitution.BLOCK_ENTITIES ? BE_STAGE : ph == Substitution.ENTITIES ? ENT_STAGE : -1;
        pendVertexColour = elements != null && elements.contains("Color");
        enter(sp);
        substitutedBinds++;
        return true;
    }

    private Map<Integer, GpuBackend.Bind> lastSet0;
    private final float[] fogTmp = new float[6];
    /** gl_Fog of each sky program (pass | vertex layout) at its first draw this frame; cleared at {@link #begin} */
    private final Map<String, double[]> skyFirstBind = new HashMap<>();
    private String pendLayout;
    /** the pending draw is Iris "new lines" (its layout's flatnormal flag) */
    private boolean pendNewLines;
    /** the pending draw's aux kind when its pipeline reads binding 2 (armed for the Drawer in beforeDraw) */
    private int pendAux;
    /** the pending TERRAIN-kind draw is a moving block (a chunk-layer core shader) */
    private boolean pendMovingBlock;

    /**
     * the next run of the draw {@link #beforeDraw} just bound (same pipeline, texture, matrices): only the
     * run's ids / entityColor change in the uniform block, then the draw is bound again. False = nothing pending.
     */
    public boolean beforeRun() {
        if (rec == null)
            return beforeRun0();
        recCur[0] = rec.draw(true);
        boolean r = beforeRun0();
        rec.drawResult(recCur[0], r);
        recCur[0] = null;
        return r;
    }

    private boolean beforeRun0() {
        if (pendSp == null || failure != null || lastSet0 == null)
            return false;
        if (open != pendSp)
            enter(pendSp);
        src.ids(perDraw);
        gpu.bindExternalDraw(pendSp.passId, pendPipe, lastSet0, pendSp.set1, ex.runUniforms(pendSp, perDraw));
        if (DrawTrace.on) // debug dump (inert unless armed)
            DrawTrace.add(true, pendSp.passId, pendClass, ex.traceUbo(pendSp));
        substitutedDraws++;
        return true;
    }

    /** tests: a per-draw value of the last draw */
    public double[] perDrawForTest(String key) {
        return perDraw.get(key);
    }

    /** the last bind was substituted and its draw is pending (a run split re-binds per run) */
    public boolean substitutedPending() {
        return pendSp != null && failure == null;
    }

    /** Renderer.uploadAndBindUBOs, right before the draw: per-draw uniforms + the pack descriptor sets; true = handled */
    public boolean beforeDraw() {
        if (rec == null)
            return beforeDraw0();
        recCur[0] = rec.draw(false);
        boolean r = beforeDraw0();
        rec.drawResult(recCur[0], r);
        recCur[0] = null;
        return r;
    }

    private boolean beforeDraw0() {
        AuxStream.kind = 0;
        BakedUvUnshrink.arm(0, 0);
        if (pendSp == null || failure != null)
            return false;
        Object tex = pendSp.texBindings.length > 0 ? src.texture() : null;
        int texHandle = tex != null ? textureHandle(tex) : -1;
        // a renderer texture
        // uploaded this frame is still in its transfer layout. Move it to SHADER_READ_ONLY as the renderer would, and
        // never inside a render pass: close our attachments for it (rare: once per freshly uploaded texture).
        if (texHandle >= 0 && !noSamplePrepForTest) {
            if (!gpu.sampleReady(texHandle)) {
                suspend();
                gpu.prepareSample(texHandle);
            } else
                gpu.noteSampled(texHandle);
        }
        if (open != pendSp)
            enter(pendSp); // a foreign recording closed the attachments between the bind and this draw
        src.modelView(mv);
        src.projection(pj);
        if (sub == Sub.SHADOW) { // casters in the shadow camera (vertices camera-relative, as the terrain's)
            double[] sv = in.uniforms().get("shadowModelView"), sp = in.uniforms().get("shadowProjection");
            if (sv != null && sp != null) {
                System.arraycopy(Mat.mul(sv, mv), 0, mv, 0, 16);
                System.arraycopy(sp, 0, pj, 0, 16);
            }
        } else if (sub == Sub.HAND) { // the hand's own projection, GL depth, x 0.125 (Iris HandRenderer)
            handProjection(pj, in.uniforms().get("gbufferProjection"));
            if (DrawTrace.on) // debug dump (inert unless armed): the hand matrices as bound
                DrawTrace.handMatrices(pendSp.passId, pendClass, pj, mv);
        } else {
            // the pack's terrain uses Minecraft's finite GL projection (GameInputs); a substituted perspective draw gets
            // the same depth mapping (Vulkrow's own matrices are infinite, zero-to-one: entities would sort behind pack terrain)
            PackCamera camera = in.camera();
            if (camera != null)
                camera.forDraw(pj, mv);
            else // offline inputs without a game camera
                PackCamera.glDepth(pj, in.uniforms().get("gbufferProjection"));
        }
        src.ids(perDraw);
        double[] atlas = perDraw.get("atlasSize"); // Iris's baked quads are unshrunk (the Drawer checks the format)
        BakedUvUnshrink.arm((int) atlas[0], (int) atlas[1]);
        perDraw.get(NEW_LINES)[0] = pendNewLines ? 1 : 0;
        if (!DrawIds.runSet && "lightning".equals(pendClass)) // Iris LightningRenderStateShard (no iris_Entity in POSITION_COLOR)
            perDraw.get("entityId")[0] = DrawIds.lightningId();
        double[] df = perDraw.get(IrisFog.DRAW_FOG), live = perDraw.get(IrisFog.DRAW_FOG_LIVE);
        df[0] = live[0] = Double.NaN;
        if (IrisFog.skyClass(pendClass) && src.drawFog(fogTmp)) { // the sky programs' fog as Iris binds them
            live[0] = fogTmp[4];
            live[1] = fogTmp[5];
            String k = pendSp.passId + '|' + pendLayout; // Iris: one program per vanilla shader key, PER_FRAME at its first bind
            double[] first = skyFirstBind.get(k);
            if (first == null) {
                double[] dens = in.uniforms().get("fogDensity");
                skyFirstBind.put(k, first = IrisFog.glFog(new float[]{fogTmp[0], fogTmp[1], fogTmp[2], fogTmp[3]},
                        dens != null ? (float) dens[0] : 0f, fogTmp[4], fogTmp[5]));
            }
            System.arraycopy(first, 0, df, 0, IrisFog.STRUCT_FLOATS);
        }
        perDraw.get(HAND_STAGE)[0] = sub == Sub.HAND ? dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf(
                phase == Phase.TRANSLUCENT ? "HAND_TRANSLUCENT" : "HAND_SOLID") : pendPhaseStage;
        double[] sky = perDraw.get(SKY_STAGE);
        sky[0] = -1;
        String skySt = skyStage(pendClass, perDraw.get(CUSTOM_SKY)[0] > 0, pendVertexColour, skyAfterSun || celestialSkipped, perDraw.get("shaderColor"));
        if (skySt != null)
            sky[0] = dev.elemore.vulkrow.shaderpack.StandardMacros.RENDER_STAGES.indexOf(skySt);
        if ("sky_textured".equals(pendClass))
            skyAfterSun = true;
        Map<Integer, GpuBackend.Bind> set0 = pendSp.set0;
        if (texHandle >= 0) {
            int h = texHandle;
            if (h >= texBinds.length)
                texBinds = java.util.Arrays.copyOf(texBinds, Math.max(h + 1, texBinds.length * 2));
            GpuBackend.Bind b = texBinds[h];
            if (b == null)
                texBinds[h] = b = GpuBackend.Bind.image(h, GpuBackend.Bind.OWN); // the texture's own sampler (Iris: GL state)
            set0 = texSet0(pendSp, h, b);
        }
        byte[] ub = ex.substUniforms(pendSp, in, pendClass, mv, pj, perDraw, pendAlpha);
        gpu.bindExternalDraw(pendSp.passId, pendPipe, set0, pendSp.set1, ub);
        if (DrawTrace.on) // debug dump (inert unless armed)
            DrawTrace.add(false, pendSp.passId, pendClass, ex.traceUbo(pendSp));
        // TERRAIN mc_Entity: moving blocks (chunk-layer types drawn in immediate mode) carry the entity / block-entity
        // ids as Iris's terrain-vertex serializer writes them; other BLOCK-format writers (beacon beam: addVertex) MixinBufferBuilder's (-1, -1)
        AuxStream.terrainIds = pendMovingBlock ? ExtendedVertexData.terrainIds((int) perDraw.get("entityId")[0], (int) perDraw.get("blockEntityId")[0])
                : ExtendedVertexData.terrainIds(-1, -1);
        AuxStream.kind = pendAux; // the Drawer computes + binds Iris's extended vertex data for this draw
        lastSet0 = set0;
        substitutedDraws++;
        int[] c = perClass.get(pendClass);
        if (c == null) {
            perClass.put(pendClass, c = new int[1]);
            counters.add(c);
        }
        c[0]++;
        return true;
    }

    /**
     * the set-0 map of {@code sp} with the draw texture {@code h} in its texture bindings, one map per (program,
     * texture), never changed after it is made. The backend caches a bind map's contents by map IDENTITY (VkPackBackend
     * bindArr); the old per-draw put into the program's one map left every later draw of that program with the
     * first texture it ever saw (in game: the pig drew with the armor stand's texture, signs vanished or turned pink, and
     * which one depended on the draw order of the first frame).
     */
    private Map<Integer, GpuBackend.Bind> texSet0(FrameExecutor.SubstPass sp, int h, GpuBackend.Bind b) {
        Map<Integer, GpuBackend.Bind>[] a = texSets.get(sp);
        if (a == null || h >= a.length) {
            if (a == null && texSets.size() >= 512)
                texSets.clear(); // programs of replaced executors must not pile up
            @SuppressWarnings("unchecked")
            Map<Integer, GpuBackend.Bind>[] n = new Map[Math.max(h + 1, a == null ? 64 : a.length * 2)];
            if (a != null)
                System.arraycopy(a, 0, n, 0, a.length);
            texSets.put(sp, a = n);
        }
        Map<Integer, GpuBackend.Bind> m = a[h];
        if (m == null) {
            m = new java.util.TreeMap<>(sp.set0);
            for (Integer binding : sp.texBindingKeys) // boxed keys: no Integer per draw
                m.put(binding, b);
            a[h] = m;
        }
        return m;
    }

    /** a freed texture handle may come back for another image: drop the maps naming it */
    private void forgetTexSets(int h) {
        for (Map<Integer, GpuBackend.Bind>[] a : texSets.values())
            if (h < a.length)
                a[h] = null;
    }

    /** the backend handle of a renderer texture (imported once per key; re-imported when recreated in place) */
    private int textureHandle(Object tex) {
        long k = src.textureKey(tex);
        long[] t = textures.get(tex);
        if (t == null || t[1] != k) {
            if (t != null) { // recreated in place: the old view is gone
                gpu.freeImage((int) t[0]);
                if (t[0] < texBinds.length)
                    texBinds[(int) t[0]] = null;
                forgetTexSets((int) t[0]);
            }
            t = new long[]{src.importTexture(tex), k};
            textures.put(tex, t);
        }
        return (int) t[0];
    }

    /**
     * game shutdown (Vulkan.cleanUp, possibly after an exception mid-frame, the frame command
     * buffer already freed): forget the open attachments and the pass state WITHOUT recording anything.
     */
    public void dropForShutdown() {
        open = null;
        vulkrowEnded = false;
        pendSp = null;
        phase = Phase.OFF;
    }

    /** harness (substAttrFixtureTest): the pack pass of the last substituted bind */
    public String lastPassForTest; // tests: the pass id of the last substituted bind

    /** negative controls (packFullVkRepro -Pmode=old): the pre-fix bind order / no sample preparation */
    static boolean oldBindOrderForTest, noSamplePrepForTest;

    /**
     * outside EVERY render pass from here on: our attachments closed (without resuming Vulkrow's pass) and
     * Vulkrow's pass ended. The next {@link #enter} opens attachments directly; {@link #leave} resumes Vulkrow's pass.
     */
    private void suspend() {
        if (open != null) {
            gpu.endAttachments();
            ex.externalEnded();
            open = null;
        }
        if (!vulkrowEnded && host.vulkrowPassBound()) {
            host.endVulkrowPass();
            vulkrowEnded = true;
        }
    }

    /** a recording that is not ours is about to begin (Vulkrow pass begin/end, endPassRunResume): close our attachments */
    public void closeForForeign() {
        leave();
    }

    /** forget imported renderer textures (world unload / reload); handles are only forgotten by the backend */
    public void forgetTextures() {
        for (long[] t : textures.values())
            gpu.freeImage((int) t[0]); // imported: only forgotten by the backend
        textures.clear();
        java.util.Arrays.fill(texBinds, null);
        texSets.clear();
    }

    private void raster() {
        rasterBinds++;
        pendSp = null;
        leave();
    }

    private void enter(FrameExecutor.SubstPass sp) {
        if (open == sp)
            return;
        if (open != null) {
            gpu.endAttachments();
            ex.externalEnded();
            open = null;
        } else if (!vulkrowEnded && host.vulkrowPassBound()) {
            host.endVulkrowPass();
            vulkrowEnded = true;
        }
        // the attachment set is a site of the executor's compiled schedule (a region between its segments): one
        // barrier for its attachment writes and bound pack images, and the executor's later passes see its writes
        // (was: one full barrier per attachment before and after every set)
        if (ex.fogClearNeeded(in)) // colortex0's fog clear with this frame's colour (first recording after the begin)
            ex.refreshFogClear(in);
        ex.external(sp);
        gpu.beginAttachments(sp.passId, sp.colour, sp.depth, sp.viewport);
        open = sp;
        passBegins++;
    }

    /**
     * when the frame's fog colour (levelFogColor) differs from the one colortex0 was cleared with at the begin and
     * nothing has recorded since, our attachments and Vulkrow's pass are closed, colortex0 is cleared again, and the caller's
     * leave() resumes as usual. No pass break in the steady state (unchanged colour).
     */
    private void refreshFog(PackFrameInputs in) {
        if (in == null || !ex.fogClearNeeded(in))
            return;
        suspend();
        ex.refreshFogClear(in);
    }

    private void leave() {
        if (open == null && !vulkrowEnded) // suspend() may have ended Vulkrow's pass with no attachments open
            return;
        if (open != null) {
            gpu.endAttachments();
            ex.externalEnded();
            open = null;
        }
        if (vulkrowEnded) {
            // 3B-REG: clear BEFORE the resume. The real host's resume re-enters closeForForeign
            // (WorldPassGame.resumeVulkrowPass -> DefaultMainPass.rebindMainTarget -> Renderer.endRenderPass ->
            // SubstitutionHook.closeForForeign -> leave); with open == null and vulkrowEnded still true the guard
            // let it through again: unbounded recursion (StackOverflowError in the Navidson world).
            vulkrowEnded = false;
            host.resumeVulkrowPass();
        }
        host.invalidateBoundState();
        host.reapplyDynamicState();
    }

    private void fail(String why) {
        if (failure == null)
            failure = why;
    }

    /** an exception in a renderer hook: fail, close our attachments, forget the pending bind (the caller draws raster) */
    public void failNow(String why) {
        fail(why);
        pendSp = null;
        try {
            leave();
        } catch (RuntimeException ignored) {
            open = null;
        }
    }

    private Decision decide(String shader, List<String> elements, boolean inWorld, int ctx) {
        Decision d = new Decision();
        if (Substitution.rasterOnly(shader, inWorld, rasterMods))
            return d;
        Substitution.Route r = Substitution.route(shader, elements, ctx);
        d.cls = r.cls();
        d.opaqueAlpha = d.translucentAlpha = r.alpha();
        d.layout = elements == null ? null : Substitution.layout(elements);
        if (d.cls == null || d.layout == null)
            return d;
        d.opaqueClass = opaqueClass(d.cls);
        d.translucentClass = translucentClass(d.cls);
        d.opaquePass = d.opaqueClass == null ? null : ex.passFor(d.opaqueClass, "gbuffers-solid");
        d.translucentPass = d.translucentClass == null ? null : ex.passFor(d.translucentClass, "gbuffers-translucent");
        if (d.opaquePass == null && d.opaqueClass != null && FALLBACK.containsKey(d.opaqueClass)) {
            d.opaqueClass = FALLBACK.get(d.opaqueClass);
            d.opaquePass = ex.passFor(d.opaqueClass, "gbuffers-solid");
        }
        if (d.translucentPass == null && d.translucentClass != null && FALLBACK.containsKey(d.translucentClass)) {
            d.translucentClass = FALLBACK.get(d.translucentClass);
            d.translucentPass = ex.passFor(d.translucentClass, "gbuffers-translucent");
        }
        d.layout = irisInputs(d.layout, r.key(), d.opaquePass != null ? d.opaquePass : d.translucentPass);
        return d;
    }

    /**
     * the vertex layout of a substituted draw with Iris's ShaderAttributeInputs exceptions for its key: FULLBRIGHT
     * keys ignore the light input, rendertype_lines drawn by a program other than gbuffers_line ("new lines": the shadow
     * program, gbuffers_basic ...) read gl_Normal (0, 0, 1)
     */
    String irisInputs(String layout, IrisShaderRouting.Key k, String pass) {
        boolean flat = k == IrisShaderRouting.Key.SHADOW_LINES
                || k == IrisShaderRouting.Key.LINES && !"gbuffers_line".equals(ex.programOf(pass));
        return VanillaLayout.withFlags(layout, IrisShaderRouting.fullbright(k), flat);
    }

    /** Iris HandRenderer.DEPTH: the hand projection's clip z is scaled by 0.125 (MC_HAND_DEPTH) */
    public static final double HAND_DEPTH = 0.125;

    /**
     * the hand draw's projection as Iris builds it: the game's hand projection (its own FOV) with the pack's
     * finite GL depth mapping, then scale(1, 1, 0.125) x P (row 2 x 0.125: depth lands near 0.5..0.56, in front of the world).
     */
    public static void handProjection(double[] pj, double[] packProjection) {
        PackCamera.glDepth(pj, packProjection);
        pj[2] *= HAND_DEPTH;
        pj[6] *= HAND_DEPTH;
        pj[10] *= HAND_DEPTH;
        pj[14] *= HAND_DEPTH;
    }

    /** the shadow caster class of a scene class (Iris: entity render types -> shadow_entities ...), null = not drawn */
    static String shadowClass(String cls, boolean blockEntity) {
        if (cls == null)
            return null;
        return switch (cls) {
            case "entities", "entities_translucent", "spider_eyes", "entities_glowing" -> blockEntity ? "shadow_block_entities" : "shadow_entities";
            case "block_entities", "block_entities_translucent" -> "shadow_block_entities";
            case "lightning" -> "shadow_lightning";
            default -> null; // glint, beams, particles, lines, sky ...: not drawn into the shadow map
        };
    }

    private Decision decideShadow(String shader, List<String> elements, boolean inWorld, boolean blockEntity) {
        Decision d = new Decision();
        if (Substitution.rasterOnly(shader, inWorld, rasterMods))
            return d;
        // Iris' shadow keys (SHADOW_ENTITIES_CUTOUT, SHADOW_BLOCK, SHADOW_TEXT, SHADOW_BEACON_BEAM ...); mod shaders
        // by their scene class as before. "shadow" (Iris' generic shadow program: leash, lines) is a PassGraph class
        Substitution.Route r = Substitution.route(shader, elements, Substitution.SHADOW | (blockEntity ? IrisShaderRouting.BLOCK_ENTITIES : 0));
        d.cls = r.cls();
        d.opaqueAlpha = r.alpha();
        d.layout = elements == null ? null : Substitution.layout(elements);
        String sc = r.key() != null ? r.cls() : shadowClass(d.cls, blockEntity);
        if (sc == null || d.layout == null)
            return d;
        d.opaqueClass = sc;
        d.opaquePass = ex.shadowPassFor(sc);
        if (d.opaquePass == null && !sc.equals("shadow_entities")) { // a pack without that caster class: the entities' program
            d.opaqueClass = "shadow_entities";
            d.opaquePass = ex.shadowPassFor("shadow_entities");
        }
        d.layout = irisInputs(d.layout, r.key(), d.opaquePass);
        return d;
    }

    /** entity-type draws while Iris' HandRenderer is active use the hand programs (MixinGameRenderer overrides) */
    static boolean handSource(String cls) {
        return cls != null && (cls.equals("entities") || cls.equals("entities_translucent") || cls.equals("block_entities")
                || cls.equals("block_entities_translucent") || cls.equals("entities_glowing"));
    }

    private Decision decideHand(String shader, List<String> elements, boolean inWorld) {
        Decision d = decide(shader, elements, inWorld, 0);
        if (d.layout == null || d.cls == null)
            return d;
        // Iris' hand keys (HAND_CUTOUT_DIFFUSE / HAND_WATER_DIFFUSE by HandRenderer.isRenderingSolid, HAND_TEXT
        // always gbuffers_hand); glint, eyes, text backgrounds keep their scene key. Mod shaders: entity classes as before.
        Substitution.Route so = Substitution.route(shader, elements, Substitution.HAND | Substitution.HAND_SOLID),
                st = Substitution.route(shader, elements, Substitution.HAND);
        boolean keyed = so.key() != null;
        if (!keyed && !handSource(d.cls))
            return d;
        String oc = keyed ? so.cls() : "hand_solid", tc = keyed ? st.cls() : "hand_translucent";
        if (isHand(oc)) {
            String op = handPass(oc, "gbuffers-solid");
            if (op != null) {
                d.opaqueClass = oc;
                d.opaquePass = op;
                d.opaqueAlpha = so.alpha();
            }
        }
        if (isHand(tc)) {
            String tp = handPass(tc, "gbuffers-translucent");
            if (tp != null) {
                d.translucentClass = tc;
                d.translucentPass = tp;
                d.translucentAlpha = st.alpha();
            }
        }
        return d;
    }

    private static boolean isHand(String cls) {
        return "hand_solid".equals(cls) || "hand_translucent".equals(cls);
    }

    /** the hand class's pass in {@code stage}; the other hand program when the stage has none (HAND_TEXT in the translucent hand) */
    private String handPass(String cls, String stage) {
        String p = ex.passFor(cls, stage);
        return p != null ? p : ex.passFor(cls.equals("hand_solid") ? "hand_translucent" : "hand_solid", stage);
    }

    /**
     * BufferUploader.drawWithShader asks this before the draw: true = skip it. In the SHADOW sub-mode a draw with
     * no shadow class (or a failed world pass, or a non-triangle draw) must not happen: it would land raster in the scene
     * with the shadow pass's vertices. Cached per shader object.
     */
    public boolean drops(Object key, String shader, List<String> elements, boolean triangles) {
        if (sub != Sub.SHADOW)
            return false;
        if (failure != null || !triangles)
            return true;
        Boolean b = dropCache.get(key);
        if (b == null) {
            Decision d = decideShadow(shader, elements, true, false);
            b = d.opaquePass == null;
            dropCache.put(key, b);
        }
        return b;
    }

    /**
     * Class drawn BEFORE deferred (opaque programs, main halves). UNVERIFIED: check in G3b. A translucent vanilla type
     * flushed before translucent terrain (vanilla endBatch of translucent sheets) is drawn with its opaque sibling (Iris'
     * fallback chain); classes with only a translucent program stay raster before deferred.
     */
    static String opaqueClass(String cls) {
        return switch (cls) {
            // Iris draws translucent entity / block-entity types before deferred with EntitiesTrans / BlockTrans
            // (PassGraph gives both classes a gbuffers-solid entry; the opaque program when the pack has no translucent file)
            case "particles_translucent" -> "particles_opaque";
            case "weather", "world_border", "hand_solid", "hand_translucent" -> null;
            default -> cls;
        };
    }

    /**
     * Class drawn AFTER deferred (translucent programs, the halves after the deferred flip). UNVERIFIED: check in G3b.
     * An opaque program's output after deferred would be lost (deferred already consumed it), so classes without a
     * translucent sibling stay raster here (drawn over the pack output by the raster-over composite).
     */
    static String translucentClass(String cls) {
        return switch (cls) {
            case "entities", "entities_translucent" -> "entities_translucent";
            case "block_entities", "block_entities_translucent" -> "block_entities_translucent";
            case "particles_opaque", "particles_translucent" -> "particles_translucent";
            case "weather" -> "weather";
            case "world_border" -> "world_border";
            case "clouds" -> "clouds";
            default -> null;
        };
    }

    /** Iris-style fallback when the pack has no program for a class (UNVERIFIED: check in G3b) */
    static final Map<String, String> FALLBACK = Map.of(
            "clouds", "particles_opaque",
            "spider_eyes", "entities",
            "entities_glowing", "entities",
            "lightning", "entities",
            "beacon_beam", "entities",
            "damaged_block", "block_entities",
            "outline", "particles_opaque");

    // ------------------------------------------------------------------------------------------------ warm-up

    static final List<String> NEW_ENTITY = List.of("Position", "Color", "UV0", "UV1", "UV2", "Normal"),
            PARTICLE = List.of("Position", "UV0", "Color", "UV2"), POSITION = List.of("Position"),
            POSITION_TEX = List.of("Position", "UV0"), BLOCK = List.of("Position", "Color", "UV0", "UV2", "Normal");
    /** translucent blend (SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA) as VK factor numbers */
    static final int[] TRANSLUCENT = {6, 7, 1, 7};

    /**
     * The vanilla render types warmed at pack load: {shader, vertex elements, depthTest, depthWrite, cull, blend}.
     * UNVERIFIED: check in G3b (replace with the G3b0 observe report's list: the states vanilla really binds).
     */
    static final Object[][] WARM = {
            {"rendertype_entity_solid", NEW_ENTITY, true, true, true, null},
            {"rendertype_entity_cutout", NEW_ENTITY, true, true, true, null},
            {"rendertype_entity_cutout_no_cull", NEW_ENTITY, true, true, false, null},
            {"rendertype_entity_cutout_no_cull", NEW_ENTITY, true, true, true, null},
            {"rendertype_entity_translucent", NEW_ENTITY, true, true, false, TRANSLUCENT},
            {"rendertype_entity_translucent_cull", NEW_ENTITY, true, true, true, TRANSLUCENT},
            {"rendertype_item_entity_translucent_cull", NEW_ENTITY, true, true, true, TRANSLUCENT},
            {"rendertype_entity_shadow", NEW_ENTITY, true, false, true, TRANSLUCENT},
            {"rendertype_armor_cutout_no_cull", NEW_ENTITY, true, true, false, null},
            {"particle", PARTICLE, true, true, false, TRANSLUCENT},
            {"particle", PARTICLE, true, true, false, null},
            {"position", POSITION, false, false, false, null},
            {"position", POSITION, false, false, false, TRANSLUCENT},
            {"position_tex", POSITION_TEX, false, false, false, new int[]{6, 1, 1, 0}},
            // crumbling keeps vanilla's POLYGON_OFFSET_LAYERING (polygonOffset(-1, -10): slope -1, constant -10)
            {"rendertype_crumbling", BLOCK, true, false, true, new int[]{4, 2, 1, 0}, new DrawState(GL_LEQUAL, 0xF, -10f, -1f, 0)},
            {"vulkrow:weather", PARTICLE, true, false, false, TRANSLUCENT}, // rain/snow: depthMask false outside Fabulous, blend, no cull
            // moving pistons / falling blocks (chunk-layer types in the BE / ENTITIES phase: MOVING_BLOCK, gbuffers_block)
            {"rendertype_solid", BLOCK, true, true, true, null},
    };

    /** compiles the WARM permutations for both phases now (pack load / executor rebuild); returns how many exist */
    public int warm() {
        if (!substitute)
            return 0;
        for (Object[] w : WARM) {
            @SuppressWarnings("unchecked") List<String> el = (List<String>) w[1];
            String sh = (String) w[0];
            boolean dt = (Boolean) w[2], dw = (Boolean) w[3], cull = (Boolean) w[4];
            int[] b = (int[]) w[5];
            DrawState ds = w.length > 6 ? (DrawState) w[6] : DrawState.DEFAULT;
            long state = b == null ? stateKey(dt, dw, cull, false, 0, 0, 0, 0, ds) : stateKey(dt, dw, cull, true, b[0], b[1], b[2], b[3], ds);
            List<String> names = b == null ? null : blendList(b[0], b[1], b[2], b[3], ds.blendOp());
            // entity render types are also block-entity types (chests, beds, signs, banners in the BE phase: gbuffers_block)
            int[] ctxs = sh.equals("rendertype_solid") ? new int[]{Substitution.BLOCK_ENTITIES}
                    : sh.startsWith("rendertype_") && el == NEW_ENTITY ? new int[]{0, Substitution.BLOCK_ENTITIES}
                    : new int[]{sh.startsWith("position") ? Substitution.SKY : 0};
            for (int ctx : ctxs) {
                Decision d = decide(sh, el, true, ctx);
                for (String pass : new String[]{d.opaquePass, d.translucentPass})
                    if (pass != null)
                        ex.substitutePipeline(pass, d.layout, state, dt, dw, cull, names, ds);
            }
        }
        return ex.substitutedPipelines();
    }

    /** VK blend factor number -> the name PipelineDesc blends use */
    private static final String[] BLEND_OPS = {"ADD", "SUBTRACT", "REVERSE_SUBTRACT", "MIN", "MAX"};

    /** 4 factor names, plus colour and alpha op names when the op is not ADD (VkPackBackend reads both forms) */
    static List<String> blendList(int srcRgb, int dstRgb, int srcA, int dstA, int vkBlendOp) {
        if (vkBlendOp <= 0 || vkBlendOp >= BLEND_OPS.length)
            return List.of(factor(srcRgb), factor(dstRgb), factor(srcA), factor(dstA));
        String op = BLEND_OPS[vkBlendOp];
        return List.of(factor(srcRgb), factor(dstRgb), factor(srcA), factor(dstA), op, op);
    }

    static String factor(int vk) {
        return switch (vk) {
            case 0 -> "ZERO";
            case 1 -> "ONE";
            case 2 -> "SRC_COLOR";
            case 3 -> "ONE_MINUS_SRC_COLOR";
            case 4 -> "DST_COLOR";
            case 5 -> "ONE_MINUS_DST_COLOR";
            case 6 -> "SRC_ALPHA";
            case 7 -> "ONE_MINUS_SRC_ALPHA";
            case 8 -> "DST_ALPHA";
            case 9 -> "ONE_MINUS_DST_ALPHA";
            case 14 -> "SRC_ALPHA_SATURATE";
            default -> "ONE";
        };
    }

    /** one line per class: substituted draws this frame */
    public String report() {
        List<String> l = new ArrayList<>();
        perClass.forEach((k, v) -> l.add(k + " " + v[0]));
        java.util.Collections.sort(l);
        return "binds substituted " + substitutedBinds + " raster " + rasterBinds + ", draws " + substitutedDraws + ", attachment switches "
                + passBegins + ", pipelines " + ex.substitutedPipelines() + (l.isEmpty() ? "" : ", " + String.join(", ", l))
                + (failure != null ? ", FAILED: " + failure : "");
    }

    /** open-addressing long -> int map (no boxing on the per-bind path) */
    static final class LongIntMap {
        static final int MISSING = Integer.MIN_VALUE;
        private long[] keys = new long[8];
        private int[] vals = new int[8];
        private boolean[] used = new boolean[8];
        private int size;

        int get(long k) {
            int mask = keys.length - 1;
            for (int i = (int) (mix(k) & mask); used[i]; i = (i + 1) & mask)
                if (keys[i] == k)
                    return vals[i];
            return MISSING;
        }

        void put(long k, int v) {
            if ((size + 1) * 2 > keys.length)
                grow();
            int mask = keys.length - 1;
            int i = (int) (mix(k) & mask);
            while (used[i] && keys[i] != k)
                i = (i + 1) & mask;
            if (!used[i])
                size++;
            used[i] = true;
            keys[i] = k;
            vals[i] = v;
        }

        private void grow() {
            long[] ok = keys;
            int[] ov = vals;
            boolean[] ou = used;
            keys = new long[ok.length * 2];
            vals = new int[ok.length * 2];
            used = new boolean[ok.length * 2];
            size = 0;
            for (int i = 0; i < ok.length; i++)
                if (ou[i])
                    put(ok[i], ov[i]);
        }

        private static long mix(long k) {
            k ^= k >>> 33;
            k *= 0xff51afd7ed558ccdL;
            return k ^ (k >>> 33);
        }
    }
}
