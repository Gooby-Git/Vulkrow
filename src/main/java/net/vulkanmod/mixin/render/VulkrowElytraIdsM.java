// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinElytraLayer.java (same injection points).
// Modified by Vulkrow contributors (2026-12-04): bodies in dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds
//   (DrawIds instead of CapturedRenderingState, world pass gate); require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.ElytraLayer;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: see IrisLayerIds. */
@Mixin(ElytraLayer.class)
public abstract class VulkrowElytraIdsM {
    private static final String RENDER = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;FFFFFF)V";

    @Inject(method = RENDER, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V"), require = 0)
    private void vulkrow$idBegin(PoseStack ps, MultiBufferSource buffers, int light, LivingEntity entity, float a, float b, float c, float d,
                              float e, float f, CallbackInfo ci) {
        IrisLayerIds.elytra(entity);
    }

    @Inject(method = RENDER, at = @At("RETURN"), require = 0)
    private void vulkrow$idEnd(CallbackInfo ci) {
        IrisLayerIds.itemEnd();
    }
}
