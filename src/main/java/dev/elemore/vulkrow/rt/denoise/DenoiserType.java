package dev.elemore.vulkrow.rt.denoise;

import java.util.EnumSet;
import java.util.Set;

import static dev.elemore.vulkrow.rt.denoise.Slot.*;

/**
 * What a denoiser instance denoises. The slot sets are the required (non-optional) inputs and the outputs, plus the
 * always-required guides IN_MV / IN_NORMAL_ROUGHNESS / IN_VIEWZ.
 */
public enum DenoiserType {
    /** Vulkrow's own minimal temporal accumulation: diffuse radiance only. */
    TEMPORAL_ACCUMULATION(EnumSet.of(IN_DIFF_RADIANCE_HITDIST), EnumSet.of(OUT_DIFF_RADIANCE_HITDIST)),
    /** Vulkrow's own SVGF-family denoiser ({@code SvgfDenoiser}): outputs are always RGBA16F (rgb = signal, a = history length). */
    VULKROW_DIFFUSE(EnumSet.of(IN_DIFF_RADIANCE_HITDIST), EnumSet.of(OUT_DIFF_RADIANCE_HITDIST)),
    VULKROW_SPECULAR(EnumSet.of(IN_SPEC_RADIANCE_HITDIST), EnumSet.of(OUT_SPEC_RADIANCE_HITDIST)),
    VULKROW_SHADOW(EnumSet.of(IN_PENUMBRA), EnumSet.of(OUT_SHADOW_TRANSLUCENCY));

    private final Set<Slot> inputs, outputs;

    DenoiserType(Set<Slot> inputs, Set<Slot> outputs) {
        this.inputs = inputs;
        this.outputs = outputs;
    }

    public Set<Slot> noisyInputs() {
        return inputs;
    }

    public Set<Slot> outputs() {
        return outputs;
    }

    /** Guides every denoiser needs. */
    public Set<Slot> guides() {
        return EnumSet.of(IN_MV, IN_NORMAL_ROUGHNESS, IN_VIEWZ);
    }
}
