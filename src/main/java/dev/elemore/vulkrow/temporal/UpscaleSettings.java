package dev.elemore.vulkrow.temporal;

import dev.elemore.vulkrow.debug.DebugSwitches;
import net.minecraft.network.chat.Component;
import net.vulkanmod.config.Config;

import java.util.Locale;

/**
 * the upscaler rows of the Vulkrow section in the video settings. The rows are stored in vulkrow.json and turned into the runtime switches here, so the settings, the -D
 * properties and VulkrowDebug all drive ONE code path. A launch property {@code -Dvulkrow.upscale.mode} wins over the
 * settings, and the settings never touch the switches while it is set.
 */
public final class UpscaleSettings {
    private UpscaleSettings() {}

    public enum Upscaler { OFF, FSR3, FSR4 }

    public enum Quality {
        NATIVE_AA(ScaleMode.NATIVE_AA), QUALITY(ScaleMode.QUALITY), BALANCED(ScaleMode.BALANCED),
        PERFORMANCE(ScaleMode.PERFORMANCE), ULTRA_PERFORMANCE(ScaleMode.ULTRA_PERFORMANCE);
        public final ScaleMode mode;
        Quality(ScaleMode m) { this.mode = m; }
    }

    /** Mip LOD bias rule row */
    public enum MipMode {
        PIXEL_ART("pixelart"), FORMULA("formula"), MANUAL("pixelart"), OFF("off");
        public final String key;
        MipMode(String key) { this.key = key; }
    }

    /** reactive mask row: BASIC = Vulkrow's colour difference, AUTO = FSR's Auto-Generated mask, VOXEL = Voxel-Aware Custom Mask */
    public enum ReactiveMask {
        BASIC("vulkrow"), AUTO("sdk"), VOXEL("voxel");
        public final String key;
        ReactiveMask(String key) { this.key = key; }
    }

    static ReactiveMask parseReactive(String s) {
        try {
            return ReactiveMask.valueOf(s);
        } catch (RuntimeException e) {
            return ReactiveMask.BASIC;
        }
    }

    static MipMode parseMip(String s) {
        try {
            return MipMode.valueOf(s);
        } catch (RuntimeException e) {
            return MipMode.PIXEL_ART;
        }
    }

    /** the settings would start the upscaler: enable the device features at device creation */
    public static boolean wantsDeviceFeatures(Config c) {
        return parse(c.upscaler) == Upscaler.FSR3 || navidsonAa(c);
    }

    /**
     * the No-RT tier is Navidson, whose TAA role goes to FSR 3.1: with upscaling on, FSR's own
     * temporal accumulation; with the Upscaler row Off, FSR native AA (1.0x). Never both, never Navidson's TAA.
     * {@code -Dvulkrow.nav.aa=off} keeps the plain Off picture (A/B runs).
     */
    public static boolean navidsonAa(Config c) {
        return c != null && dev.elemore.vulkrow.tier.RenderTier.parse(c.renderTier) == dev.elemore.vulkrow.tier.RenderTier.NO_RT
                && parse(c.upscaler) == Upscaler.OFF && !"off".equals(System.getProperty("vulkrow.nav.aa"));
    }

