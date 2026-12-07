package dev.elemore.vulkrow.frame.vk;

import dev.elemore.vulkrow.frame.DepthConvention;
import dev.elemore.vulkrow.gpu.depth.DepthPhase;
import dev.elemore.vulkrow.frame.CompiledGraph;
import dev.elemore.vulkrow.frame.GraphCache;
import dev.elemore.vulkrow.frame.GraphVerifier;
import dev.elemore.vulkrow.frame.ImageState;
import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.Resource;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkOffset3D;

import java.util.List;
import java.util.function.Consumer;

import static org.lwjgl.system.MemoryUtil.memPutInt;
import static org.lwjgl.vulkan.VK10.*;

/**
 * the frame owner. Records the whole frame through the one frame graph ({@link MainGraph}): begins it (prologue,
 * the CLEAR scope of the {@code blaze3d} IMMEDIATE pass, handed to VulkanMod's main pass), ends it (whatever VulkanMod left
 * the scene images in is fixed up to the plan, then the present copy and the swapchain's final layout). Same code in the
 * game (Renderer / DefaultMainPass) and offline (mainFrameReplay on lavapipe).
 * <p>
 * Per frame: no allocation, no hashing. A configuration change (scene size or formats, swapchain size or format, blit
 * support) is noticed by comparing primitives; only then a key is built and the plan selected from the cache (compiled and
 * verified on a miss) and the executor rebuilt (no transients: imported images only, so a rebuild is struct building).
 */
public final class MainFrame implements AutoCloseable {
    private final GraphExecutor exec;
    private final GraphCache<MainGraph.Key> cache = new GraphCache<>(4);
    private final Consumer<String> log;
    private final int presentLayout;
    private CompiledGraph plan;
    /** this plan's resources (ids fixed by MainGraph) */
    private Resource color, depth, swap;
    // current key, as primitives (compared per frame without allocation)
    private int sw = -1, sh, cf, df, ww, wh, wf, slots;
    private boolean blit;
    /** this plan's segment per slot (by ordinal, null: not in the mask) and the last slot reached this frame */
    private final Pass[] segments = new Pass[MainGraph.Slot.VALUES.length];
    private int reached = -1;
    /** slots entered on the graph (one suspend / resume each), slots passed over (never reached in their frame) */
    public long statSlots;
    // present structs, built once
    private final VkImageBlit.Buffer blitRegion = VkImageBlit.calloc(1);
    private final VkImageCopy.Buffer copyRegion = VkImageCopy.calloc(1);
    private final Pass.Body presentBody = this::recordPresent;
    // ---- the UI split (MainGraph ui / ui.composite / ui.after) ----
    /** {@link #uiState}: no split this frame (direct path, or split planned but not reached), GUI drawing into ui.color, composited */
    public static final int UI_NONE = 0, UI_SPLIT = 1, UI_COMPOSITED = 2;
    private final NavDevice dev;
    private final Pass.Body compositeBody = this::recordComposite;
    /** where the composite pipeline's cache lives (game: DiskCache.dir(); null: no disk cache) */
    public java.nio.file.Path pipelineCache;
    private NavPipelines pipes;
    private long compositePipeline;
    private final ResourceHeap.Img[] compositeImgs = new ResourceHeap.Img[1];
    /** this plan's UI resources / passes (null: the plan has no split) */
    private Resource uiColor, uiDepth;
    private Pass uiPass, uiAfterPass;
    /** key part: the plan has the split; this frame's UI images (set by {@link #uiTargets} before begin; 0 = direct) */
    private boolean uiKey;
    /** the world depth convention of the selected plan */
    private DepthConvention worldDepth = DepthConvention.STANDARD;
    private long uiCImg, uiCView, uiDImg, uiDView;
    private ImageState uiCSt, uiDSt;
    private int uiState;
    /** frames that split, splits composited early (collapseUi) */
    public long statUiSplits, statUiCollapses;
    // ---- frame generation (MainGraph fg.interpolate / fg.composite / fg.present) ----
    /**
     * records the generated picture between the previous real frame and this one. {@code colorImage}
     * is the UI-free scene colour (SHADER_READ_ONLY, GL row order), {@code outImage} fg.interp (GENERAL); both must be left in
     * those layouts. Returns false when nothing was generated this frame (history reset, inputs missing): the frame then
     * presents a duplicate of the real picture through swapchain.fg. Must not allocate.
     */
    public interface FrameInterpolator {
        boolean record(VkCommandBuffer cb, long colorImage, int colorFormat, int width, int height, long outImage);
    }

    private FrameInterpolator interpolator;
    private long fgImg, fgView, fgSwapImg, fgSwapView;
    private boolean fgKey, fgValid, fgGenerated;
    private Resource fgInterp, fgSwap;
    private final Pass.Body fgBody = this::recordInterpolate, fgPresentBody = this::recordFgPresent;
    /** frames that presented a generated picture through swapchain.fg, frames that presented a duplicate */
    public long statFgGenerated, statFgDuplicates;
    /** the work the next {@code ext@<slot>} pass records, and what it threw (rethrown by the caller) */
    private final Pass.Body extBody = this::recordExtension;
    private final boolean[] hasExt = new boolean[MainGraph.Slot.VALUES.length];
    private Runnable pending;
    private Throwable pendingError;
    /** this frame's scene images and their states (the ext fix-up), and fix-ups recorded after extension work */
    private long colorImg, depthImg;
    private ImageState colorSt, depthSt;
    public long statExtFixups, statExtScopeLeft;
    /** game: true while a rendering scope is bound (VulkanMod's tracker). Ext work that leaves one bound fails the graph frame. */
    public java.util.function.BooleanSupplier scopeBound;
    // ---- the render-resolution world (MainGraph world / upscale / world.after) ----
    /** {@link #worldState}: the world was not entered on the graph this frame, the world scope is open (render size), upscaled */
    public static final int WORLD_NONE = 0, WORLD_IN = 1, WORLD_UPSCALED = 2, WORLD_PASSED = 3;
    private long wCImg, wCView, wDImg, wDView;
    private ImageState wCSt, wDSt;
    /** requested render size ({@link #worldTargets}), the selected plan's render size (0: unscaled plan) */
    private int reqRw, reqRh, keyRw, keyRh;
    private Resource wColor, wDepth;
    private Pass worldPass, worldAfterPass;
    private int worldState;
    private final VkImageBlit.Buffer upscaleRegion = VkImageBlit.calloc(1);
    private final Pass.Body upscaleBody = this::recordUpscale;
    /** frames whose world was entered on the graph, upscale node runs */
    public long statWorlds, statUpscales;
    // ---- the temporal upscaler (MainGraph velocity + the COMPUTE upscale node) ----
    /**
     * records the temporal upscaler's two passes of a {@link MainGraph.Key#temporal} plan with
     * the images in the layouts the plan declared and leaves them there: no transitions of graph resources inside. Must not
     * allocate per frame.
     */
    public interface TemporalUpscaler {
        /**
         * {@code velocity}: world.color GENERAL (storage), world.depth SHADER_READ_ONLY, the four inputs GENERAL (storage writes).
         * @return false when nothing was written (the upscale then gets no usable motion: it should fall back)
         */
        boolean velocity(VkCommandBuffer cb);

