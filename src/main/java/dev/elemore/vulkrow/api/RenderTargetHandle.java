package dev.elemore.vulkrow.api;

/** api 4: an off-screen image ({@link VulkrowTargets}); screen-scaled targets follow window resizes. */
public interface RenderTargetHandle extends GpuTexture {
    VulkrowTargets.Format format();

    /** Scale of the window (1 = full size), or 0 for a fixed size. */
    float scale();
}
