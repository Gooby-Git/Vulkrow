package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.frame.Rw;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * part of the oracle time hold ({@link Rw#HOLD}, never on in play). {@code /tick freeze} does not stop
 * {@code LevelRenderer.tick}, whose counter drives the vanilla cloud drift (0.03 blocks per tick) and the rain / snow animation,
 * so two shots of one frozen pose differ by a sub-pixel cloud shift. While held, the renderer's tick does nothing.
 */
@Mixin(LevelRenderer.class)
public abstract class VulkrowHoldLevelTicksM {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void vulkrow$holdTick(CallbackInfo ci) {
        if (Rw.HOLD) ci.cancel();
    }
}
