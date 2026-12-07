// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinEntityRenderer.java (minecraft:name_tag from the getViewYRot call in renderNameTag, the
//   previous entity id restored at RETURN).
// Modified by Vulkrow contributors (2026-12-04): DrawIds instead of CapturedRenderingState, world pass gate;
//   require = 0.
package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.renderer.entity.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: name tags carry entityId minecraft:name_tag (text vertices are recorded too). */
@Mixin(EntityRenderer.class)
public abstract class VulkrowNameTagIdM {
    @Unique private int vulkrow$lastId = -100;

    @Inject(method = "renderNameTag", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getViewYRot(F)F"), require = 0)
    private void vulkrow$nameTagBegin(CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.entityIds == null)
            return;
        vulkrow$lastId = DrawIds.entity;
        DrawIds.setEntity(DrawIds.entityId("minecraft:name_tag"));
    }

    @Inject(method = "renderNameTag", at = @At("RETURN"), require = 0)
    private void vulkrow$nameTagEnd(CallbackInfo ci) {
        if (vulkrow$lastId != -100) {
            DrawIds.setEntity(vulkrow$lastId);
            vulkrow$lastId = -100;
        }
    }
}
