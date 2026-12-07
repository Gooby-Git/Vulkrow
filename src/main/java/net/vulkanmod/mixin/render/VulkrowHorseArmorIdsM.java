// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinHorseArmorLayer.java (same injection points).
// Modified by Vulkrow contributors (2026-12-04): bodies in dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds
//   (DrawIds instead of CapturedRenderingState, world pass gate); require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.IrisLayerIds;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.HorseArmorLayer;
import net.minecraft.world.entity.animal.horse.Horse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: see IrisLayerIds. */
@Mixin(HorseArmorLayer.class)
public abstract class VulkrowHorseArmorIdsM {
    private static final String RENDER = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/animal/horse/Horse;FFFFFF)V";

    @Inject(method = RENDER, at = @At("HEAD"), require = 0)
    private void vulkrow$idBegin(PoseStack ps, MultiBufferSource buffers, int light, Horse entity, float a, float b, float c, float d,
                              float e, float f, CallbackInfo ci) {
        IrisLayerIds.horseArmor(entity);
    }

    @Inject(method = RENDER, at = @At("TAIL"), require = 0)
    private void vulkrow$idEnd(CallbackInfo ci) {
        IrisLayerIds.itemEnd();
    }
}
