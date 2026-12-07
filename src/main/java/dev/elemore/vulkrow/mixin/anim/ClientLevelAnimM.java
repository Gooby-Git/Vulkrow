package dev.elemore.vulkrow.mixin.anim;

import dev.elemore.vulkrow.anim.AnimHooks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** a client-side block-state change starts (or ends) a block animation. Observe-only; AnimHooks returns at once while the layer is off. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelAnimM {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), require = 1)
    private void vulkrow$anim(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        AnimHooks.onBlockUpdated(pos, oldState, newState);
    }
}
