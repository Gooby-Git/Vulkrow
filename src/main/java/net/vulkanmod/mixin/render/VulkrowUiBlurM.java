package net.vulkanmod.mixin.render;

import net.minecraft.client.renderer.GameRenderer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.PostChain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * the 1.21 menu blur (Screen.renderBlurredBackground -> processBlurEffect) blurs the main target in place and
 * expects world + HUD in it. On a split frame the UI is composited first (MainFrame.collapseUi) and the rest of the GUI
 * draws on the scene colour, so the blur reads exactly what the direct path gives it. The caller flushed its GUI batch
 * (Screen.renderBlurredBackground runs between flushes).
 */
@Mixin(GameRenderer.class)
public abstract class VulkrowUiBlurM {
    @Shadow
    private PostChain blurEffect;

    @Inject(method = "processBlurEffect", at = @At("HEAD"))
    private void vulkrow$uiCollapse(float partialTick, CallbackInfo ci) {
        // only when the blur will run (vanilla: blurEffect present and blurriness >= 1); a no-op call keeps the split
        if (this.blurEffect == null || Minecraft.getInstance().options.getMenuBackgroundBlurriness() < 1)
            return;
        if (DefaultMainPass.frameOnGraph && Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp)
            dmp.collapseUi();
    }
}
