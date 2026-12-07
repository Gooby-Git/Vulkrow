package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.debug.DebugSwitches;

/**
 * debug dump (inert unless armed): one line per substituted world draw and per id run of the next N world-pass
 * frames, with the id / stage members DECODED FROM THE UNIFORM BYTES the draw binds (what the GPU reads, not the CPU maps).
 * Arm: {@code VulkrowDebug.set("vulkrow.pack.drawTrace", "<frames>")} (a changed value re-arms; "0" stops). Read:
 * {@code VulkrowDebug.get("vulkrow.pack.drawTrace.report")}, published when the last armed frame ends ("armed ..." / "recording ..."
 * before). Line: {@code f<frame> <draw|run> pass=<pass id> class=<geometry class> <member>=<value> ...}; members the
 * program does not declare are absent. Capped at {@link #MAX_LINES} lines (then "... truncated").
 * Render thread only after arming; the per-draw check is one static boolean.
 */
public final class DrawTrace {

    public static final String SWITCH = "vulkrow.pack.drawTrace";
    public static final String REPORT = "vulkrow.pack.drawTrace.report";
    /** the uniform members each line reports (when the draw's program declares them) */
    static final String[] KEYS = {"entityId", "blockEntityId", "currentRenderedItemId", "renderStage", "heldItemId", "heldItemId2",
            "heldBlockLightValue", "heldBlockLightValue2", "entityColor"};
    static final int MAX_LINES = 3000;

    private static volatile int armed;     // frames still to record (switch thread -> render thread)
    /** true while a frame is being recorded (render thread; the per-draw check) */
    static boolean on;
    private static int frame, lines;
    private static final StringBuilder SB = new StringBuilder();
    /** the "mat" lines already written this frame (one per distinct pass + matrices) */
    private static final java.util.Set<String> MATS = new java.util.HashSet<>();

    private DrawTrace() {}

    /** the switch's onChange: arm for {@code v} frames (0 = stop) */
    static String arm(String v) {
        int n;
        try {
            n = Math.max(0, Math.min(10, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            return "error: frames must be an integer 0..10";
        }
        armed = n;
        DebugSwitches.publish(REPORT, n > 0 ? "armed " + n + " frame(s)" : "off");
        return "ok";
    }

    /** WorldPass.begin: a world frame starts; ends the previous recorded frame and publishes after the last one */
    static void frameStart() {
        int a = armed;
        if (a <= 0) {
            if (on)
                finish();
            return;
        }
        if (!on) {
            SB.setLength(0);
            frame = lines = 0;
            on = true;
        } else
            frame++;
        MATS.clear();
        armed = a - 1;
        DebugSwitches.publish(REPORT, "recording frame " + frame);
    }

    private static void finish() {
        on = false;
        SB.append("END frames=").append(frame + 1).append(" draws=").append(lines).append('\n');
        DebugSwitches.publish(REPORT, SB.toString());
    }

    /** one draw ({@code run} false) or one id run of it; {@code values} = KEYS-aligned decoded members, null = not declared */
    static void add(boolean run, String passId, String cls, double[][] values) {
        if (!on)
            return;
        if (lines >= MAX_LINES) {
            if (lines++ == MAX_LINES)
                SB.append("... truncated\n");
            return;
        }
        lines++;
        SB.append('f').append(frame).append(run ? " run" : " draw").append(" pass=").append(passId).append(" class=").append(cls);
        for (int i = 0; i < KEYS.length; i++) {
            double[] v = values[i];
            if (v == null)
                continue;
            SB.append(' ').append(KEYS[i]).append('=');
            for (int j = 0; j < v.length; j++) {
                if (j > 0)
                    SB.append(',');
                double x = v[j];
                if (x == Math.rint(x) && Math.abs(x) < 1e9)
                    SB.append((long) x);
                else
                    SB.append((float) x);
            }
        }
        SB.append('\n');
    }

    /**
     * a hand draw's matrices as bound (WorldPass.beforeDraw after handProjection: GL depth mapping, z x 0.125),
     * column-major, one {@code f<frame> mat pass=<pass id> class=<class> proj=<16> mv=<16>} line per distinct value per frame.
     * Compared against Iris's HandRenderer recipe (scale(1, 1, DEPTH) x getProjectionMatrix(getFov(camera, pt, false))) by the
     * probe table: m[8] / m[9] show a sub-pixel jitter or offset on the hand.
     */
    static void handMatrices(String passId, String cls, double[] pj, double[] mv) {
        if (!on || pj == null || mv == null)
            return;
        StringBuilder l = new StringBuilder();
        l.append(" pass=").append(passId).append(" class=").append(cls).append(" proj=");
        for (int i = 0; i < 16; i++)
            l.append(i > 0 ? "," : "").append(String.format(java.util.Locale.ROOT, "%.9g", pj[i]));
        l.append(" mv=");
        for (int i = 0; i < 16; i++)
            l.append(i > 0 ? "," : "").append(String.format(java.util.Locale.ROOT, "%.9g", mv[i]));
        String k = l.toString();
        if (!MATS.add(k))
            return;
        if (lines >= MAX_LINES) {
            if (lines++ == MAX_LINES)
                SB.append("... truncated\n");
            return;
        }
        lines++;
        SB.append('f').append(frame).append(" mat").append(k).append('\n');
    }

    /** tests */
    static void resetForTest() {
        armed = 0;
        on = false;
        SB.setLength(0);
        MATS.clear();
        frame = lines = 0;
    }
}
