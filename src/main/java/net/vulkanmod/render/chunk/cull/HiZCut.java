package net.vulkanmod.render.chunk.cull;

/**
 * when pass 1 of the two-pass Hi-Z cull must not use the previous frame's pyramid (a camera cut). The retest
 * against this frame's pyramid already guarantees that nothing visible goes missing whatever pass 1 does; after a cut the
 * old pyramid describes another view, so pass 1 would cull by stale depth and the retest would draw most of the scene in
 * pass 2 (worse than drawing it in pass 1). On a cut pass 1 is conservative: Hi-Z off for that frame, the other techniques
 * as usual, and the pyramid built at the end of the frame is used from the next frame on.
 * <p>Cut = the camera moved more than {@link #MAX_SHIFT} blocks since the pyramid's frame (teleport, respawn, dimension
 * travel: those also rebuild the grid, which drops the pyramid), turned more than {@link #MAX_TURN_DEG} degrees, or the
 * projection scale changed by more than {@link #MAX_ZOOM} (spyglass, FOV effects); NaN = cut.
 */
public final class HiZCut {
    /** shift and zoom limits are the shared camera-cut rule's (CameraCut); the turn rule is the cull's own */
    public static final double MAX_SHIFT = dev.elemore.vulkrow.frame.CameraCut.MAX_SHIFT, MAX_TURN_DEG = 45.0, MAX_ZOOM = dev.elemore.vulkrow.frame.CameraCut.MAX_ZOOM;
    private static final double COS_MAX_TURN = Math.cos(Math.toRadians(MAX_TURN_DEG));

    private HiZCut() {}

    /**
     * @param shift   camera movement since the pyramid's frame, blocks
     * @param cosTurn cosine of the angle between the view directions then and now
     * @param zoom    projection x-scale now / then
     */
    public static boolean isCut(double shift, double cosTurn, double zoom) {
        if (!(shift <= MAX_SHIFT)) return true; // also NaN
        if (!(cosTurn >= COS_MAX_TURN)) return true;
        return !(Math.abs(zoom - 1.0) <= MAX_ZOOM);
    }

    /**
     * {@link #isCut} from two column-major view-projection matrices (camera-relative positions) and the camera shift. The
     * view direction is the third row's xyz (clip z grows along the view direction for both standard and reversed depth up to
     * sign, so the two rows are compared with the sign of the dot product kept); the zoom is the ratio of the projected
     * x-axis lengths (first row).
     */
    public static boolean isCut(float[] prevMvp, float[] mvp, double shiftX, double shiftY, double shiftZ) {
        return isCut(prevMvp, mvp, shiftX, shiftY, shiftZ, false);
    }

    /**
     * pass 1 of this frame must not use the previous pyramid. True on the frame's shared camera cut
     * ({@link dev.elemore.vulkrow.frame.CameraCut#cut}: dimension, screen, resize, switches, a teleport seen earlier) or on this
     * pose test; a shift / zoom cut found here is NOTED (TELEPORT / FOV) so the upscaler resets and the velocity history rolls in
     * the same frame. A turn beyond {@link #MAX_TURN_DEG} is the cull's own rule (the upscaler reprojects turns): not noted.
     */
    public static boolean pass1Cut(float[] prevMvp, float[] mvp, double shiftX, double shiftY, double shiftZ) {
        return dev.elemore.vulkrow.frame.CameraCut.cut() || isCut(prevMvp, mvp, shiftX, shiftY, shiftZ, true);
    }

    private static boolean isCut(float[] prevMvp, float[] mvp, double shiftX, double shiftY, double shiftZ, boolean note) {
        double shift = Math.sqrt(shiftX * shiftX + shiftY * shiftY + shiftZ * shiftZ);
        // row 3 (w) of a perspective projection * view = -forward (view space looks down -z); its xyz is the view direction
        double ax = prevMvp[3], ay = prevMvp[7], az = prevMvp[11], bx = mvp[3], by = mvp[7], bz = mvp[11];
        double la = Math.sqrt(ax * ax + ay * ay + az * az), lb = Math.sqrt(bx * bx + by * by + bz * bz);
        double cos = la > 0 && lb > 0 ? (ax * bx + ay * by + az * bz) / (la * lb) : Double.NaN;
        double xa = Math.sqrt(prevMvp[0] * prevMvp[0] + prevMvp[4] * prevMvp[4] + prevMvp[8] * prevMvp[8]);
        double xb = Math.sqrt(mvp[0] * mvp[0] + mvp[4] * mvp[4] + mvp[8] * mvp[8]);
        double zoom = xa > 0 ? xb / xa : Double.NaN;
        if (note && dev.elemore.vulkrow.frame.CameraCut.pose(shift, zoom)) return true;
        return isCut(shift, cos, zoom);
    }
}
