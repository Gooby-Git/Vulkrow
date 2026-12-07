package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.NonCullingFrustum;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * a pack's {@code frustum.culling=false} (BSL World Curvature) also draws entities outside the camera
 * frustum, as Iris does by swapping LevelRenderer.cullingFrustum for its NonCullingFrustum at renderLevel HEAD. Vulkrow changes only
 * the frustum the main pass's EntityRenderDispatcher.shouldRender call receives (terrain and block entities follow SectionGraph's
 * noFrustum switch; VulkanMod's own VFrustum keeps the real camera frustum for everything else). require = 0: a mod that rewrites
 * the entity loop keeps vanilla culling.
 */
@Mixin(LevelRenderer.class)
public abstract class VulkrowPackEntityFrustumM {
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z"),
            index = 1, require = 0)
    private Frustum vulkrow$packEntityFrustum(Frustum frustum) {
        return NonCullingFrustum.of(frustum);
    }
}
