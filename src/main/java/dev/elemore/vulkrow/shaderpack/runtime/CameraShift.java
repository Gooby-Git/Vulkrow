package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * the {@code cameraPosition} / {@code previousCameraPosition} values packs get, as Iris'
 * CameraUniforms.CameraPositionTracker computes them (behaviour re-implemented from reading it, no code copied).
 * <p>
 * Per frame: previous := current, current := camera + shift. Then, per axis x and z (never y): when |current| exceeds
 * 30000 or the jump from previous exceeds 1000, the shift grows by -(v - v % 30000) (Java remainder, sign of v), and
 * current and previous both move by that amount, so their difference (motion vectors) stays intact. Before the first
 * frame previous is (0, 0, 0), as in Iris. The *Int / *Fract uniforms and eyePosition use the UNSHIFTED position.
 * Pure logic, tested offline (irisSpecTest).
 */
public final class CameraShift {
    static final double WALK_RANGE = 30000, TP_RANGE = 1000;

    private final double[] shift = new double[3];
    private double[] current = new double[3], previous = new double[3];
    private double[] currentRaw = new double[3], previousRaw = new double[3];

    /** one frame: {@code cam} = the camera position this frame (unshifted) */
    public void update(double[] cam) {
        previous = current;
        previousRaw = currentRaw;
        current = new double[]{cam[0] + shift[0], cam[1] + shift[1], cam[2] + shift[2]};
        currentRaw = cam.clone();
        double dx = shiftFor(current[0], previous[0]);
        double dz = shiftFor(current[2], previous[2]);
        if (dx != 0 || dz != 0) {
            shift[0] += dx;
            shift[2] += dz;
            current[0] += dx;
            current[2] += dz;
            previous = previous.clone(); // previous is last frame's array: shifting it must not touch anything else
            previous[0] += dx;
            previous[2] += dz;
        }
    }

    static double shiftFor(double v, double prev) {
        if (Math.abs(v) > WALK_RANGE || Math.abs(v - prev) > TP_RANGE)
            return -(v - (v % WALK_RANGE));
        return 0;
    }

    /** shifted, what {@code cameraPosition} reads */
    public double[] current() {
        return current;
    }

    /** shifted, what {@code previousCameraPosition} reads */
    public double[] previous() {
        return previous;
    }

    /** unshifted previous frame position ({@code previousCameraPositionInt/Fract}) */
    public double[] previousRaw() {
        return previousRaw;
    }
}
