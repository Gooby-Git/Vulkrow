package dev.elemore.vulkrow.api;

/** How Vulkrow's mesher draws leaves right now. */
public enum LeavesQuality {
    /** Transparent leaves, inner faces drawn (cut down only by leaf culling and vetoes). */
    FANCY,
    /** Opaque leaves. */
    FAST
}
