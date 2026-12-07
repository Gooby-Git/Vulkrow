package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import dev.elemore.vulkrow.shaderpack.runtime.PhaseRenderType;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.SequencedMap;

/**
 * Vulkrow: the block-entity phase wrapper (PhaseRenderType) keeps vanilla's fixed-buffer batching. The wrapper of a
 * fixed type gets a fixed buffer of its own in the same source (registered by PhaseRenderType.companion through this
 * accessor) and is flushed right after the wrapped type's own flush. Inert with the pack off: the wrapper only exists under
 * the world-pass bit, and {@link PhaseRenderType#afterEndBatch} returns at once while no companion exists.
 */
@Mixin(MultiBufferSource.BufferSource.class)
public abstract class VulkrowBufferSourceM implements PhaseRenderType.FixedBuffers {

    @Shadow
    @Final
    protected SequencedMap<RenderType, ByteBufferBuilder> fixedBuffers;

    @Override
    public SequencedMap<RenderType, ByteBufferBuilder> vulkrow$fixedBuffers() {
        return fixedBuffers;
    }

    @Inject(method = "endBatch(Lnet/minecraft/client/renderer/RenderType;)V", at = @At("TAIL"))
    private void vulkrow$flushPhaseCompanion(RenderType renderType, CallbackInfo ci) {
        PhaseRenderType.afterEndBatch((MultiBufferSource.BufferSource) (Object) this, renderType);
    }
}
