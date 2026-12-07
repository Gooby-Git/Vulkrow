package dev.elemore.vulkrow.upscale;

/**
 * where the upscaler's reactive mask comes from. {@code VULKROW}: the own colour-difference compute in the
 * velocity pass (the pre-Q6 behaviour). {@code SDK}: FSR's ffxFsr3UpscalerContextGenerateReactiveMask (Auto-Generated, luminance /
 * alpha delta between the opaque copy and the final colour). {@code VOXEL}: Voxel-Aware Custom Mask ({@link VoxelMask}).
 * Switch {@code vulkrow.upscale.reactiveMode}.
 */
public enum ReactiveMode {
    VULKROW("vulkrow"), SDK("sdk"), VOXEL("voxel");

    public final String key;

    ReactiveMode(String key) {
        this.key = key;
    }

    public static ReactiveMode parse(String s) {
        if (s != null)
            for (ReactiveMode m : values())
                if (m.key.equals(s))
                    return m;
        return DEFAULT;
    }

    /** the default picked from the ghost metrics */
    public static final ReactiveMode DEFAULT = VULKROW;

    public static String keys() {
        return "vulkrow | sdk | voxel";
    }
}
