package net.vulkanmod.mixin.render.particle;

import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.LightTexture;
import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Queue;

/**
 * Vulkrow (rc3r2): {@code -Dvulkrow.particleStats=true} logs once a second
 * {@code [vulkrow-particles] particles=N batches=B render avg=X ms max=Y ms over F frames}, measured around vanilla's
 * ParticleEngine.render (one buffer, one upload and one draw per non-empty ParticleRenderType; Vulkrow's
 * SingleQuadParticleM writes the 4 vertices directly and culls by section visibility). For the Phase 2 storm /
 * explosion scenes. HEAD / RETURN injects only, so other mods' injectors into render() are untouched; off = one
 * static boolean test per frame.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineStatsM {
    @Unique private static final boolean VULKROW_STATS = Boolean.getBoolean("vulkrow.particleStats");
    @Unique private static long vulkrow$t0, vulkrow$windowStart, vulkrow$sumNs, vulkrow$maxNs, vulkrow$particles, vulkrow$batches;
    @Unique private static int vulkrow$frames;

    @Shadow @Final private Map<ParticleRenderType, Queue<Particle>> particles;

    @Inject(method = "render", at = @At("HEAD"))
    private void vulkrow$statsBegin(LightTexture lightTexture, Camera camera, float f, CallbackInfo ci) {
        if (!VULKROW_STATS) return;
        long n = 0, b = 0;
        for (Queue<Particle> q : this.particles.values()) {
            if (q != null && !q.isEmpty()) {
                n += q.size();
                b++;
            }
        }
        vulkrow$particles += n;
        vulkrow$batches += b;
        vulkrow$t0 = System.nanoTime();
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void vulkrow$statsEnd(LightTexture lightTexture, Camera camera, float f, CallbackInfo ci) {
        if (!VULKROW_STATS) return;
        long now = System.nanoTime(), dt = now - vulkrow$t0;
        vulkrow$sumNs += dt;
        vulkrow$maxNs = Math.max(vulkrow$maxNs, dt);
        vulkrow$frames++;
        if (vulkrow$windowStart == 0) vulkrow$windowStart = now;
        if (now - vulkrow$windowStart >= 1_000_000_000L) {
            Initializer.LOGGER.info("[vulkrow-particles] particles={} batches={} render avg={} ms max={} ms over {} frames",
                    vulkrow$particles / vulkrow$frames, vulkrow$batches / vulkrow$frames,
                    String.format("%.3f", vulkrow$sumNs / 1e6 / vulkrow$frames), String.format("%.3f", vulkrow$maxNs / 1e6), vulkrow$frames);
            vulkrow$windowStart = now;
            vulkrow$sumNs = vulkrow$maxNs = vulkrow$particles = vulkrow$batches = 0;
            vulkrow$frames = 0;
        }
    }
}
