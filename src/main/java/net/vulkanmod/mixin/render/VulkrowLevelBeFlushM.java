package net.vulkanmod.mixin.render;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.elemore.vulkrow.shaderpack.runtime.PhaseRenderType;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vulkrow: LevelRenderer.renderLevel's own explicit flushes (bufferSource.endBatch(Sheets.bedSheet()), chest, sign,
 * shulker, banner ... 1.21.1 lines 1042-1103, all before translucent terrain = before the pack's deferred) also flush the
 * block-entity phase companion of the flushed type. VulkrowBufferSourceM's TAIL inject on BufferSource.endBatch(RenderType) does
 * the same, but a BufferSource SUBCLASS that overrides endBatch(RenderType) without calling super never reaches it:
 * ImmediatelyFast's BatchableBufferSource (the level's bufferSource in the VulkanTesting clone) draws through its own drawDirect.
 * There the companions waited for the final endBatch() after translucent terrain: beds / chests / signs / shulker boxes /
 * banner patterns went through gbuffers_block_translucent AFTER deferred, missing from depthtex0 and colortex at deferred
 * (Complementary's SSAO lit the ground under them, gate probe block-entities). A second flush of the same companion (vanilla
 * source: TAIL inject and this wrap both run) finds no started builder and draws nothing.
 */
@Mixin(LevelRenderer.class)
public abstract class VulkrowLevelBeFlushM {
    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;endBatch(Lnet/minecraft/client/renderer/RenderType;)V"),
            require = 0)
    private void vulkrow$flushBeCompanion(MultiBufferSource.BufferSource source, RenderType type, Operation<Void> original) {
        original.call(source, type);
        PhaseRenderType.afterEndBatch(source, type);
    }
}
