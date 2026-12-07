package net.vulkanmod.mixin.render;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.PackRuntime;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vulkrow: observe-only weather context for the world pass. Rain and snow are drawn with the PARTICLE core shader,
 * so the shader name alone cannot tell gbuffers_weather from gbuffers_textured; draws inside renderSnowAndRain are class
 * weather. require = 0; if a HEAD cancel skips RETURN, the world pass resets the flag at END.
 * a pack's {@code weather=false} skips renderSnowAndRain while its frame is active, and
 * {@code weather=<x> false} makes tickRain see ParticleStatus.MINIMAL (no splash particles), as Iris does.
 */
@Mixin(value = LevelRenderer.class, priority = 1500)
public abstract class VulkrowWeatherContextM {
    @Inject(method = "renderSnowAndRain(Lnet/minecraft/client/renderer/LightTexture;FDDD)V", at = @At("HEAD"), require = 0, cancellable = true)
    private void vulkrow$weatherHead(LightTexture lt, float partial, double x, double y, double z, CallbackInfo ci) {
        if (PackRuntime.skipWeather()) {
            ci.cancel();
            return;
        }
        if ((Substitution.HOOK & Substitution.WORLD) != 0)
            DrawIds.weather = true;
    }

    @Inject(method = "renderSnowAndRain(Lnet/minecraft/client/renderer/LightTexture;FDDD)V", at = @At("RETURN"), require = 0)
    private void vulkrow$weatherReturn(LightTexture lt, float partial, double x, double y, double z, CallbackInfo ci) {
        DrawIds.weather = false;
    }

    /**
     * right after renderLevel's FogRenderer.levelFogColor(): this frame's fog colour for the
     * pack's fogColor / gl_Fog colour (Iris reads them PER_FRAME at program binds, all after this point). Here rather than in a
     * mixin of its own so the pack-reference count of packDefaultOffTest stays (one volatile read when the pack is off).
     */
    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/FogRenderer;levelFogColor()V", shift = At.Shift.AFTER), require = 0)
    private void vulkrow$levelFogColor(CallbackInfo ci) {
        PackRuntime.onLevelFogColor();
    }

    @ModifyExpressionValue(method = "tickRain(Lnet/minecraft/client/Camera;)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;", ordinal = 1), require = 0)
    private Object vulkrow$rainParticles(Object status) {
        return PackRuntime.skipRainParticles() ? ParticleStatus.MINIMAL : status;
    }
}
