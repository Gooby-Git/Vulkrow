package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.PackRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * vanilla's in-water screen overlay (water.png at 10 % over the view) is not drawn while a shader pack frame is
 * active unless the pack sets {@code underwaterOverlay=true} (Iris PackDirectives default false). Priority 1500 (mixin rules).
 */
@Mixin(value = ScreenEffectRenderer.class, priority = 1500)
public abstract class VulkrowUnderwaterOverlayM {
    @Inject(method = "renderWater", at = @At("HEAD"), cancellable = true)
    private static void vulkrow$underwaterOverlay(Minecraft minecraft, PoseStack poseStack, CallbackInfo ci) {
        if (PackRuntime.skipUnderwaterOverlay())
            ci.cancel();
    }
}
