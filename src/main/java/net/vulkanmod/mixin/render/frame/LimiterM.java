package net.vulkanmod.mixin.render.frame;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.perf.FrameLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** RenderSystem.limitDisplayFPS stays the entry point; the body is {@link FrameLimiter}. */
@Mixin(RenderSystem.class)
public abstract class LimiterM {
    @Inject(method = "limitDisplayFPS(I)V", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void vulkrow$limit(int fps, CallbackInfo ci) {
        if (FrameLimiter.VANILLA) return;
        FrameLimiter.limit(fps);
        ci.cancel();
    }
}
