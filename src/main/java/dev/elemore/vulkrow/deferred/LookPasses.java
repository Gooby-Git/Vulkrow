package dev.elemore.vulkrow.deferred;

import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.GpuBuffer;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.IndirectPipelineHandle;
import dev.elemore.vulkrow.api.VulkrowCompute;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.rt.RtFrameData;
import dev.elemore.vulkrow.rt.RtLookModel;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * the No-RT look passes on Vulkrow's api 4 layer (owner {@link #OWNER}; GPU time per pass in the api profiler
 * "vulkrow-deferred sky / mist / grade / view"). Everything is made on first use and reused: per frame one 656-byte look
 * upload into the frame slot's buffer (from a reused direct buffer) and the 128-byte push block (reused); the look block
 * itself ({@link RtLookModel#apply}, which allocates) is recomputed at most every {@link #LOOK_PERIOD_NS} (time of day and
 * weather move slowly). A failure turns the passes off for the session with one log line; the forward picture stays.
 */
final class LookPasses implements AutoCloseable {
    static final String OWNER = "vulkrow-deferred";
    static final long LOOK_PERIOD_NS = 250_000_000L;
    static final int LOOK_BYTES = RtFrameData.BYTES + 48, PUSH_BYTES = 128;

    private GpuCore core;
    private IndirectPipelineHandle sky, mist, grade, view;
    private GpuBuffer[] lookBufs;
    private RenderTargetHandle depthCopy, colourCopy;
    private final RtFrameData fd = new RtFrameData();
    private final RtLookModel.Inputs in = new RtLookModel.Inputs();
    private float[] post = {0, 0, 0, 0, 1, 1, 0, 0, 1.15f, 0.97f, 16f, 0.20f};
    private final ByteBuffer lookData = MemoryUtil.memAlloc(LOOK_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memAlloc(PUSH_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private long lastLook;
    private long convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch(); // converge refreshes the look inputs now
    private boolean dead, skyWorld, closed;
    private int slotWritten = -1;
    private final float[] fogRgb = new float[4];
    /** reused per-frame arguments (no allocation in the frame) */
    private VulkrowCompute.Binding[][] lookBind;
    private GpuTexture[] noTex, depthTex, colourTex, viewTex;
    /** the frame of the mist's depth snapshot ({@link #copyDepth}) */
    private long snapFrame;
    private boolean snapshotRef;
    private final Runnable copyDepth = () -> {
        if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.take(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.WORLD_END, snapFrame); // shared snapshot
        else core.mainDepthCopy(depthCopy);
    }, copyColour = () -> core.mainColorCopy(colourCopy);

    private boolean ready() {
        if (dead || closed) return false;
        if (core != null) return true;
        try {
            core = GpuCore.get();
            VulkrowTargets.Format c = core.mainColor().format(), d = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert");
            sky = core.indirectPipeline(OWNER, "sky", vs, DeferredShaders.source("sky.frag"), 1, 0, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
            mist = core.indirectPipeline(OWNER, "mist", vs, DeferredShaders.source("mist.frag"), 1, 1, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.ALPHA);
            grade = core.indirectPipeline(OWNER, "grade", vs, DeferredShaders.source("grade.frag"), 1, 1, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
            if (DeferredRuntime.VIEW != 0 && DeferredRuntime.VIEW < DeferredRuntime.VIEW_SHADOW)
                view = DeferredRuntime.COMPACT // + compact words w1, w2 at bindings 4, 5
                        ? core.indirectPipeline(OWNER, "view", vs, DeferredShaders.source("gbview.frag", dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.DEFINE), 1, 5, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE)
                        : core.indirectPipeline(OWNER, "view", vs, DeferredShaders.source("gbview.frag"), 1, 3, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
            int frames = Math.max(1, core.framesInFlight());
            lookBufs = new GpuBuffer[frames];
            for (int i = 0; i < frames; i++) {
                lookBufs[i] = core.createBuffer(OWNER, "look " + i, LOOK_BYTES, GpuCore.STORAGE);
                if (lookBufs[i] == null) throw new IllegalStateException("look buffer refused: " + core.lastRefusal());
            }
            if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) { // the shared world depth snapshot replaces the private copy
                dev.elemore.vulkrow.gpu.depth.DepthSnapshots.acquire();
                snapshotRef = true;
                depthCopy = dev.elemore.vulkrow.gpu.depth.DepthSnapshots.handle(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.WORLD_END);
            } else depthCopy = core.createTarget(OWNER, "No-RT depth copy", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
            colourCopy = core.createTarget(OWNER, "No-RT colour copy", c, 0, 0, 1);
            if (depthCopy == null || colourCopy == null) throw new IllegalStateException("targets refused: " + core.lastRefusal());
            lookBind = new VulkrowCompute.Binding[frames][];
            for (int i = 0; i < frames; i++) lookBind[i] = new VulkrowCompute.Binding[]{VulkrowCompute.Binding.read(lookBufs[i])};
            noTex = new GpuTexture[0];
            depthTex = new GpuTexture[]{depthCopy};
            colourTex = new GpuTexture[]{colourCopy};
            if (view != null)
                viewTex = DeferredRuntime.COMPACT
                        ? new GpuTexture[]{core.externalTexture(DeferredRuntime.KEY_OPAQUE), core.externalTexture(DeferredRuntime.KEY_TRANSLUCENT), core.externalTexture("vulkrow:lightmap"),
                                core.externalTexture(DeferredRuntime.KEY_W1), core.externalTexture(DeferredRuntime.KEY_W2)}
                        : new GpuTexture[]{core.externalTexture(DeferredRuntime.KEY_OPAQUE), core.externalTexture(DeferredRuntime.KEY_TRANSLUCENT), core.externalTexture("vulkrow:lightmap")};
            DeferredRuntime.LOG.info("Vulkrow: No-RT look passes ready (sky, mist, grade{}; main {} / {})", view != null ? ", view" : "", c, d);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Vulkrow: No-RT look passes off for this session ({})", e.toString());
        freeAll();
        return false;
    }

    /** BEFORE_MAIN_PASS: the look block into this frame slot's buffer (no pass is bound). */
    void beforeMainPass(FrameContext c) {
        if (DeferredRuntime.effects() == 0 && (DeferredRuntime.VIEW == 0 || DeferredRuntime.VIEW >= DeferredRuntime.VIEW_SHADOW)) return;
        if (!ready()) return;
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (level == null) return;
            long now = System.nanoTime();
            if (now - lastLook >= LOOK_PERIOD_NS || lastLook == 0L || convergeSeen != dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch()) {
                convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();
                lastLook = now;
                LookInputs.fill(in, level, mc.gameRenderer.getMainCamera(), c.partialTick());
                skyWorld = LookInputs.lookSkyDimension(level);
                post = RtLookModel.apply(fd, in);
                writeLook(lookData, fd, post);
            }
            int slot = core.frameSlot() % lookBufs.length;
            lookData.position(0).limit(LOOK_BYTES);
            core.upload(lookBufs[slot], 0, lookData);
            slotWritten = slot;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private boolean frameReady() {
        return core != null && !dead && !closed && slotWritten == core.frameSlot() % lookBufs.length;
    }

    private VulkrowCompute.Binding[] look() {
        return lookBind[slotWritten];
    }

    /** the 128-byte push block (common.glsl P) */
    private ByteBuffer push(FrameContext c, float strength, float fogA, float mode) {
        // the projection the main pass draws with (FSR jitter included when it is on), so the look sky and the mist
        // reconstruction sit on the same sub-pixel grid as vanilla's jittered sky and terrain
        return writePush(push, m, dev.elemore.vulkrow.temporal.TemporalFrame.gpuProjection(c.projectionMatrix()), c.viewMatrix(), c.cameraPos(), strength, fogRgb, fogA,
                core.mainColor().width(), core.mainColor().height(), mode, skyWorld);
    }

    /** the look block (common.glsl Look: RtFrameData + post.comp's three grade vectors) */
    static void writeLook(ByteBuffer lookData, RtFrameData fd, float[] post) {
        lookData.clear();
        fd.write(lookData);
        for (int i = 0; i < 12; i++) lookData.putFloat(RtFrameData.BYTES + i * 4, post[i]);
        lookData.limit(LOOK_BYTES).position(0);
    }

    /** common.glsl P from the frame's projection and rotation-only view (static: the lavapipe sky test writes it too) */
    static ByteBuffer writePush(ByteBuffer push, Matrix4f m, org.joml.Matrix4fc projection, org.joml.Matrix4fc view, org.joml.Vector3dc cam,
                                float strength, float[] fogRgb, float fogA, int w, int h, float mode, boolean skyWorld) {
        m.set(projection).mul(view).invert();
        push.clear();
        m.get(0, push);
        push.putFloat(64, (float) cam.x()).putFloat(68, (float) cam.y()).putFloat(72, (float) cam.z()).putFloat(76, strength);
        push.putFloat(80, fogRgb[0]).putFloat(84, fogRgb[1]).putFloat(88, fogRgb[2]).putFloat(92, fogA);
        push.putFloat(96, w).putFloat(100, h).putFloat(104, 1f / Math.max(1, w)).putFloat(108, 1f / Math.max(1, h));
        push.putFloat(112, mode).putFloat(116, skyWorld ? 1 : 0).putFloat(120, 0).putFloat(124, 0);
        push.position(0).limit(push.capacity());
        return push;
    }

    /** AFTER_SKY: the look sky over vanilla's (overworld-like dimensions only). */
    void sky(FrameContext c) {
        if (!frameReady()) return;
        LookInputs.vanillaFog(fogRgb); // this frame's fog colour (FogRenderer.setupColor ran before the sky)
        if ((DeferredRuntime.effects() & DeferredRuntime.E_SKY) == 0 || !skyWorld) return;
        if (dev.elemore.vulkrow.nav.NavRuntime.skyDrawn(c.frameIndex())) return; // the render graph's sky drew it
        try {
            core.profileBegin(OWNER, "sky");
            core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
            core.draw(sky, look(), noTex, push(c, 1f, 0.22f, 0), 3, 1);
            core.endRendering();
            core.profileEnd(OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** Navidson's luminance-preserving element tint at world (x, z) and {@code amount} (via the pinned RT look model seam) */
    static float[] elementTint(double x, double z, float amount) {
        return RtLookModel.tint(RtLookModel.elementWeights(x, z), amount);
    }

    /** {@link #elementTint(double, double, float)} into {@code out} (3 floats), {@code w} 4 floats of scratch, no allocation */
    static float[] elementTint(double x, double z, float amount, float[] w, float[] out) {
        return RtLookModel.elementTint(x, z, amount, w, out);
    }

    /** the elemental grade vector (post.comp g[0], g[1]: weights; exposure, saturation, amount, strength), or null before the first look */
    float[] gradeVector() {
        return core == null || dead || closed || lastLook == 0L ? null : post;
    }

    /** the atmosphere pass drew the height fog this frame (its own draw at WORLD_END 880): the mist steps aside */
    long atmosMistFrame = -1;

    /** the height fog the mist would draw now (gate, parameters, time) into the atmosphere's frame; false = none */
    boolean mist(dev.elemore.vulkrow.nav.atmos.AtmosModel.Frame f) {
        if (!frameReady() || (DeferredRuntime.effects() & DeferredRuntime.E_FOG) == 0 || !skyWorld || !LookInputs.heightFogWanted()) return false;
        f.fogBase = fd.hfog0[0];
        f.fogThickness = fd.hfog0[1];
        f.fogDensity = fd.hfog0[2];
        f.fogOpacity = fd.hfog0[3];
        f.fogPatchiness = fd.hfog1[0];
        f.fogHazeAmount = fd.hfog1[1];
        f.fogHazeDist = fd.hfog1[2];
        f.fogStart = fd.hfog1[3];
        f.fogWeather = fd.wet[0];
        f.time = fd.skyDown[3];
        return true;
    }

    /**
     * The stand-alone mist draws only when the fog effect is on in a sky world with far terrain, the atmosphere pass has not already
     * drawn the fog this frame, and the camera is not inside a fluid (the atmosphere pass skips that view, and a fog layer over the
     * underwater picture would be wrong).
     */
    static boolean standaloneMistWanted(boolean fogEffect, boolean skyWorld, boolean heightFogWanted, boolean atmosDrew, boolean cameraInFluid) {
        return fogEffect && skyWorld && heightFogWanted && !atmosDrew && !cameraInFluid;
    }

    /** WORLD_END: the height-fog mist over the scene (needs the depth copy), then the debug view if asked. */
    void worldEnd(FrameContext c, boolean gbufferFrame) {
        boolean wantMist = standaloneMistWanted((DeferredRuntime.effects() & DeferredRuntime.E_FOG) != 0, skyWorld, LookInputs.heightFogWanted(),
                atmosMistFrame == c.frameIndex(), LookInputs.cameraInFluid());
        boolean wantView = DeferredRuntime.VIEW != 0 && DeferredRuntime.VIEW < DeferredRuntime.VIEW_SHADOW && gbufferFrame && view != null;
        if ((!wantMist && !wantView) || !frameReady()) return;
        try {
            if (wantMist) {
                core.profileBegin(OWNER, "mist");
                snapFrame = c.frameIndex();
                core.runOutsideMainPass(copyDepth);
                core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
                core.draw(mist, look(), depthTex, push(c, 1f, 1f, 0), 3, 1);
                core.endRendering();
                core.profileEnd(OWNER);
            }
            if (wantView) {
                core.profileBegin(OWNER, "view");
                core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
                core.draw(view, look(), viewTex, push(c, 1f, 0f, DeferredRuntime.VIEW), 3, 1);
                core.endRendering();
                core.profileEnd(OWNER);
            }
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** BEFORE_HUD: the elemental grade on the display picture (identity outside the elemental regions: skipped there). */
    void grade(FrameContext c) {
        if ((DeferredRuntime.effects() & DeferredRuntime.E_GRADE) == 0 || !frameReady()) return;
        if (dev.elemore.vulkrow.nav.NavRuntime.gradesInPost()) return; // the render graph's post.toneGrade grades (no copy, no draw)
        if (post[0] + post[1] + post[2] + post[3] < 0.002f) return; // grade() is the identity there: no copy, no draw
        try {
            core.profileBegin(OWNER, "grade");
            core.runOutsideMainPass(copyColour);
            core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
            core.draw(grade, look(), colourTex, push(c, 1f, 0f, 0), 3, 1);
            core.endRendering();
            core.profileEnd(OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private void freeAll() {
        if (core != null) core.freeOwner(OWNER);
        sky = mist = grade = view = null;
        lookBufs = null;
        depthCopy = colourCopy = null;
        if (snapshotRef) {
            snapshotRef = false;
            dev.elemore.vulkrow.gpu.depth.DepthSnapshots.release();
        }
        core = null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        freeAll();
        MemoryUtil.memFree(lookData);
        MemoryUtil.memFree(push);
    }
}
