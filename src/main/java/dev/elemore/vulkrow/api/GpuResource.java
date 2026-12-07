package dev.elemore.vulkrow.api;

/**
 * api 4: a GPU object a mod created through Vulkrow (buffer, compute or indirect pipeline, render target). Owned by the
 * mod id given at creation: Vulkrow frees everything an owner still holds when the world unloads, when the owner's hook is
 * removed after repeated failures, or at shutdown ("owner dies = Vulkrow frees"). Frees are deferred until the GPU is done.
 */
public interface GpuResource extends AutoCloseable {
    String owner();

    String name();

    /** False once closed (by the mod or by Vulkrow). */
    boolean alive();

    /** Frees it (deferred on the GPU side). Idempotent. Render thread. */
    @Override
    void close();
}
