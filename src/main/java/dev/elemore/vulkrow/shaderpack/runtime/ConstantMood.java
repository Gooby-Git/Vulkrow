package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * Iris constantMood: the moodiness Iris's
 * MixinBiomeAmbientSoundsHandler accumulates without vanilla's reset to 0 when the mood sound plays, published by
 * VulkrowConstantMoodM for the player whose handler ticks. Client thread writes, render thread reads (a float: no tearing).
 */
public final class ConstantMood {
    private ConstantMood() {}

    public static volatile Object owner;
    public static volatile float value;

    /** Iris LocalPlayer.getCurrentConstantMood for {@code player}: 0 for any other entity / before the first tick */
    public static float of(Object player) {
        return player != null && player == owner ? value : 0f;
    }
}
