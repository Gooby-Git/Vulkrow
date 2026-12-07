package dev.elemore.vulkrow.config;

import dev.elemore.vulkrow.ui.CapabilityReport;
import net.minecraft.network.chat.Component;

/**
 * Availability predicates behind the greyed-out lines on the Shaders tab. Each returns null when usable, otherwise the
 * reason shown next to the option. Frame generation and Fabulous keep a switch; the other features are gated by TierGate / UpscaleSettings. A missing capability reports the hardware reason first.
 */
public final class Availability {
    private Availability() {}

    public static volatile boolean FRAME_GENERATION_IMPLEMENTED = true;
    /**
     * Fabulous graphics: vanilla's transparency post chain on Vulkrow's off-screen targets. On unless
     * {@code -Dvulkrow.fabulous=false}. Vanilla itself drops back to Fancy (with its warning screen) if the chain fails to load.
     */
    public static final boolean FABULOUS_IMPLEMENTED = !"false".equals(System.getProperty("vulkrow.fabulous"));

    public static Component fabulous() {
        return FABULOUS_IMPLEMENTED ? null : Component.translatable("vulkrow.reason.fabulous");
    }

    /** the device offers ray query + acceleration structures (the hardware half of {@link dev.elemore.vulkrow.tier.TierGate}). */
    public static boolean rayQuerySupported() {
        CapabilityReport r = CapabilityReport.get();
        return r.has("rayQuery") && r.has("accelerationStructure");
    }

    /** null while the row can be switched; the shader-pack / FSR library reasons otherwise (the rest are logged at run time) */
    public static Component frameGeneration() {
        if (!FRAME_GENERATION_IMPLEMENTED) return Component.translatable("vulkrow.reason.notYet");
        if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active()) return Component.translatable("vulkrow.reason.fgPack");
        if (!dev.elemore.vulkrow.upscale.fsr.NativeLoader.load()) return Component.translatable("vulkrow.reason.fgLibrary");
        return null;
    }
}
