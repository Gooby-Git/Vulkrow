// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinHumanoidArmorLayer and helpers/EntityState.java (item id of the armor piece from copyPropertiesTo, 0 at renderArmorPiece TAIL; trim_<material asset name> interposed around renderTrim).
// Modified by Vulkrow contributors (2026-12-04): writes DrawIds instead of CapturedRenderingState, gated on
//   the world pass bit (Iris: item / entity map loaded); require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.armortrim.ArmorTrim;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: currentRenderedItemId of worn armor and its trim. */
@Mixin(HumanoidArmorLayer.class)
public abstract class VulkrowArmorIdsM {
    private static final String PIECE = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;)V";
    private static final String TRIM = "renderTrim(Lnet/minecraft/core/Holder;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/item/armortrim/ArmorTrim;Lnet/minecraft/client/model/HumanoidModel;Z)V";

    @Inject(method = PIECE, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/HumanoidModel;copyPropertiesTo(Lnet/minecraft/client/model/HumanoidModel;)V"), require = 0)
    private void vulkrow$armorBegin(PoseStack ps, MultiBufferSource buffers, LivingEntity entity, EquipmentSlot slot, int light, HumanoidModel<?> model, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.itemIds == null)
            return;
        // Iris reads the ArmorItem local; it is the item in this slot (vanilla's instanceof check just passed)
        DrawIds.setItem(DrawIds.itemId(BuiltInRegistries.ITEM.getKey(entity.getItemBySlot(slot).getItem()).toString()));
    }

    @Inject(method = PIECE, at = @At("TAIL"), require = 0)
    private void vulkrow$armorEnd(PoseStack ps, MultiBufferSource buffers, LivingEntity entity, EquipmentSlot slot, int light, HumanoidModel<?> model, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) != 0)
            DrawIds.setItem(0);
    }

    @Inject(method = TRIM, at = @At("HEAD"), require = 0)
    private void vulkrow$trimBegin(Holder<ArmorMaterial> material, PoseStack ps, MultiBufferSource buffers, int light, ArmorTrim trim, HumanoidModel<?> model,
                                boolean inner, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.itemIds == null)
            return;
        DrawIds.interposeItem(DrawIds.itemId("minecraft:trim_" + trim.material().value().assetName()));
    }

    @Inject(method = TRIM, at = @At("TAIL"), require = 0)
    private void vulkrow$trimEnd(Holder<ArmorMaterial> material, PoseStack ps, MultiBufferSource buffers, int light, ArmorTrim trim, HumanoidModel<?> model,
                              boolean inner, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) != 0)
            DrawIds.restoreItem();
    }
}
