package dev.elemore.vulkrow.api;

/** See {@link VulkrowSky#overrideClouds}. Render thread, once per frame where vanilla draws clouds. */
@FunctionalInterface
public interface CloudOverride {
    /** Draw the clouds (through {@link VulkrowDraw}) and return true to claim the stage, or false to let the next one / Vulkrow's own draw. */
    boolean draw(FrameContext context);
}
