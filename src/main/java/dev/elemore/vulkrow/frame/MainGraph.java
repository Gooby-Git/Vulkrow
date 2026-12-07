package dev.elemore.vulkrow.frame;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * the declarations of the whole frame (step). The graph owns the frame from the first
 * command to the present: the scene target (colour + depth) and the acquired swapchain image are IMPORTED resources with
 * graph-owned layouts (their ImageStates are VulkanImage's trackers), Blaze3D (vanilla and mod drawing) records into the
 * IMMEDIATE pass {@code blaze3d}, and the {@code present} pass copies the scene colour into the swapchain image with the
 * GL-row-order flip. Later slices add the segment slots (shadows, culling, animation, api-4 extension passes, the pack
 * executor) between immediate segments; the resource ids below stay first.
 * <p>
 * Synchronisation choices (all checked by {@link GraphVerifier} on every compile):
 * <ul>
 *   <li>The swapchain image starts UNDEFINED with its earlier use at ALL_TRANSFER: the frame submit waits for the acquire
 *       at the TRANSFER stage, the only stage that touches it. A wait at COLOR_ATTACHMENT_OUTPUT would hold
 *       every colour write of the frame back until the presentation engine released an image.</li>
 *   <li>The scene colour rests in TRANSFER_SRC between frames (where present leaves it) and is discarded by the CLEAR of
 *       {@code blaze3d}; the discard waits for last frame's present read at the transfer stages only (the legacy UNDEFINED
 *       transition from BOTTOM_OF_PIPE waited for all commands).</li>
 *   <li>A blit runs in the BLIT stage, a copy in COPY ({@link Access#BLIT_SRC} / {@link Access#COPY_SRC}); a COPY-stage
 *       barrier does not order a blit.</li>
 * </ul>
 * Pure (no Vulkan calls): compiled and verified offline by frameGraphTest, executed by {@code frame.vk.MainFrame}.
 */
public final class MainGraph {
    /** resource ids (declaration order) */
    public static final int SCENE_COLOR = 0, SCENE_DEPTH = 1, SWAPCHAIN = 2;
    /** resource ids of the UI split (only in a key with {@code uiSplit}) and the skip group of its composite */
    public static final int UI_COLOR = 3, UI_DEPTH = 4, UI_GROUP = 40;
    /** pass names of the UI split (not "blaze3d@...": those are slot segments) */
    public static final String UI = "ui", UI_COMPOSITE = "ui.composite", UI_AFTER = "ui.after";
    /**
     * resource ids of frame generation (only in a key with {@code frameGen}, which needs
     * {@code uiSplit}), the skip group of its two in-UI passes, and the pass names. {@code fg.interp}: the generated picture
     * (display size, scene colour format, STORAGE + COLOR_ATTACHMENT + TRANSFER_SRC); {@code swapchain.fg}: the second
     * swapchain image acquired for the frame (presented BEFORE {@code swapchain}).
     */
    public static final int FG_INTERP = 5, SWAPCHAIN_FG = 6, FG_GROUP = 41;
    public static final String FG_INTERPOLATE = "fg.interpolate", FG_COMPOSITE = "fg.composite", FG_PRESENT = "fg.present";
    /**
     * the render-resolution world of a key with a render size ({@link Key#scaled}). Pass names
     * and the skip group of {@code upscale}. Resource names {@code world.color} / {@code world.depth} (no fixed ids: they are
     * declared after the UI / FG imports' fixed ids would be, so consumers find them by name, {@link #named}).
     */
    public static final String WORLD = "world", UPSCALE = "upscale", WORLD_AFTER = "world.after";
    public static final int WORLD_GROUP = 42;
    /**
     * a {@link Key#temporal} plan (scaled + a temporal upscaler, FSR 3.1.6). The
     * {@code velocity} pass (COMPUTE) and the render-size inputs it writes for the upscaler, imported (the upscaler runtime
     * owns them; formats fixed): motion vectors RG16F, the merged depth R32F (scene depth before the hand + the hand), the
     * reactive mask and the transparency-and-composition mask.
     */
    public static final String VELOCITY = "velocity", T_VELOCITY = "temporal.velocity", T_DEPTH = "temporal.depth",
            T_REACTIVE = "temporal.reactive", T_TC = "temporal.tc";
    public static final int T_VELOCITY_FORMAT = VK_FORMAT_R16G16_SFLOAT, T_DEPTH_FORMAT = VK_FORMAT_R32_SFLOAT,
            T_MASK_FORMAT = VK_FORMAT_R8_UNORM;
    /**
     * the world depth snapshot taken right before vanilla's
     * pre-hand depth clear (DepthSnapshots BEFORE_HAND, or the upscaler's private copy), imported at render size in a
     * {@link Key#beforeHand} key and read by {@code velocity} as a sampled image in GENERAL (the api-4 snapshot's layout;
     * the private copy is moved there by the graph). The image is written OUTSIDE the graph (the copy at the hand clear,
     * inside the world span; its tracker records that write, the segment close fixes it up). Format D32F.
     */
    public static final String T_BEFORE_HAND = "world.depth@beforeHand";
    /**
     * the GLSL-pack tier's upscale node ({@link Key#bicubic}: scaled, not temporal).
     * {@code upscale.bicubic} (COMPUTE: world.color SAMPLED, the display-size RGBA8 transient {@code upscale.scratch} STORAGE)
     * then {@code upscale} (TRANSFER: scratch COPY_SRC -> scene.color COPY_DST), as PackBicubicAdapter (the display colour has
     * no STORAGE usage on every device). Both skippable ({@link #WORLD_GROUP}).
     */
    public static final String BICUBIC = "upscale.bicubic", BICUBIC_SCRATCH = "upscale.scratch";
    /**
     * the main view's GPU section cull ({@link Key#cull}). In a key
     * that {@link Key#culls}, the cull declares its imports and {@code cull.p1} right before the BEFORE_TERRAIN segment, which
     * then also reads pass 1's commands as BUFFER_INDIRECT (the opaque terrain's pass-1 draws record in it); {@code cull.hiz}
     * (the world depth sampled) + {@code cull.p2} right before the AFTER_OPAQUE_LAYERS segment, which reads pass 2's commands
     * (the pass-2 draws). Skip groups: {@link #CULL_GROUP} (the three passes: a frame that does not cull passes them over) and
     * {@link #CULL_RETEST_GROUP} (Hi-Z build + retest only: a frustum-only frame). Without {@code cull} the plan is unchanged.
     */
    public static final int CULL_GROUP = 43, CULL_RETEST_GROUP = 44;

    /** the main-view cull's declarations (implemented by dev.elemore.vulkrow.cull; equals-compared as layout) */
    public interface CullPasses {
        /** the view's imports on {@code g}; {@code depth}: the world depth import of this plan, {@code depthW} x {@code depthH} */
        CullDecl declare(RenderGraph g, Resource depth, int depthW, int depthH);
    }

    /** one plan's cull declarations */
    public interface CullDecl {
        /** declares {@code cull.p1}; returns the buffer the BEFORE_TERRAIN segment's pass-1 draws read indirectly */
        Resource pass1(RenderGraph g);

        /** declares {@code cull.hiz} + {@code cull.p2}; returns the buffer the AFTER_OPAQUE_LAYERS segment's pass-2 draws read */
        Resource retest(RenderGraph g);

        /**
         * the view's Hi-Z pyramid import of this plan ({@code cull.hiz@<tag>}: R32_SFLOAT, mip
         * chain, GENERAL; see {@link HiZSource} for the contract), null when the declarations have none. A {@link CullHook}
         * reads it with {@link Access#SAMPLED_GENERAL_COMPUTE} (never writes it).
         */
        default Resource pyramid() {
            return null;
        }

        /** the host-side reader of {@link #pyramid} (null when none) */
        default HiZSource hizSource() {
            return null;
        }
    }

    /**
     * where a {@link CullHook} declares its passes inside a culling plan ({@link Key#culls}), both
     * in the AFTER_OPAQUE_LAYERS slot, right before its segment {@code blaze3d@AFTER_OPAQUE_LAYERS} (the terrain's pass-2 draws).
     * They run when the recorder enters that slot; in game today only WorldRenderer.afterOpaqueGraph enters it, on a frame whose
     * graph cull armed Hi-Z (a CPU-path, frustum-only or other-framebuffer frame never enters it and MainFrame.end passes the hook
     * passes over: an owner that must draw every frame notes whether its bodies ran and draws through its own path otherwise):
     * <ul>
     *   <li>{@link #BEFORE_HIZ}: after the BEFORE_TERRAIN segment (the terrain's pass-1 draws) and the slot's contributor
     *       passes, before {@code cull.hiz@main}. Depth written here is in the pyramid this frame builds. The pyramid import
     *       holds LAST frame's build (or nothing, {@link HiZSource#previousValid}).</li>
     *   <li>{@link #AFTER_HIZ}: after {@code cull.hiz@main} + {@code cull.p2@main}: the pyramid holds THIS frame's depth when
     *       {@link HiZSource#builtThisFrame} says so (query it inside a pass body declared here, at record time).</li>
     * </ul>
     */
    public enum HookPoint { BEFORE_HIZ, AFTER_HIZ }

    /**
     * another owner's passes INSIDE the main plan around the main view's
     * Hi-Z build (the LOD lane: phase A cull + draw at {@link HookPoint#BEFORE_HIZ} so the pyramid holds LOD depth, phase B at
     * {@link HookPoint#AFTER_HIZ} next to the terrain's pass 2). Equals-compared as part of {@link Key} (its layout: everything
     * the declarations depend on; a change is another cached plan). Declared only in a plan that {@link Key#culls}. Every access is
     * declared (the graph records the barriers; no hidden one): {@code color} / {@code depth} are the plan's world images (render
     * size in a scaled plan: relative transients resolve against them), {@code cull.pyramid()} the pyramid import. A pass
     * declared without a skip group gets {@link #CULL_HOOK_GROUP} (a frame that never enters AFTER_OPAQUE_LAYERS passes it over;
     * the owner may skip it with {@code MainFrame.skip}). Pass bodies outlive the object that declared them (plan cache): keep
     * per-frame state in the owner, as the cull does.
     */
    public interface CullHook {
        void declare(RenderGraph g, HookPoint point, Resource color, Resource depth, CullDecl cull);
    }

    /** the skip group a {@link CullHook} pass gets when it declares none */
    public static final int CULL_HOOK_GROUP = 45;

    /**
     * the main view's Hi-Z pyramid as a consumer sees it (implemented by
     * dev.elemore.vulkrow.cull.HiZReader). Contract of the image ({@link CullDecl#pyramid}):
     * <ul>
     *   <li>R32_SFLOAT, GENERAL layout always; read with texelFetch (a nearest sampler or a storage read), never filtered,
     *       never written by a consumer.</li>
     *   <li>Level 0 = ceil(W/2) x ceil(H/2) of the W x H world depth (render size in a scaled plan); level k = max(1, level0 >> k)
     *       ({@link #levelWidth} / {@link #levelHeight}); {@link #levels} = floor(log2(max(level0))) + 1, at most 16.</li>
     *   <li>Texel (x, y) of level k = the FARTHEST raw device depth of the depth pixels [x 2^(k+1), (x+1) 2^(k+1)) per axis; the
     *       LAST texel of a row (column) reaches to the image edge (odd sizes). Farthest = MAX for standard depth, MIN for
     *       {@link #reversed}. The sky (cleared depth) is the far value (1 standard, 0 reversed).</li>
     *   <li>Raw depth to view distance (camera-plane distance, blocks): {@link #viewDistance} (infinite far plane, near
     *       {@link #near}; standard {@code z = n / (1 - d / S)} with S = 1 - 1e-6 the game's JOML infinite projection, reversed
     *       {@code z = n / d}).</li>
     * </ul>
     */
    public interface HiZSource {
        /** reversed-Z pyramid (farthest = MIN) */
        boolean reversed();

        int levels();

        int levelWidth(int k);

        int levelHeight(int k);

        /** {width, height} of level {@code k} (allocates; per-frame code uses {@link #levelWidth} / {@link #levelHeight}) */
        default int[] levelExtent(int k) {
            return new int[]{levelWidth(k), levelHeight(k)};
        }

        /** the depth size the pyramid is laid out for (W x H) */
        int sourceWidth();

        int sourceHeight();

        /**
         * THIS frame's build recorded (cull.hiz ran on this frame's depth, not refused, not skipped). Meaningful at record time
         * inside a pass body at {@link HookPoint#AFTER_HIZ} (before that point it is false). False: a consumer treats everything as
         * unoccluded (the pyramid is last frame's, never built, or undefined).
         */
        boolean builtThisFrame();

        /**
         * LAST frame's pyramid may judge this frame's camera (phase A at {@link HookPoint#BEFORE_HIZ}): false on the first culled
         * frame, after a camera cut, after a refused build or a pyramid (re)creation, and on a frame that does not cull. Valid after
         * the cull owner armed the frame (host, before the slot is entered).
         */
        boolean previousValid();

        /** the main projection's near plane (blocks) */
        float near();

        /** view distance of a raw pyramid value; +infinity for the far value */
        float viewDistance(float raw);
    }
    public static final int BICUBIC_SCRATCH_FORMAT = VK_FORMAT_R8G8B8A8_UNORM;

    /**
     * the segment slots of a frame, ONE table in frame order. A slot in
     * the key's mask gets a span segment {@code blaze3d@<slot>}; the work of the slot (Vulkrow's own subscribers of its stage,
     * the GPU terrain cull's two points inside WorldRenderer) runs at the segment's start, outside any rendering scope, in one
     * suspend / resume of the foreign scope. Order inside a slot is fixed by code (table entries), not by hook priorities.
     * {@link #stage} names the api FrameStage a slot dispatches (null: a WorldRenderer point, no hooks).
     */
    public enum Slot {
        WORLD_START("WORLD_START"),
        /** the No-RT sky chain (entered by its own AFTER_SKY hook, first of the stage: no hooks of its own) */
        NAV_SKY(null),
        AFTER_SKY("AFTER_SKY"), BEFORE_TERRAIN(null), AFTER_OPAQUE_LAYERS(null),
        AFTER_OPAQUE_TERRAIN("AFTER_OPAQUE_TERRAIN"), AFTER_ENTITIES("AFTER_ENTITIES"),
        /** Vulkrow's WorldRenderer at the translucent terrain layer (the pack's deferred / solid hand segment) */
        TRANSLUCENT_TERRAIN(null), AFTER_TRANSLUCENT("AFTER_TRANSLUCENT"),
        AFTER_WEATHER("AFTER_WEATHER"), WORLD_END("WORLD_END"), BEFORE_HUD("BEFORE_HUD"),
        /** the No-RT post chain (entered by its own BEFORE_HUD hook after the stage's earlier work) */
        NAV_POST(null);

        public static final Slot[] VALUES = values();
        /** the api FrameStage name this slot dispatches (null: a WorldRenderer point) */
        public final String stage;

        Slot(String stage) {
            this.stage = stage;
        }

        public int bit() {
            return 1 << ordinal();
        }

        /** the slot lies inside the world phase (renderLevel), i.e. on the render-size images of a scaled plan */
        public boolean worldPhase() {
            return ordinal() < BEFORE_HUD.ordinal();
        }
    }

    /**
     * Everything a compiled main frame depends on. {@code blit}: the swapchain format can be a blit target (else a copy,
     * no flip). {@code presentLayout}: PRESENT_SRC_KHR in the game, TRANSFER_SRC in harnesses that read the image back.
     */
    public record Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                      boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen,
                      int renderWidth, int renderHeight, boolean temporal, boolean beforeHand, boolean bicubic, CullPasses cull, CullHook cullHook) {
        /**
         * {@code worldDepth} = the convention of the WORLD content of {@code scene.depth} (= {@code world.depth}
         * until the pre-hand clear) in this plan: REVERSED on a frame whose world phase is reversed (gpu.depth.DepthPhase), else
         * STANDARD. null reads STANDARD. REVERSED is declared on {@code scene.depth} ({@link RenderGraph#convention}), so a slot
         * pass that expects STANDARD, or DEPTH_WRITEs it with a clear that is not 0, is a compile error; STANDARD stays
         * undeclared (the graph compiles exactly as before this field). The GUI after the world draws on a standard depth
         * ({@code ui.depth}, or {@code scene.depth} after vanilla's pre-GUI clear): never read a GUI-time depth through this.
         */
        public Key {
            if (worldDepth == null) worldDepth = DepthConvention.STANDARD;
            if (frameGen && !uiSplit) throw new IllegalArgumentException("frame generation needs the UI split (a UI-free world picture)");
            if (renderWidth < 0 || renderHeight < 0 || (renderWidth == 0) != (renderHeight == 0))
                throw new IllegalArgumentException("render size " + renderWidth + "x" + renderHeight);
            if (temporal && renderWidth == 0) throw new IllegalArgumentException("a temporal upscaler needs a render size");
            if (beforeHand && !temporal) throw new IllegalArgumentException("the before-hand depth read belongs to the velocity pass (temporal key)");
            if (bicubic && (temporal || renderWidth == 0)) throw new IllegalArgumentException("the bicubic upscale node needs a scaled, non-temporal key");
            if (cull == null) cullHook = null; // the hook lives inside the cull's passes (one key, one plan without it)
        }

        /** shape: no cull hook */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen,
                   int renderWidth, int renderHeight, boolean temporal, boolean beforeHand, boolean bicubic, CullPasses cull) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, beforeHand, bicubic, cull, null);
        }

        /**
         * this key with {@code h}'s passes at the two {@link HookPoint}s (equals-compared; null =
         * none). Kept only together with a cull ({@link #culls}); without one the key normalises it to null.
         */
        public Key withCullHook(CullHook h) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, beforeHand, bicubic, cull, h);
        }

        /** the plan declares the cull hook's passes */
        public boolean hooked() {
            return cullHook != null && culls();
        }

        /** shape: no main-view GPU section cull */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen,
                   int renderWidth, int renderHeight, boolean temporal, boolean beforeHand, boolean bicubic) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, beforeHand, bicubic, null);
        }

        /**
         * this key with the main view's GPU section cull ({@code c}: its layout, equals-compared like
         * {@code passes}; null = none, the plan is the one without it). Declared only when BEFORE_TERRAIN and AFTER_OPAQUE_LAYERS
         * are both in {@code slots}.
         */
        public Key withCull(CullPasses c) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, beforeHand, bicubic, c, cullHook);
        }

        /** the plan declares the main-view cull passes */
        public boolean culls() {
            int both = Slot.BEFORE_TERRAIN.bit() | Slot.AFTER_OPAQUE_LAYERS.bit();
            return cull != null && (slots & both) == both;
        }

        /** shape: no declared before-hand depth read (the velocity pass reads it as an external image) */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen,
                   int renderWidth, int renderHeight, boolean temporal) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, false, false);
        }

        /**
         * this key with the before-hand depth snapshot imported ({@link #T_BEFORE_HAND}) and declared as a
         * read of {@code velocity}; {@code on} needs {@link #temporal}, ignored (false) otherwise.
         */
        public Key withBeforeHand(boolean on) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, on && temporal, bicubic, cull, cullHook);
        }

        /**
         * this key with the GLSL-pack tier's bicubic upscale node ({@link #BICUBIC}) instead of the bilinear
         * blit; {@code on} needs a scaled, non-temporal key, ignored (false) otherwise.
         */
        public Key withBicubic(boolean on) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, temporal, beforeHand, on && renderWidth > 0 && !temporal, cull, cullHook);
        }

        /** shape: no temporal upscaler */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen,
                   int renderWidth, int renderHeight) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, false);
        }

        /**
         * this key with a temporal upscaler ({@code velocity} pass + the COMPUTE upscale node) or without
         * (the bilinear blit). {@code on} needs {@link #scaled}; ignored (false) on an unscaled key.
         */
        public Key withTemporal(boolean on) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, renderWidth, renderHeight, on && renderWidth > 0, beforeHand && on && renderWidth > 0,
                    bicubic && !(on && renderWidth > 0), cull, cullHook);
        }

        /** shape: no render-resolution world */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth, boolean frameGen) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, 0, 0);
        }

        /**
         * this key with the world rendered at {@code w} x {@code h} (render size class) and upscaled into the
         * display-size {@code scene.color}; 0 x 0 = no render-resolution world (the world draws on the display images).
         */
        public Key withScale(int w, int h) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, frameGen, w, h, temporal && w > 0, beforeHand && temporal && w > 0, bicubic && w > 0, cull, cullHook);
        }

        /** the plan has the render-resolution world ({@code world}, {@code upscale}, {@code world.after}) */
        public boolean scaled() {
            return renderWidth > 0;
        }

        /** shape: no frame generation */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit, DepthConvention worldDepth) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    worldDepth, false);
        }

        /** this key with frame generation on or off ({@code on} needs {@code uiSplit}) */
        public Key withFrameGen(boolean on) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit, worldDepth, on,
                    renderWidth, renderHeight, temporal, beforeHand, bicubic, cull, cullHook);
        }

        /** shape: the world depth convention STANDARD */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes, boolean uiSplit) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit,
                    DepthConvention.STANDARD);
        }

        /** this key with the world depth convention {@code c} */
        public Key withWorldDepth(DepthConvention c) {
            return new Key(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, uiSplit, c, frameGen,
                    renderWidth, renderHeight, temporal, beforeHand, bicubic, cull, cullHook);
        }

        /** shape: no UI split */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots, Object passes) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, passes, false);
        }

        /** slice 2 shape: no declared slot passes */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout, int slots) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, slots, null);
        }

        /** slice 1 shape: no segment slots */
        public Key(int sceneWidth, int sceneHeight, int colorFormat, int depthFormat, int swapWidth, int swapHeight, int swapFormat,
                   boolean blit, int presentLayout) {
            this(sceneWidth, sceneHeight, colorFormat, depthFormat, swapWidth, swapHeight, swapFormat, blit, presentLayout, 0);
        }
    }

    public final Key key;
    public final RenderGraph graph = new RenderGraph();
    public final Resource sceneColor, sceneDepth, swapchain;
    public final Pass blaze3d, present;
    /**
     * Only in a key with {@code uiSplit} (null otherwise: the
     * DIRECT path, the GUI draws onto {@code scene.color} after the world, zero extra passes):
     * <ul>
     *   <li>{@code ui.color} / {@code ui.depth}: imported display-size images in the scene formats (SceneTarget's UI image set: VulkanMod's GUI pipelines need no new attachment formats, and its
     *       trackers stay their ImageStates), discarded every frame. {@code ui.color} holds the GUI with premultiplied alpha
     *       over transparent black; the GUI after the split point draws and clears {@code ui.depth} (its own image, standard Z
     *       always: the depth convention of {@code scene.depth} may differ). NOTE: {@code scene.depth} at frame end is NOT the
     *       world depth either way: vanilla clears it before the hand (renderLevel) and again before the GUI
     *       (GameRenderer.render); the world depth for FSR / FG is a snapshot taken before the hand clear (today
     *       TemporalRuntime's copy, later the depth contract's {@code depth@afterTranslucent}).</li>
     *   <li>{@code ui}: IMMEDIATE segment, CLEAR (0,0,0,0 / depth 1), handed to the foreign recorder at the split point (the
     *       GUI from the hotbar layer on).</li>
     *   <li>{@code ui.composite}: ONE full-screen raster pass, {@code ui.color} drawn over {@code scene.color} in place
     *       (blend ONE, ONE_MINUS_SRC_ALPHA). Skippable ({@link #UI_GROUP}): a frame that never split passes it over.</li>
     *   <li>{@code ui.after}: span segment on the scene images: GUI drawn after an early composite (the menu blur reads the
     *       whole picture: MainFrame.collapseUi) lands on {@code scene.color} as on the direct path.</li>
     * </ul>
     * After the composite {@code scene.color} holds world + UI as on the direct path, so the present blit, F2 screenshots
     * (read between frames) and anything else that reads the main target after the frame see the same picture.
     */
    public final Resource uiColor, uiDepth;
    public final Pass ui, uiComposite, uiAfter;
    /** frame generation's images and passes (null without {@code key.frameGen}) */
    public final Resource fgInterp, swapchainFg;
    public final Pass fgInterpolate, fgComposite, fgPresent;
    /** the span segment of each slot in the key's mask (by ordinal; null when not in the mask) */
    public final Pass[] segments = new Pass[Slot.VALUES.length];
    /**
     * the EXTENSION pass {@code ext@<slot>} declared right before each slot's segment when the graph is
     * built with an extension body (null otherwise). It hosts the slot's first out-of-pass recording (an api-4
     * {@code runOutsideMainPass} or an Vulkrow subscriber's outside part): the executor steps it while entering the slot, so that
     * work records as a graph pass, outside any scope. It declares no resources (the work reaches the scene images only
     * through VulkanImage's trackers = the imports' ImageStates, fixed up at the segment's close) and is skippable (group =
     * slot ordinal): a slot never reached this frame passes it over. No barriers of its own: the command stream equals the
     * slice 2 one (mainFrameReplay {@code ext}).
     */
    public final Pass[] extensions = new Pass[Slot.VALUES.length];
    /**
     * Only in a {@link Key#scaled} key (null otherwise: the world draws on the
     * display images, as before):
     * <ul>
     *   <li>{@code world.color} / {@code world.depth}: RENDER size class (key.renderWidth x renderHeight), imported (SceneTarget's
     *       world image set: VulkanMod's main target follows the bound set, its trackers are the ImageStates). They rest in
     *       TRANSFER_SRC / DEPTH_ATTACHMENT between frames; a state left by a legacy frame (velocity / FSR) is fixed up once by
     *       the prologue. {@code scene.color} / {@code scene.depth} are the DISPLAY size class.</li>
     *   <li>{@code world}: IMMEDIATE, CLEAR on the world images, handed to the foreign recorder at renderLevel HEAD
     *       (DefaultMainPass.beginWorld). The slot segments of the world slots ({@link Slot#worldPhase}) are spans on the world
     *       images; a contributor declares its passes there with the world images, under {@link RenderGraph#extent} at the
     *       render size (slice 4: its relative transients are the render class; display slots keep the display class).</li>
     *   <li>{@code upscale}: the upscale node, world.color -> display (scene.color). Slice 1: TRANSFER, the bilinear blit
     *       (LINEAR, NEAREST at equal sizes; no flip: both GL row order). Skippable ({@link #WORLD_GROUP}): a frame that never
     *       entered the world (menus) passes it over. Next slices: the FSR 3.1.6 node (declared world.depth, velocity,
     *       reactive, exposure reads, one camera-cut signal).</li>
     *   <li>{@code world.after}: span on the display images (the hand of a pack frame, BEFORE_HUD, the GUI).</li>
     * </ul>
     */
    public final Resource worldColor, worldDepth;
    public final Pass world, upscale, worldAfter;
    /**
     * only in a {@link Key#temporal} key (null otherwise). {@code velocity} (COMPUTE, skip group
     * {@link #WORLD_GROUP}): reads world.color (storage, GENERAL: the velocity shader binds it as a storage image) and world.depth
     * (sampled: the depth at world end, hand included; the scene depth BEFORE the hand clear is the depth contract's snapshot,
     * an external read), writes the four upscaler inputs. {@code upscale} becomes COMPUTE: reads world.color,
     * temporal.depth, temporal.velocity, temporal.reactive, temporal.tc (SHADER_READ_ONLY), writes scene.color (storage,
     * GENERAL). Exposure: FSR's AUTO_EXPOSURE (no exposure image). The body records the FFX dispatch with these layouts as its
     * declared resource states; the FFX backend restores them after its own internal transitions (fsr.md), so the graph's
     * states stay true.
     */
    public final Resource tVelocity, tDepth, tReactive, tTc;
    /** the before-hand depth snapshot (null unless {@link Key#beforeHand}) */
    public final Resource tBeforeHand;
    /** the bicubic node and its display-size scratch (null unless {@link Key#bicubic}) */
    public final Resource bicubicScratch;
    public final Pass bicubic;
    public final Pass velocity;

    public MainGraph(Key k, Pass.Body presentBody) {
        this(k, presentBody, null);
    }

    /**
     * graph passes a subsystem declares at a slot (the No-RT sky and post chains). Called once per slot in the
     * key's mask while the plan is declared, after the slot's {@code ext@} pass and before its segment, so the executor steps
     * them when the slot is entered. {@code Key.passes} is the contributor's layout (everything its declarations depend on,
     * equals-compared: part of the plan key, so the plan is cached with the main plan and rebuilt only when it changes).
     * Every pass added without a skip group gets {@link #passGroup}: a frame that never enters the slot passes them over.
     */
    public interface SlotPasses {
        void declare(RenderGraph g, Slot s, Resource sceneColor, Resource sceneDepth);
    }

    /**
     * Frame API addition: skip groups a contributor may give its own passes ({@code Pass.skippable}) and skip per
     * frame through {@code MainFrame.skip} (48..63: above the slot ext@ groups 0..15, the slot pass groups 16..31 and the UI
     * group 40).
     */
    public static final int CONTRIBUTOR_GROUP = 48, CONTRIBUTOR_GROUPS = Pass.SKIP_GROUPS - CONTRIBUTOR_GROUP;

    /** contributor skip group {@code i} (0 .. {@link #CONTRIBUTOR_GROUPS} - 1) */
    public static int contributorGroup(int i) {
        if (i < 0 || i >= CONTRIBUTOR_GROUPS) throw new IllegalArgumentException("contributor skip group " + i);
        return CONTRIBUTOR_GROUP + i;
    }

    /** the skip group of the passes {@link SlotPasses} declares at {@code s} */
    public static int passGroup(Slot s) {
        return 16 + s.ordinal();
    }

    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody) {
        this(k, presentBody, extBody, null);
    }

    /**
     * @param extBody body of every slot's {@code ext@<slot>} pass (null: none declared, the slice 2 shape)
     * @param passes  declares graph passes at the slots when {@code k.passes} is not null
     */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes) {
        this(k, presentBody, extBody, passes, null);
    }

    /** with the body of {@code ui.composite} (used only when the key has {@code uiSplit}) */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes, Pass.Body compositeBody) {
        this(k, presentBody, extBody, passes, compositeBody, null, null);
    }

    /**
     * with frame generation's bodies (used only when the key has {@code frameGen}).
     * Plan order with the split: {@code ui} (GUI into ui.color), {@code fg.interpolate} (COMPUTE: reads the UI-free scene.color,
     * writes fg.interp; skip group {@link #FG_GROUP}), {@code ui.composite}, {@code fg.composite} (the same composite over
     * fg.interp, body = {@code compositeBody}; skip group FG_GROUP), {@code ui.after}, {@code fg.present} (TRANSFER: fg.interp OR
     * the composited scene.color -> swapchain.fg, the body picks: a frame without a generated picture presents a duplicate),
     * {@code present}. A frame whose split is never reached passes over everything up to ui.after; fg.present still runs.
     */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes, Pass.Body compositeBody,
                     Pass.Body fgBody, Pass.Body fgPresentBody) {
        this(k, presentBody, extBody, passes, compositeBody, fgBody, fgPresentBody, null);
    }

    /**
     * with the body of {@code upscale} (used only when the key is {@link Key#scaled}; null
     * there records nothing, for structure tests).
     */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes, Pass.Body compositeBody,
                     Pass.Body fgBody, Pass.Body fgPresentBody, Pass.Body upscaleBody) {
        this(k, presentBody, extBody, passes, compositeBody, fgBody, fgPresentBody, upscaleBody, null);
    }

    /**
     * with the body of {@code velocity} (used only when the key is {@link Key#temporal};
     * {@code upscaleBody} then records the temporal upscaler instead of the blit).
     */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes, Pass.Body compositeBody,
                     Pass.Body fgBody, Pass.Body fgPresentBody, Pass.Body upscaleBody, Pass.Body velocityBody) {
        this(k, presentBody, extBody, passes, compositeBody, fgBody, fgPresentBody, upscaleBody, velocityBody, null);
    }

    /**
     * with the body of {@code upscale.bicubic} (used only when the key is
     * {@link Key#bicubic}; {@code upscaleBody} then records the scratch -> scene.color copy).
     */
    public MainGraph(Key k, Pass.Body presentBody, Pass.Body extBody, SlotPasses passes, Pass.Body compositeBody,
                     Pass.Body fgBody, Pass.Body fgPresentBody, Pass.Body upscaleBody, Pass.Body velocityBody, Pass.Body bicubicBody) {
        this.key = k;
        sceneColor = graph.importImage("scene.color", k.colorFormat, k.sceneWidth, k.sceneHeight, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, 0,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false);
        sceneDepth = graph.importImage("scene.depth", k.depthFormat, k.sceneWidth, k.sceneHeight,
                VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false);
        boolean readBack = k.presentLayout == VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        swapchain = graph.importImage("swapchain", k.swapFormat, k.swapWidth, k.swapHeight, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, 0,
                VK_IMAGE_LAYOUT_UNDEFINED, k.presentLayout, readBack ? VK_PIPELINE_STAGE_2_COPY_BIT : VK_PIPELINE_STAGE_2_NONE,
                readBack ? VK_ACCESS_2_TRANSFER_READ_BIT : 0, true);
        if (sceneColor.id != SCENE_COLOR || sceneDepth.id != SCENE_DEPTH || swapchain.id != SWAPCHAIN) throw new AssertionError("main graph ids");
        if (k.scaled()) { // render size class
            worldColor = graph.importImage("world.color", k.colorFormat, k.renderWidth, k.renderHeight, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, 0,
                    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false);
            worldDepth = graph.importImage("world.depth", k.depthFormat, k.renderWidth, k.renderHeight,
                    VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false);
            if (k.temporal) { // slice 2: the upscaler inputs (render size, rewritten whole by the velocity pass every world frame)
                tVelocity = temporalInput(T_VELOCITY, T_VELOCITY_FORMAT, k);
                tDepth = temporalInput(T_DEPTH, T_DEPTH_FORMAT, k);
                tReactive = temporalInput(T_REACTIVE, T_MASK_FORMAT, k);
                tTc = temporalInput(T_TC, T_MASK_FORMAT, k);
                // slice 5: written by a transfer copy outside the graph earlier in this frame (the tracker says so); rests in GENERAL.
                // Init stages also cover last frame's velocity read (its tracker then matches: no prologue barrier per frame)
                tBeforeHand = k.beforeHand ? graph.importImage(T_BEFORE_HAND, VK_FORMAT_D32_SFLOAT, k.renderWidth, k.renderHeight,
                        VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false) : null;
            } else {
                tVelocity = tDepth = tReactive = tTc = tBeforeHand = null;
            }
        } else {
            worldColor = worldDepth = null;
            tVelocity = tDepth = tReactive = tTc = tBeforeHand = null;
        }
        // the convention belongs to the image that holds the world (world.depth when scaled)
        if (k.worldDepth() == DepthConvention.REVERSED) graph.convention(k.scaled() ? worldDepth : sceneDepth, DepthConvention.REVERSED);
        blaze3d = graph.immediate("blaze3d").use(sceneColor, Access.COLOR_WRITE).use(sceneDepth, Access.DEPTH_WRITE).clear(0, 0, 0, 0)
                .clearDepth(k.scaled() ? DepthConvention.STANDARD.clearValue() : k.worldDepth().clearValue()).sideEffect();
        world = k.scaled() ? graph.immediate(WORLD).use(worldColor, Access.COLOR_WRITE).use(worldDepth, Access.DEPTH_WRITE).clear(0, 0, 0, 0)
                .clearDepth(k.worldDepth().clearValue()).sideEffect() : null;
        Resource slotColor = k.scaled() ? worldColor : sceneColor, slotDepth = k.scaled() ? worldDepth : sceneDepth;
        Pass up = null, after = null;
        Pass[] vel = {null, null};
        Resource[] scratch = {null};
        CullDecl cullDecl = null;
        for (Slot sl : Slot.VALUES)
            if ((k.slots & sl.bit()) != 0) {
                if (k.scaled() && up == null && !sl.worldPhase()) { // the world ends before the first display slot
                    up = upscalePass(k, upscaleBody, velocityBody, bicubicBody, vel, scratch);
                    after = graph.immediate(WORLD_AFTER).span().use(sceneColor, Access.COLOR_LOAD).use(sceneDepth, Access.DEPTH_LOAD).sideEffect();
                    slotColor = sceneColor;
                    slotDepth = sceneDepth;
                }
                if (extBody != null)
                    extensions[sl.ordinal()] = graph.extension("ext@" + sl.name()).skippable(sl.ordinal()).sideEffect().body(extBody);
                if (passes != null && k.passes != null) {
                    int first = graph.passes().size();
                    // a contributor's world-phase passes are the RENDER size class (relative transients resolve against
                    // the world images); its display-phase passes (after upscale) the display class, as before
                    boolean renderClass = slotColor == worldColor && worldColor != null;
                    if (renderClass) graph.extent(k.renderWidth, k.renderHeight);
                    try {
                        passes.declare(graph, sl, slotColor, slotDepth);
                    } finally {
                        if (renderClass) graph.clearExtent();
                    }
                    for (int i = first; i < graph.passes().size(); i++) {
                        Pass p = graph.passes().get(i);
                        if (p.skipGroup() < 0) p.skippable(passGroup(sl));
                    }
                }
                Resource indirect = null;
                if (k.culls() && sl == Slot.BEFORE_TERRAIN) { // the world depth of this plan (render size when scaled)
                    boolean rc = slotDepth == worldDepth && worldDepth != null;
                    cullDecl = k.cull.declare(graph, slotDepth, rc ? k.renderWidth : k.sceneWidth, rc ? k.renderHeight : k.sceneHeight);
                    indirect = cullDecl.pass1(graph);
                } else if (cullDecl != null && sl == Slot.AFTER_OPAQUE_LAYERS) {
                    if (k.hooked()) declareHook(k, HookPoint.BEFORE_HIZ, slotColor, slotDepth, cullDecl);
                    indirect = cullDecl.retest(graph);
                    if (k.hooked()) declareHook(k, HookPoint.AFTER_HIZ, slotColor, slotDepth, cullDecl);
                }
                segments[sl.ordinal()] = graph.immediate("blaze3d@" + sl.name()).span().use(slotColor, Access.COLOR_LOAD)
                        .use(slotDepth, Access.DEPTH_LOAD).sideEffect();
                if (indirect != null) segments[sl.ordinal()].use(indirect, Access.BUFFER_INDIRECT);
            }
        if (k.scaled() && up == null) {
            up = upscalePass(k, upscaleBody, velocityBody, bicubicBody, vel, scratch);
            after = graph.immediate(WORLD_AFTER).span().use(sceneColor, Access.COLOR_LOAD).use(sceneDepth, Access.DEPTH_LOAD).sideEffect();
        }
        upscale = up;
        worldAfter = after;
        velocity = vel[0];
        bicubic = vel[1];
        bicubicScratch = scratch[0];
        boolean fixedIds = graph.resources().size() == SWAPCHAIN + 1;
        if (k.uiSplit) {
            uiColor = graph.importImage("ui.color", k.colorFormat, k.sceneWidth, k.sceneHeight,
                    VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, 0, 0, false);
            uiDepth = graph.importImage("ui.depth", k.depthFormat, k.sceneWidth, k.sceneHeight,
                    VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, 0, 0, false);
            // the fixed ids hold only without imports before them (a scaled key's world images, a contributor's own imports at
            // its slots: No-RT + the UI split threw here before); MainFrame finds these by name
            if (fixedIds && (uiColor.id != UI_COLOR || uiDepth.id != UI_DEPTH)) throw new AssertionError("main graph ui ids");
            if (k.frameGen) {
                fgInterp = graph.importImage("fg.interp", k.colorFormat, k.sceneWidth, k.sceneHeight, VK_PIPELINE_STAGE_2_NONE, 0,
                        VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false); // rewritten whole every frame
                swapchainFg = graph.importImage("swapchain.fg", k.swapFormat, k.swapWidth, k.swapHeight, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, 0,
                        VK_IMAGE_LAYOUT_UNDEFINED, k.presentLayout, readBack ? VK_PIPELINE_STAGE_2_COPY_BIT : VK_PIPELINE_STAGE_2_NONE,
                        readBack ? VK_ACCESS_2_TRANSFER_READ_BIT : 0, true);
                if (fixedIds && (fgInterp.id != FG_INTERP || swapchainFg.id != SWAPCHAIN_FG)) throw new AssertionError("main graph fg ids");
            } else {
                fgInterp = swapchainFg = null;
            }
            ui = graph.immediate(UI).use(uiColor, Access.COLOR_WRITE).use(uiDepth, Access.DEPTH_WRITE).clear(0, 0, 0, 0)
                    .clearDepth(DepthConvention.STANDARD.clearValue()).sideEffect(); // the GUI depth is STANDARD always
            fgInterpolate = k.frameGen ? graph.compute(FG_INTERPOLATE).use(sceneColor, Access.SAMPLED_COMPUTE).use(fgInterp, Access.STORAGE_WRITE_COMPUTE)
                    .skippable(FG_GROUP).sideEffect().body(fgBody) : null;
            uiComposite = graph.raster(UI_COMPOSITE).use(uiColor, Access.SAMPLED_FRAGMENT).use(sceneColor, Access.COLOR_LOAD)
                    .skippable(UI_GROUP).body(compositeBody);
            fgComposite = k.frameGen ? graph.raster(FG_COMPOSITE).use(uiColor, Access.SAMPLED_FRAGMENT).use(fgInterp, Access.COLOR_LOAD)
                    .skippable(FG_GROUP).sideEffect().body(compositeBody) : null;
            uiAfter = graph.immediate(UI_AFTER).span().use(sceneColor, Access.COLOR_LOAD).use(sceneDepth, Access.DEPTH_LOAD).sideEffect();
        } else {
            uiColor = uiDepth = null;
            ui = uiComposite = uiAfter = null;
            fgInterp = swapchainFg = null;
            fgInterpolate = fgComposite = null;
        }
        fgPresent = k.frameGen ? graph.transfer(FG_PRESENT).use(fgInterp, k.blit ? Access.BLIT_SRC : Access.COPY_SRC)
                .use(sceneColor, k.blit ? Access.BLIT_SRC : Access.COPY_SRC).use(swapchainFg, k.blit ? Access.BLIT_DST : Access.COPY_DST)
                .body(fgPresentBody) : null;
        present = graph.transfer("present").use(sceneColor, k.blit ? Access.BLIT_SRC : Access.COPY_SRC)
                .use(swapchain, k.blit ? Access.BLIT_DST : Access.COPY_DST).body(presentBody);
    }

    /**
     * the hook's passes at {@code point}; world-phase extent as a contributor's (render size when scaled); passes without
     * a skip group get {@link #CULL_HOOK_GROUP}.
     */
    private void declareHook(Key k, HookPoint point, Resource color, Resource depth, CullDecl cull) {
        int first = graph.passes().size();
        boolean renderClass = color == worldColor && worldColor != null;
        if (renderClass) graph.extent(k.renderWidth, k.renderHeight);
        try {
            k.cullHook.declare(graph, point, color, depth, cull);
        } finally {
            if (renderClass) graph.clearExtent();
        }
        for (int i = first; i < graph.passes().size(); i++) {
            Pass p = graph.passes().get(i);
            if (p.skipGroup() < 0) p.skippable(CULL_HOOK_GROUP);
        }
    }

    /**
     * the frame's named images for consumers that come later (FSR upscale node, frame generation).
     * {@code world.color}: UI-free colour; on the graph it is {@code scene.color} up to {@code ui.composite} (with render scale
     * on, the display-size picture the world phase's upscale wrote; makes it the render-size world image).
     * {@code display.color}: {@code scene.color}. {@code ui.color}: the GUI, premultiplied (null without the split).
     * {@code world.depth}: {@code scene.depth} = the world depth only until the pre-hand clear in renderLevel (a reader after
     * that needs a snapshot, see the class doc). {@code world.velocity}: null (TemporalRuntime owns it today). The
     * depth convention is a property of {@code world.depth}; {@code ui.depth} stays standard.
     */
    public Resource named(String name) {
        return switch (name) {
            case "world.color" -> key.scaled() ? worldColor : sceneColor; // render size class when scaled
            case "display.color" -> sceneColor;
            case "world.depth" -> key.scaled() ? worldDepth : sceneDepth;
            case T_VELOCITY -> tVelocity;
            case T_DEPTH -> tDepth;
            case T_REACTIVE -> tReactive;
            case T_TC -> tTc;
            case T_BEFORE_HAND -> tBeforeHand;
            case "ui.color" -> uiColor;
            case "ui.depth" -> uiDepth;
            case "fg.interp" -> fgInterp;
            default -> null;
        };
    }

    /**
     * the convention of {@code world.depth} in this plan (lanes declaring slot passes read it here or as
     * {@code sceneDepth.convention()} in {@link SlotPasses#declare}, never assume STANDARD).
     */
    public DepthConvention worldDepthConvention() {
        return key.worldDepth();
    }

    /**
     * the upscale node (slice 1: TRANSFER blit world.color -> scene.color; skippable: a frame without a world passes it over).
     * Slice 2, a temporal key: {@code velocity} first (into {@code vel[0]}), then the COMPUTE upscale reading the declared inputs.
     */
    private Pass upscalePass(Key k, Pass.Body body, Pass.Body velocityBody, Pass.Body bicubicBody, Pass[] vel, Resource[] scratch) {
        Pass.Body b = body != null ? body : c -> {};
        if (k.bicubic) { // slice 5: the GLSL-pack tier (PackBicubicAdapter's shape: compute into a storage scratch, copy to the display)
            scratch[0] = graph.transientImage(BICUBIC_SCRATCH, BICUBIC_SCRATCH_FORMAT, k.sceneWidth, k.sceneHeight);
            vel[1] = graph.compute(BICUBIC).use(worldColor, Access.SAMPLED_COMPUTE).use(scratch[0], Access.STORAGE_WRITE_COMPUTE)
                    .skippable(WORLD_GROUP).body(bicubicBody != null ? bicubicBody : c -> {});
            return graph.transfer(UPSCALE).use(scratch[0], Access.COPY_SRC).use(sceneColor, Access.COPY_DST).skippable(WORLD_GROUP).body(b);
        }
        if (!k.temporal)
            return graph.transfer(UPSCALE).use(worldColor, Access.BLIT_SRC).use(sceneColor, Access.BLIT_DST).skippable(WORLD_GROUP).body(b);
        Pass v = graph.compute(VELOCITY).use(worldColor, Access.STORAGE_READ_COMPUTE).use(worldDepth, Access.SAMPLED_COMPUTE);
        if (tBeforeHand != null) v.use(tBeforeHand, Access.SAMPLED_GENERAL_COMPUTE); // slice 5: the depth contract read
        vel[0] = v.use(tVelocity, Access.STORAGE_WRITE_COMPUTE).use(tDepth, Access.STORAGE_WRITE_COMPUTE)
                .use(tReactive, Access.STORAGE_WRITE_COMPUTE).use(tTc, Access.STORAGE_WRITE_COMPUTE)
                .skippable(WORLD_GROUP).body(velocityBody != null ? velocityBody : c -> {});
        return graph.compute(UPSCALE).use(worldColor, Access.SAMPLED_COMPUTE).use(tDepth, Access.SAMPLED_COMPUTE)
                .use(tVelocity, Access.SAMPLED_COMPUTE).use(tReactive, Access.SAMPLED_COMPUTE).use(tTc, Access.SAMPLED_COMPUTE)
                .use(sceneColor, Access.STORAGE_WRITE_COMPUTE).skippable(WORLD_GROUP).body(b);
    }

    /**
     * one upscaler input, imported at render size. Rests in SHADER_READ_ONLY after the upscale read (frame
     * generation reads temporal.depth / temporal.velocity later in the frame outside the graph, read-only); a different
     * tracked state (first frame, a legacy frame) is fixed up by the prologue.
     */
    private Resource temporalInput(String name, int format, Key k) {
        return graph.importImage(name, format, k.renderWidth, k.renderHeight, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, 0,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_UNDEFINED, 0, 0, false);
    }

    /** compile for the key (no frame-relative sizes: every resource is imported with its own extent) */
    public CompiledGraph compile() {
        return graph.compile(key.sceneWidth, key.sceneHeight);
    }
}
