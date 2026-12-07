package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.config.VulkrowOptions;
import dev.elemore.vulkrow.telemetry.TelemetryOverlay;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * HUD options: the vignette switch and the Telemetry overlay (was the FPS counter).
 * Priority 1500 so pack mods' injectors at the default 1000 run first.
 */
@Mixin(value = Gui.class, priority = 1500)
public abstract class VulkrowHudM {
    @Shadow @Final private DebugScreenOverlay debugOverlay;

    /**
     * enableVignette = false: vanilla's vignette (and its world border tint) is not drawn. Nor while a shader
     * pack frame is active and the pack does not set {@code vignette=true} (Iris default). The skipped method's tail
     * leaves depth test on and the default blend function; restore them as Iris does.
     */
    @Inject(method = "renderVignette", at = @At("HEAD"), cancellable = true)
    private void vulkrow$vignette(GuiGraphics guiGraphics, Entity entity, CallbackInfo ci) {
        if (!VulkrowOptions.vignette() || dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.skipVignette()) {
            com.mojang.blaze3d.systems.RenderSystem.enableDepthTest();
            com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc();
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void vulkrow$telemetry(GuiGraphics guiGraphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        TelemetryOverlay.render(guiGraphics, this.debugOverlay.showDebugScreen());
    }
}
