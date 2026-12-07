// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinBlockEntityRenderDispatcher.java (block entity id = the state's block.properties id, -1 when
//   unmapped, set at the isValid check; 0 after tryRender).
// Modified by Vulkrow contributors (2026-12-04): writes DrawIds, ids from PackBlockStates, gated on the world
//   pass bit; no buffer-source wrapping; require = 0.
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.PackBlockStates;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: the captured block entity id (DrawIds) with Iris semantics; the BLOCK_ENTITIES phase wrapper. */
@Mixin(value = BlockEntityRenderDispatcher.class, priority = 1500)
public abstract class VulkrowBlockEntityIdsM {
    private static final String RENDER = "render(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V";

    @Inject(method = RENDER, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/BlockEntityType;isValid(Lnet/minecraft/world/level/block/state/BlockState;)Z"), require = 0)
    private void vulkrow$blockEntityBegin(BlockEntity be, float partial, PoseStack poseStack, MultiBufferSource buffers, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) != 0 && DrawIds.entityIds != null)
            DrawIds.setBlockEntity(PackBlockStates.id(be.getBlockState())); // -1 when unmapped (Iris getOrDefault(state, -1))
    }

    /**
     * Iris MixinBlockEntityRenderDispatcher.iris$wrapBufferSource: the last point before the source is captured by the
     * tryRender lambda. The wrapped types set DrawIds.phase at their draw (vanilla flushes them later, with the entities).
     */
    @ModifyVariable(method = RENDER, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/BlockEntityType;isValid(Lnet/minecraft/world/level/block/state/BlockState;)Z"),
            argsOnly = true, require = 0)
    private MultiBufferSource vulkrow$blockEntityPhase(MultiBufferSource buffers) {
        return (Substitution.HOOK & Substitution.WORLD) != 0 ? dev.elemore.vulkrow.shaderpack.runtime.PhaseRenderType.blockEntities(buffers) : buffers;
    }

    @Inject(method = RENDER, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;tryRender(Lnet/minecraft/world/level/block/entity/BlockEntity;Ljava/lang/Runnable;)V",
            shift = At.Shift.AFTER), require = 0)
    private void vulkrow$blockEntityEnd(BlockEntity be, float partial, PoseStack poseStack, MultiBufferSource buffers, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) != 0)
            DrawIds.setBlockEntity(0);
    }
}
