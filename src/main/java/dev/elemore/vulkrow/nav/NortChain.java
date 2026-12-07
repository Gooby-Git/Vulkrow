package dev.elemore.vulkrow.nav;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.DepthConvention;
import dev.elemore.vulkrow.frame.ImageState;
import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;
import dev.elemore.vulkrow.nav.light.LightChain;
import dev.elemore.vulkrow.nav.light.LightGraph;
import dev.elemore.vulkrow.nav.light.LightModel;
import dev.elemore.vulkrow.nav.shadow.ShadowChain;
import dev.elemore.vulkrow.nav.shadow.ShadowGraph;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * the No-RT world light as passes of the MAIN frame graph (Minecraft-free: the game's
 * {@link NortWorld} and the offline nortMainReplay drive the same object). Declared through NavRuntime's one main-graph
 * contributor ({@code MainGraph.SlotPasses}); the slot's passes run when the slot is entered.
 * <ul>
 *   <li>AFTER_OPAQUE_TERRAIN: {@code snapshot:}{@value #DEPTH_OPAQUE} = the scene depth after the opaque terrain (the
 *       G-buffer's depth; snapshot, executor-recorded copy).</li>
 *   <li>AFTER_TRANSLUCENT: {@code snapshot:}{@value #DEPTH_TRANSLUCENT} (the depth now: the water surfaces; a copy, so a
 *       D24S8 scene depth is sampled through a depth-only view), shadow.resolve + shadow.up over the LEGACY cascades
 *       (deferred.ShadowPass's api 4 maps, read in GENERAL: {@link Access#SAMPLED_GENERAL_COMPUTE}), the LightChain
 *       (gi.trace, gi.filter, ssr.hiz, ssr.trace, light.resolve with the WATER spec over the sky chain's octa map),
 *       {@value #ENCODE} (world.hdr H -> display RGBA8, premultiplied, only where the graph owns the pixel: CPU twin
 *       {@link NortModel}) and {@value #COMPOSITE} (premultiplied OVER onto scene.color, ui_composite.frag).</li>
 * </ul>
 * Skip group: every pass is in {@link #GROUP} = the sky chain's group: light.resolve / ssr.trace read SkyChain's TRANSIENT
 * octa map, and the compiler allows a transient first written by a skippable pass only for passes of the same group (the
 * depth snapshot is a transient read one slot later for the same reason).
 * <p>
 * Gate: a plan with these passes is selected at frame start from the layout ({@link Key}); whether a frame really is a nort
 * frame is decided later (the caller's AFTER_OPAQUE_TERRAIN hook: the snapshot ran, the G-buffer is this frame's, the sky
 * drew). Every AFTER_TRANSLUCENT body records only while {@link #armed}; the first one of a frame runs {@link #prep} (the
 * caller's per-frame settings, filled after the legacy cascades were fitted). An unarmed frame records barriers only and
 * the legacy api-4 frames keep the picture.
 * <p>
 * Steady state allocates nothing: settings are filled in place, bodies bind through {@link ImgCache}, pipeline handles are
 * cached per declared chain, imports are found by name once per plan.
 */
public final class NortChain implements AutoCloseable {
    public static final String DEPTH_OPAQUE = "nort.depth.opaque", DEPTH_TRANSLUCENT = "nort.depth.translucent", COLOR = "nort.color",
            ENCODE = "nort.encode", COMPOSITE = "nort.composite";
    /**
     * the terrain relight moved to AFTER_ENTITIES (after the entities and their legacy light / shadow draws):
     * the depth after the entities, the picture after the terrain composite (the water floor), the AFTER_TRANSLUCENT water
     * passes (water-only light.resolve as {@value #WATER_RESOLVE}, its encode and composite)
     */
    public static final String DEPTH_ENTITIES = "nort.depth.entities", COLOR_ENTITIES = "nort.color.entities", WATER_HDR = "nort.water.hdr",
            WATER_COLOR = "nort.water.color", WATER_ENCODE = "nort.water.encode", WATER_COMPOSITE = "nort.water.composite",
            WATER_RESOLVE = dev.elemore.vulkrow.nav.light.LightGraph.WATER_RESOLVE;
    /**
     * render scale: the render-size world image set (SceneTarget's world colour / depth, VulkanMod images with
     * their trackers) every nort pass works on when {@link Key#scaled}; the WORLD_END depth snapshot (after the LOD late
     * composite: the atmosphere sees the LOD depth).
     */
    public static final String WORLD_COLOR = "nort.world.color", WORLD_DEPTH = "nort.world.depth", DEPTH_WORLD_END = "nort.depth.worldEnd";
    public static final String ENCODE_SHADER = "nort_encode.comp";
    /** the premultiplied OVER full-screen fragment (frame.vk.MainFrame.UI_COMPOSITE_SHADER) */
    public static final String COMPOSITE_SHADER = "ui_composite.frag";
    /** imports bound by name every frame ({@link #bind}) */
    public static final String GB_W0 = "nort.gb.w0", GB_W1 = "nort.gb.w1", GB_W2 = "nort.gb.w2", GB_TRANS = "nort.gb.translucent",
            VOLUME = "nort.light.volume", TAGS = "nort.light.tags", WATER_SET = "nort.water.set";
    static final String[] GB = {GB_W0, GB_W1, GB_W2, GB_TRANS};
    static final String[] MAPS = {"nort.shadow.map0", "nort.shadow.map1", "nort.shadow.map2", "nort.shadow.map3"};
    /** SkyChain's transient octahedral sky map in the same main graph (the water composite's sky reflection) */
    public static final String SKY_OCTA = "sky.octaMap";
    /**
     * the graph cascades. {@value #CULL} (compute, side effect, at AFTER_OPAQUE_TERRAIN): the caster frame's prep
     * ({@link CasterSource#prep}: fits, light, {@link ShadowChain.Settings#plan}) and the GPU cull; it adds the skip bits of the
     * cached cascades ({@link #casterGroup}) to the frame's mask, so their rasters and hook passes record barriers only and the
     * maps keep last frame's depth. The maps are imported as {@code shadow.map<c>} ({@link ShadowChain.Maps}, owned here).
     */
    public static final String CULL = "shadow.cull", CASTER_MAP = "shadow.map";

    /** the main-plan skip group of graph cascade {@code c} (its raster and the hook passes declared on it) */
    public static int casterGroup(int c) {
        return MainGraph.contributorGroup(c);
    }

    /** the game's (or a harness's) casters of the graph cascades */
    public interface CasterSource {
        /**
         * Inside {@value #CULL}, once per frame: is this a caster frame (the world, a shadow dimension, enough light, the key's
         * shape)? If so fill {@code s} (light, view, {@link ShadowChain.Settings#plan} with the caster generation) and return true.
         */
        boolean prep(ShadowChain.Settings s);

        /** the per-cascade GPU cull for this frame's planned cascades (no rendering scope open) */
        void cull(GraphExecutor.PassContext c, ShadowChain.Settings s);

        /** cascade {@code cascade}'s casters inside its open, cleared depth scope ({@code viewProj}: camera-relative world -> clip) */
        void draw(GraphExecutor.PassContext c, int cascade, float[] viewProj);

        /**
         * this frame's entity casters (entities, block entities) into cascade {@code cascade} inside its open depth
         * scope (loaded: the terrain is there), at AFTER_ENTITIES; only in frames that redrew the cascade
         */
        default void drawEntities(GraphExecutor.PassContext c, int cascade, float[] viewProj) {
        }

        /**
         * a cheap signature of this frame's entity casters (geometry and placement, independent of the camera's
         * rotation), read at AFTER_ENTITIES: a cached cascade redraws when it holds other entities than this signature's
         */
        default long entitySignature() {
            return 0L;
        }

        /**
         * cascade {@code cascade}'s translucent casters (water, stained glass, ice) inside its tint scope: colour =
         * the tint map (cleared to 1, multiplied: ShadowRaster's translucent pipeline with {@code waterMark} 1), depth = the
         * cascade's finished opaque map, tested read-only. Only cascades below the key's tint count, only when the cascade redrew.
         */
        default void drawTranslucent(GraphExecutor.PassContext c, int cascade, float[] viewProj) {
        }
    }

    /**
     * entities cast into the graph cascades ({@value #ENTITY_SIG} + {@code shadow.e<c>} at AFTER_ENTITIES; set by the
     * owner before the first declaration, plan-level: a change needs a new plan)
     */
    public boolean entityCasters;
    /**
     * the entities are lit by the graph ({@code shadow.entity} with graph casters, {@value LightChain#ENTITY} and
     * {@value #ENTITY_COMPOSITE}); deferred.LightFrame's entity draws step aside (plan-level, like {@link #entityCasters})
     */
    public boolean entityLight;
    public static final String ENTITY_SIG = "shadow.entities", ENTITY_RASTER = "shadow.e", ENTITY_COLOR = "nort.entity.color",
            ENTITY_COMPOSITE = "nort.entity.composite";
    /** harness taps (null in game): the entity mask and the entity colour written to these imports */
    public Resource tapEntityMask, tapEntity;
    /** entity caster telemetry: generation bumps, entity rasters recorded */
    public long statEntityBumps, statEntityCascades;
    private final long[] bakedSig = new long[ShadowChain.ENTITY_CASCADES];
    private long lastEntitySig;

    /** set by the owner before the first frame (null: a caster key records nothing and every frame stays legacy) */
    public CasterSource casters;
    /** the exception that turned {@link #casters} off (the owner logs it once), else null */
    public volatile Throwable casterError;
    /** extra usage bits of the caster maps (a harness adds TRANSFER_SRC for readback) */
    public int casterMapUsage;
    /** harness tap for shadow.tintAt (null in game); tint passes recorded (telemetry, tests) */
    public Resource tapTint;
    public long statTintCascades;
    private ShadowChain.TintMaps tintMaps;
    private Resource[] pendingTints;
    private final Resource[] tintRes = new Resource[3];
    /** the water floor after the entity light ({@value #COLOR_FLOOR}: a submerged entity seen through water is lit like terrain) */
    public static final String COLOR_FLOOR = "nort.color.floor";

    /** the skip group of every nort pass (see the class doc) */
    public static final int GROUP = MainGraph.passGroup(MainGraph.Slot.NAV_SKY);
    /** std140 bytes of the atmosphere block (AtmosChain.BLOCK_BYTES; the constructor's parameter shadows the package name) */
    static final int ATMOS_BLOCK_BYTES = dev.elemore.vulkrow.nav.atmos.AtmosChain.BLOCK_BYTES;
    /** the compact G-buffer word format (deferred.GBufferTargets.COMPACT_FORMAT) */
    public static final int WORD_FORMAT = VK_FORMAT_R32_UINT;
    /** bytes of the water material bitset (nav.water.WaterApply.MATERIAL_WORDS x 4) */
    public static final long WATER_SET_BYTES = 65536 / 32 * 4L;

    /**
     * What the declarations depend on (part of the main plan key through NavRuntime.Layout; equals-compared). {@code cascades}
     * 0 = no shadow mask (light.resolve lit everywhere); {@code mapFormat}/{@code mapSize}: the legacy cascades.
     */
    public record Key(int cascades, int mapFormat, int mapSize, boolean gi, boolean water, boolean ssr, boolean atmos, int worldW, int worldH,
                      boolean casters, Object hooks, int tints) {
        public Key(int cascades, int mapFormat, int mapSize, boolean gi, boolean water, boolean ssr, boolean atmos, int worldW, int worldH) {
            this(cascades, mapFormat, mapSize, gi, water, ssr, atmos, worldW, worldH, false, null, 0);
        }

        public Key(int cascades, int mapFormat, int mapSize, boolean gi, boolean water, boolean ssr, boolean atmos, int worldW, int worldH,
                   boolean casters, Object hooks) {
            this(cascades, mapFormat, mapSize, gi, water, ssr, atmos, worldW, worldH, casters, hooks, 0);
        }

        /**
         * {@code n} tint maps on the nearest graph cascades (coloured translucent shadows; needs {@link #casters} and
         * more than one cascade, else 0): {@code shadow.t<c>} after each tinted cascade, shadow.up tints the mask
         */
        public Key withTints(int n) {
            int t = casters && cascades > 1 ? Math.max(0, Math.min(Math.min(3, cascades), n)) : 0;
            return t == tints ? this : new Key(cascades, mapFormat, mapSize, gi, water, ssr, atmos, worldW, worldH, casters, hooks, t);
        }

        /**
         * {@code casters} = the cascades are drawn by the graph ({@link #CULL}, {@code shadow.c0..cN} at
         * AFTER_OPAQUE_TERRAIN into the chain's own D32 {@link ShadowChain.Maps}; {@code mapFormat} must be
         * {@link ShadowChain#DEPTH_FORMAT}); {@code hooks} = frame.ShadowCasters.layout() of the registered caster hooks (the
         * LOD lane), part of the key so a hook change rebuilds the plan
         */
        public Key withCasters(boolean on, Object hookLayout) {
            return new Key(cascades, mapFormat, mapSize, gi, water, ssr, atmos, worldW, worldH, on, hookLayout, on ? tints : 0);
        }

        public Key(int cascades, int mapFormat, int mapSize, boolean gi, boolean water, boolean ssr) {
            this(cascades, mapFormat, mapSize, gi, water, ssr, false);
        }

        public Key(int cascades, int mapFormat, int mapSize, boolean gi, boolean water, boolean ssr, boolean atmos) {
            this(cascades, mapFormat, mapSize, gi, water, ssr, atmos, 0, 0);
        }

        /** the passes run on the render-size world image set ({@link #WORLD_COLOR} / {@link #WORLD_DEPTH}) */
        public boolean scaled() {
            return worldW > 0;
        }

        public boolean same(int c, int f, int s, boolean g, boolean w, boolean r, boolean a) {
            return same(c, f, s, g, w, r, a, 0, 0);
        }

        public boolean same(int c, int f, int s, boolean g, boolean w, boolean r, boolean a, int ww, int wh) {
            return same(c, f, s, g, w, r, a, ww, wh, false, null);
        }

        /** {@code h} compared by identity (the caller keeps its old list while ShadowCasters.sameLayout holds) */
        public boolean same(int c, int f, int s, boolean g, boolean w, boolean r, boolean a, int ww, int wh, boolean cast, Object h) {
            return same(c, f, s, g, w, r, a, ww, wh, cast, h, 0);
        }

        /** with the tint map count */
        public boolean same(int c, int f, int s, boolean g, boolean w, boolean r, boolean a, int ww, int wh, boolean cast, Object h, int t) {
            return cascades == c && mapFormat == f && mapSize == s && gi == g && water == w && ssr == r && atmos == a && worldW == ww && worldH == wh
                    && casters == cast && hooks == h && tints == t;
        }
    }

    /** this frame's handles, filled in place by the caller before {@link #bind} (no allocation) */
    public static final class Frame {
        /** compact G-buffer words w0, w1, w2 and the translucent word (VulkanMod images: their layout trackers) */
        public final long[] gbImage = new long[4], gbView = new long[4];
        public final ImageState[] gbState = new ImageState[4];
        public int gbWidth, gbHeight;
        /** the legacy cascades (api 4 targets: GENERAL, no tracker) and their sampled views */
        public final long[] mapImage = new long[4], mapView = new long[4];
        /** light volume (the buffer of the last flood step), slot tags, water material bitset (VkBuffers) */
        public long volume, tags, waterSet;
        /** render scale: the world image set (bound only when the key is scaled) */
        public long worldColorImage, worldColorView, worldDepthImage, worldDepthView;
        public ImageState worldColorState, worldDepthState;
    }

    public final LightChain.Settings light = new LightChain.Settings();
    public final ShadowChain.Settings shadow = new ShadowChain.Settings();
    /** WORLD_END (lane/NORT-atmos slice 5b): the atmosphere's settings, filled per frame by the caller ({@code atmos.shadow}: set here) */
    public final dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings atmos = new dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings();
    public final Frame frame = new Frame();
    public final NavPipelines pipes;
    private final NavDevice device;
    private final LightChain.Params params, waterParams;
    private final NavUbo shadowUbo, atmosUbo;

    /** set per frame by the caller (after {@link #bind}): this frame's AFTER_TRANSLUCENT bodies record */
    public boolean armed;
    /** set per frame by the caller in an armed frame: the WORLD_END atmosphere bodies record (its settings are this frame's) */
    public boolean atmosOn;
    /** per-frame settings fill, run by the first armed body of a frame (may set {@link #armed} false); null = none */
    public Runnable prep;
    /** harness taps (null in game): shadow mask / world.hdr written to these imports, world.hdr@prev read from one, the atmosphere */
    public Resource tapMask, tapHdr, tapHdrPrev, tapAtmos, tapWater;
    /** frames bound, gated bodies skipped, armed frames recorded (telemetry, tests) */
    public long statFrames, statGated, statArmed;

    long frameNo, preparedFrame = -1, atmosRecorded = -1, castersFrame = -1;
    /** caster frames, cascades drawn / reused (telemetry, tests) */
    public long statCasterFrames, statCascadesDrawn, statCascadesCached;
    private ShadowChain.Maps casterMaps;
    private Resource[] pendingMaps;
    private final Resource[] casterRes = new Resource[4];
    /** hook passes declared on each caster cascade, by the cascade resource (one plan's set per resource) */
    private final java.util.IdentityHashMap<Resource, List<dev.elemore.vulkrow.frame.ShadowCasters.Declared>> hookDecl = new java.util.IdentityHashMap<>();
    private GraphExecutor binderExec;
    private dev.elemore.vulkrow.frame.ShadowCasters.Binder binder;
    private RenderGraph pendingGraph, atGraph;
    private Resource pendingOpaque, pendingColor, pendingDepth;
    /** the world images of the plan bound last (null when not scaled) */
    private Resource worldColorRes, worldDepthRes;
    /** what the AFTER_TRANSLUCENT declaration made, for the WORLD_END atmosphere of the same graph */
    private Resource atTrans, atVol, atTags, atSky, atColor, atDepth;
    /** what the AFTER_ENTITIES declaration made, for the AFTER_TRANSLUCENT water of the same graph */
    private RenderGraph aeGraph;
    private Resource aeEntities, aeFloor, aeHdrPrev, aeWaterSet;
    private final Resource[] aeGb = new Resource[4];
    private Resource[] atMaps;
    private CompiledGraph boundPlan;
    /** the plan bound last has the AFTER_TRANSLUCENT water passes (light.water): the key's water flag alone does not say it */
    private boolean planWater;
    private final Resource[] gbRes = new Resource[4], mapRes = new Resource[4];
    private Resource volRes, tagRes, waterRes;
    private boolean closed;
    /**
     * the world depth convention of the plan being declared, read from the slot depth at AFTER_OPAQUE_TERRAIN
     * (MainGraph declares REVERSED on scene.depth from its key; STANDARD stays undeclared). Every nort expect uses it.
     */
    private DepthConvention depthConv = DepthConvention.STANDARD;

    public NortChain(NavDevice dev, int framesInFlight, NavPipelines pipes) {
        this.device = dev;
        this.pipes = pipes;
        LightChain.Params p = new LightChain.Params(dev, framesInFlight), pw = null;
        NavUbo su = null;
        try {
            pw = new LightChain.Params(dev, framesInFlight); // the water resolve's own block (another pass of the same frame)
            su = new NavUbo(dev, framesInFlight, ShadowChain.BLOCK_BYTES, "nort shadow block");
            atmosUbo = new NavUbo(dev, framesInFlight, ATMOS_BLOCK_BYTES, "nort atmos block");
        } catch (RuntimeException e) {
            p.close();
            if (pw != null) pw.close();
            if (su != null) su.close();
            throw e;
        }
        waterParams = pw;
        shadowUbo = su;
        params = p;
        shadow.skyDepth = atmos.skyDepth = depthConv.clearValue(); // until a plan is declared (declare() / NortWorld.bind per frame)
    }

    /** every pipeline the chain records for a scene colour format (prewarm with the post / sky permutations) */
    public static List<NavPipelines.Wanted> permutations(int sceneFormat) {
        List<NavPipelines.Wanted> w = new ArrayList<>(LightChain.permutations());
        w.addAll(ShadowChain.permutations());
        w.addAll(ShadowChain.entityPermutations());
        w.add(NavPipelines.Wanted.computeWide(ENCODE_SHADER, ENCODE_DRY));
        w.add(NavPipelines.Wanted.computeWide(ENCODE_SHADER, ENCODE_WATER));
        w.add(NavPipelines.Wanted.fullscreenOver(COMPOSITE_SHADER, NavPipelines.Spec.NONE, sceneFormat));
        w.addAll(dev.elemore.vulkrow.nav.atmos.AtmosChain.permutations(sceneFormat));
        return w;
    }

    static final NavPipelines.Spec ENCODE_DRY = new NavPipelines.Spec(0, 0), ENCODE_WATER = new NavPipelines.Spec(0, 1);

    // ------------------------------------------------------------------------------------------------ declarations

    /** MainGraph.SlotPasses for {@code k} (null: nothing); called at plan build only */
    public void declare(RenderGraph g, MainGraph.Slot s, Resource color, Resource depth, Key k) {
        if (k == null) return;
        if (s == MainGraph.Slot.AFTER_OPAQUE_TERRAIN) {
            Resource c = color, d = depth;
            // the world depth's convention comes from the slot depth (MainGraph's key: REVERSED on a reversed-Z
            // launch), never assumed; the slot depth itself is MainGraph's and is never re-declared here
            DepthConvention dc = depth.convention();
            if (dc != depthConv) { // the sky markers start from the plan's far value; NortWorld.bind still sets them per frame
                depthConv = dc;
                shadow.skyDepth = atmos.skyDepth = light.skyDepth = dc.clearValue();
            }
            if (k.scaled()) { // render scale: the world phase draws into SceneTarget's render-size set, not scene.color / depth
                c = worldImport(g, WORLD_COLOR, color.format, k);
                d = worldImport(g, WORLD_DEPTH, depth.format, k);
                // the render-size world depth holds what the world phase drew: the same convention (the main plan's
                // world.depth is the slot depth itself, already labelled by MainGraph)
                if (d != depth) g.convention(d, depthConv);
            }
            pendingOpaque = snapshot(g, DEPTH_OPAQUE, d);
            pendingTints = null;
            pendingMaps = k.casters() && k.cascades() > 0 ? declareCasters(g, k) : null;
            pendingColor = c;
            pendingDepth = d;
            pendingGraph = g;
        } else if (s == MainGraph.Slot.AFTER_ENTITIES) {
            if (pendingGraph != g || pendingOpaque == null) return; // the opaque slot is not in this plan: no nort passes
            Resource opaque = pendingOpaque, c = pendingColor, d = pendingDepth;
            Resource[] cm = pendingMaps, tm = pendingTints;
            pendingGraph = null;
            pendingOpaque = pendingColor = pendingDepth = null;
            pendingMaps = pendingTints = null;
            if (k.scaled()) g.extent(k.worldW(), k.worldH());
            try {
                declareEntities(g, c, d, opaque, k, cm, tm);
            } finally {
                g.clearExtent();
            }
            atColor = c;
            atDepth = d;
        } else if (s == MainGraph.Slot.AFTER_TRANSLUCENT) {
            if (aeGraph != g) return;
            aeGraph = null;
            if (k.scaled()) g.extent(k.worldW(), k.worldH());
            try {
                if (aeFloor != null) declareWater(g, atColor, atDepth, k);
            } finally {
                g.clearExtent();
                aeEntities = aeFloor = aeHdrPrev = aeWaterSet = null;
                java.util.Arrays.fill(aeGb, null);
            }
        } else if (s == MainGraph.Slot.WORLD_END) {
            if (k.atmos() && atGraph == g) {
                if (k.scaled()) g.extent(k.worldW(), k.worldH());
                try {
                    declareAtmos(g, atColor, atDepth);
                } finally {
                    g.clearExtent();
                }
            }
            atGraph = null;
            atTrans = atVol = atTags = atSky = atColor = atDepth = null;
            atMaps = null;
        }
    }

    /**
     * WORLD_END (lane/NORT-atmos slice 5b): atmos.march / atmos.up / atmos.apply over the scene colour, replacing deferred.AtmosFrame
     * in the frames they record. Depth = the AFTER_TRANSLUCENT snapshot (a copy: D24S8-safe; what drew after it, particles
     * and weather, is not fogged by depth), maps = the legacy cascades when the key has shadows, sky = SkyChain's octa map.
     */
    private void declareAtmos(RenderGraph g, Resource color, Resource depth) {
        // the depth NOW (after the WORLD_END slot's ext@ pass, which hosts the LOD late composite): the atmosphere
        // fogs the distant terrain the LOD composite drew, as deferred.AtmosFrame's own main depth copy at 880 does
        Resource now = snapshot(g, DEPTH_WORLD_END, depth);
        int first = g.passes().size();
        atmos.shadow = atMaps != null ? shadow : null;
        dev.elemore.vulkrow.nav.atmos.AtmosChain.declare(g, new dev.elemore.vulkrow.nav.atmos.AtmosGraph.Inputs(color, now, atMaps, atVol, atTags, atSky,
                null, tapAtmos), atmos, pipes, atmosUbo);
        List<Pass> all = g.passes();
        for (int i = first; i < all.size(); i++) {
            Pass q = all.get(i);
            if (q.skipGroup() < 0) q.skippable(GROUP);
            if (q.body() != null) q.body(gateAtmos(q.body()));
            for (Pass.Use u : q.uses()) if (u.resource() == now) q.expect(now, depthConv);
        }
    }

    /** records {@code b} only when this frame's atmosphere is on (an armed frame whose WORLD_END hook filled the settings) */
    private Pass.Body gateAtmos(Pass.Body b) {
        return ctx -> {
            if (!armed || !atmosOn || closed) {
                statGated++;
                return;
            }
            atmosRecorded = frameNo;
            b.record(ctx);
        };
    }

    /** true when this frame's atmosphere passes recorded (deferred.AtmosFrame steps aside) */
    public boolean atmosRecorded() {
        return atmosRecorded == frameNo;
    }

    /**
     * one image of the render-size world set (a VulkanMod image: its tracker is the import's ImageState, bound per
     * frame; a foreign recorder's layout changes are fixed up at every span close, as for scene.color / scene.depth)
     */
    private static Resource worldImport(RenderGraph g, String name, int format, Key k) {
        for (Resource r : g.resources()) if (r.name.equals(name)) return r; // declared earlier in this graph (the sky at NAV_SKY: one import per image)
        // a scaled main plan imports this very set itself (MainGraph "world.color" / "world.depth", render size
        // class, the same trackers): the passes work on those (a second import of one image would split its tracked state)
        String main = name.equals(WORLD_COLOR) ? "world.color" : name.equals(WORLD_DEPTH) ? "world.depth" : null;
        if (main != null)
            for (Resource r : g.resources())
                if (r.name.equals(main)) {
                    if (r.width != k.worldW() || r.height != k.worldH())
                        throw new IllegalStateException("nort render size " + k.worldW() + "x" + k.worldH() + " != the main plan's " + main + " " + r.width + "x" + r.height);
                    return r;
                }
        boolean d = Resource.isDepth(format);
        int layout = d ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        return g.importImage(name, format, k.worldW(), k.worldH(), d ? DEPTH_TESTS : VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                d ? VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT : VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, layout, layout,
                VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, !d);
        // the colour is an OUTPUT (a cull root): its readers (the upscaler, endWorld's blit) are outside the graph; without the
        // flag the compiler culled sky.compose, light.resolve, encode, composite and the atmosphere (nortMainReplay)
    }

    /**
     * the image the sky chain composes onto at NAV_SKY: under render scale ({@link Key#scaled}) the render-size
     * world colour ({@link #WORLD_COLOR}, the same import the nort passes use later), else {@code color}. The sky's octa map
     * then belongs to the frame the water reads, so the water composite stays on when scaled.
     */
    public static Resource skyTarget(RenderGraph g, Resource color, Key k) {
        return k != null && k.scaled() ? worldImport(g, WORLD_COLOR, color.format, k) : color;
    }

    private static Resource snapshot(RenderGraph g, String name, Resource depth) {
        Resource snap = g.snapshot(name, depth);
        for (Pass p : g.passes()) // declaration time only (passes() copies)
            if (p.name.equals("snapshot:" + name)) p.skippable(GROUP);
        return snap;
    }

    /** one declared AFTER_TRANSLUCENT chain: its resources, cached descriptor forms and pipeline handles */
    private final class Plan {
        Resource hdr, opaque, trans, word, waterSet, out, color;
        boolean water;
        long encodePipe, compositePipe;
        final ImgCache img = new ImgCache(6);
        final ResourceHeap.Img[] eS = new ResourceHeap.Img[3], eU = new ResourceHeap.Img[1], eO = new ResourceHeap.Img[1], cS = new ResourceHeap.Img[1];
        final long[] eB = new long[1];
    }

    /**
     * AFTER_ENTITIES: the depth after the entities, shadow.resolve, GI, light.resolve (no water), encode + composite where the
     * G-buffer covers the pixel and nothing drew in front of the opaque terrain (the entities keep their colour; glass, water
     * and particles draw over the relit terrain afterwards); with water, the picture after the composite is snapshotted as the
     * water's floor (submerged entities included).
     */
    private void declareEntities(RenderGraph g, Resource color, Resource depth, Resource opaque, Key k, Resource[] casterMapsRes, Resource[] tints) {
        // the entity casters first (before the resolve reads the maps); gated by the caster frame, not by `armed`
        if (casterMapsRes != null && entityCasters && k.cascades() > 1) declareEntityCasters(g, casterMapsRes);
        int first = g.passes().size();
        int w = depth.width, h = depth.height; // the G-buffer is the world images' size (scene, or the render-scale set: NortWorld checks it)
        Resource ents = snapshot(g, DEPTH_ENTITIES, depth);
        // water passes only with the sky chain's octa map in this plan; without it the translucent word and the water set
        // are not imported either (an import no pass uses left the word's tracker out of step: oldLayout-01197 in nortMainReplay
        // "sky gate, old rule", the state of every in-game water key before NavSlotGate)
        Resource sky = null;
        if (k.water()) for (Resource r : g.resources()) if (r.name.equals(SKY_OCTA)) sky = r;
        boolean water = k.water() && sky != null;
        Resource[] gb = new Resource[4];
        for (int i = 0; i < 4; i++)
            gb[i] = i == 3 && !water ? null : g.importImage(GB[i], WORD_FORMAT, w, h, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, false);
        Resource vol = buffer(g, VOLUME, (long) LightModel.VOXELS * 4), tags = buffer(g, TAGS, LightModel.SLOTS * 4L);
        Resource waterSet = water ? buffer(g, WATER_SET, WATER_SET_BYTES) : null;
        ShadowGraph.Handles sh = null;
        if (casterMapsRes != null) { // the graph cascades of this plan (drawn at AFTER_OPAQUE_TERRAIN, read-only depth)
            shadow.cascades = k.cascades();
            shadow.size = k.mapSize();
            sh = ShadowChain.declareResolve(g, new ShadowGraph.Inputs(casterMapsRes, opaque, gb[0], tapMask, null, -1), shadow, Access.SAMPLED_DEPTH_COMPUTE,
                    pipes, shadowUbo);
        } else if (k.cascades() > 0) {
            Resource[] maps = new Resource[k.cascades()];
            // api 4 targets: GENERAL in and out, written by the legacy raster (depth attachment writes: terrain, entity and LOD
            // casters, the pass clears). Precise stages, not ALL_COMMANDS: an ALL_COMMANDS source scope also stalls everything
            // before it, and GraphVerifier's chain test does not expand meta stages
            for (int c = 0; c < maps.length; c++)
                maps[c] = g.importImage(MAPS[c], k.mapFormat(), k.mapSize(), k.mapSize(), DEPTH_TESTS, VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                        VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                        VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, false);
            shadow.cascades = k.cascades();
            shadow.size = k.mapSize();
            sh = ShadowChain.declareResolve(g, new ShadowGraph.Inputs(maps, opaque, gb[0], tapMask, null, -1), shadow, Access.SAMPLED_GENERAL_COMPUTE,
                    pipes, shadowUbo);
        }
        // coloured translucent shadows: the upsample tints the mask and writes the sun tint at the depth after the
        // entities; its body raises the light block's tinted-mask flag for this frame (bind() lowers it)
        Resource tintAt = tints != null && sh != null && casterMapsRes != null
                ? ShadowChain.declareTint(g, sh, tints, ents, tapTint, shadow, pipes, shadowUbo, TINT_ON) : null;
        light.gi = k.gi();
        light.shadow = sh != null;
        light.ssr = k.ssr();
        LightGraph.Handles lh = LightChain.declare(g, new LightGraph.Inputs(gb[0], gb[1], gb[2], opaque, sh != null ? sh.mask() : null, vol, tags,
                tapHdr, tapHdrPrev, null, null), light, pipes, params);
        atGraph = g; // for the WORLD_END atmosphere of this graph
        atVol = vol;
        atTags = tags;
        atSky = sky;
        atMaps = sh != null ? sh.in().maps() : null;
        encodeComposite(g, color, lh.hdr(), opaque, ents, gb[0], tags, false, COLOR, ENCODE, COMPOSITE);
        aeGraph = g;
        // after the composite: the relit floor + the entities (the water's floor; the entity light's forward colour)
        Resource snap = water || entityLight ? g.snapshot(COLOR_ENTITIES, color) : null;
        if (snap != null) for (Pass p : g.passes()) if (p.name.equals("snapshot:" + COLOR_ENTITIES)) p.skippable(GROUP);
        aeFloor = water ? snap : null;
        if (entityLight) {
            declareEntityLight(g, color, snap, ents, opaque, gb, vol, tags, casterMapsRes != null ? sh : null, tintAt);
            // the water's floor is the picture AFTER the entity light, so an entity seen through
            // the water is lit like the terrain beside it before the water absorbs both (was: its forward colour)
            if (water) {
                aeFloor = g.snapshot(COLOR_FLOOR, color);
                for (Pass p : g.passes()) if (p.name.equals("snapshot:" + COLOR_FLOOR)) p.skippable(GROUP);
            }
        }
        aeEntities = ents;
        aeHdrPrev = tapHdrPrev != null ? tapHdrPrev : lh.hdr().prev();
        aeWaterSet = waterSet;
        System.arraycopy(gb, 0, aeGb, 0, 4);
        groupGate(g, first, opaque, ents);
    }

    /**
     * AFTER_TRANSLUCENT (water only): the depth after the translucent layer, ssr.hiz / ssr.trace, the water-only light.resolve over
     * the AFTER_ENTITIES picture (its floor), encode + composite onto the water pixels seen from above.
     */
    private void declareWater(RenderGraph g, Resource color, Resource depth, Key k) {
        int first = g.passes().size();
        Resource trans = snapshot(g, DEPTH_TRANSLUCENT, depth);
        atTrans = trans;
        Resource out = tapWater != null ? tapWater : g.transientImage(WATER_HDR, VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        LightGraph.Water wt = new LightGraph.Water(trans, aeGb[3], aeWaterSet, atSky, null, null, k.ssr(), aeFloor);
        LightGraph.Handles lh = LightChain.declare(g, new LightGraph.Inputs(aeGb[0], aeGb[1], aeGb[2], aeEntities, null, atVol, atTags,
                out, aeHdrPrev, null, wt), light, pipes, waterParams, false);
        encodeComposite(g, color, lh.hdr(), aeEntities, trans, aeGb[3], aeWaterSet, true, WATER_COLOR, WATER_ENCODE, WATER_COMPOSITE);
        groupGate(g, first, aeEntities, trans);
    }

    /**
     * the entity light at AFTER_ENTITIES: with graph casters {@code shadow.entity} (the sun visibility of the pixels
     * drawn after the terrain phase), {@value LightChain#ENTITY} (their light as a factor on the colour snapshot after the terrain
     * composite) and {@value #ENTITY_COMPOSITE} (premultiplied OVER, a = 1 only there). Without graph casters the factor has no
     * shadow term (the legacy ShadowPass.apply darkens the entities in those frames).
     */
    private void declareEntityLight(RenderGraph g, Resource color, Resource snap, Resource ents, Resource opaque, Resource[] gb, Resource vol, Resource tags,
                                    ShadowGraph.Handles sh, Resource tintAt) {
        Resource mask = sh != null ? ShadowChain.declareEntity(g, sh, ents, tapEntityMask, shadow, Access.SAMPLED_DEPTH_COMPUTE, pipes, shadowUbo) : null;
        Plan p = new Plan();
        p.out = tapEntity != null ? tapEntity : g.transientImage(ENTITY_COLOR, VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        LightChain.declareEntity(g, new LightChain.EntityInputs(ents, mask, snap, opaque, gb[0], gb[1], gb[2], vol, tags, p.out, tintAt), light, pipes, params);
        p.compositePipe = pipes.fullscreenOver(COMPOSITE_SHADER, NavPipelines.Spec.NONE, color.format);
        g.raster(ENTITY_COMPOSITE).use(p.out, Access.SAMPLED_FRAGMENT).use(color, Access.COLOR_LOAD).body(c -> composite((GraphExecutor.PassContext) c, p));
    }

    /**
     * {@value #ENTITY_SIG} (CPU only: the entity signature, the near cascades' entity generation) and per near cascade
     * {@code shadow.e<c>} (DEPTH_LOAD over the cascade drawn at AFTER_OPAQUE_TERRAIN, in the cascade's {@link #casterGroup}: a
     * cached cascade records neither, so entities never stack on an old map).
     */
    private void declareEntityCasters(RenderGraph g, Resource[] maps) {
        g.compute(ENTITY_SIG).sideEffect().skippable(GROUP).body(c -> entitySig());
        int n = Math.min(ShadowChain.ENTITY_CASCADES, maps.length);
        for (int c = 0; c < n; c++) {
            int cc = c;
            g.raster(ENTITY_RASTER + c).use(maps[c], Access.DEPTH_LOAD).skippable(casterGroup(c)).body(ctx -> entityCascade((GraphExecutor.PassContext) ctx, cc));
        }
    }

    /**
     * the entity signature against what the near cascades hold: a redrawn cascade holds this frame's entities; a cached one that
     * holds others, or entities that moved since last frame (they likely keep moving), bump the entity generation so the near
     * cascades redraw next frame (one frame late at the start of a motion; a still scene keeps every cascade cached)
     */
    private void entitySig() {
        CasterSource src = casters;
        if (closed || src == null || castersFrame != frameNo) return;
        long sig;
        try {
            sig = src.entitySignature();
        } catch (RuntimeException | LinkageError e) {
            casters = null;
            casterError = e;
            return;
        }
        boolean dirty = sig != lastEntitySig;
        int n = Math.min(ShadowChain.ENTITY_CASCADES, shadow.cascades);
        for (int i = 0; i < n; i++)
            if ((shadow.skip >> i & 1) == 0) bakedSig[i] = sig;
            else if (bakedSig[i] != sig) dirty = true;
        lastEntitySig = sig;
        if (dirty) {
            shadow.entityGen++;
            statEntityBumps++;
        }
    }

    /** {@code shadow.e<c>}: the entity casters into the cascade this frame drew */
    private void entityCascade(GraphExecutor.PassContext c, int cascade) {
        CasterSource src = casters;
        if (closed || src == null || castersFrame != frameNo) return;
        vkCmdSetDepthBias(c.cb, 0f, 0f, dev.elemore.vulkrow.deferred.ShadowMath.RASTER_SLOPE_BIAS);
        src.drawEntities(c, cascade, shadow.renderedMatrix(cascade));
        statEntityCascades++;
        c.exec.heap.invalidateBinding(); // the casters bound ShadowRaster's graphics sets
    }

    /** the encode (world light H -> display RGBA8 where the graph owns the pixel) and the OVER composite onto {@code color} */
    private void encodeComposite(RenderGraph g, Resource color, Resource hdr, Resource d0, Resource d1, Resource word, Resource set, boolean water,
                                 String outName, String encName, String compName) {
        Plan p = new Plan();
        p.hdr = hdr;
        p.opaque = d0;
        p.trans = d1;
        p.water = water;
        p.word = word; // with WATER = 0 a stand-in (statically used bindings must be complete; never read)
        p.waterSet = set;
        p.color = color;
        p.out = g.transientImage(outName, VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL);
        g.compute(encName).use(p.hdr, Access.SAMPLED_COMPUTE).use(d0, Access.SAMPLED_DEPTH_COMPUTE).use(d1, Access.SAMPLED_DEPTH_COMPUTE)
                .use(p.word, Access.SAMPLED_COMPUTE).use(p.waterSet, Access.BUFFER_READ_COMPUTE).use(p.out, Access.STORAGE_WRITE_COMPUTE)
                .expect(d0, depthConv).expect(d1, depthConv).body(c -> encode((GraphExecutor.PassContext) c, p));
        p.compositePipe = pipes.fullscreenOver(COMPOSITE_SHADER, NavPipelines.Spec.NONE, color.format);
        g.raster(compName).use(p.out, Access.SAMPLED_FRAGMENT).use(color, Access.COLOR_LOAD).body(c -> composite((GraphExecutor.PassContext) c, p));
    }

    /**
     * {@value #CULL} then per cascade {@code shadow.c<c>} (clear to the far plane, standard depth: the shadow
     * convention) and the registered caster hooks' passes on it (frame.ShadowCasters: the LOD lane), both in the cascade's
     * {@link #casterGroup}. Returns the map imports (the AFTER_ENTITIES resolve and the WORLD_END atmosphere read them).
     */
    private Resource[] declareCasters(RenderGraph g, Key k) {
        int n = k.cascades();
        Resource[] maps = new Resource[n];
        for (int c = 0; c < n; c++)
            maps[c] = g.importImage(CASTER_MAP + c, ShadowChain.DEPTH_FORMAT, k.mapSize(), k.mapSize(), VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, 0,
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, false);
        g.compute(CULL).sideEffect().skippable(GROUP).body(c -> cull((GraphExecutor.PassContext) c, n));
        for (int c = 0; c < n; c++) {
            int cc = c;
            g.raster(ShadowGraph.raster(c)).use(maps[c], Access.DEPTH_WRITE).clearDepth(dev.elemore.vulkrow.deferred.ShadowRaster.SHADOW_CONVENTION.clearValue())
                    .skippable(casterGroup(c)).body(ctx -> cascade((GraphExecutor.PassContext) ctx, cc));
            List<dev.elemore.vulkrow.frame.ShadowCasters.Declared> d = dev.elemore.vulkrow.frame.ShadowCasters.declare(g, maps[c], c, n); // the count (the LOD takes the farthest)
            for (dev.elemore.vulkrow.frame.ShadowCasters.Declared x : d)
                for (Pass p : x.passes()) if (p.skipGroup() < 0) p.skippable(casterGroup(c)); // cached with the cascade
            hookDecl.put(maps[c], d);
        }
        // the tint maps of the nearest k.tints() cascades: shadow.t<c> after the cascade and its hooks (the opaque depth
        // is final), in the cascade's caster group (a cached cascade keeps its tint map); the entity casters (AFTER_ENTITIES) come later
        int nt = Math.min(k.tints(), Math.min(3, n));
        if (nt > 0) {
            Resource[] t = new Resource[nt];
            for (int c = 0; c < nt; c++) {
                int cc = c;
                t[c] = ShadowChain.importTint(g, c, k.mapSize());
                g.raster(ShadowChain.TINT_RASTER + c).use(t[c], Access.COLOR_WRITE).clear(1f, 1f, 1f, 1f).use(maps[c], Access.DEPTH_TEST)
                        .skippable(casterGroup(c)).body(ctx -> tintCascade((GraphExecutor.PassContext) ctx, cc));
            }
            pendingTints = t;
        }
        return maps;
    }

    /** {@value #CULL}: the caster frame's prep, the skip bits of the cached cascades, the GPU cull of the redrawn ones */
    private void cull(GraphExecutor.PassContext c, int n) {
        long all = 0;
        for (int i = 0; i < n; i++) all |= 1L << casterGroup(i);
        CasterSource src = casters;
        boolean on = false;
        if (!closed && src != null) {
            try {
                on = src.prep(shadow) && shadow.cascades == n;
            } catch (RuntimeException | LinkageError e) {
                casters = null; // a caster bug never fails the frame: the owner sees casterError, frames stay legacy
                casterError = e;
                on = false;
            }
        }
        if (!on) { // not a caster frame: no cascade records (a clearing raster would wipe the cached maps)
            c.exec.skip(all);
            return;
        }
        castersFrame = frameNo;
        statCasterFrames++;
        long bits = 0;
        int skip = shadow.skip;
        for (int i = 0; i < n; i++)
            if ((skip >> i & 1) != 0) {
                bits |= 1L << casterGroup(i);
                statCascadesCached++;
            }
        c.exec.skip(bits);
        if (bits != all) {
            src.cull(c, shadow);
            c.exec.heap.invalidateBinding(); // the cull bound its own compute set (fact 3: the next bindless bind must re-bind)
        }
    }

    /** {@code shadow.c<c>}: depth bias, the casters, then the cascade counts as drawn */
    private void cascade(GraphExecutor.PassContext c, int cascade) {
        CasterSource src = casters;
        if (src == null || castersFrame != frameNo) return; // cannot happen: the cull skipped it (cleared only)
        vkCmdSetDepthBias(c.cb, 0f, 0f, dev.elemore.vulkrow.deferred.ShadowMath.RASTER_SLOPE_BIAS);
        float[] m = shadow.renderedMatrix(cascade);
        src.draw(c, cascade, m);
        List<dev.elemore.vulkrow.frame.ShadowCasters.Declared> d = hookDecl.get(casterRes[cascade]);
        if (d != null) dev.elemore.vulkrow.frame.ShadowCasters.cascade(d, m); // the hooks' passes record next, with this matrix
        shadow.markDrawn(cascade);
        statCascadesDrawn++;
        c.exec.heap.invalidateBinding(); // the casters bound ShadowRaster's graphics sets
    }

    /** {@code shadow.t<c>}: the translucent casters into the tint map of the cascade this frame drew */
    private void tintCascade(GraphExecutor.PassContext c, int cascade) {
        CasterSource src = casters;
        if (closed || src == null || castersFrame != frameNo) return; // cleared to 1 only (cannot happen: the cull skipped it)
        src.drawTranslucent(c, cascade, shadow.renderedMatrix(cascade));
        statTintCascades++;
        c.exec.heap.invalidateBinding(); // the casters bound ShadowRaster's graphics sets
    }

    /** the tinted upsample recorded this frame: the light passes read the tinted mask / shadow.tintAt */
    private final Runnable TINT_ON = () -> light.tint = true;

    /** true when this frame's {@value #CULL} ran a caster frame (the graph cascades hold this frame's shadows) */
    public boolean castersRan() {
        return castersFrame == frameNo;
    }

    /** the graph cascade images (null until a caster plan was bound) */
    public ShadowChain.Maps casterMaps() {
        return casterMaps;
    }

    /** every pass declared since {@code first}: the sky group, the armed gate, the depth convention of the snapshots */
    private void groupGate(RenderGraph g, int first, Resource a, Resource b) {
        List<Pass> all = g.passes();
        for (int i = first; i < all.size(); i++) {
            Pass q = all.get(i);
            if (q.skipGroup() < 0) q.skippable(GROUP);
            if (q.body() != null) q.body(gate(q.body()));
            for (Pass.Use u : q.uses())
                if (u.resource() == a || u.resource() == b) q.expect(u.resource(), depthConv);
        }
    }

    static final long DEPTH_TESTS = VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT;

    /** an api 4 buffer: written by its compute (the light flood step) or an upload (copy or host write) earlier in the frame */
    private static Resource buffer(RenderGraph g, String name, long bytes) {
        return g.importBuffer(name, bytes, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT | VK_PIPELINE_STAGE_2_HOST_BIT,
                VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT | VK_ACCESS_2_TRANSFER_WRITE_BIT | VK_ACCESS_2_HOST_WRITE_BIT, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT, false);
    }

    /** records {@code b} only in an armed frame; the frame's first armed body runs {@link #prep} first */
    private Pass.Body gate(Pass.Body b) {
        return ctx -> {
            if (armed && preparedFrame != frameNo) {
                preparedFrame = frameNo;
                if (prep != null) prep.run();
                if (armed) statArmed++;
            }
            if (!armed || closed) {
                statGated++;
                return;
            }
            b.record(ctx);
        };
    }

    private void encode(GraphExecutor.PassContext c, Plan p) {
        if (p.encodePipe == 0) p.encodePipe = pipes.computeWide(ENCODE_SHADER, p.water ? ENCODE_WATER : ENCODE_DRY);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, p.encodePipe);
        p.eS[0] = p.img.use(c, 0, p.hdr);
        p.eS[1] = p.img.use(c, 1, p.opaque);
        p.eS[2] = p.img.use(c, 2, p.trans);
        p.eU[0] = p.img.use(c, 3, p.word);
        p.eO[0] = p.img.use(c, 4, p.out);
        p.eB[0] = c.buffer(p.waterSet);
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, p.eS, p.eU, p.eO, p.eB, VK_NULL_HANDLE);
        GraphExecutor.Img o = c.image(p.out);
        c.push.putInt(0, o.width).putInt(4, o.height).putInt(8, 0).putInt(12, 0);
        c.pushConstantsWide(16);
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private void composite(GraphExecutor.PassContext c, Plan p) {
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_GRAPHICS, p.compositePipe);
        p.cS[0] = p.img.use(c, 5, p.out);
        c.bind(VK_PIPELINE_BIND_POINT_GRAPHICS, p.cS, null);
        c.pushConstants(16);
        vkCmdDraw(c.cb, 3, 1, 0, 0);
    }

    // ------------------------------------------------------------------------------------------------ per frame

    /**
     * Frame start (MainFrame.begin, through the contributor): this frame's handles from {@link #frame} onto the plan's
     * imports (found by name once per plan); disarms (the caller arms after the opaque snapshot). No allocation.
     */
    public void bind(GraphExecutor ex, CompiledGraph plan) {
        if (plan != boundPlan) {
            boundPlan = plan;
            java.util.Arrays.fill(gbRes, null);
            java.util.Arrays.fill(mapRes, null);
            volRes = tagRes = waterRes = worldColorRes = worldDepthRes = null;
            java.util.Arrays.fill(casterRes, null);
            java.util.Arrays.fill(tintRes, null);
            planWater = false;
            for (CompiledGraph.Step st : plan.steps) if (st.pass.name.equals(LightGraph.WATER_RESOLVE)) planWater = true;
            for (Resource r : plan.resources) {
                if (r.name.startsWith(CASTER_MAP) && r.name.length() == CASTER_MAP.length() + 1) casterRes[r.name.charAt(CASTER_MAP.length()) - '0'] = r;
                if (r.name.startsWith(ShadowChain.TINT_MAP) && r.name.length() == ShadowChain.TINT_MAP.length() + 1)
                    tintRes[r.name.charAt(ShadowChain.TINT_MAP.length()) - '0'] = r;
                if (r.name.equals(WORLD_COLOR)) worldColorRes = r;
                else if (r.name.equals(WORLD_DEPTH)) worldDepthRes = r;
                for (int i = 0; i < 4; i++) {
                    if (r.name.equals(GB[i])) gbRes[i] = r;
                    if (r.name.equals(MAPS[i])) mapRes[i] = r;
                }
                if (r.name.equals(VOLUME)) volRes = r;
                else if (r.name.equals(TAGS)) tagRes = r;
                else if (r.name.equals(WATER_SET)) waterRes = r;
            }
        }
        Frame f = frame;
        for (int i = 0; i < 4; i++) {
            if (gbRes[i] != null) ex.bindImport(gbRes[i], f.gbImage[i], f.gbView[i], f.gbWidth, f.gbHeight, f.gbState[i]);
            Resource m = mapRes[i];
            if (m != null) ex.bindImport(m, f.mapImage[i], f.mapView[i], m.width, m.height);
        }
        if (worldColorRes != null)
            ex.bindImport(worldColorRes, f.worldColorImage, f.worldColorView, worldColorRes.width, worldColorRes.height, f.worldColorState);
        if (worldDepthRes != null)
            ex.bindImport(worldDepthRes, f.worldDepthImage, f.worldDepthView, worldDepthRes.width, worldDepthRes.height, f.worldDepthState);
        bindCasters(ex);
        bindBuffers(ex);
        frameNo++;
        statFrames++;
        armed = false;
        atmosOn = false;
        light.tint = false; // raised by the tinted shadow.up body of this frame
    }

    /** the caster maps (rebuilt when the plan's shape outgrew them: every cascade redraws) and the hooks' buffers */
    private void bindCasters(GraphExecutor ex) {
        Resource r0 = casterRes[0];
        if (r0 == null) return;
        int n = 0;
        while (n < 4 && casterRes[n] != null) n++;
        ShadowChain.Maps m = casterMaps;
        if (m == null || m.count < n || m.size != r0.width) {
            if (m != null) device.deferFree(m::close);
            casterMaps = m = new ShadowChain.Maps(device, n, r0.width, casterMapUsage);
            shadow.invalidate();
        }
        if (binderExec != ex) {
            binderExec = ex;
            binder = ex::bindBuffer;
        }
        for (int c = 0; c < n; c++) {
            ex.bindImport(casterRes[c], m.images[c], m.views[c], m.size, m.size, m.state(c));
            List<dev.elemore.vulkrow.frame.ShadowCasters.Declared> d = hookDecl.get(casterRes[c]);
            if (d != null) dev.elemore.vulkrow.frame.ShadowCasters.bind(d, binder); // indexed (0 B)
        }
        // the tint maps (rebuilt with the caster maps' size, or when the plan wants more of them)
        int nt = 0;
        while (nt < 3 && tintRes[nt] != null) nt++;
        if (nt == 0) return;
        ShadowChain.TintMaps t = tintMaps;
        if (t == null || t.count < nt || t.size != r0.width) {
            if (t != null) device.deferFree(t::close);
            tintMaps = t = new ShadowChain.TintMaps(device, nt, r0.width, casterMapUsage);
            shadow.invalidate(); // the new tint maps are undefined: every cascade (and its tint) redraws
        }
        for (int c = 0; c < nt; c++) ex.bindImport(tintRes[c], t.images[c], t.views[c], t.size, t.size, t.state(c));
    }

    /** the tint map images (null until a tinted caster plan was bound) */
    public ShadowChain.TintMaps tintMaps() {
        return tintMaps;
    }

    /** the buffers again (the light volume flips its buffer at every flood step: {@link #prep} calls this with the current one) */
    public void bindBuffers(GraphExecutor ex) {
        if (volRes != null) ex.bindBuffer(volRes, frame.volume);
        if (tagRes != null) ex.bindBuffer(tagRes, frame.tags);
        if (waterRes != null) ex.bindBuffer(waterRes, frame.waterSet);
    }

    /**
     * true when the plan bound last has the water passes. A water key declares them only when the sky chain's octa map
     * is in the same plan (NAV_SKY); without it the legacy water re-shade must not step aside (NortWorld.waterRan)
     */
    public boolean planHasWater() {
        return boundPlan != null && planWater;
    }

    /** true when the plan bound last has the nort passes */
    public boolean planHasPasses() {
        return boundPlan != null && volRes != null;
    }

    /** the parameter blocks go after frames in flight (deferred); cached plans holding this chain's bodies must be dropped first */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        armed = false;
        LightChain.Params p = params, pw = waterParams;
        NavUbo u = shadowUbo, a = atmosUbo;
        ShadowChain.Maps cm = casterMaps;
        ShadowChain.TintMaps tm = tintMaps;
        casterMaps = null;
        tintMaps = null;
        hookDecl.clear();
        device.deferFree(() -> {
            if (cm != null) cm.close();
            if (tm != null) tm.close();
            p.close();
            pw.close();
            u.close();
            a.close();
        });
    }
}
