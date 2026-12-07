package dev.elemore.vulkrow.mixin.gl;

import dev.elemore.vulkrow.glshim.GlQueries;
import dev.elemore.vulkrow.glshim.GlShim;
import net.vulkanmod.gl.VkGlBuffer;
import org.lwjgl.opengl.GL15C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Array overloads of buffer name management (they bypass the GlNet table, see GL11CM). */
@Mixin(value = GL15C.class, remap = false)
public class GL15CM {

    @Inject(method = "glGenBuffers([I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowGenBuffersArray(int[] buffers, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        for (int k = 0; k < buffers.length; k++) buffers[k] = VkGlBuffer.glGenBuffers();
        ci.cancel();
    }

    @Inject(method = "glDeleteBuffers([I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowDeleteBuffersArray(int[] buffers, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        for (int b : buffers) VkGlBuffer.glDeleteBuffers(b);
        ci.cancel();
    }

    // ---- query objects (Reflex AntiLag): array overloads of GlQueries

    @Inject(method = "glGenQueries([I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowGenQueriesArray(int[] ids, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        for (int k = 0; k < ids.length; k++) ids[k] = GlQueries.gen();
        ci.cancel();
    }

    @Inject(method = "glDeleteQueries([I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowDeleteQueriesArray(int[] ids, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        for (int id : ids) GlQueries.delete(id);
        ci.cancel();
    }

    @Inject(method = "glGetQueryiv(II[I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowGetQueryivArray(int target, int pname, int[] params, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        params[0] = GlQueries.queryiv(target, pname);
        ci.cancel();
    }

    @Inject(method = "glGetQueryObjectiv(II[I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowGetQueryObjectivArray(int id, int pname, int[] params, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        params[0] = (int) GlQueries.object(id, pname);
        ci.cancel();
    }

    @Inject(method = "glGetQueryObjectuiv(II[I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void vulkrowGetQueryObjectuivArray(int id, int pname, int[] params, CallbackInfo ci) {
        if (!GlShim.noContext()) return;
        params[0] = (int) GlQueries.object(id, pname);
        ci.cancel();
    }
}
