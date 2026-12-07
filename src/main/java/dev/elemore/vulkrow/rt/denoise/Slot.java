package dev.elemore.vulkrow.rt.denoise;

/** Denoiser image slots: what Vulkrow's own denoisers (SVGF-family and the temporal fallback) read and write. */
public enum Slot {
    // guides
    IN_MV, IN_VIEWZ, IN_NORMAL_ROUGHNESS,
    /** albedo; when present the noisy input is MODULATED and is demodulated/re-modulated inside the denoiser. */
    IN_ALBEDO,
    // noisy signals
    IN_DIFF_RADIANCE_HITDIST, IN_SPEC_RADIANCE_HITDIST, IN_PENUMBRA,
    // outputs
    OUT_DIFF_RADIANCE_HITDIST, OUT_SPEC_RADIANCE_HITDIST, OUT_SHADOW_TRANSLUCENCY;

    public boolean isInput() {
        return name().startsWith("IN_");
    }

    public boolean isOutput() {
        return name().startsWith("OUT_");
    }
}
