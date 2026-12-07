// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/sky/
//   MixinLevelRenderer_SunMoonToggle.java (sun / moon / sky disc / sunrise / horizon / stars wraps; the weather parts are
//   VulkrowWeatherContextM); the sun-path tilt of common/src/main/java/net/irisshaders/iris/mixin/
//   MixinLevelRenderer.java (iris$renderSky$tiltSun).
// Modified by Vulkrow contributors: the pipeline queries read PackRuntime (the pack frame active and the
// directive false), require = 0, and a skipped sun or moon still advances WorldPass's sky phase.
package net.vulkanmod.mixin.render;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import dev.elemore.vulkrow.shaderpack.runtime.PackRuntime;
import dev.elemore.vulkrow.shaderpack.runtime.WorldPass;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.level.LevelHeightAccessor;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * a shader pack's {@code sun=false}, {@code moon=false}, {@code stars=false} and {@code sky=false}
 * skip vanilla's sun quad, moon quad, stars and sky disc / sunrise fan / dark disc while the pack frame is active, as Iris does
 * (same call sites in LevelRenderer.renderSky). Every wrap is require = 0: a renderSky another mod rewrote keeps drawing.
 */
@Mixin(LevelRenderer.class)
public abstract class VulkrowPackSkyToggleM {

    @WrapOperation(method = "renderSky",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/BufferUploader;drawWithShader(Lcom/mojang/blaze3d/vertex/MeshData;)V"),
        slice = @Slice(
            from = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/LevelRenderer;SUN_LOCATION:Lnet/minecraft/resources/ResourceLocation;"),
            to = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/LevelRenderer;MOON_LOCATION:Lnet/minecraft/resources/ResourceLocation;")),
        allow = 1, require = 0)
    private void vulkrow$sun(MeshData meshData, Operation<Void> original) {
        if (PackRuntime.skipSun()) {
            meshData.close();
            WorldPass.celestialSkipped = true;
        } else
            original.call(meshData);
    }

    @WrapOperation(method = "renderSky",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/BufferUploader;drawWithShader(Lcom/mojang/blaze3d/vertex/MeshData;)V"),
        slice = @Slice(
            from = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/LevelRenderer;MOON_LOCATION:Lnet/minecraft/resources/ResourceLocation;"),
            to = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getStarBrightness(F)F")),
        allow = 1, require = 0)
    private void vulkrow$moon(MeshData meshData, Operation<Void> original) {
        if (PackRuntime.skipMoon()) {
            meshData.close();
            WorldPass.celestialSkipped = true;
        } else
            original.call(meshData);
    }

    @WrapOperation(method = "renderSky",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexBuffer;drawWithShader(Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;Lnet/minecraft/client/renderer/ShaderInstance;)V"),
        slice = @Slice(
            from = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/FogRenderer;levelFogColor()V"),
            to = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexBuffer;unbind()V", ordinal = 0)),
        allow = 1, require = 0)
    private void vulkrow$skyDisc(VertexBuffer instance, Matrix4f modelView, Matrix4f projection, ShaderInstance shader, Operation<Void> original) {
        if (!PackRuntime.skipSkyDisc())
            original.call(instance, modelView, projection, shader);
    }

    @WrapOperation(method = "renderSky", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/DimensionSpecialEffects;getSunriseColor(FF)[F"), require = 0)
    private float[] vulkrow$sunrise(DimensionSpecialEffects instance, float timeOfDay, float partialTicks, Operation<float[]> original) {
        return PackRuntime.skipSkyDisc() ? null : original.call(instance, timeOfDay, partialTicks);
    }

    @WrapOperation(method = "renderSky", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/ClientLevel$ClientLevelData;getHorizonHeight(Lnet/minecraft/world/level/LevelHeightAccessor;)D"), require = 0)
    private double vulkrow$horizon(ClientLevel.ClientLevelData instance, LevelHeightAccessor level, Operation<Double> original) {
        return PackRuntime.skipSkyDisc() ? Double.NEGATIVE_INFINITY : original.call(instance, level);
    }

    /**
     * the pack's sunPathRotation tilts vanilla's sun, moon and
     * stars about Z, between the Y -90 turn and the time-of-day X turn (Ry(-90) Rz(sunPath) Rx(time)), as the shadow light
     * (shadowLightPosition) is tilted. Without it the vanilla sun / moon quads drew on the untilted path (BSL -40: gate
     * clouds pose sun missing, sky-night moon 168 px higher than under Iris). 0 when no pack frame runs (Iris's vanilla pipeline).
     */
    @Inject(method = "renderSky", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getTimeOfDay(F)F"),
        slice = @Slice(from = @At(value = "FIELD", target = "Lcom/mojang/math/Axis;YP:Lcom/mojang/math/Axis;")), require = 0)
    private void vulkrow$tiltSun(Matrix4f modelView, Matrix4f projection, float partialTick, Camera camera, boolean foggy, Runnable fog,
                              CallbackInfo ci, @Local PoseStack poseStack) {
        float rot = PackRuntime.sunPathRotation();
        if (rot != 0f)
            poseStack.mulPose(Axis.ZP.rotationDegrees(rot));
    }

    @WrapOperation(method = "renderSky", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/ClientLevel;getStarBrightness(F)F"), require = 0)
    private float vulkrow$stars(ClientLevel instance, float partialTick, Operation<Float> original) {
        return PackRuntime.skipStars() ? -0.1f : original.call(instance, partialTick);
    }
}
