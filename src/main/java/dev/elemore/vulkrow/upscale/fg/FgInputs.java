package dev.elemore.vulkrow.upscale.fg;

/**
 * what frame interpolation needs from this frame's world phase, published by TemporalRuntime.recordWorldEnd right after
 * the FSR dispatch (render thread, primitive fields, no allocation). {@link #serial} rises once per published world end; a
 * frame whose serial did not move (a menu frame, a world phase that did not run the velocity pass) has no inputs. Images:
 * the merged depth (R32F, render size, the FSR depth input) and the velocity (RG16F, UV units, scaled by render size), both
 * left in SHADER_READ_ONLY by the world end.
 */
public final class FgInputs {
    private FgInputs() {}

    public static long serial;
    /** true when FSR 3.1 (not bilinear / bicubic) consumed these inputs this frame */
    public static boolean fsr;
    public static long depthImage, velocityImage;
    public static int depthFormat, velocityFormat, depthUsage, velocityUsage, renderW, renderH;
    public static float jitterX, jitterY, frameTimeMs, cameraNear, fovY;
    public static boolean reset;

    public static void publish(boolean fsrRan, long depth, int depthFmt, int depthUse, long velocity, int velocityFmt, int velocityUse,
                               int rw, int rh, float jx, float jy, float ms, float near, float fov, boolean rst) {
        fsr = fsrRan;
        depthImage = depth;
        depthFormat = depthFmt;
        depthUsage = depthUse;
        velocityImage = velocity;
        velocityFormat = velocityFmt;
        velocityUsage = velocityUse;
        renderW = rw;
        renderH = rh;
        jitterX = jx;
        jitterY = jy;
        frameTimeMs = ms;
        cameraNear = near;
        fovY = fov;
        reset = rst;
        serial++;
    }
}
