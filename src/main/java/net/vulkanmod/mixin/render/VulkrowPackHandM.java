package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.PackWorldExtras;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * under a pack world frame the hands are drawn by the pack (gbuffers_hand / gbuffers_hand_water inside the
 * level render, PackWorldExtras.drawHands): vanilla's own hand draw after the level is skipped (Iris
 * MixinGameRenderer.iris$disableVanillaHandRendering), and each pass draws only its items (Iris MixinItemInHandRenderer:
 * solid pass = not translucent block items). Priority 1500 (mixin rules).
 */
@Mixin(value = ItemInHandRenderer.class, priority = 1500)
public abstract class VulkrowPackHandM {
    @Inject(method = "renderHandsWithItems", at = @At("HEAD"), cancellable = true)
    private void vulkrow$packHands(float partialTick, PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, LocalPlayer player,
                                int light, CallbackInfo ci) {
        if (PackWorldExtras.skipVanillaHands())
            ci.cancel();
    }

    @Inject(method = "renderArmWithItem", at = @At("HEAD"), cancellable = true)
    private void vulkrow$packArm(AbstractClientPlayer player, float partialTick, float pitch, InteractionHand hand, float swing, ItemStack stack,
                              float equip, PoseStack poseStack, MultiBufferSource buffers, int light, CallbackInfo ci) {
        if (PackWorldExtras.skipArm(stack))
            ci.cancel();
    }
}
