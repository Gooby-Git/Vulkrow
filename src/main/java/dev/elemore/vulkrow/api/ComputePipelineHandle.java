package dev.elemore.vulkrow.api;

/** api 4: a compute pipeline ({@link VulkrowCompute#pipeline}). */
public interface ComputePipelineHandle extends GpuResource {
    int storageBuffers();

    int pushBytes();
}
