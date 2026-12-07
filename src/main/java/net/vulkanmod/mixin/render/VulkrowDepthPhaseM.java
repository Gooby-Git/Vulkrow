package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.gpu.depth.DepthPhase;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * the reversed-Z world phase (gpu.depth.DepthPhase): from GameRenderer.renderLevel's first draw (the level's
 * own depth clear included) to its return (after the hand and its depth clear). The GUI's depth clear in
 * GameRenderer.render comes after the return and stays standard. Does nothing on a standard launch or with a shader pack.
 * Priority 500: the HEAD hook runs before other mods' renderLevel HEAD draws (their RETURN draws may follow ours: standard).
 */
@Mixin(value = GameRenderer.class, priority = 500)
public abstract class VulkrowDepthPhaseM {
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void vulkrow$depthPhaseBegin(DeltaTracker deltaTracker, CallbackInfo ci) {
        DepthPhase.beginWorld();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void vulkrow$depthPhaseEnd(DeltaTracker deltaTracker, CallbackInfo ci) {
        DepthPhase.endWorld();
    }
}
