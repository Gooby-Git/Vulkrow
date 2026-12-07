package net.vulkanmod.mixin.render.upscale;

import dev.elemore.vulkrow.temporal.TemporalRuntime;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Vulkrow render scale: LevelRenderer's PostChains (entity outline, Fabulous transparency) render in the world
 * phase and copy the main depth, so they are sized like the world target (render size) while upscaling is on.
 * Identity with vulkrow.upscale.mode off.
 */
@Mixin(LevelRenderer.class)
public abstract class VulkrowRenderScaleLevelM {
    @ModifyArg(method = {"initOutline", "initTransparency", "resize"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/PostChain;resize(II)V"), index = 0)
    private int vulkrow$chainW(int w) {
        return TemporalRuntime.chainWidth(w);
    }

    @ModifyArg(method = {"initOutline", "initTransparency", "resize"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/PostChain;resize(II)V"), index = 1)
    private int vulkrow$chainH(int h) {
        return TemporalRuntime.chainHeight(h);
    }
}
