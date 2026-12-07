package dev.elemore.vulkrow.api;

/** A pipeline from {@link VulkrowDraw#pipeline}. Immutable, kept by Vulkrow across resizes; any thread may hold it. */
public interface PipelineHandle {
    PipelineDecl decl();

    boolean valid();
}
