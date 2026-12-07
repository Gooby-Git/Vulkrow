package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.frame.Rw;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * part of the oracle time hold ({@link Rw#HOLD}, never on in play). Under {@code /tick freeze} the game still hands the
 * camera, hand and GUI code the real-time partial tick ({@code getGameTimeDeltaPartialTick(true)} sweeps 0..1 while no tick runs), so
 * a hand sway / bob pair that froze mid-convergence moves the held sword between two shots of one pose. While held both flavours
 * return 1.0 (what vanilla already returns for the frozen flavour): the interpolated state sits at its newest tick.
 */
@Mixin(targets = "net.minecraft.client.DeltaTracker$Timer")
public abstract class VulkrowHoldPartialTickM {
    @Inject(method = "getGameTimeDeltaPartialTick", at = @At("RETURN"), cancellable = true)
    private void vulkrow$hold(boolean ignoreFreeze, CallbackInfoReturnable<Float> cir) {
        if (Rw.HOLD) cir.setReturnValue(1.0f);
    }
}
