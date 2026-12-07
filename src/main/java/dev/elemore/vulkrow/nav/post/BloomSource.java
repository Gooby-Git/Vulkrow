package dev.elemore.vulkrow.nav.post;

import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.IndirectPipelineHandle;
import dev.elemore.vulkrow.api.VulkrowCompute;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.deferred.DeferredShaders;
import dev.elemore.vulkrow.gpu.GpuCore;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * "bloom.source": the api-4 draw that writes the bloom's scene-referred energy into a
 * HALF render-res RGBA16F target (deferred/bloom_source.frag: emissive G-buffer texels from their albedo, the sky with sun /
 * moon lobes, everything else below the threshold). Minecraft-free (the harness runs it on HeadlessGpuDevice); the game side is
 * deferred.BloomFrame. The target lives in GENERAL (api-4) and is imported by the post segment's pyramid.
 */
public final class BloomSource implements AutoCloseable {
    public static final String OWNER = "vulkrow-bloom-source";
    public static final int PUSH_BYTES = 128;

    /** tuned values (docs: defaults by eye; system properties for the tuning runs) */
    public static float emissiveGain = Float.parseFloat(System.getProperty("vulkrow.nav.bloom.emissive", "10.0")),
            sunLobe = Float.parseFloat(System.getProperty("vulkrow.nav.bloom.sun", "6.0")),
            moonLobe = Float.parseFloat(System.getProperty("vulkrow.nav.bloom.moon", "3.0")),
            lobeExponent = Float.parseFloat(System.getProperty("vulkrow.nav.bloom.lobe", "96"));

    private final GpuCore core;
    private final boolean compactGb;
    private final IndirectPipelineHandle pipe;
    private final GpuTexture[] tex;
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private boolean closed;
    private static final VulkrowCompute.Binding[] NO_BUFFERS = new VulkrowCompute.Binding[0];

    public BloomSource(GpuCore core, boolean compactGb) {
        this.core = core;
        this.compactGb = compactGb;
        this.tex = new GpuTexture[compactGb ? 6 : 4];
        try {
            String vs = DeferredShaders.source("fullscreen.vert"), fs = compactGb
                    ? DeferredShaders.source("bloom_source.frag", dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.DEFINE)
                    : DeferredShaders.source("bloom_source.frag");
            pipe = core.indirectPipeline(OWNER, "bloom source", vs, fs, 0, tex.length, PUSH_BYTES, VulkrowTargets.Format.RGBA16F, null,
                    VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(push);
            throw e;
        }
    }

    /**
     * One frame's source into {@code target} (RGBA16F, half the render size). {@code sun}: the sun direction in the camera-
     * relative world (unit), {@code sunStrength} / {@code moonStrength} the lobe strengths with day / night / rain folded in;
     * {@code gbuffer}: the wide texel or the compact words w0, w1, w2 (SHADER_READ_ONLY by now); {@code fog}: start, end,
     * shape (0 sphere / 1 cylinder), alpha. Outside a render pass (it begins its own).
     */
    public void draw(RenderTargetHandle target, GpuTexture scene, GpuTexture depth0, GpuTexture depth1, GpuTexture[] gbuffer,
                     Matrix4fc projection, Matrix4fc viewMatrix, float[] sun, float sunStrength, float moonStrength, float threshold, float[] fog) {
        draw(target, scene, depth0, depth1, gbuffer, projection, viewMatrix, sun, sunStrength, moonStrength, threshold, fog, 0f);
    }

    /** {@code threshold} 0 .. 4 (below 1 lit surfaces join), {@code glow} the share g of their light the glow moves */
    public void draw(RenderTargetHandle target, GpuTexture scene, GpuTexture depth0, GpuTexture depth1, GpuTexture[] gbuffer,
                     Matrix4fc projection, Matrix4fc viewMatrix, float[] sun, float sunStrength, float moonStrength, float threshold, float[] fog,
                     float glow) {
        if (gbuffer.length != (compactGb ? 3 : 1)) throw new IllegalArgumentException("G-buffer images " + gbuffer.length);
        tex[0] = scene;
        tex[1] = depth0;
        tex[2] = depth1;
        tex[3] = gbuffer[0];
        if (compactGb) {
            tex[4] = gbuffer[1];
            tex[5] = gbuffer[2];
        }
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        push.putFloat(64, sun[0]).putFloat(68, sun[1]).putFloat(72, sun[2]).putFloat(76, Math.max(0f, sunStrength));
        push.putFloat(80, Math.max(0f, moonStrength)).putFloat(84, Math.max(0f, Math.min(4f, threshold))).putFloat(88, Math.max(0f, emissiveGain))
                .putFloat(92, Math.max(1f, lobeExponent));
        push.putFloat(96, fog[0]).putFloat(100, fog[1]).putFloat(104, fog[2]).putFloat(108, fog[3]);
        push.putFloat(112, Math.max(0f, Math.min(1f, glow))).putFloat(116, 0).putFloat(120, 0).putFloat(124, 0);
        push.position(0).limit(PUSH_BYTES);
        core.beginRendering(target, null, false, null, 1f);
        try { // never leave the api-4 pass open on a throwing draw
            core.draw(pipe, NO_BUFFERS, tex, push, 3, 1);
        } finally {
            core.endRendering();
        }
    }

    /** zero the target (a fresh image holds garbage, maybe NaN: the pyramid must never read that) */
    public void clear(RenderTargetHandle target) {
        core.beginRendering(target, null, true, new float[]{0, 0, 0, 0}, 1f);
        core.endRendering();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        MemoryUtil.memFree(push);
    }
}