    /**
     * vulkrow.json -> switches. A shader pack running: its render scale ({@link #packScale}; native = mode off, no pass), never FSR.
     * Else Off: mode off. FSR 3.1: the quality mode + upscaler fsr + sharpness.
     */
    public static void apply(Config c) {
        if (System.getProperty(UpscaleSwitches.MODE) != null)
            return; // a launch property owns the switches
        UpscaleSwitches.registerAll();
        appliedPack = dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active();
        packWatch = appliedPack || packScale(c) != Quality.NATIVE_AA;
        if (appliedPack) { // render scale drives the pack's bicubic pass; the FSR rows are Vulkrow's rendering only
            Quality q = packScale(c);
            DebugSwitches.set(UpscaleSwitches.MODE, q == Quality.NATIVE_AA ? "off" : q.mode.key);
            return;
        }
        Upscaler u = parse(c.upscaler);
        boolean navAa = navidsonAa(c); // No-RT + Off = FSR native AA in place of Navidson's TAA
        if (u != Upscaler.FSR3 && !navAa) {
            DebugSwitches.set(UpscaleSwitches.MODE, "off");
            return;
        }
        Quality q;
        try {
            q = navAa ? Quality.NATIVE_AA : Quality.valueOf(c.upscaleQuality);
        } catch (RuntimeException e) {
            q = Quality.QUALITY;
        }
        DebugSwitches.set(UpscaleSwitches.UPSCALER, "fsr");
        // below 0 = Auto (the runtime reads Rcas.forRatio for the current mode), 0 = off; native AA: off (the
        // post chain's sharpen is Navidson's)
        int s = navAa ? 0 : Math.min(100, c.upscaleSharpness);
        DebugSwitches.set(UpscaleSwitches.SHARPNESS, s < 0 ? "auto" : s == 0 ? "off" : String.format(Locale.ROOT, "%.2f", s / 100f));
        // mip bias rule; MANUAL pins the float, the others let the runtime follow the current render size
        MipMode mm = parseMip(c.upscaleMipMode);
        DebugSwitches.set(UpscaleSwitches.MIP_MODE, mm.key);
        DebugSwitches.set(UpscaleSwitches.MIP_BIAS, mm == MipMode.MANUAL
                ? String.format(Locale.ROOT, "%.2f", Math.max(-50, Math.min(0, c.upscaleMipBias)) / 10f) : "auto");
        DebugSwitches.set(UpscaleSwitches.REACTIVE_MODE, parseReactive(c.upscaleReactiveMask).key);
        DebugSwitches.set(UpscaleSwitches.MODE, q.mode.key);
    }

    /** the pack state {@link #apply} last used; TemporalRuntime re-applies when the pack goes on or off. */
    static volatile boolean appliedPack;

    /**
     * TemporalRuntime must look at the pack state on the off path: a pack render scale is chosen (a pack starting turns
     * the mode on) or a pack's scale is applied (the pack stopping hands the switch back to FSR's rows). False = nothing to do
     * when a pack starts or stops (both sides off), and the off path stays one read.
     */
    public static volatile boolean packWatch;

    /** reads the pack state, re-applies when it changed since the last apply; returns it. */
    public static boolean packCheck() {
        boolean packNow = dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active();
        if (packNow != appliedPack)
            packStateChanged(packNow, dev.elemore.vulkrow.config.VulkrowOptions.config());
        return packNow;
    }

    /** a shader pack started or stopped since the last apply: the mode switch follows. */
    public static void packStateChanged(boolean packNow, Config c) {
        if (packNow != appliedPack && c != null)
            apply(c);
        appliedPack = packNow;
        if (c != null) packWatch = packNow || packScale(c) != Quality.NATIVE_AA;
    }

    /** the shader-pack render scale (Native = no upscale). */
    public static Quality packScale(Config c) {
        try {
            return Quality.valueOf(c.packRenderScale);
        } catch (RuntimeException e) {
            return Quality.NATIVE_AA;
        }
    }

    static Upscaler parse(String s) {
        try {
            return Upscaler.valueOf(s);
        } catch (RuntimeException e) {
            return Upscaler.OFF;
        }
    }

    /** Why a choice of the Upscaler row cannot be picked, or null. */
    public static Component upscalerReason(Upscaler u) {
        if (packWins()) // under a shader pack only Off and the basic (bicubic) upscale are offered; never FSR
            return u == Upscaler.OFF || u == Upscaler.FSR3 ? null : Component.translatable("vulkrow.reason.packBasic");
        return ownReason(u);
    }