        /**
         * {@code upscale}: world.color and the four inputs SHADER_READ_ONLY, scene.color GENERAL (storage). The FFX backend's own
         * transitions start from and restore exactly these states.
         * @param velocityRan what {@link #velocity} returned this frame
         * @return false when nothing was recorded (no upscaler context): the node then blits (its own barriers, states restored)
         */
        boolean upscale(VkCommandBuffer cb, boolean velocityRan);
    }

    private TemporalUpscaler temporal;

    /**
     * the owner's per-frame world-end bookkeeping (game: TemporalRuntime's camera history roll
     * and FG-input publish), run by MainFrame for EVERY graph world, also one {@link #end} closes because its owner left it open.
     */
    public interface WorldEnd {
        /** inside {@link #upscaleWorld}, before the upscale (and velocity) node records: they read what this step prepares */
        void beforeUpscale();

        /** after the upscale, only when {@link #end} closed the world (an owner that calls upscaleWorld runs its own after-step) */
        void afterUpscale();
    }

    private WorldEnd worldEnd;
    /** worlds {@link #end} had to close (their owner never called {@link #upscaleWorld}) */
    public long statWorldsClosedAtEnd;

    /** sets the world-end hook (null: none); set once, not per frame */
    public void worldEnd(WorldEnd w) {
        worldEnd = w;
    }
    private long tVImg, tVView, tDImg, tDView, tRImg, tRView, tTImg, tTView;
    private ImageState tVSt, tDSt, tRSt, tTSt;
    private Resource tVel, tDep, tRea, tTc;
    private boolean temporalKey, velocityRan;
    // ---- the before-hand depth snapshot as a declared read of velocity (MainGraph.T_BEFORE_HAND) ----
    private long bhImg, bhView;
    private ImageState bhSt;
    private Resource tBh;
    private boolean bhKey;
    // ---- the GLSL-pack tier's bicubic upscale node (MainGraph.BICUBIC) ----
    /**
     * records the pack tier's bicubic upscale (game: PackBicubicAdapter's BicubicPass) from
     * {@code srcView} (world.color, SHADER_READ_ONLY) into {@code dstView} (the plan's display-size RGBA8 scratch, GENERAL,
     * storage). No transitions: the graph established both. Must not allocate per frame.
     */
    public interface BicubicUpscaler {
        void record(VkCommandBuffer cb, long srcView, int srcLayout, long dstView, int inW, int inH, int outW, int outH);
    }

    private BicubicUpscaler bicubicU;
    private Resource bicScratch;
    private boolean bicKey;
    private final org.lwjgl.vulkan.VkImageCopy.Buffer bicCopy = org.lwjgl.vulkan.VkImageCopy.calloc(1);
    private final Pass.Body bicubicBody = this::recordBicubic;
    /** frames whose upscale was the bicubic node */
    public long statBicubic;
    private final Pass.Body velocityBody = this::recordVelocity;
    /** temporal frames: velocity passes recorded, temporal upscales recorded, fallback blits (no upscaler context) */
    public long statVelocity, statTemporal, statTemporalFallbacks;
    /** frames recorded, plan selections that compiled, verifier findings (logged) */
    public long statFrames, statCompiles, statVerifierFindings;

    /**
     * a subsystem whose graph passes are declared in the main plan at its slots (the No-RT chains). Asked
     * for its layout at every frame start (part of the plan key: return the SAME instance while nothing changed, no
     * allocation), and to bind its own imports into the selected plan before the executor begins (the barriers of passes a
     * frame passes over need the handles too).
     */
    public interface Contributor extends MainGraph.SlotPasses {
        /** what this frame's declarations depend on (equals-compared), null: no passes this frame */
        Object layout();

        /** binds the contributor's imported resources of {@code plan} (found by name) on {@code exec} */
        void bind(GraphExecutor exec, CompiledGraph plan);

        /** the contributor threw in layout / declare / bind and was removed (the frame goes on without its passes) */
        default void failed(Throwable t) {
        }
    }

    private void contributorFailed(Throwable t) {
        Contributor c = contributor;
        contributor = null;
        log.accept("main frame graph: slot pass contributor removed after " + t);
        if (c != null) c.failed(t);
    }

    private Contributor contributor;
    private Object passLayout;

    /**
     * the owner of the main view's GPU section cull
     * ({@link MainGraph.Key#cull}). Asked for its layout at every frame start (part of the plan key: the SAME instance or an
     * equal one while nothing changed); when the selected plan declares the cull passes, {@link #bind} runs before the executor
     * begins (prepare the frame on {@code cb}: nothing else recorded yet, and bind the cull's imports of {@code plan}).
     */
    public interface CullOwner {
        /** this frame's cull layout, null: no cull passes this frame */
        MainGraph.CullPasses layout();

        void bind(GraphExecutor exec, CompiledGraph plan, VkCommandBuffer cb, int frameSlot);

        /** the owner threw in layout / bind or its declarations broke the compile; it was removed */
        default void failed(Throwable t) {
        }
    }

    private CullOwner cullOwner;
    private MainGraph.CullPasses cullLayout;
    private boolean planCulls;

    /** sets (null: removes) the main-view cull owner; takes effect at the next frame start */
    public void cullOwner(CullOwner c) {
        cullOwner = c;
    }

    public CullOwner cullOwner() {
        return cullOwner;
    }

    /** this frame's plan declares the main-view cull passes (and the owner bound them) */
    public boolean cullPlanned() {
        return planCulls && cullLayout != null;
    }

    private void cullFailed(Throwable t) {
        CullOwner c = cullOwner;
        cullOwner = null;
        log.accept("main frame graph: GPU-cull graph owner removed after " + t);
        if (c != null) c.failed(t);
    }

    /**
     * the owner of the {@link MainGraph.CullHook} passes (the LOD lane's
     * phase A / phase B around the main view's Hi-Z build). Asked for its layout at every frame start (part of the plan key; only
     * planned while the cull owner's passes are: {@link #cullHookPlanned}); when the selected plan declares the hook passes,
     * {@link #bind} runs before the cull owner binds and before the executor begins (bind the hook's own imports of {@code plan},
     * found by name). A throw in layout / bind, or declarations that break the compile, remove the owner ({@link #failed}) and
     * the frame goes on with the plan without its passes (the cull and the contributor kept).
     */
    public interface CullHookOwner {
        /** this frame's hook layout (equals-compared), null: no hook passes this frame */
        MainGraph.CullHook layout();

        void bind(GraphExecutor exec, CompiledGraph plan);

        default void failed(Throwable t) {
        }
    }

