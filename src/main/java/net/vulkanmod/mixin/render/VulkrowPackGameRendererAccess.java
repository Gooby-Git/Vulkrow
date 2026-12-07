package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** what the pack's hand step needs from GameRenderer (Iris GameRendererAccessor equivalents) */
@Mixin(GameRenderer.class)
public interface VulkrowPackGameRendererAccess {
    @Invoker("bobHurt")
    void vulkrow$bobHurt(PoseStack poseStack, float partialTick);

    @Invoker("bobView")
    void vulkrow$bobView(PoseStack poseStack, float partialTick);

    @Invoker("getFov")
    double vulkrow$getFov(Camera camera, float partialTick, boolean useFovSetting);

    @Accessor("renderHand")
    boolean vulkrow$renderHand();

    @Accessor("panoramicMode")
    boolean vulkrow$panoramicMode();
}