    /**
     * the row's choice rule. Under a shader pack the row is a statement, not a switch: it reads "Basic upscaling
     * (shader packs)" whatever is saved, every other choice is greyed with the reason (no arrow), and the render scale row
     * below drives the bicubic pass. The saved choice is kept for Vulkrow's own rendering when the pack is switched off.
     */
    public static Component upscalerReason(Upscaler u, Config c) {
        if (packWins())
            return u == parse(c.upscaler) ? null : Component.translatable("vulkrow.reason.packBasic");
        return ownReason(u);
    }

    private static Component ownReason(Upscaler u) {
        return switch (u) {
            case OFF -> null;
            case FSR3 -> {
                if (!dev.elemore.vulkrow.upscale.fsr.NativeLoader.load())
                    yield Component.translatable("vulkrow.reason.needsNativeLibrary");
                yield null;
            }
            case FSR4 -> Component.translatable(isWindows() ? "vulkrow.reason.notYet" : "vulkrow.reason.fsr4Windows");
        };
    }

    /**
     * the Upscaler row's label. While a shader pack runs (or is asked for at launch) the FSR 3.1 choice is shown as
     * "Basic upscaling (shader packs)": the pack gets the bicubic pass at the chosen render scale, never FSR. The saved
     * value stays FSR3, so FSR 3.1 is back on Vulkrow's own rendering when the pack is switched off.
     */
    public static Component upscalerLabel(Upscaler u) {
        if (packWins()) // what applies under a pack, whatever the saved choice (Off included): render scale + bicubic
            return Component.translatable("vulkrow.options.upscaler.packBasic");
        return Component.translatable("vulkrow.options.upscaler." + u.name().toLowerCase(Locale.ROOT));
    }

    /**
     * a shader pack path is on (or asked for at launch by -D or vulkrow.json): the upscaler rows describe the basic
     * pack upscale (render scale only) instead of FSR.
     */
    public static boolean packWins() {
        if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active())
            return true;
        String v = System.getProperty(dev.elemore.vulkrow.shaderpack.runtime.PackSwitches.ENABLED);
        return "true".equals(v) || "on".equals(v)
                || dev.elemore.vulkrow.shaderpack.ui.PackSelection.startupWantedFromGame(); // asked by vulkrow.json
    }

    public static Component qualityReason(Config c) {
        if (packWins())
            return null; // the pack's render scale, live whatever the FSR choice
        return parse(c.upscaler) == Upscaler.OFF ? Component.translatable("vulkrow.reason.upscalerOff") : null;
    }

    /** the quality row shows and stores the pack's render scale while a pack is on, FSR's quality otherwise. */
    public static Quality qualityRow(Config c) {
        if (packWins())
            return packScale(c);
        try {
            return Quality.valueOf(c.upscaleQuality);
        } catch (RuntimeException e) {
            return Quality.QUALITY;
        }
    }

    public static void setQualityRow(Config c, Quality q) {
        if (packWins()) c.packRenderScale = q.name();
        else c.upscaleQuality = q.name();
    }

    public static Component qualityLabel(Quality q) {
        if (q == Quality.NATIVE_AA && packWins())
            return Component.translatable("vulkrow.options.upscaleQuality.packNative");
        return Component.translatable("vulkrow.options.upscaleQuality." + q.name().toLowerCase(Locale.ROOT));
    }

    public static Component sharpnessReason(Config c) {
        if (packWins())
            return Component.translatable("vulkrow.reason.packBasic"); // FSR-only rows (sharpening, mip bias, masks), any saved choice
        return parse(c.upscaler) != Upscaler.FSR3 ? Component.translatable("vulkrow.reason.fsrOnly") : null;
    }

    /** the slider only drives the bias in Manual mode. */
    public static Component mipBiasReason(Config c) {
        Component r = sharpnessReason(c);
        return r != null ? r : parseMip(c.upscaleMipMode) != MipMode.MANUAL ? Component.translatable("vulkrow.reason.mipManualOnly") : null;
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
