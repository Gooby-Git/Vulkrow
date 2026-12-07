// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   MixinTheEndPortalRenderer.java (cancel the portal shader draw at HEAD while a pack is in use; entitySolid quads of
//   END_PORTAL_LOCATION with the renderer's getOffsetUp / getOffsetDown, which the gateway renderer overrides).
// Modified by Vulkrow contributors ((c), 2026-12-04): gated on the pack world pass bit; the quads come
//   from EndPortalQuads; frameTimeCounter from Vulkrow's port of Iris's SystemTimeUniforms timer; require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.elemore.vulkrow.shaderpack.iris.uniforms.SystemTimeUniforms;
import dev.elemore.vulkrow.shaderpack.runtime.EndPortalQuads;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.TheEndPortalRenderer;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vulkrow (c): while the pack's world pass runs, end portals and gateways are drawn as Iris draws them: an
 * entitySolid quad per visible face inside the block-entity phase (gbuffers_block + blockEntityId), not the vanilla
 * rendertype_end_portal / end_gateway shader (which Iris leaves to vanilla and never reaches the pack).
 */
@Mixin(TheEndPortalRenderer.class)
public abstract class VulkrowEndPortalM {
    @Unique private static final Direction[] VULKROW_DIRS = Direction.values();

    @Shadow
    protected abstract float getOffsetUp();

    @Shadow
    protected abstract float getOffsetDown();

    @Inject(method = "render(Lnet/minecraft/world/level/block/entity/TheEndPortalBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("HEAD"), cancellable = true, require = 0)
    private void vulkrow$packPortal(TheEndPortalBlockEntity be, float partial, PoseStack poseStack, MultiBufferSource buffers, int light,
                                 int overlay, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0)
            return;
        ci.cancel();
        VertexConsumer vc = buffers.getBuffer(RenderType.entitySolid(TheEndPortalRenderer.END_PORTAL_LOCATION));
        PoseStack.Pose pose = poseStack.last();
        EndPortalQuads.emit(getOffsetUp(), getOffsetDown(), EndPortalQuads.progress(SystemTimeUniforms.TIMER.getFrameTimeCounter()),
                d -> be.shouldRenderFace(VULKROW_DIRS[d]),
                (x, y, z, u, v, nx, ny, nz) -> vc.addVertex(pose, x, y, z)
                        .setColor(EndPortalQuads.RED, EndPortalQuads.GREEN, EndPortalQuads.BLUE, 1.0f)
                        .setUv(u, v).setOverlay(overlay).setLight(light).setNormal(pose, nx, ny, nz));
    }
}
