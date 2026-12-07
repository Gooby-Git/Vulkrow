package net.vulkanmod.mixin.render.light;

import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * the first-person hand takes the held light as its block-light floor (No-RT light apply only; vanilla lights the
 * hand with the light at the player and never with what it holds). Changes only the packed light argument.
 */
@Mixin(GameRenderer.class)
abstract class VulkrowHeldLightHandM {
    @ModifyArg(method = "renderItemInHand", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ItemInHandRenderer;renderHandsWithItems(FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/player/LocalPlayer;I)V"), index = 4)
    private int vulkrow$heldLight(int packed) {
        return dev.elemore.vulkrow.nav.light.HeldLight.handLight(packed);
    }
}