    private CullHookOwner hookOwner;
    private MainGraph.CullHook hookLayout;
    private boolean planHooks;

    /** sets (null: removes) the cull hook owner; takes effect at the next frame start */
    public void cullHookOwner(CullHookOwner o) {
        hookOwner = o;
    }

    public CullHookOwner cullHookOwner() {
        return hookOwner;
    }

    /** this frame's plan declares the cull hook's passes (and the owner bound them) */
    public boolean cullHookPlanned() {
        return planHooks && hookLayout != null && cullPlanned();
    }

    private void hookFailed(Throwable t) {
        CullHookOwner o = hookOwner;
        hookOwner = null;
        log.accept("main frame graph: cull hook owner removed after " + t);
        if (o != null) o.failed(t);
    }

    /**
     * @param presentLayout PRESENT_SRC_KHR (game) or TRANSFER_SRC (harness readback)
     * @param log           one line per compile (plan summary, verifier findings)
     */
    public MainFrame(NavDevice dev, int ring, int presentLayout, Consumer<String> log) {
        this.exec = new GraphExecutor(dev, ring, null);
        this.presentLayout = presentLayout;
        this.log = log;
        this.dev = dev;
        blitRegion.get(0).srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        blitRegion.get(0).dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        copyRegion.get(0).srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        copyRegion.get(0).dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        upscaleRegion.get(0).srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        upscaleRegion.get(0).dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        bicCopy.get(0).srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        bicCopy.get(0).dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
    }

    public GraphExecutor executor() {
        return exec;
    }

    public CompiledGraph plan() {
        return plan;
    }

    /**
     * Begins the frame on {@code cb} (begun, nothing recorded) and returns with the {@code blaze3d} scope OPEN and handed to
     * the caller: it records into it, may end it and open others, and must have no scope open when it calls {@link #end}.
     * The scene images' layouts are graph-owned through {@code colorState} / {@code depthState} (VulkanImage's trackers).
     */
    public void begin(VkCommandBuffer cb, int slot, long colorImage, long colorView, int colorFormat, ImageState colorState,
                      long depthImage, long depthView, int depthFormat, ImageState depthState, int sceneW, int sceneH,
                      long swapImage, long swapView, int swapFormat, int swapW, int swapH, boolean canBlit) {
        begin(cb, slot, colorImage, colorView, colorFormat, colorState, depthImage, depthView, depthFormat, depthState, sceneW, sceneH,
                swapImage, swapView, swapFormat, swapW, swapH, canBlit, 0);
    }

