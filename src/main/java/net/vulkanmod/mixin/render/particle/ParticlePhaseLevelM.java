package net.vulkanmod.mixin.render.particle;

import dev.elemore.vulkrow.shaderpack.runtime.ParticlePhase;
import dev.elemore.vulkrow.shaderpack.runtime.PackRuntime;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * the early particle call of a MIXED / BEFORE shader pack, at the point vanilla starts the
 * entities (its model-view stack already holds the camera rotation there, as the particle shader needs). Without a pack
 * world frame {@link PackRuntime#beforeEntityParticles} only resets the phase. RETURN resets it for anything drawn
 * outside the world pass.
 */
@Mixin(LevelRenderer.class)
public abstract class ParticlePhaseLevelM {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;entitiesForRendering()Ljava/lang/Iterable;"))
    private void vulkrow$earlyParticles(DeltaTracker deltaTracker, boolean bl, Camera camera, GameRenderer gameRenderer, LightTexture lightTexture,
                                     Matrix4f matrix4f, Matrix4f matrix4f2, CallbackInfo ci) {
        PackRuntime.beforeEntityParticles(() -> {
            minecraft.getProfiler().push("vulkrow_opaque_particles");
            minecraft.particleEngine.render(lightTexture, camera, deltaTracker.getGameTimeDeltaPartialTick(false));
            minecraft.getProfiler().pop();
        });
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void vulkrow$resetParticlePhase(DeltaTracker deltaTracker, boolean bl, Camera camera, GameRenderer gameRenderer, LightTexture lightTexture,
                                         Matrix4f matrix4f, Matrix4f matrix4f2, CallbackInfo ci) {
        ParticlePhase.current = ParticlePhase.Phase.EVERYTHING;
    }
}
