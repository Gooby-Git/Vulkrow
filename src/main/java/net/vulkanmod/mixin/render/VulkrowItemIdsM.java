// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinItemRenderer.java (item id at render HEAD: a BlockItem (not a SolidBucketItem) gives blockEntityId 1 and the block's default-state id, 0 when unmapped; any other item its item.properties id; item 0 and the previous block entity at RETURN).
// Modified by Vulkrow contributors (2026-12-04): writes DrawIds instead of CapturedRenderingState, gated on
//   the world pass bit (Iris: item / entity map loaded); require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.PackBlockStates;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SolidBucketItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: currentRenderedItemId of items (hand, dropped, frames, mobs' held items). */
@Mixin(value = ItemRenderer.class, priority = 1010)
public abstract class VulkrowItemIdsM {
    private static final String RENDER = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V";

    @Unique private int vulkrow$previousBe;

    @Inject(method = RENDER, at = @At("HEAD"), require = 0)
    private void vulkrow$itemBegin(ItemStack stack, ItemDisplayContext ctx, boolean left, PoseStack ps, MultiBufferSource buffers, int light,
                                int overlay, BakedModel model, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.itemIds == null)
            return;
        if (stack.getItem() instanceof BlockItem bi && !(stack.getItem() instanceof SolidBucketItem)) {
            vulkrow$previousBe = DrawIds.blockEntity;
            DrawIds.setBlockEntity(1);
            int id = PackBlockStates.id(bi.getBlock().defaultBlockState());
            DrawIds.setItem(id == -1 ? 0 : id); // Iris getOrDefault(defaultBlockState, 0)
        } else
            DrawIds.setItem(DrawIds.itemId(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()));
    }

    @Inject(method = RENDER, at = @At("RETURN"), require = 0)
    private void vulkrow$itemEnd(ItemStack stack, ItemDisplayContext ctx, boolean left, PoseStack ps, MultiBufferSource buffers, int light,
                              int overlay, BakedModel model, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0)
            return;
        DrawIds.setItem(0);
        DrawIds.setBlockEntity(vulkrow$previousBe);
        vulkrow$previousBe = 0;
    }
}
