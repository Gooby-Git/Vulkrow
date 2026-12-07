package dev.elemore.vulkrow.frame;

/**
 * ONE camera-cut signal per frame, shared by every reader of last frame's
 * picture: the temporal upscaler's reset flag (TemporalFrame.reset, read by FSR's graph node and FG), the velocity pass's camera
 * history (identity reprojection, history rolled) and the two-pass Hi-Z terrain cull (pass 1 skips the stale pyramid, HiZCut).
 * Pure, render thread only, allocation free.
 * <p>Frame protocol: {@link #beginFrame} at GameRenderer.render HEAD (every frame, upscaler on or off) forgets the last frame's
 * cut, {@link #endFrame} at its TAIL; a {@link #note} inside a frame is that frame's cut, one between frames (a settings click,
 * a tick-time event) the next frame's; readers ask {@link #cut}. Sources: a teleport or FOV jump
 * ({@link #pose}: the Hi-Z cull at the opaque terrain, TemporalFrame at world end, whichever sees it first), dimension / level
 * change, screen and camera-type changes (TemporalFrame.noteContext), a render-size or mode change, an upscaler or render-tier
 * switch. A reader that ran BEFORE the source in the same frame did not see it: sources run before the readers that matter
 * (frame-start notes before the world; the Hi-Z pose test before TemporalFrame's world end, which also runs the pose test itself).
 */
public final class CameraCut {
    private CameraCut() {}

    public enum Reason { TELEPORT, FOV, DIMENSION, SCREEN, CAMERA_TYPE, RESIZE, SWITCH, HISTORY }

    /** camera shift per frame (blocks) beyond which the picture is a different one (teleport, respawn, dimension travel) */
    public static final double MAX_SHIFT = 16.0;
    /** projection scale change per frame beyond which it is a cut (spyglass, FOV effects; sprint FOV moves less per frame) */
    public static final double MAX_ZOOM = 0.15;

    private static long frame, cutFrame = -1;
    private static int reasons, pendingReasons;
    private static boolean rendering;
    /** cuts noted since start (tests, telemetry) */
    public static long notes;

    /** GameRenderer.render HEAD: a new frame (the last frame's cut is forgotten) */
    public static void beginFrame() {
        frame++;
        rendering = true;
        if (pendingReasons != 0) { // noted between frames: this frame's cut
            cutFrame = frame;
            reasons = pendingReasons;
            pendingReasons = 0;
        }
    }

    /** GameRenderer.render TAIL: notes until the next {@link #beginFrame} belong to the next frame */
    public static void endFrame() {
        rendering = false;
    }

    /** a cut in the frame being rendered (between frames: in the next one) */
    public static void note(Reason r) {
        notes++;
        if (!rendering) {
            pendingReasons |= 1 << r.ordinal();
            return;
        }
        if (cutFrame != frame) reasons = 0;
        cutFrame = frame;
        reasons |= 1 << r.ordinal();
    }

    /** this frame is a camera cut */
    public static boolean cut() {
        return cutFrame == frame;
    }

    /** this frame's reasons (bit = Reason ordinal), 0 without a cut */
    public static int reasons() {
        return cutFrame == frame ? reasons : 0;
    }

    /**
     * The shared pose rule: camera shift since the previous frame (blocks) and projection scale now / then. Notes TELEPORT or FOV
     * and returns true when either is beyond its limit (NaN = cut, conservative).
     */
    public static boolean pose(double shift, double zoom) {
        if (!(shift <= MAX_SHIFT)) {
            note(Reason.TELEPORT);
            return true;
        }
        if (!(Math.abs(zoom - 1.0) <= MAX_ZOOM)) {
            note(Reason.FOV);
            return true;
        }
        return false;
    }

    /** tests: fresh state */
    public static void resetForTest() {
        frame = 0;
        cutFrame = -1;
        reasons = pendingReasons = 0;
        notes = 0;
        rendering = false;
    }
}
