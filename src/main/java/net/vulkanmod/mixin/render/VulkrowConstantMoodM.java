// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   MixinBiomeAmbientSoundsHandler.java (constantMoodiness: sky light > 0 subtracts light / maxLight x 0.001, else
//   (block light - 1) / tickDelay, clamped to [0, 1], at the mood lambda's first getBrightness) and MixinLocalPlayer.java
//   (read through the player's BiomeAmbientSoundsHandler).
// Modified by Vulkrow contributors (2026-12-04): the value is published to ConstantMood with its player
//   instead of an accessor interface on LocalPlayer.
package net.vulkanmod.mixin.render;

import com.llamalad7.mixinextras.sugar.Local;
import dev.elemore.vulkrow.shaderpack.runtime.ConstantMood;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.BiomeAmbientSoundsHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.AmbientMoodSettings;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vulkrow: Iris's constantMood (see ConstantMood). require = 0: a mod replacing the lambda only loses the value (0). */
@Mixin(BiomeAmbientSoundsHandler.class)
public abstract class VulkrowConstantMoodM {
    @Shadow @Final private LocalPlayer player;

    @Unique private float vulkrow$constantMoodiness;

    @Inject(method = "method_26271(Lnet/minecraft/world/level/biome/AmbientMoodSettings;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBrightness(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I", ordinal = 0),
            require = 0)
    private void vulkrow$constantMood(AmbientMoodSettings settings, CallbackInfo ci, @Local BlockPos blockPos) {
        int j = this.player.level().getBrightness(LightLayer.SKY, blockPos);
        if (j > 0)
            this.vulkrow$constantMoodiness -= (float) j / (float) this.player.level().getMaxLightLevel() * 0.001F;
        else
            this.vulkrow$constantMoodiness -= (float) (this.player.level().getBrightness(LightLayer.BLOCK, blockPos) - 1) / (float) settings.getTickDelay();
        this.vulkrow$constantMoodiness = Mth.clamp(this.vulkrow$constantMoodiness, 0.0f, 1.0f);
        ConstantMood.owner = this.player;
        ConstantMood.value = this.vulkrow$constantMoodiness;
    }
}
