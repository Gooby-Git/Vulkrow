package dev.elemore.vulkrow.api;

/** api 4: a device-local buffer ({@link VulkrowBuffers}). */
public interface GpuBuffer extends GpuResource {
    long bytes();

    /** {@link VulkrowBuffers#STORAGE} | {@link VulkrowBuffers#INDIRECT} | {@link VulkrowBuffers#INDEX} | {@link VulkrowBuffers#VERTEX}. */
    int usage();
}
