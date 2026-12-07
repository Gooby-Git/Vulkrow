// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinEnderDragonRenderer.java (same injection points).
// Modified by Vulkrow contributors (2026-12-04): bodies in dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds
//   (DrawIds instead of CapturedRenderingState, world pass gate); require = 0.
package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds;
import net.minecraft.client.renderer.entity.EnderDragonRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: see IrisLayerIds. */
@Mixin(EnderDragonRenderer.class)
public abstract class VulkrowCrystalBeamIdsM {
    @Inject(method = "renderCrystalBeams", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V"), require = 0)
    private static void vulkrow$idBegin(CallbackInfo ci) {
        IrisLayerIds.beamBegin();
    }

    @Inject(method = "renderCrystalBeams", at = @At("RETURN"), require = 0)
    private static void vulkrow$idEnd(CallbackInfo ci) {
        IrisLayerIds.beamEnd();
    }
}
