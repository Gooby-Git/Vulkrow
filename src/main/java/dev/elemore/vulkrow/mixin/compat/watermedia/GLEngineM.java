package dev.elemore.vulkrow.mixin.compat.watermedia;

import dev.elemore.vulkrow.compat.watermedia.VulkrowVideoTexture;
import dev.elemore.vulkrow.glshim.GlShim;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.watermedia.api.media.engines.GFXEngine;
import org.watermedia.api.util.PixelFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.Executor;

/**
 * WaterMedia 3.x {@code GLEngine} under Vulkrow (blocker A: the FancyMenu title video aborted the JVM in
 * {@code GLEngine$Env.restore} -> glActiveTexture). When the engine is created on a thread without a GL context (every
 * Minecraft thread under Vulkrow), its public methods are taken over by {@link VulkrowVideoTexture}: BGRA frames only
 * (FFMediaPlayer then lets FFmpeg's swscale convert), uploaded into a Vulkan image whose GL id {@code texture()}
 * returns. An engine created on a thread that owns a real context (a mod's own GL window) keeps WaterMedia's code.
 * Only loaded when the mod {@code watermedia} is present (VulkrowCompatPlugin). WaterMedia's jar is not modified.
 */
@Pseudo
@Mixin(targets = "org.watermedia.api.media.engines.GLEngine", remap = false)
public abstract class GLEngineM extends GFXEngine {

    @Unique
    private VulkrowVideoTexture vulkrow$video;

    @Inject(method = "<init>(Ljava/lang/Thread;Ljava/util/concurrent/Executor;)V", at = @At("TAIL"), remap = false)
    private void vulkrow$init(Thread renderThread, Executor renderThreadEx, CallbackInfo ci) {
        if (GlShim.noContext()) this.vulkrow$video = new VulkrowVideoTexture();
    }

    @Inject(method = "supports(Lorg/watermedia/api/util/PixelFormat;)Z", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$supports(PixelFormat fmt, CallbackInfoReturnable<Boolean> cir) {
        if (this.vulkrow$video != null) cir.setReturnValue(fmt == PixelFormat.BGRA);
    }

    @Inject(method = "format(Lorg/watermedia/api/util/PixelFormat;III)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$format(PixelFormat fmt, int width, int height, int bits, CallbackInfo ci) {
        if (this.vulkrow$video == null) return;
        this.format = fmt;
        this.width = width;
        this.height = height;
        this.bits = bits;
        this.vulkrow$video.format(fmt == PixelFormat.BGRA, String.valueOf(fmt), width, height);
        ci.cancel();
    }

    @Inject(method = "upload([Ljava/nio/ByteBuffer;[I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$upload(ByteBuffer[] buffers, int[] strides, CallbackInfo ci) {
        if (this.vulkrow$video == null) return;
        this.vulkrow$video.upload(buffers, strides);
        ci.cancel();
    }

    @Inject(method = "texture()J", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$texture(CallbackInfoReturnable<Long> cir) {
        if (this.vulkrow$video != null) cir.setReturnValue(this.vulkrow$video.textureId());
    }

    @Inject(method = "preload()Z", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$preloadQuery(CallbackInfoReturnable<Boolean> cir) {
        if (this.vulkrow$video != null) cir.setReturnValue(false);
    }

    @Inject(method = "preload([Ljava/nio/ByteBuffer;I)Z", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$preload(ByteBuffer[] frames, int count, CallbackInfoReturnable<Boolean> cir) {
        if (this.vulkrow$video != null) cir.setReturnValue(false);
    }

    @Inject(method = "frame(I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$frame(int index, CallbackInfo ci) {
        if (this.vulkrow$video != null) ci.cancel();
    }

    @Inject(method = "release()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void vulkrow$release(CallbackInfo ci) {
        if (this.vulkrow$video == null) return;
        this.vulkrow$video.release();
        ci.cancel();
    }
}
