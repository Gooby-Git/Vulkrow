// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/sky/
//   MixinOptions_CloudsOverride.java.
// Modified by Vulkrow contributors: the setting comes from PackRuntime.cloudsOverride; require = 0.
package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.PackRuntime;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * a shader pack's {@code clouds=off|fast|fancy} replaces the player's cloud mode while the pack is in
 * use (render distance 4 or more, as vanilla draws no clouds below), as Iris does; VulkanMod's CloudRenderer reads
 * getCloudsType. Priority 1010 as Iris (after mods that overwrite getCloudsType).
 */
@Mixin(value = Options.class, priority = 1010)
public abstract class VulkrowPackCloudsM {
    @Shadow
    @Final
    private OptionInstance<Integer> renderDistance;

    @Inject(method = "getCloudsType", at = @At("HEAD"), cancellable = true, require = 0)
    private void vulkrow$packClouds(CallbackInfoReturnable<CloudStatus> cir) {
        CloudStatus s = PackRuntime.cloudsOverride(renderDistance.get());
        if (s != null)
            cir.setReturnValue(s);
    }
}
