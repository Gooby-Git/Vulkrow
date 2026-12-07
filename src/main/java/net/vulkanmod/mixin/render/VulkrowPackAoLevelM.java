package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.PackMeshSettings;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * a shader pack's {@code const float ambientOcclusionLevel} scales the smooth-lighting
 * occlusion every mesher reads from BlockState.getShadeBrightness: {@code 1 - level x (1 - v)}. Behaviour derived from
 * Iris 1.21.1 MixinBlockStateBehavior (12ea3bf1, LGPL-3.0, read only; same injection point and priority 990 so mods that
 * redirect the method still apply after it). Only while sections are meshed in the pack format
 * ({@link PackMeshSettings#active}).
 */
@Mixin(value = BlockBehaviour.BlockStateBase.class, priority = 990)
public abstract class VulkrowPackAoLevelM {
    @Inject(method = "getShadeBrightness", at = @At("RETURN"), cancellable = true)
    private void vulkrow$packAoLevel(BlockGetter level, BlockPos pos, CallbackInfoReturnable<Float> cir) {
        PackMeshSettings s = PackMeshSettings.active();
        if (s != null) // applied at level 1.0 too, as Iris does: 1 - (1 - 0.2F) is 0.19999999F, not 0.2F
            cir.setReturnValue(PackMeshSettings.aoApplied(cir.getReturnValue(), s.aoLevel));
    }
}
