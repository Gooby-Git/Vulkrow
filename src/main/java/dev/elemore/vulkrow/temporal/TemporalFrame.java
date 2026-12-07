package dev.elemore.vulkrow.temporal;

import dev.elemore.vulkrow.debug.DebugSwitches;
import dev.elemore.vulkrow.frame.CameraCut;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Per-frame state of the temporal-upscaler inputs. Pure: no game, no Vulkan, render thread only.
 * With {@code vulkrow.upscale.mode} off every flag stays false and every query below is the identity (UpscaleDefaultOffTest).
 * <p>Frame protocol (driven by TemporalRuntime from the GameRenderer hooks):
 * {@link #beginFrame} at GameRenderer.render HEAD -> world phase (renderLevel HEAD .. just before the GUI) during which
 * {@link #IN_WORLD} is true and perspective projections are jittered -> {@link #onWorldCamera} at the world start
 * (Fabric WorldRenderEvents.START: camera position, rotation-only model-view, UNJITTERED projection) ->
 * {@link #endWorld} builds the reprojection matrix for the velocity pass and rolls the camera history.
 */
public final class TemporalFrame {
    private TemporalFrame() {}

    /** a non-off mode is in effect this frame */
    public static boolean ACTIVE;
    /** the world phase is open: the main target is the render-size world image set */
    public static boolean IN_WORLD;
    /** perspective projections uploaded to the GPU get the jitter (world phase only) */
    public static boolean JITTER_ON;
    /** world-phase texture LOD bias in effect */
    public static boolean MIP_ON;
    /**
     * a shader pack is on this frame. Then never jitter, no velocity pass, no debug view, no
     * mip bias (nothing accumulates over frames), and a render size equal to the display size is OFF (no world phase).
     */
    public static boolean PACK;

    public static ScaleMode mode = ScaleMode.OFF;
    public static int displayW, displayH, renderW, renderH;
    public static long frameIndex;
    public static int phaseCount = 1;
    public static float jitterPxX, jitterPxY, jitterNdcX, jitterNdcY;
    public static float mipBias;
    /** the bias of alpha-tested (cutout) pipelines: clamped toward 0 so foliage and fences keep their edges */
    public static float cutoutBias;
    public static boolean velocityOn;
    /** where the reactive mask comes from this frame */
    public static dev.elemore.vulkrow.upscale.ReactiveMode reactiveMode = dev.elemore.vulkrow.upscale.ReactiveMode.DEFAULT;
    public static boolean viewportFix;
    /** 0 none, 1 velocity, 2 reactive, 3 depth, 4 jitter (velocity.comp modes) */
    public static int debugMode;
    /** the upscaler must drop its history this frame (first frame, mode/size change, teleport, dimension change) */
    public static boolean reset = true;

    // camera history (doubles: world coordinates are large)
    private static final Matrix4d curPR = new Matrix4d(), prevPR = new Matrix4d();
    private static double curX, curY, curZ, prevX, prevY, prevZ;
    private static boolean haveCur, havePrev;
    public static float cameraNear = 0.05f, fovY;
    /** reprojection matrix for this frame's velocity pass (identity when there is no history) */
    public static final Matrix4d reproject = new Matrix4d();
    /** inverse of this frame's PR (camera-relative unprojection for object boxes) */
    public static final Matrix4d invCurPR = new Matrix4d();
    /** moving objects; fed by TemporalRuntime, packed into {@link #params} at world end */
    public static final ObjectMotion objects = new ObjectMotion();
    /** velocity pass parameters of this frame (objects, hand) */
    public static final VelocityPass.Frame params = new VelocityPass.Frame();
    // hand: P_hand * W (view bob / hurt bob) of this and the previous frame
    private static final Matrix4d handCur = new Matrix4d(), handPrev = new Matrix4d(), HAND_SCRATCH = new Matrix4d();
    private static boolean haveHandCur, haveHandPrev;
    /** hand reprojection of this frame, valid when {@link #handValid} */
    public static final Matrix4d handReproject = new Matrix4d();
    public static boolean handValid;

    /** teleport threshold (blocks per frame) beyond which history is dropped: the shared camera-cut rule's (was 64) */
    public static final double TELEPORT = dev.elemore.vulkrow.frame.CameraCut.MAX_SHIFT;
    /** the one camera-cut signal (also read by the Hi-Z cull); {@link #reset} follows it */
    private static final CameraCut.Reason CUT_SWITCH = CameraCut.Reason.SWITCH;

    private static final float[] JIT = new float[2];
    private static final Matrix4f SCRATCH = new Matrix4f();
    private static int lastRenderW, lastRenderH;
    private static ScaleMode lastMode = ScaleMode.OFF;

    /**
     * Reads the switches and sets this frame's sizes, jitter, bias. {@code temporalUpscaler} / {@code upscalerWantsVelocity}
     * come from the attached upscaler (bilinear: false / false).
     * @return true when the render size or on/off state changed (world post chains must be resized)
     */
    public static boolean beginFrame(int dispW, int dispH, boolean temporalUpscaler, boolean upscalerWantsVelocity) {
        CameraCut.beginFrame(); // the shared camera cut's frame (TemporalRuntime.onRenderHead advances it when off)
        ScaleMode m = UpscaleSwitches.mode();
        boolean on = m.on() && dispW > 0 && dispH > 0;
        mode = on ? m : ScaleMode.OFF;
        if (!on) {
            boolean changed = ACTIVE;
            if (changed) CameraCut.note(CUT_SWITCH);
            ACTIVE = IN_WORLD = JITTER_ON = MIP_ON = false;
            velocityOn = false;
            debugMode = 0;
            haveCur = havePrev = false;
            reset = true;
            lastMode = ScaleMode.OFF;
            return changed;
        }
        float custom;
        try {
            custom = Float.parseFloat(DebugSwitches.getOr(UpscaleSwitches.SCALE, "1.5"));
        } catch (NumberFormatException e) {
            custom = 1.5f;
        }
        float ratio = m.ratio(custom);
        int rw = TemporalMath.renderSize(dispW, ratio), rh = TemporalMath.renderSize(dispH, ratio);
        if (PACK && rw == dispW && rh == dispH) { // render scale 1.0 under a shader pack: nothing to upscale
            boolean changed = ACTIVE;
            if (changed) CameraCut.note(CUT_SWITCH);
            ACTIVE = IN_WORLD = JITTER_ON = MIP_ON = false;
            velocityOn = false;
            debugMode = 0;
            haveCur = havePrev = false;
            reset = true;
            lastMode = ScaleMode.OFF;
            return changed;
        }
        displayW = dispW;
        displayH = dispH;
        renderW = rw;
        renderH = rh;
        boolean changed = !ACTIVE || renderW != lastRenderW || renderH != lastRenderH;
        if (changed || m != lastMode) {
            reset = true;
            havePrev = false;
            CameraCut.note(changed ? CameraCut.Reason.RESIZE : CUT_SWITCH);
        }
        lastRenderW = renderW;
        lastRenderH = renderH;
        lastMode = m;
        ACTIVE = true;
        frameIndex++;
        objects.beginFrame(frameIndex);

        String j = DebugSwitches.getOr(UpscaleSwitches.JITTER, "auto");
        boolean jitter = !PACK && (j.equals("on") || (j.equals("auto") && temporalUpscaler)); // never under a pack
        phaseCount = TemporalMath.jitterPhaseCount(renderW, displayW);
        if (jitter) {
            // under the oracle time hold (Rw.HOLD) the jitter phase stands still, so a frozen pose converges to one image
            TemporalMath.jitterOffset(dev.elemore.vulkrow.frame.Rw.HOLD ? 0 : (int) (frameIndex % Integer.MAX_VALUE), phaseCount, JIT);
            jitterPxX = JIT[0];
            jitterPxY = JIT[1];
        } else {
            jitterPxX = jitterPxY = 0f;
        }
        jitterNdcX = TemporalMath.jitterNdcX(jitterPxX, renderW);
        jitterNdcY = TemporalMath.jitterNdcY(jitterPxY, renderH);
        JITTER_ON = jitter;

        // the bias follows the CURRENT render size every frame (mode switch, render scale, later dynamic resolution),
        // quantized so a sliding size creates a bounded set of samplers; cutout pipelines clamp it (samplerBias).
        String mb = DebugSwitches.getOr(UpscaleSwitches.MIP_BIAS, "auto");
        if (mb.equals("off")) {
            mipBias = 0f;
        } else if (mb.equals("auto")) {
            mipBias = jitter ? dev.elemore.vulkrow.upscale.MipBias.resolve(
                    dev.elemore.vulkrow.upscale.MipBias.Mode.parse(DebugSwitches.getOr(UpscaleSwitches.MIP_MODE, "pixelart")), renderW, displayW) : 0f;
        } else {
            try {
                mipBias = dev.elemore.vulkrow.upscale.MipBias.quantize(Float.parseFloat(mb));
            } catch (NumberFormatException e) {
                mipBias = 0f;
            }
        }
        if (PACK)
            mipBias = 0f; // no temporal accumulation under a pack: a negative bias would only alias
        cutoutBias = dev.elemore.vulkrow.upscale.MipBias.cutout(mipBias);
        MIP_ON = mipBias != 0f;

        debugMode = switch (DebugSwitches.getOr(UpscaleSwitches.DEBUG_VIEW, "off")) {
            case "velocity" -> 1;
            case "reactive" -> 2;
            case "depth" -> 3;
            case "jitter" -> 4;
            default -> 0;
        };
        reactiveMode = dev.elemore.vulkrow.upscale.ReactiveMode.parse(DebugSwitches.getOr(UpscaleSwitches.REACTIVE_MODE, dev.elemore.vulkrow.upscale.ReactiveMode.DEFAULT.key));
        String v = DebugSwitches.getOr(UpscaleSwitches.VELOCITY, "auto");
        if (PACK)
            debugMode = 0;
        velocityOn = !PACK && (v.equals("on") || (v.equals("auto") && (upscalerWantsVelocity || debugMode != 0)));
        String vf = DebugSwitches.getOr(UpscaleSwitches.VIEWPORT_FIX, "on");
        viewportFix = vf.equals("on") || vf.equals("true") || vf.equals("1");
        return changed;
    }

    /**
     * The projection the GPU gets: jittered when the world phase is open and the matrix is a perspective one (world,
     * hand, sky); otherwise the argument itself. Mods reading RenderSystem.getProjectionMatrix and the matrices Fabric
     * events hand out are never touched (they keep the unjittered matrix). Returns a scratch matrix: use it at once.
     */
    public static Matrix4fc gpuProjection(Matrix4fc m) {
        if (!JITTER_ON || !IN_WORLD || !TemporalMath.isPerspective(m))
            return m;
        return TemporalMath.jitter(m, jitterNdcX, jitterNdcY, SCRATCH);
    }

    /** The same for a column-major float[16] (converted shaders' ProjMat). In place on {@code m}. */
    public static void gpuProjection(float[] m) {
        if (!JITTER_ON || !IN_WORLD)
            return;
        if (Math.abs(m[15]) >= 0.5f || Math.abs(m[11]) <= 0.5f)
            return;
        for (int c = 0; c < 4; c++) {
            m[c * 4] += jitterNdcX * m[c * 4 + 3];
            m[c * 4 + 1] += jitterNdcY * m[c * 4 + 3];
        }
    }

    /** World start: camera position, rotation-only model-view, unjittered world projection. */
    public static void onWorldCamera(double x, double y, double z, Matrix4fc rotation, Matrix4fc projection) {
        if (!ACTIVE)
            return;
        curPR.set(projection).mul(new Matrix4d().set(rotation));
        curX = x;
        curY = y;
        curZ = z;
        haveCur = true;
        if (Math.abs(projection.m11()) > 1e-6f)
            fovY = (float) (2.0 * Math.atan(1.0 / projection.m11()));
    }

    /** The hand's projection and model-view (bob) at renderHandsWithItems; unjittered. */
    public static void onHand(Matrix4fc projection, Matrix4fc modelView) {
        if (!ACTIVE)
            return;
        handCur.set(projection).mul(HAND_SCRATCH.set(modelView)); // no per-frame Matrix4d
        haveHandCur = true;
    }

    /** H1C: frameTimeDelta bounds in ms. SDK docs: values below 1.0 trigger FSR_API_DEBUG_WARNING (VERIFIED, super-resolution-upscaler.md); the 100 ms cap is ours (UNVERIFIED), so a hitch cannot make FSR believe the motion is huge. */
    public static final float FRAME_TIME_MIN_MS = 1f, FRAME_TIME_MAX_MS = 100f;

    public static float clampFrameTime(float ms) {
        return Float.isNaN(ms) ? 16.7f : Math.max(FRAME_TIME_MIN_MS, Math.min(FRAME_TIME_MAX_MS, ms));
    }

    private static Object lastCameraType, lastDimension;
    private static boolean lastScreen, haveContext;

    /**
     * H1C: the upscaler must forget its history when the picture changes under it without the camera matrices saying so:
     * the camera type (F5 first/third person), a screen opening or closing, or another dimension. Level identity and teleports are
     * handled by the callers ({@code TemporalRuntime.onWorldStart}, {@link #endWorld}). Compared with equals, so tests can pass plain objects.
     * @return true when the history was dropped
     */
    public static boolean noteContext(Object cameraType, boolean screenOpen, Object dimension) {
        boolean camera = !java.util.Objects.equals(cameraType, lastCameraType), screen = screenOpen != lastScreen,
                dim = !java.util.Objects.equals(dimension, lastDimension);
        boolean changed = haveContext && (camera || screen || dim);
        lastCameraType = cameraType;
        lastScreen = screenOpen;
        lastDimension = dimension;
        haveContext = true;
        if (changed)
            invalidateHistory(dim ? CameraCut.Reason.DIMENSION : screen ? CameraCut.Reason.SCREEN : CameraCut.Reason.CAMERA_TYPE);
        return changed;
    }

    /** Drops the history (dimension change, respawn, world change). */
    public static void invalidateHistory() {
        invalidateHistory(CameraCut.Reason.HISTORY);
    }

    /** drops the history and notes the frame's camera cut with its reason */
    public static void invalidateHistory(CameraCut.Reason why) {
        havePrev = false;
        reset = true;
        CameraCut.note(why);
    }

    /** World end: builds {@link #reproject} from the history, then rolls it. */
    public static void endWorld() {
        if (!ACTIVE)
            return;
        boolean history = false;
        if (haveCur && havePrev) {
            double dx = curX - prevX, dy = curY - prevY, dz = curZ - prevZ;
            // the shared cut (noted earlier this frame by any source, or now by the pose rule: teleport / FOV jump)
            CameraCut.pose(Math.sqrt(dx * dx + dy * dy + dz * dz), xScale(curPR) / xScale(prevPR));
            if (CameraCut.cut()) {
                reproject.identity();
                reset = true;
            } else {
                TemporalMath.reprojection(prevPR, curPR, dx, dy, dz, reproject);
                history = true;
            }
        } else {
            reproject.identity();
        }
        if (haveCur)
            invCurPR.set(curPR).invert();
        objects.build(new double[]{curX, curY, curZ}, new double[]{prevX, prevY, prevZ}, history ? prevPR : null, params);
        handValid = haveHandCur && haveHandPrev && history;
        if (handValid)
            handReproject.set(handPrev).mul(new Matrix4d(handCur).invert());
        else
            handReproject.identity();
        if (haveHandCur)
            handPrev.set(handCur);
        haveHandPrev = haveHandCur;
        haveHandCur = false;
        if (haveCur) {
            prevPR.set(curPR);
            prevX = curX;
            prevY = curY;
            prevZ = curZ;
            havePrev = true;
        }
        haveCur = false;
    }

    /** length of a projection * rotation matrix's first row: the projection's x scale (rotation is orthonormal) */
    private static double xScale(Matrix4d pr) {
        return Math.sqrt(pr.m00() * pr.m00() + pr.m10() * pr.m10() + pr.m20() * pr.m20());
    }

    /** after the upscaler consumed this frame */
    public static void frameDone() {
        reset = false;
    }

    /**
     * Viewport/scissor rects given in DISPLAY pixels by mods (Window size) while the world phase draws into the
     * render-size main target: a rect reaching beyond the render target is scaled by render/display. Rects inside the
     * render target (vanilla's own, from mainTarget.viewWidth) are left alone. In place on {x, y, w, h}.
     */
    public static boolean fixRect(int[] r) {
        if (!IN_WORLD || !viewportFix || displayW <= 0)
            return false;
        if (r[0] + r[2] <= renderW && r[1] + r[3] <= renderH)
            return false;
        double sx = (double) renderW / displayW, sy = (double) renderH / displayH;
        int x0 = (int) Math.round(r[0] * sx), y0 = (int) Math.round(r[1] * sy);
        int x1 = (int) Math.round((r[0] + r[2]) * sx), y1 = (int) Math.round((r[1] + r[3]) * sy);
        r[0] = x0;
        r[1] = y0;
        r[2] = x1 - x0;
        r[3] = y1 - y0;
        return true;
    }

    /**
     * a PostChain pass (vanilla PostPass.process) draws the quad (0,0)..(outW,outH) through the
     * chain's ortho matrix, which vanilla builds from the main target's size at {@code PostChain.resize} time. Vulkrow resizes
     * LevelRenderer's chains (Fabulous transparency, entity outline) and GameRenderer.postEffect to the RENDER size while
     * the resize itself runs outside the world phase (main target = DISPLAY size): every pass then covered render/display of
     * its target, the texture lookup (pos / OutSize) shrank the picture with it, and a two-pass chain (transparency +
     * blit) left the world in the lower-left (render/display)^2 of the screen. True when the pass must use an ortho of its
     * own out target's size instead: in the world phase, the out target is the render-size world set, and the chain's ortho
     * was built for another size. Never true with the upscaler off or at render scale 1 (vanilla behaviour unchanged), and
     * never for a mod chain's own display-size or custom-size targets.
     */
    public static boolean postPassOwnOrtho(int orthoW, int orthoH, int outW, int outH) {
        return postPassOwnOrtho(IN_WORLD, renderW, renderH, orthoW, orthoH, outW, outH);
    }

    /** the rule of {@link #postPassOwnOrtho(int, int, int, int)} with the frame state passed in (offline harnesses) */
    public static boolean postPassOwnOrtho(boolean inWorld, int renderW, int renderH, int orthoW, int orthoH, int outW, int outH) {
        return inWorld && renderW > 0 && outW == renderW && outH == renderH && (orthoW != outW || orthoH != outH);
    }

    /** the width (or height) an ortho matrix from {@code setOrtho(0, size, ..)} was built for: 2 / m00 (or 2 / m11) */
    public static int orthoSize(float m) {
        return m == 0f ? 0 : Math.round(2f / m);
    }

    /** For tests: back to the state of a fresh JVM. */
    public static void resetForTest() {
        ACTIVE = IN_WORLD = JITTER_ON = MIP_ON = PACK = false;
        mode = lastMode = ScaleMode.OFF;
        frameIndex = 0;
        haveCur = havePrev = false;
        haveHandCur = haveHandPrev = handValid = false;
        reset = true;
        lastRenderW = lastRenderH = 0;
        lastCameraType = lastDimension = null;
        lastScreen = haveContext = false;
        reproject.identity();
    }

    /**
     * terrain.fsh's per-fragment foliage clamp. In the pass with alpha cutoff 0.5 (cutout_mipped merged into the solid
     * pass by uniqueOpaqueLayer) fragments with alpha &lt; 1 (leaf, grass, fence edges) are sampled again with this extra bias,
     * which cancels the sampler's negative bias; 0 everywhere else (the 0.1 cutout and translucent passes are handled per pipeline / left alone).
     */
    public static float foliageMipClamp(float alphaCutout) {
        return MIP_ON && IN_WORLD && alphaCutout >= 0.3f ? -mipBias : 0f;
    }

    /** the world-phase LOD bias for a pipeline's samplers (cutout pipelines get the clamped bias). */
    public static float samplerBias(net.vulkanmod.vulkan.shader.Pipeline p) {
        return dev.elemore.vulkrow.upscale.MipBias.isCutoutPipeline(p.name, net.vulkanmod.vulkan.VRenderSystem.alphaCutout) ? cutoutBias : mipBias;
    }
}
