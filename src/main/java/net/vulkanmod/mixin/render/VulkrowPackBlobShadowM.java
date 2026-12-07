package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelReader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * vanilla's round entity blob shadows are not drawn while a pack with a shadow pass renders the world (Iris
 * IrisRenderingPipeline.shouldDisableVanillaEntityShadows = shadowRenderer != null; MixinEntityRenderDispatcher).
 */
@Mixin(value = EntityRenderDispatcher.class, priority = 1500)
public abstract class VulkrowPackBlobShadowM {
    @Inject(method = "renderShadow", at = @At("HEAD"), cancellable = true)
    private static void vulkrow$packBlobShadow(PoseStack poseStack, MultiBufferSource buffers, Entity entity, float opacity, float partialTick,
                                            LevelReader level, float radius, CallbackInfo ci) {
        if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.skipBlobShadows())
            ci.cancel();
    }
}
