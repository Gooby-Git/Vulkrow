package net.vulkanmod.mixin.render;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * the UI split point (MainGraph ui.color). With the split planned (a consumer needs a UI-free
 * world picture), the GUI from the hotbar layer on draws into ui.color. Everything drawn before stays in the world picture:
 * the confusion overlay and the totem animation (GameRenderer), BEFORE_HUD api hooks, and Gui's camera overlays (vignette,
 * pumpkin, powder snow, spyglass, portal) and crosshair, whose blends read the world under them (vignette multiplies it,
 * the crosshair inverts it), so they render exactly as on the direct path. A frame that never reaches this layer (title screen,
 * a mod that replaces the hotbar layer) stays on the direct path; F1 splits at Gui.render TAIL instead. Priority 1500: after other mods' HEAD
 * injectors at 1000 (a HUD mod drawing there lands in the world picture, as its geometry was queued before ours).
 */
@Mixin(value = Gui.class, priority = 1500)
public abstract class VulkrowUiSplitM {
    @Inject(method = "renderHotbarAndDecorations", at = @At("HEAD"))
    private void vulkrow$uiSplit(GuiGraphics guiGraphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        if (!DefaultMainPass.frameOnGraph || !(Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp))
            return;
        if (!dmp.uiSplitAhead())
            return; // direct path: no extra flush (batching order unchanged)
        guiGraphics.flush(); // what is queued so far belongs to the world picture
        dmp.splitUi();
    }

    /**
     * F1 (hideGui) skips renderHotbarAndDecorations, so the split above is never reached and frame generation would
     * duplicate. Gui.render still runs with a level: split at its TAIL (the world picture holds everything drawn so far;
     * toasts, overlays and screens that follow land in ui.color). Nothing changes when the split is not planned or already done.
     */
    @Inject(method = "render", at = @At("TAIL"))
    private void vulkrow$uiSplitHidden(GuiGraphics guiGraphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        if (!net.minecraft.client.Minecraft.getInstance().options.hideGui
                || !DefaultMainPass.frameOnGraph || !(Renderer.getInstance().getMainPass() instanceof DefaultMainPass dmp))
            return;
        if (!dmp.uiSplitAhead())
            return;
        guiGraphics.flush();
        dmp.splitUi();
    }
}
