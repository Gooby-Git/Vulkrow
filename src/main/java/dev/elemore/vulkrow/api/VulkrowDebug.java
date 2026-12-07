package dev.elemore.vulkrow.api;

import dev.elemore.vulkrow.debug.DebugSwitches;

import java.nio.file.Path;

/**
 * Runtime switches for in-session A/B tests.
 * Keys are the {@code vulkrow.<area>.<name>} property names. {@link #set} needs
 * {@code -Dvulkrow.debug=true} (else it refuses); {@link #get} always answers. Unknown keys throw IllegalArgumentException.
 * Returns: {@code ok}, {@code rebuild} (a rebuild was scheduled), {@code restart} (stored for the next launch only,
 * nothing applied), or a detail string.
 * <p>the one registry: pack (..), perf (perf/hitches) and upscale switches.
 */
public final class VulkrowDebug {

    private VulkrowDebug() {}

    static boolean allowed() {
        return Boolean.getBoolean("vulkrow.debug");
    }

    public static String set(String key, String value) {
        if (!allowed())
            return "refused: runtime switches need -Dvulkrow.debug=true";
        dev.elemore.vulkrow.shaderpack.runtime.PackSwitches.registerAll();
        dev.elemore.vulkrow.perf.PerfSwitches.registerAll();
        dev.elemore.vulkrow.temporal.UpscaleSwitches.registerAll();
        dev.elemore.vulkrow.frame.Rw.registerSwitches();
        return DebugSwitches.set(key, value);
    }

    public static String get(String key) {
        dev.elemore.vulkrow.shaderpack.runtime.PackSwitches.registerAll();
        dev.elemore.vulkrow.perf.PerfSwitches.registerAll();
        dev.elemore.vulkrow.temporal.UpscaleSwitches.registerAll();
        dev.elemore.vulkrow.frame.Rw.registerSwitches();
        if (dev.elemore.vulkrow.shaderpack.runtime.PackSwitches.SUBST_REPORT.equals(key))
            DebugSwitches.publish(key, dev.elemore.vulkrow.shaderpack.runtime.Substitution.report());
        return DebugSwitches.get(key);
    }

    /** every registered switch and its value, one per line */
    public static String list() {
        dev.elemore.vulkrow.shaderpack.runtime.PackSwitches.registerAll();
        dev.elemore.vulkrow.perf.PerfSwitches.registerAll();
        dev.elemore.vulkrow.temporal.UpscaleSwitches.registerAll();
        dev.elemore.vulkrow.frame.Rw.registerSwitches();
        StringBuilder sb = new StringBuilder();
        DebugSwitches.switches().forEach((k, s) -> sb.append(k).append('=').append(DebugSwitches.getOr(k, s.defaultValue()))
                .append("  # ").append(s.help()).append('\n'));
        return sb.toString();
    }

    /**
     * Writes ONE {@code .vulkrowframe} capture of the next pack frame into {@code dir} (async readback; bounded 512 MiB;
     * refused while another capture is in progress or when the pack path is not running). Returns {@code ok} when
     * scheduled, or the reason it was refused. The file layout is FrameCapture's (frame.json + raw float images).
     */
    public static String capturePackFrame(Path dir) {
        if (!allowed())
            return "refused: needs -Dvulkrow.debug=true";
        return dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.requestCapture(dir);
    }
}
