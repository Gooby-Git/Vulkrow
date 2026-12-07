package dev.elemore.vulkrow.api;

/** api 4: a vertex-pulling draw pipeline for {@link VulkrowDraw#multiDrawIndirectCount} ({@link VulkrowDraw#indirectPipeline}). */
public interface IndirectPipelineHandle extends GpuResource {
    int storageBuffers();

    int sampledTextures();

    int pushBytes();

    VulkrowTargets.Format colorFormat();

    VulkrowTargets.Format depthFormat();
}
