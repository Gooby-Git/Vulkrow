package dev.elemore.vulkrow.frame;

/**
 * the depth convention of a depth image, a property of the graph resource so a
 * reader that assumes the other one is a compile error ({@link RenderGraph#convention}, {@link Pass#expect}), not a picture bug.
 * STANDARD: {@code d = 1 - near/z} (infinite far, zero-to-one), clear 1, LESS / LESS_OR_EQUAL. REVERSED: {@code d = near/z},
 * clear 0, GREATER / GREATER_OR_EQUAL; nearer is larger. The two are exact complements: {@code reversed = 1 - standard}.
 */
public enum DepthConvention {
    STANDARD, REVERSED;

    /** the clear value meaning "nothing drawn" (the far plane): 1 standard, 0 reversed */
    public float clearValue() {
        return this == STANDARD ? 1f : 0f;
    }

    /** true when depth {@code a} is nearer the camera than {@code b} under this convention */
    public boolean closer(float a, float b) {
        return this == STANDARD ? a < b : a > b;
    }
}