    /**
     * As above, with the segment slots of this frame ({@code slotMask}: {@link MainGraph.Slot#bit} of each slot that has work;
     * part of the plan key, so a change selects another cached plan).
     */
    public void begin(VkCommandBuffer cb, int slot, long colorImage, long colorView, int colorFormat, ImageState colorState,
                      long depthImage, long depthView, int depthFormat, ImageState depthState, int sceneW, int sceneH,
                      long swapImage, long swapView, int swapFormat, int swapW, int swapH, boolean canBlit, int slotMask) {
        exec.abandon(); // clears only cursor fields; a frame that died anywhere between begin and end left them set
        reached = -1;
        Object layout = null;
        try {
            layout = contributor == null ? null : contributor.layout();
        } catch (RuntimeException | LinkageError e) { // review: a contributor bug must never fail the main frame
            contributorFailed(e);
        }
        MainGraph.CullPasses cl = null;
        try {
            cl = cullOwner == null ? null : cullOwner.layout();
        } catch (RuntimeException | LinkageError e) {
            cullFailed(e);
        }
        MainGraph.CullHook hl = null; // only with a cull (the key drops it otherwise: compare what the key keeps)
        try {
            hl = hookOwner == null || cl == null ? null : hookOwner.layout();
        } catch (RuntimeException | LinkageError e) {
            hookFailed(e);
        }
        pending = null;
        pendingError = null;
        // the world depth convention of this frame's plan (what DepthPhase.beginWorld will decide)
        DepthConvention wd = DepthPhase.plannedWorldReversed()
                ? DepthConvention.REVERSED : DepthConvention.STANDARD;
        // the render-resolution world, also with contributor passes (slice 4: their world-slot declarations get the
        // world images and the render-size extent, MainGraph)
        int srw = wCImg != 0 ? reqRw : 0, srh = srw != 0 ? reqRh : 0;
        if (sceneW != sw || sceneH != sh || colorFormat != cf || depthFormat != df || swapW != ww || swapH != wh || swapFormat != wf
                || canBlit != blit || slotMask != slots || layout != passLayout && !java.util.Objects.equals(layout, passLayout) || (uiCImg != 0) != uiKey
                || wd != worldDepth || fgWanted() != fgKey || srw != keyRw || srh != keyRh || (srw != 0 && temporalWanted()) != temporalKey
                || (srw != 0 && temporalWanted() && bhImg != 0) != bhKey || bicubicWanted(srw, srh, sceneW, sceneH) != bicKey
                || cl != cullLayout && !java.util.Objects.equals(cl, cullLayout) || hl != hookLayout && !java.util.Objects.equals(hl, hookLayout)) {
            sw = -1; // a failed select must be retried next frame
            boolean hooked = false;
            Throwable hookErr = null;
            if (hl != null) { // with the hook first; blamed only when the plan without it compiles (cull + contributor kept)
                try {
                    select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, layout, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(srw, srh).withTemporal(temporalWanted()).withBeforeHand(bhImg != 0).withBicubic(bicubicWanted(srw, srh, sceneW, sceneH)).withCull(cl).withCullHook(hl));
                    hooked = true;
                } catch (RuntimeException | LinkageError e) {
                    hookErr = e;
                    hl = null;
                }
            }
            if (!hooked) try {
                select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, layout, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(srw, srh).withTemporal(temporalWanted()).withBeforeHand(bhImg != 0).withBicubic(bicubicWanted(srw, srh, sceneW, sceneH)).withCull(cl));
                if (hookErr != null) hookFailed(hookErr); // the plan without the hook compiles: its declarations broke it
            } catch (RuntimeException | LinkageError e) {
                if (layout == null && cl == null) throw e;
                if (cl != null) { // the cull first (the newest declarations), then the contributor
                    cullFailed(e);
                    cl = null;
                } else {
                    contributorFailed(e); // its declarations broke the compile: the plan without them
                    layout = null;
                }
                try {
                    select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, layout, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(srw, srh).withTemporal(temporalWanted()).withBeforeHand(bhImg != 0).withBicubic(bicubicWanted(srw, srh, sceneW, sceneH)));
                } catch (RuntimeException | LinkageError e2) {
                    if (layout == null) throw e2;
                    contributorFailed(e2); // review: the cull was blamed but the contributor's declarations were the broken part
                    layout = null;
                    select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, null, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(srw, srh).withTemporal(temporalWanted()).withBeforeHand(bhImg != 0).withBicubic(bicubicWanted(srw, srh, sceneW, sceneH)));
                }
            }
            cullLayout = cl;
            hookLayout = cl == null ? null : hl; // the cull failed: the plan has no hook either
            keyRw = srw;
            keyRh = srh;
            temporalKey = tVel != null;
            bhKey = tBh != null;
            bicKey = bicScratch != null;
            uiKey = uiCImg != 0;
            fgKey = fgWanted();
            worldDepth = wd;
            sw = sceneW; sh = sceneH; cf = colorFormat; df = depthFormat; ww = swapW; wh = swapH; wf = swapFormat; blit = canBlit; slots = slotMask;
            passLayout = layout;
            preparePresent();
        }
        if (passLayout != null) { // before the main imports: a failure re-selects the plan without the slot passes
            try {
                if (contributor == null) throw new IllegalStateException("contributor removed inside the frame");
                contributor.bind(exec, plan);
            } catch (RuntimeException | LinkageError e) {
                contributorFailed(e);
                select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, null, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(keyRw, keyRh).withTemporal(temporalKey).withBeforeHand(bhKey).withBicubic(bicKey).withCull(cullLayout).withCullHook(hookLayout)); // keep the UI split (and the scale; and the hook)
                passLayout = null;
            }
        }
        if (hookLayout != null && planHooks) { // before the cull binds (a failure re-selects without the hook, the cull kept)
            try {
                if (hookOwner == null) throw new IllegalStateException("cull hook owner removed inside the frame");
                hookOwner.bind(exec, plan);
            } catch (RuntimeException | LinkageError e) {
                hookFailed(e);
                hookLayout = null;
                select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, passLayout, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(keyRw, keyRh).withTemporal(temporalKey).withBeforeHand(bhKey).withBicubic(bicKey).withCull(cullLayout));
                if (passLayout != null) { // the plan without the hook: its contributor imports again
                    try {
                        contributor.bind(exec, plan);
                    } catch (RuntimeException | LinkageError e2) {
                        contributorFailed(e2);
                        passLayout = null;
                        select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, null, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(keyRw, keyRh).withTemporal(temporalKey).withBeforeHand(bhKey).withBicubic(bicKey).withCull(cullLayout));
                    }
                }
            }
        }
        if (cullLayout != null && planCulls) { // before the main imports, like the contributor (a failure re-selects without it)
            try {
                if (cullOwner == null) throw new IllegalStateException("cull owner removed inside the frame");
                cullOwner.bind(exec, plan, cb, slot);
            } catch (RuntimeException | LinkageError e) {
                cullFailed(e);
                cullLayout = null;
                hookLayout = null; // the plan without the cull has no hook passes
                select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, passLayout, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(keyRw, keyRh).withTemporal(temporalKey).withBeforeHand(bhKey).withBicubic(bicKey));
                if (passLayout != null) { // the plan without the cull: its contributor imports again
                    try {
                        contributor.bind(exec, plan);
                    } catch (RuntimeException | LinkageError e2) {
                        contributorFailed(e2);
                        passLayout = null;
                        select(new MainGraph.Key(sceneW, sceneH, colorFormat, depthFormat, swapW, swapH, swapFormat, canBlit, presentLayout, slotMask, null, uiCImg != 0).withWorldDepth(wd).withFrameGen(fgWanted()).withScale(keyRw, keyRh).withTemporal(temporalKey).withBeforeHand(bhKey).withBicubic(bicKey));
                    }
                }
            }
        }
        colorImg = colorImage;
        depthImg = depthImage;
        colorSt = colorState;
        depthSt = depthState;
        exec.bindImport(color, colorImage, colorView, sceneW, sceneH, colorState);
        exec.bindImport(depth, depthImage, depthView, sceneW, sceneH, depthState);
        exec.bindImport(swap, swapImage, swapView, swapW, swapH);
        uiState = UI_NONE;
        worldState = WORLD_NONE;
        if (wColor != null) {
            exec.bindImport(wColor, wCImg, wCView, keyRw, keyRh, wCSt);
            exec.bindImport(wDepth, wDImg, wDView, keyRw, keyRh, wDSt);
        }
        velocityRan = false;
        if (tVel != null) {
            exec.bindImport(tVel, tVImg, tVView, keyRw, keyRh, tVSt);
            exec.bindImport(tDep, tDImg, tDView, keyRw, keyRh, tDSt);
            exec.bindImport(tRea, tRImg, tRView, keyRw, keyRh, tRSt);
            exec.bindImport(tTc, tTImg, tTView, keyRw, keyRh, tTSt);
            if (tBh != null) exec.bindImport(tBh, bhImg, bhView, keyRw, keyRh, bhSt); // slice 5
        }
        if (uiColor != null) {
            exec.bindImport(uiColor, uiCImg, uiCView, sceneW, sceneH, uiCSt);
            exec.bindImport(uiDepth, uiDImg, uiDView, sceneW, sceneH, uiDSt);
        }
        fgValid = fgGenerated = false;
        if (fgInterp != null) {
            exec.bindImport(fgInterp, fgImg, fgView, sceneW, sceneH);
            exec.bindImport(fgSwap, fgSwapImg, fgSwapView, swapW, swapH);
        }
        exec.begin(cb, slot, 0L);
        Pass p = exec.advance();
        if (p == null || p.kind != Pass.Kind.IMMEDIATE) throw new IllegalStateException("main frame: expected the blaze3d scope, got " + p);
        exec.handOffScope();
    }

    /**
     * Frame API addition: skips the not yet recorded passes of this frame in the given skip groups
     * ({@link GraphExecutor#skip}; default nothing skipped, reset by {@link #begin}). Contributors use their own groups
     * ({@link MainGraph#contributorGroup}); a slot's own group ({@link MainGraph#passGroup}) passes over the slot's passes.
     */
    public void skip(long groups) {
        exec.skip(groups);
    }

    /** Ends the frame: fix-ups, present copy, final barriers. No scope may be open. */
    public void end() {
        if (worldState == WORLD_IN) { // a world never closed by its owner is still upscaled (no scope may be open)
            statWorldsClosedAtEnd++;
            upscaleWorld(); // slice 3: with the owner's before-step (the velocity node reads this frame's reprojection, not last frame's)
            if (worldEnd != null) worldEnd.afterUpscale();
        }
        worldState = WORLD_NONE;
        if (uiState == UI_SPLIT) exec.advanceTo(uiAfterPass); // closes the ui scope, records the composite
        uiState = UI_NONE;
        exec.advanceTo(null); // slots not reached this frame are passed over (barriers only)
        reached = MainGraph.Slot.VALUES.length;
        statFrames++;
    }

    /**
     * true when {@code s} has a segment in this frame's plan and the frame has not passed it yet (slots
     * are reached in table order; a call site reached a second time, or out of order, runs its legacy break instead).
     */
    public boolean slotAhead(MainGraph.Slot s) {
        return exec.immediateOpen() && segments[s.ordinal()] != null && s.ordinal() > reached
                // in a scaled plan the world slots are spans on the world images: only while the world is open on the graph;
                // a display slot never while it is open (it would pass the upscale over)
                && (worldPass == null || (s.worldPhase() ? worldState == WORLD_IN : worldState != WORLD_IN));
    }

    /**
     * enters slot {@code s} (check {@link #slotAhead} first). The caller has SUSPENDED the foreign scope
     * (nothing may be open): the slots before it that were never reached are passed over, the segment {@code blaze3d@s} opens
     * without a scope (span) and belongs to the foreign recorder from here: the slot's work records now, outside any scope,
     * and the caller then resumes its scope. Whatever the work leaves the scene images in is fixed up at the segment's close.
     */
    public void enterSlot(MainGraph.Slot s) {
        try {
            exec.advanceTo(segments[s.ordinal()]);
            statSlots++;
        } finally {
            reached = s.ordinal(); // never entered twice, also after a failure
        }
    }

    /**
     * enters slot {@code s} with {@code work} recorded as the slot's EXTENSION pass {@code ext@<slot>}
     * (stepped by the executor on the way to the segment; same command stream as {@link #enterSlot(MainGraph.Slot)} then
     * {@code work.run()}). What {@code work} throws is RETURNED, not thrown (the caller rethrows it after the slot is entered:
     * a hook's failure is not a graph failure). A graph failure throws; then {@link #takePending} hands back the work if it
     * never ran (the caller runs it on the legacy path).
     */
    public Throwable enterSlot(MainGraph.Slot s, Runnable work) {
        pending = work;
        pendingError = null;
        if (!hasExt[s.ordinal()]) {
            enterSlot(s); // throws: takePending hands the work back
            pending = null;
            try {
                work.run();
            } catch (Throwable t) {
                return t;
            }
            return null;
        }
        reached = s.ordinal(); // set first: the work may ask slotAhead (a nested slot call runs its legacy break)
        exec.advanceTo(segments[s.ordinal()]); // throws: takePending / takePendingError tell what ran
        statSlots++;
        return takePendingError();
    }

    /** what the work of the last {@link #enterSlot(MainGraph.Slot, Runnable)} threw (null: nothing or not run); cleared */
    public Throwable takePendingError() {
        Throwable t = pendingError;
        pendingError = null;
        return t;
    }

    /** the work of a failed {@link #enterSlot(MainGraph.Slot, Runnable)} that never ran (null: it ran) */
    public Runnable takePending() {
        Runnable w = pending;
        pending = null;
        return w;
    }

    private void recordExtension(Object ctx) {
        Runnable w = pending;
        pending = null;
        if (w == null) return; // entered without work (enterSlot(Slot)): nothing to record
        try {
            w.run();
        } catch (Throwable t) {
            pendingError = t;
        }
        if (scopeBound != null && scopeBound.getAsBoolean()) { // review: barriers must not land inside that scope
            statExtScopeLeft++;
            throw new IllegalStateException("main frame: the work hosted by an ext@ pass left a rendering scope bound");
        }
        // the segment opens right after this pass and publishes the scene images as attachments: whatever the work left
        // them in goes back first (else the published state hides the work's layout from the foreign recorder's trackers;
        // mainFrameReplay "slots+ext" validation). Same barrier the segment's close would record, earlier.
        extFixup(((GraphExecutor.PassContext) ctx).cb);
    }

    private void extFixup(VkCommandBuffer cb) {
        // while the world is open on the graph, a world slot's segment publishes the WORLD images (render size class):
        // those are what the hosted work drew on and what must go back (the display images stay where blaze3d left them)
        boolean w = worldState == WORLD_IN;
        ImageState colorSt = w ? wCSt : this.colorSt, depthSt = w ? wDSt : this.depthSt;
        long colorImg = w ? wCImg : this.colorImg, depthImg = w ? wDImg : this.depthImg;
        boolean c = colorSt != null && colorSt.layout != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        boolean d = depthSt != null && depthSt.layout != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
        if (!c && !d) return;
        try (org.lwjgl.system.MemoryStack st = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkImageMemoryBarrier2.Buffer b = org.lwjgl.vulkan.VkImageMemoryBarrier2.calloc((c ? 1 : 0) + (d ? 1 : 0), st);
            int i = 0;
            if (c) fix(b.get(i++), colorSt, colorImg, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                    org.lwjgl.vulkan.VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT | org.lwjgl.vulkan.VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT);
            if (d) fix(b.get(i), depthSt, depthImg, depthAspect(df), VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT | org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                    org.lwjgl.vulkan.VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | org.lwjgl.vulkan.VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
            org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(cb, org.lwjgl.vulkan.VkDependencyInfo.calloc(st).sType$Default().pImageMemoryBarriers(b));
            statExtFixups += b.remaining();
        }
    }

    private static void fix(org.lwjgl.vulkan.VkImageMemoryBarrier2 b, ImageState s, long image, int aspect, int layout, long stages, long access) {
        b.sType$Default().srcStageMask(s.stages != 0 ? s.stages : org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT).srcAccessMask(s.access)
                .dstStageMask(stages).dstAccessMask(access).oldLayout(s.layout).newLayout(layout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(image);
        b.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
        s.set(layout, stages, access & ~(org.lwjgl.vulkan.VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | org.lwjgl.vulkan.VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT));
    }

    private static int depthAspect(int format) {
        return format == VK_FORMAT_D16_UNORM_S8_UINT || format == VK_FORMAT_D24_UNORM_S8_UINT || format == VK_FORMAT_D32_SFLOAT_S8_UINT
                ? VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
    }

    /** true when {@code s} is in this frame's plan and the frame already entered or passed it */
    public boolean slotPassed(MainGraph.Slot s) {
        return exec.immediateOpen() && segments[s.ordinal()] != null && s.ordinal() <= reached;
    }

    /**
     * sets (null: removes) the contributor of declared slot passes; takes effect at the next frame start
     * (its layout is part of the plan key). Render thread, between frames or inside one (the open frame keeps its plan).
     */
    public void contributor(Contributor c) {
        contributor = c;
    }

    public Contributor contributor() {
        return contributor;
    }

    /** the contributor layout the current plan was declared with (null: no slot passes) */
    public Object passLayout() {
        return passLayout;
    }

    /** this frame's scene colour image (the import bound at {@link #begin}) */
    public long colorImage() {
        return colorImg;
    }

    /** the slot mask of the current plan */
    public int slotMask() {
        return slots;
    }

    /** the frame being recorded is dropped (its command buffer was reset) */
    public void abandon() {
        uiState = UI_NONE;
        worldState = WORLD_NONE;
        exec.abandon();
    }

    /** true between {@link #begin} and {@link #end} */
    public boolean open() {
        return exec.immediateOpen();
    }

    private void select(MainGraph.Key key) {
        boolean changed = cache.select(key, k -> {
            CompiledGraph g = new MainGraph(k, presentBody, extBody, contributor, compositeBody, fgBody, fgPresentBody, upscaleBody, velocityBody, bicubicBody).compile(); // the cache holds the plan; declarations are not kept
            List<String> v = GraphVerifier.verify(g);
            statCompiles++;
            if (!v.isEmpty()) {
                statVerifierFindings += v.size();
                log.accept("main frame graph verifier: " + v);
            }
            log.accept("main frame graph " + k + ": " + g.describe().lines().findFirst().orElse(""));
            return g;
        });
        plan = cache.current();
        planCulls = key.culls();
        planHooks = key.hooked();
        color = plan.resources.get(MainGraph.SCENE_COLOR);
        depth = plan.resources.get(MainGraph.SCENE_DEPTH);
        swap = plan.resources.get(MainGraph.SWAPCHAIN);
        uiColor = uiDepth = null;
        uiPass = uiAfterPass = null;
        worldPass = worldAfterPass = null;
        wColor = key.scaled() ? named("world.color") : null; // render size class (ids after the fixed ones shift: by name)
        wDepth = key.scaled() ? named("world.depth") : null;
        tVel = key.temporal() ? named(MainGraph.T_VELOCITY) : null;
        tDep = key.temporal() ? named(MainGraph.T_DEPTH) : null;
        tRea = key.temporal() ? named(MainGraph.T_REACTIVE) : null;
        tTc = key.temporal() ? named(MainGraph.T_TC) : null;
        tBh = key.beforeHand() ? named(MainGraph.T_BEFORE_HAND) : null; // slice 5
        bicScratch = key.bicubic() ? named(MainGraph.BICUBIC_SCRATCH) : null;
        if (key.bicubic()) bicCopy.get(0).extent().set(key.sceneWidth(), key.sceneHeight(), 1);
        fgInterp = key.frameGen() ? named("fg.interp") : null;
        fgSwap = key.frameGen() ? named("swapchain.fg") : null;
        if (key.scaled()) {
            VkImageBlit b = upscaleRegion.get(0); // both GL row order: no flip
            b.srcOffsets(0).set(0, 0, 0);
            b.srcOffsets(1).set(key.renderWidth(), key.renderHeight(), 1);
            b.dstOffsets(0).set(0, 0, 0);
            b.dstOffsets(1).set(key.sceneWidth(), key.sceneHeight(), 1);
        }
        if (key.uiSplit()) {
            uiColor = named("ui.color");
            uiDepth = named("ui.depth");
            if (pipes == null) pipes = new NavPipelines(dev, exec.heap, pipelineCache);
            compositePipeline = pipes.fullscreenOver(UI_COMPOSITE_SHADER, NavPipelines.Spec.NONE, key.colorFormat()); // per key, not per frame
        }
        java.util.Arrays.fill(segments, null);
        java.util.Arrays.fill(hasExt, false);
        for (int i = 0; i < plan.steps.size(); i++) { // the plan's segments, by name (the cache keeps plans, not declarations)
            Pass p = plan.steps.get(i).pass;
            if (p.name.equals(MainGraph.UI)) uiPass = p;
            else if (p.name.equals(MainGraph.WORLD)) worldPass = p;
            else if (p.name.equals(MainGraph.WORLD_AFTER)) worldAfterPass = p;
            else if (p.name.equals(MainGraph.UI_AFTER)) uiAfterPass = p;
            else if (CompiledGraph.segment(plan.steps.get(i)) && p.name.startsWith("blaze3d@"))
                segments[MainGraph.Slot.valueOf(p.name.substring(8)).ordinal()] = p;
            else if (p.kind == Pass.Kind.EXTENSION && p.name.startsWith("ext@"))
                hasExt[MainGraph.Slot.valueOf(p.name.substring(4)).ordinal()] = true;
        }
        if (changed) exec.build(plan);
    }

    /** this plan's resource {@code name} (select time only: a loop over the plan's resources) */
    private Resource named(String name) {
        for (Resource r : plan.resources) if (r.name.equals(name)) return r;
        throw new IllegalStateException("main frame plan has no resource " + name);
    }

    // ---- the render-resolution world ----

    /**
     * this frame's world image set (render size class: SceneTarget's world colour + depth and their trackers),
     * set before {@link #begin}. A colour image of 0: no render-resolution world in the plan (the world draws on the display
     * images, or the legacy world phase swaps them in by itself). Allocation free; a change selects another cached plan.
     */
    public void worldTargets(long colorImage, long colorView, ImageState colorState, long depthImage, long depthView, ImageState depthState,
                             int renderW, int renderH) {
        wCImg = colorImage;
        wCView = colorView;
        wCSt = colorState;
        wDImg = depthImage;
        wDView = depthView;
        wDSt = depthState;
        reqRw = colorImage != 0 ? renderW : 0;
        reqRh = colorImage != 0 ? renderH : 0;
    }

    /** the world colour image the selected plan imports (0: unscaled plan): the caller checks it is the one it binds */
    public long worldImage() {
        return wColor != null ? wCImg : 0L;
    }

    /** WORLD_NONE, WORLD_IN or WORLD_UPSCALED */
    public int worldState() {
        return worldState;
    }

    /** the plan is scaled and this frame can still enter its world (nothing of the frame after blaze3d was reached) */
    public boolean worldAhead() {
        return worldPass != null && worldState == WORLD_NONE && reached < 0 && uiState == UI_NONE && exec.immediateOpen();
    }

    /**
     * renderLevel HEAD. The caller has SUSPENDED its scope (nothing open) and bound the world images as its main target.
     * The {@code world} scope opens (CLEAR world.color / world.depth at render size) and is handed to the foreign recorder.
     */
    public void enterWorld() {
        if (!worldAhead()) throw new IllegalStateException("main frame: no world ahead");
        Pass p = exec.advanceTo(worldPass);
        if (p != worldPass) throw new IllegalStateException("main frame: expected the world scope, got " + p);
        exec.handOffScope();
        worldState = WORLD_IN;
        statWorlds++;
    }

    /**
     * the world ends (the bindWrite before the GUI, or before the hand on a pack frame). The caller has SUSPENDED its
     * scope. World slots not reached are passed over, the {@code upscale} node records (world.color -> scene.color), and the
     * span {@code world.after} hands the display images back: the caller resumes its own scope on them (LOAD).
     */
    public void upscaleWorld() {
        if (worldState != WORLD_IN) throw new IllegalStateException("main frame: the world is not open");
        worldState = WORLD_UPSCALED; // set first: a failure must not run it twice (end)
        reached = Math.max(reached, MainGraph.Slot.BEFORE_HUD.ordinal() - 1);
        if (worldEnd != null) worldEnd.beforeUpscale(); // slice 3: whoever closes the world
        exec.advanceTo(worldAfterPass);
    }

    /**
     * this frame's world runs the LEGACY phase although the plan is scaled (the upscaler turned temporal after the plan was
     * chosen, a size change, an extraPhase). Called with nothing bound BEFORE the legacy phase touches the world images: the world
     * segments and the upscale are passed over now (barriers only, from the states the prologue established), so the world
     * images' trackers hold the plan's states when the legacy phase starts, and {@code world.after} is open on the display
     * images. World slots then run their legacy breaks; the fix-ups at world.after's close reconcile what the legacy phase left.
     */
    public void passWorld() {
        if (!worldAhead()) return;
        worldState = WORLD_PASSED;
        reached = Math.max(reached, MainGraph.Slot.BEFORE_HUD.ordinal() - 1);
        exec.advanceTo(worldAfterPass);
    }

    private void recordUpscale(Object o) {
        GraphExecutor.PassContext ctx = (GraphExecutor.PassContext) o;
        if (worldState != WORLD_UPSCALED) return; // not reached this frame: passed over (barriers only) - never runs, kept as a guard
        if (tVel != null) {
            recordTemporalUpscale(ctx);
            return;
        }
        if (bicScratch != null) { // slice 5: the bicubic node wrote the scratch
            vkCmdCopyImage(ctx.cb, ctx.image(bicScratch).image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, ctx.image(color).image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, bicCopy);
            statUpscales++;
            return;
        }
        vkCmdBlitImage(ctx.cb, ctx.image(wColor).image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, ctx.image(color).image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                upscaleRegion, keyRw == sw && keyRh == sh ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        statUpscales++;
    }

    // ---- the bicubic node ----

    /**
     * the GLSL-pack tier's upscaler (null: the bilinear blit node), set before {@link #begin} with
     * {@link #worldTargets}. Used only in a scaled, non-temporal plan whose render size differs from the display (at equal sizes
     * the node is the NEAREST blit, as PackBicubicAdapter falls back to). A change of on / off selects another cached plan.
     */
    public void bicubicTarget(BicubicUpscaler u) {
        bicubicU = u;
    }

    /** the selected plan's upscale is the bicubic node */
    public boolean bicubicPlanned() {
        return bicScratch != null;
    }

    private boolean bicubicWanted(int rw, int rh, int sceneW, int sceneH) {
        return bicubicU != null && rw != 0 && !temporalWanted() && (rw != sceneW || rh != sceneH);
    }

    private void recordBicubic(Object o) {
        GraphExecutor.PassContext ctx = (GraphExecutor.PassContext) o;
        if (worldState != WORLD_UPSCALED) return; // guard, as recordUpscale
        bicubicU.record(ctx.cb, ctx.image(wColor).view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, ctx.image(bicScratch).view, keyRw, keyRh, sw, sh);
        statBicubic++;
    }

    // ---- render-scale world, part 2 ----

    /**
     * this frame's temporal upscaler and its four render-size inputs (owned by the caller; their trackers are the
     * ImageStates), set before {@link #begin} with {@link #worldTargets}. {@code u == null} or a 0 image: no temporal plan (the
     * bilinear upscale node). Allocation free; a change of the on / off state selects another cached plan.
     */
    public void temporalTargets(TemporalUpscaler u, long velImg, long velView, ImageState velSt, long depImg, long depView, ImageState depSt,
                                long reaImg, long reaView, ImageState reaSt, long tcImg, long tcView, ImageState tcSt) {
        temporal = u;
        tVImg = u == null ? 0 : velImg;
        tVView = velView;
        tVSt = velSt;
        tDImg = depImg;
        tDView = depView;
        tDSt = depSt;
        tRImg = reaImg;
        tRView = reaView;
        tRSt = reaSt;
        tTImg = tcImg;
        tTView = tcView;
        tTSt = tcSt;
    }

    private boolean temporalWanted() {
        return temporal != null && tVImg != 0 && tDImg != 0 && tRImg != 0 && tTImg != 0;
    }

    /**
     * this frame's before-hand depth snapshot (render size, D32F, its
     * tracker), set before {@link #begin} next to {@link #temporalTargets}. The image is written later in the frame OUTSIDE the
     * graph (the copy at vanilla's pre-hand clear, inside the world span): its tracker must record that write (layout GENERAL,
     * a transfer write) or the layout the writer left; the span's close fixes it up, {@code velocity} reads it SAMPLED in GENERAL.
     * An image of 0: no declared read (the velocity body reads its snapshot as an external image, slice 2). Only in a temporal
     * plan. Allocation free; on / off selects another cached plan, a new image of the same size only rebinds.
     */
    public void beforeHandTarget(long image, long view, ImageState state) {
        bhImg = state == null ? 0 : image;
        bhView = view;
        bhSt = state;
    }

    /** the selected plan declares the before-hand snapshot read; the image it binds (0: none) */
    public long beforeHandImage() {
        return tBh != null ? bhImg : 0L;
    }

    /** the selected plan has the velocity pass and the temporal upscale node */
    public boolean temporalPlanned() {
        return tVel != null;
    }

    private void recordVelocity(Object o) {
        GraphExecutor.PassContext ctx = (GraphExecutor.PassContext) o;
        if (worldState != WORLD_UPSCALED) return; // guard, as recordUpscale
        velocityRan = temporal.velocity(ctx.cb);
        statVelocity++;
    }

    private void recordTemporalUpscale(GraphExecutor.PassContext ctx) {
        long wc = ctx.image(wColor).image, sc = ctx.image(color).image;
        if (temporal.upscale(ctx.cb, velocityRan)) {
            statTemporal++;
            return;
        }
        // no upscaler context this frame (its create failed): the bilinear blit, inside the node, from and back to the declared
        // states (world.color SHADER_READ_ONLY, read by compute; scene.color GENERAL, written by compute)
        try (org.lwjgl.system.MemoryStack st = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.vulkan.VkImageMemoryBarrier2.Buffer b = org.lwjgl.vulkan.VkImageMemoryBarrier2.calloc(2, st);
            long cs = org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, bl = org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_BLIT_BIT;
            long tr = org.lwjgl.vulkan.VK13.VK_ACCESS_2_TRANSFER_READ_BIT, tw = org.lwjgl.vulkan.VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT;
            long sr = org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, sw2 = org.lwjgl.vulkan.VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT;
            img2(b.get(0), wc, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, cs, 0, bl, tr);
            img2(b.get(1), sc, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, cs, 0, bl, tw);
            org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(ctx.cb, org.lwjgl.vulkan.VkDependencyInfo.calloc(st).sType$Default().pImageMemoryBarriers(b));
            vkCmdBlitImage(ctx.cb, wc, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, sc, VK_IMAGE_LAYOUT_GENERAL, upscaleRegion,
                    keyRw == sw && keyRh == sh ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
            img2(b.get(0), wc, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, bl, 0, cs, sr);
            img2(b.get(1), sc, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, bl, tw, cs, sw2);
            org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(ctx.cb, org.lwjgl.vulkan.VkDependencyInfo.calloc(st).sType$Default().pImageMemoryBarriers(b));
        }
        statTemporalFallbacks++;
    }

    private static void img2(org.lwjgl.vulkan.VkImageMemoryBarrier2 b, long image, int from, int to, long srcStage, long srcAccess, long dstStage, long dstAccess) {
        b.sType$Default().srcStageMask(srcStage).srcAccessMask(srcAccess).dstStageMask(dstStage).dstAccessMask(dstAccess).oldLayout(from).newLayout(to)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(image);
        b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    }

    private void preparePresent() {
        VkImageBlit b = blitRegion.get(0);
        // GL row order (row 0 = bottom) to the top-down swapchain: destination rows swapped
        b.srcOffsets(0).set(0, 0, 0);
        b.srcOffsets(1).set(sw, sh, 1);
        b.dstOffsets(0).set(0, wh, 0);
        b.dstOffsets(1).set(ww, 0, 1);
        VkImageCopy c = copyRegion.get(0);
        c.extent().set(Math.min(sw, ww), Math.min(sh, wh), 1);
    }

    private void recordPresent(Object o) {
        GraphExecutor.PassContext ctx = (GraphExecutor.PassContext) o;
        long src = ctx.image(color).image, dst = ctx.image(swap).image;
        if (blit)
            vkCmdBlitImage(ctx.cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blitRegion,
                    sw == ww && sh == wh ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        else
            vkCmdCopyImage(ctx.cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion);
    }

    /**
     * this frame's UI image set (SceneTarget's ui images and their trackers), set before {@link #begin}. A colour
     * image of 0 is the DIRECT path (no split in the plan). Allocation free; a change selects another cached plan.
     */
    public void uiTargets(long colorImage, long colorView, ImageState colorState, long depthImage, long depthView, ImageState depthState) {
        uiCImg = colorImage;
        uiCView = colorView;
        uiCSt = colorState;
        uiDImg = depthImage;
        uiDView = depthView;
        uiDSt = depthState;
    }

    /** UI_NONE, UI_SPLIT or UI_COMPOSITED (what a consumer of world.color / ui.color may assume this frame) */
    public int uiState() {
        return uiState;
    }

    /** true when the plan has the split and this frame has not split yet (the GUI may switch to ui.color) */
    public boolean uiAhead() {
        return uiPass != null && uiState == UI_NONE && exec.immediateOpen();
    }

    /**
     * the split point. The caller has SUSPENDED its scope (nothing open) and flushed pending GUI geometry. Every
     * slot not reached yet is passed over, the {@code ui} scope opens (CLEAR ui.color to transparent black, ui.depth to 1)
     * and is handed to the foreign recorder, which records the rest of the GUI into it. No slot can be entered afterwards.
     */
    public void enterUi() {
        if (!uiAhead()) throw new IllegalStateException("main frame: no UI split ahead");
        reached = MainGraph.Slot.VALUES.length;
        Pass p = exec.advanceTo(uiPass);
        if (p != uiPass) throw new IllegalStateException("main frame: expected the ui scope, got " + p);
        exec.handOffScope();
        uiState = UI_SPLIT;
        statUiSplits++;
    }

    /**
     * composite now (a reader of the whole picture mid-GUI: the menu blur). The caller has suspended the ui
     * scope. {@code ui.composite} records, then the span segment {@code ui.after} hands the scene images back: the caller
     * resumes its own scope on scene.color (the direct path from here). No-op unless the frame is split.
     * @return true when it composited
     */
    public boolean collapseUi() {
        if (uiState != UI_SPLIT) return false;
        exec.advanceTo(uiAfterPass);
        fgValid = false; // the GUI from here on draws on scene.color, not into ui.color: the generated picture would miss it
        uiState = UI_COMPOSITED;
        statUiCollapses++;
        return true;
    }

    private void recordComposite(Object o) {
        GraphExecutor.PassContext c = (GraphExecutor.PassContext) o;
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_GRAPHICS, compositePipeline);
        ResourceHeap.Img img = compositeImgs[0];
        if (img == null || img.view() != uiCView) // per image set, not per frame (c.use allocates)
            compositeImgs[0] = c.use(uiColor);
        c.bind(VK_PIPELINE_BIND_POINT_GRAPHICS, compositeImgs, null);
        c.pushConstants(16);
        vkCmdDraw(c.cb, 3, 1, 0, 0);
    }

    public static final String UI_COMPOSITE_SHADER = "ui_composite.frag";

    /**
     * this frame's frame generation targets, set before {@link #begin} (allocation free). {@code fi == null} or a 0 image:
     * no frame generation in the plan. Needs the UI split ({@link #uiTargets} with a colour image), else the plan has none.
     * {@code interpImage}: display-size image of the scene colour format (STORAGE | COLOR_ATTACHMENT | TRANSFER_SRC | SAMPLED);
     * {@code swapImage}: the second swapchain image acquired for this frame (presented before the real one).
     */
    public void frameGen(FrameInterpolator fi, long interpImage, long interpView, long swapImage, long swapView) {
        interpolator = fi;
        fgImg = fi == null ? 0 : interpImage;
        fgView = interpView;
        fgSwapImg = swapImage;
        fgSwapView = swapView;
    }

    private boolean fgWanted() {
        return fgImg != 0 && fgSwapImg != 0 && uiCImg != 0;
    }

    /** the world depth convention of the selected plan (MainGraph.worldDepthConvention of its key) */
    public DepthConvention worldDepth() {
        return worldDepth;
    }

    /** true when the selected plan writes swapchain.fg (the caller must present that image, before the real one) */
    public boolean fgPlanned() {
        return fgInterp != null;
    }

    /** after {@link #end}: true when swapchain.fg got a generated picture this frame, false when a duplicate */
    public boolean fgGenerated() {
        return fgGenerated;
    }

    private void recordInterpolate(Object o) {
        GraphExecutor.PassContext c = (GraphExecutor.PassContext) o;
        FrameInterpolator fi = interpolator;
        fgValid = fi != null && uiState == UI_SPLIT && fi.record(c.cb, colorImg, cf, sw, sh, c.image(fgInterp).image);
    }

    private void recordFgPresent(Object o) {
        GraphExecutor.PassContext ctx = (GraphExecutor.PassContext) o;
        fgGenerated = fgValid;
        fgValid = false;
        if (fgGenerated) statFgGenerated++;
        else statFgDuplicates++;
        long src = ctx.image(fgGenerated ? fgInterp : color).image, dst = ctx.image(fgSwap).image;
        if (blit)
            vkCmdBlitImage(ctx.cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blitRegion,
                    sw == ww && sh == wh ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        else
            vkCmdCopyImage(ctx.cb, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion);
    }

    @Override
    public void close() {
        if (pipes != null) pipes.close();
        exec.close();
        blitRegion.free();
        copyRegion.free();
        upscaleRegion.free();
        bicCopy.free();
    }
}
