package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** vanilla's per-entity render (position lerp + dispatcher) for the pack's shadow casters */
@Mixin(LevelRenderer.class)
public interface VulkrowPackLevelRendererAccess {
    @Invoker("renderEntity")
    void vulkrow$renderEntity(Entity entity, double camX, double camY, double camZ, float partialTick, PoseStack poseStack,
                           MultiBufferSource bufferSource);
}
