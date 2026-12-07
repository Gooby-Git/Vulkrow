package dev.elemore.vulkrow.api;

/**
 * api 4.1: something a pipeline can sample (combined image sampler): a {@link RenderTargetHandle}, a texture
 * made with {@link VulkrowTextures#create}, or one of Vulkrow's own textures ({@link VulkrowTextures#blockAtlasTexture},
 * {@link VulkrowTextures#lightmapTexture}: resolved when bound, so a resource reload never leaves a stale view).
 */
public interface GpuTexture extends GpuResource {
    int width();

    int height();
}
