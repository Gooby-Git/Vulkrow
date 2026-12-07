package net.vulkanmod.mixin.render.target;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.vulkanmod.gl.VkGlTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vulkrow diagnostics for RenderTarget buffer lifetimes, observe-only (HEAD injects that never cancel,
 * so every other mod's injectors into createBuffers / destroyBuffers / resize keep working):
 * <ul>
 * <li>resize storm: a target resized more than 30 times within 60 s logs ONE warning with the caller stack;</li>
 * <li>orphaned buffers: createBuffers on a target whose previous colour/depth textures were never deleted (no
 *     destroyBuffers in between, or a destroyBuffers that did not reach the GL texture delete) logs ONE warning naming
 *     the target class, the stale GL ids and the stack: the exact place where window-sized images start to leak.</li>
 * </ul>
 * Cost: a few field reads per resize/create (rare calls).
 */
@Mixin(value = RenderTarget.class, priority = 1500)
public abstract class RenderTargetLifecycleM {
    @Shadow protected int depthBufferId;
    @Shadow protected int colorTextureId;

    @Unique private long vulkrow$windowStart;
    @Unique private int vulkrow$resizes;
    @Unique private boolean vulkrow$stormLogged;
    @Unique private int vulkrow$lastColor = -1, vulkrow$lastDepth = -1;
    @Unique private boolean vulkrow$created;
    @Unique private static boolean vulkrow$orphanLogged;

    @Inject(method = "resize", at = @At("HEAD"))
    private void vulkrow$countResize(int width, int height, boolean clearError, CallbackInfo ci) {
        long now = System.nanoTime();
        if (now - this.vulkrow$windowStart > 60_000_000_000L) {
            this.vulkrow$windowStart = now;
            this.vulkrow$resizes = 0;
        }
        if (++this.vulkrow$resizes > 30 && !this.vulkrow$stormLogged) {
            this.vulkrow$stormLogged = true;
            net.vulkanmod.Initializer.LOGGER.warn("[vulkrow] resize storm: {} {}x{} resized {} times within 60 s by {}",
                    this.getClass().getName(), width, height, this.vulkrow$resizes, dev.elemore.vulkrow.diag.EmuStats.callerMod(),
                    new Throwable("resized from"));
        }
    }

    @Inject(method = "createBuffers", at = @At("HEAD"))
    private void vulkrow$checkOrphans(int width, int height, boolean clearError, CallbackInfo ci) {
        if (this.vulkrow$created && !vulkrow$orphanLogged) {
            boolean colorAlive = this.vulkrow$lastColor > 0 && VkGlTexture.exists(this.vulkrow$lastColor);
            boolean depthAlive = this.vulkrow$lastDepth > 0 && VkGlTexture.exists(this.vulkrow$lastDepth);
            if (colorAlive || depthAlive) {
                vulkrow$orphanLogged = true;
                net.vulkanmod.Initializer.LOGGER.warn("[vulkrow] RenderTarget {} recreated while its previous textures still exist (colour {} {}, depth {} {}); "
                                + "destroyBuffers did not run or did not delete them. Caller {} (logged once)",
                        this.getClass().getName(), this.vulkrow$lastColor, colorAlive ? "alive" : "deleted", this.vulkrow$lastDepth,
                        depthAlive ? "alive" : "deleted", dev.elemore.vulkrow.diag.EmuStats.callerMod(), new Throwable("createBuffers from"));
            }
        }
    }

    @Inject(method = "createBuffers", at = @At("RETURN"))
    private void vulkrow$remember(int width, int height, boolean clearError, CallbackInfo ci) {
        this.vulkrow$created = true;
        this.vulkrow$lastColor = this.colorTextureId;
        this.vulkrow$lastDepth = this.depthBufferId;
    }
}
