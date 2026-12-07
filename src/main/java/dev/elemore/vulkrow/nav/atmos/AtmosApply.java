// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.nav.atmos;

import dev.elemore.vulkrow.api.GpuBuffer;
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
 * the No-RT atmosphere draw on api 4 (deferred/atmos_apply.frag; model and twin {@link AtmosModel}). Minecraft-free:
 * the harness runs it on HeadlessGpuDevice, the game side is deferred.AtmosFrame. One full-screen draw over the main colour
 * with Blend.UNDER (scene = L + scene x T). Bindings: buffers 0 = this frame's atmosphere block, 1 = the No-RT shadow block,
 * 2 / 3 = the light volume's light words and slot tags; textures 0 = a main depth copy, 1..4 = the shadow maps. Whatever is
 * absent this frame (no shadow pass, no light volume) is bound to a zero stand-in and its flag stays clear.
 */
public final class AtmosApply implements AutoCloseable {
    public static final String OWNER = "vulkrow-atmos";
    /** the shadow block's size (ShadowPass.BLOCK_BYTES); the stand-in is zero-filled at this size */
    public static final int SHADOW_BLOCK_BYTES = 544;

    private final GpuCore core;
    private final IndirectPipelineHandle pipe;
    private final GpuBuffer[] blocks;
    private final GpuBuffer zeroShadow, zeroWords;
    private final RenderTargetHandle zeroMap;
    private final GpuTexture[] tex = new GpuTexture[5];
    private final VulkrowCompute.Binding[] bind = new VulkrowCompute.Binding[4];
    private final GpuBuffer[] reads = new GpuBuffer[4];
    private final ByteBuffer block = MemoryUtil.memCalloc(AtmosModel.BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memCalloc(AtmosModel.PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private int written = -1;
    private boolean closed;

    public AtmosApply(GpuCore core) {
        this.core = core;
        ByteBuffer zero = null;
        try {
            VulkrowTargets.Format c = core.mainColor().format(), dz = core.mainDepth().format();
            pipe = core.indirectPipeline(OWNER, "atmosphere", DeferredShaders.source("fullscreen.vert"), DeferredShaders.source("atmos_apply.frag"),
                    4, tex.length, AtmosModel.PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.UNDER);
            int frames = Math.max(1, core.framesInFlight());
            blocks = new GpuBuffer[frames];
            for (int i = 0; i < frames; i++) blocks[i] = need(core.createBuffer(OWNER, "atmosphere block " + i, AtmosModel.BLOCK_BYTES, GpuCore.STORAGE));
            zeroShadow = need(core.createBuffer(OWNER, "atmosphere shadow stand-in", SHADOW_BLOCK_BYTES, GpuCore.STORAGE));
            zeroWords = need(core.createBuffer(OWNER, "atmosphere volume stand-in", 4096, GpuCore.STORAGE));
            zero = MemoryUtil.memCalloc(4096); // GPU HANG RULE: a new buffer is zero before any read
            core.upload(zeroShadow, 0, zero.limit(SHADOW_BLOCK_BYTES));
            core.upload(zeroWords, 0, zero.limit(4096).position(0));
            for (GpuBuffer b : blocks) core.upload(b, 0, zero.limit(AtmosModel.BLOCK_BYTES).position(0));
            RenderTargetHandle[] made = new RenderTargetHandle[1];
            core.runOutsideMainPass(() -> made[0] = core.createTarget(OWNER, "atmosphere shadow map stand-in", VulkrowTargets.Format.DEPTH32F, 1, 1, 0));
            zeroMap = made[0];
            if (zeroMap == null) throw new IllegalStateException("atmosphere stand-in refused: " + core.lastRefusal());
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(block);
            MemoryUtil.memFree(push);
            throw e;
        } finally {
            if (zero != null) MemoryUtil.memFree(zero);
        }
    }

    private GpuBuffer need(GpuBuffer b) {
        if (b == null) throw new IllegalStateException("atmosphere buffer refused: " + core.lastRefusal());
        return b;
    }

    /** this frame's block (before {@link #draw}); outside a pass */
    public void writeBlock(AtmosModel.Frame f) {
        AtmosModel.writeBlock(block, f);
        int slot = Math.floorMod(core.frameSlot(), blocks.length);
        core.upload(blocks[slot], 0, block);
        written = slot;
    }

    /**
     * The draw over the main colour (outside a render pass: it begins its own). {@code shadowBlock} / {@code maps}: this
     * frame's No-RT shadow block and maps (null when the shadow pass did not run: the block's F_SHADOWS flag must then be
     * clear); {@code lightWords} / {@code tags}: the light volume (null = none, F_VOLUME clear).
     */
    public void draw(Matrix4fc projection, Matrix4fc viewMatrix, GpuTexture depth, GpuBuffer shadowBlock, GpuTexture[] maps,
                     GpuBuffer lightWords, GpuBuffer tags) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        tex[0] = depth;
        for (int i = 0; i < 4; i++) tex[1 + i] = maps == null || maps.length == 0 ? zeroMap : maps[Math.min(i, maps.length - 1)];
        reads[0] = blocks[written];
        reads[1] = shadowBlock != null ? shadowBlock : zeroShadow;
        reads[2] = lightWords != null ? lightWords : zeroWords;
        reads[3] = tags != null ? tags : zeroWords;
        for (int i = 0; i < 4; i++) bind[i] = VulkrowCompute.Binding.read(reads[i]);
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        RenderTargetHandle mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        push.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        push.position(0).limit(AtmosModel.PUSH_BYTES);
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, reads);
        try { // never leave the api-4 pass open on a throwing draw
            core.draw(pipe, bind, tex, push, 3, 1);
        } finally {
            core.endRendering();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        MemoryUtil.memFree(block);
        MemoryUtil.memFree(push);
    }
}
