// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/layer/
//   OuterWrappedRenderType.java (a RenderType wrapping another with an extra state shard: same format, mode, buffer size,
//   crumbling and sort flags, unwrap-then-wrap, equals = wrapped + shard, hashCode = wrapped + 1, outline delegated),
//   BufferSourceWrapper.java (a MultiBufferSource that changes the requested type), BlockEntityRenderStateShard.java /
//   EntityRenderStateShard.java + GbufferPrograms.java (the shard sets the BLOCK_ENTITIES / ENTITIES phase in setup and
//   NONE in clear).
// Modified by Vulkrow contributors ((b), 2026-12-04): the phase goes to DrawIds.phase (read by the
//   world pass at the draw's bind); draw(MeshData) sets the phase itself because vanilla's BufferSource calls
//   renderType.draw directly (Iris's batched source calls setupRenderState around it); wrappers are cached per wrapped
//   instance (no allocation per getBuffer); the entity source wraps only the chunk-layer types (the only ones whose routing
//   the ENTITIES phase changes: MOVING_BLOCK); no Groupable / BlendingStateHolder (Iris batched entity rendering).
package dev.elemore.vulkrow.shaderpack.runtime;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.elemore.vulkrow.shaderpack.iris.pipeline.IrisShaderRouting;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;

/**
 * Iris's block-entity / entity phase. A RenderType that draws {@link #unwrap() its wrapped type} with
 * {@link DrawIds#phase} set to {@link IrisShaderRouting#BLOCK_ENTITIES} or {@link IrisShaderRouting#ENTITIES} for the
 * draw: the world pass then routes it with that phase (Iris ShaderKey: entity_cutout -> BLOCK_ENTITY_DIFFUSE ->
 * gbuffers_block, text -> TEXT_BE, chunk layers -> MOVING_BLOCK) and reads renderStage from it. A flag set at the dispatcher's
 * HEAD / RETURN cannot do this: vanilla flushes the entity and block-entity buffers after both loops. Render thread only.
 */
public final class PhaseRenderType extends RenderType {

    private final RenderType wrapped;
    private final int phase;

    private PhaseRenderType(String name, RenderType wrapped, int phase, boolean sortOnUpload) {
        super(name, wrapped.format(), wrapped.mode(), wrapped.bufferSize(), wrapped.affectsCrumbling(), sortOnUpload,
                wrapped::setupRenderState, wrapped::clearRenderState);
        this.wrapped = wrapped;
        this.phase = phase;
    }

    /** the wrapped type's sortOnUpload flag (translucent types sort their quads before the draw) */
    private static boolean sortOnUpload(RenderType t) {
        return t instanceof net.vulkanmod.mixin.render.VulkrowRenderTypeAccess a && a.vulkrow$sortOnUpload();
    }

    private static final int CACHE_MAX = 4096; // mods that make a RenderType per call must not grow this without bound
    @SuppressWarnings("unchecked")
    private static final Map<RenderType, PhaseRenderType>[] CACHE = new Map[]{new IdentityHashMap<>(), new IdentityHashMap<>()};

    /** Iris wrapExactlyOnce: {@code type} (unwrapped first if it is a phase type) drawn in {@code phase} */
    public static RenderType wrap(RenderType type, int phase) {
        if (type instanceof PhaseRenderType p) {
            if (p.phase == phase)
                return p;
            type = p.wrapped;
        }
        Map<RenderType, PhaseRenderType> c = CACHE[phase == IrisShaderRouting.BLOCK_ENTITIES ? 0 : 1];
        PhaseRenderType w = c.get(type);
        if (w == null) {
            if (c.size() >= CACHE_MAX)
                c.clear();
            w = new PhaseRenderType(phase == IrisShaderRouting.BLOCK_ENTITIES ? "vulkrow:block_entity" : "vulkrow:entity", type, phase,
                    sortOnUpload(type));
            c.put(type, w);
        }
        return w;
    }

    /** Iris BufferSourceWrapper over the block-entity dispatcher's source: every type drawn in the BLOCK_ENTITIES phase */
    public static MultiBufferSource blockEntities(MultiBufferSource src) {
        if (src instanceof Source s && s.phase == IrisShaderRouting.BLOCK_ENTITIES)
            return src;
        if (src != lastBeSrc) { // one wrapper per source (the level's buffer source: not one per block entity)
            lastBeSrc = src;
            lastBe = new Source(src, IrisShaderRouting.BLOCK_ENTITIES);
        }
        return lastBe;
    }

    private static MultiBufferSource lastBeSrc, lastBe, lastEntSrc, lastEnt;

    /**
     * The entity dispatcher's source: only the chunk-layer types change routing in the ENTITIES phase (Iris keys them
     * MOVING_BLOCK: falling blocks); every other type keeps its own buffer (Iris wraps them too, with no routing effect,
     * since Vulkrow's entity classes already read renderStage ENTITIES).
     */
    public static MultiBufferSource entities(MultiBufferSource src) {
        if (src instanceof Source s && s.phase == IrisShaderRouting.ENTITIES)
            return src;
        if (src != lastEntSrc) {
            lastEntSrc = src;
            lastEnt = new Source(src, IrisShaderRouting.ENTITIES);
        }
        return lastEnt;
    }

    /** the vanilla chunk-layer render types (RenderType.chunkBufferLayers + translucent_moving_block) by name */
    static boolean chunkLayer(RenderType t) {
        return switch (t.name) {
            case "solid", "cutout", "cutout_mipped", "translucent", "tripwire", "translucent_moving_block" -> true;
            default -> false;
        };
    }

    record Source(MultiBufferSource src, int phase) implements MultiBufferSource {
        @Override
        public VertexConsumer getBuffer(RenderType type) {
            if (phase == IrisShaderRouting.ENTITIES && !chunkLayer(type instanceof PhaseRenderType p ? p.wrapped : type))
                return src.getBuffer(type);
            RenderType w = wrap(type, phase);
            if (phase == IrisShaderRouting.BLOCK_ENTITIES && w instanceof PhaseRenderType pw && pw.companionChecked != src)
                companion(src, pw);
            return src.getBuffer(w);
        }
    }

    /** vanilla BufferSource's fixed buffers (VulkrowBufferSourceM: accessor + the endBatch(RenderType) hook) */
    public interface FixedBuffers {
        SequencedMap<RenderType, ByteBufferBuilder> vulkrow$fixedBuffers();
    }

    /** wrapped fixed type -> its BLOCK_ENTITIES companion (a fixed buffer of its own in the same source) */
    private static final Map<RenderType, PhaseRenderType> COMPANION = new IdentityHashMap<>();
    /** the source this wrapper was last checked against for a companion (render thread) */
    private Object companionChecked;

    /**
     * a wrapped type is not one of vanilla's fixed buffers, so every type switch in the block-entity loop flushed
     * the shared buffer (BeBatchTest: 64 chest + sign + banner groups, 320 draws vs vanilla's 131; with companions 131). When the wrapped type IS a
     * fixed buffer of {@code src}, the wrapper gets its own fixed buffer there and is flushed right after the wrapped type's
     * own flush ({@link #afterEndBatch}): vanilla's batching, vanilla's flush points. Not for the chunk layers vanilla only
     * flushes in the final endBatch() (cutout, cutout_mipped, translucent, tripwire: after translucent terrain, i.e. after the
     * pack's deferred; Iris draws block entities before it): those keep the shared buffer.
     */
    static void companion(MultiBufferSource src, PhaseRenderType w) {
        w.companionChecked = src;
        if (!(src instanceof FixedBuffers fb))
            return;
        SequencedMap<RenderType, ByteBufferBuilder> m = fb.vulkrow$fixedBuffers();
        RenderType t = w.wrapped;
        if (m == null || m.containsKey(w) || !m.containsKey(t) || chunkLayer(t) && !"solid".equals(t.name))
            return;
        m.put(w, new ByteBufferBuilder(t.bufferSize()));
        COMPANION.put(t, w);
    }

    /** BufferSource.endBatch(type) TAIL: flush the type's block-entity companion right after it */
    public static void afterEndBatch(MultiBufferSource.BufferSource source, RenderType type) {
        if (COMPANION.isEmpty() || type instanceof PhaseRenderType)
            return;
        PhaseRenderType c = COMPANION.get(type);
        if (c != null)
            source.endBatch(c);
    }

    public RenderType unwrap() {
        return wrapped;
    }

    public int phase() {
        return phase;
    }

    @Override
    public void setupRenderState() {
        DrawIds.enterPhase(phase);
        super.setupRenderState();
    }

    @Override
    public void clearRenderState() {
        super.clearRenderState();
        DrawIds.exitPhase(phase);
    }

    /** vanilla BufferSource.endBatch calls draw directly: the phase is set around the wrapped type's own draw */
    @Override
    public void draw(MeshData meshData) {
        DrawIds.enterPhase(phase);
        try {
            wrapped.draw(meshData);
        } finally {
            DrawIds.exitPhase(phase);
        }
    }

    @Override
    public Optional<RenderType> outline() {
        return wrapped.outline();
    }

    @Override
    public boolean isOutline() {
        return wrapped.isOutline();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PhaseRenderType p && p.phase == phase && p.wrapped.equals(wrapped);
    }

    @Override
    public int hashCode() {
        return wrapped.hashCode() + 1 + phase; // never the wrapped type's hash (Iris: no guaranteed collision in a shared map)
    }

    @Override
    public String toString() {
        return name + ":" + wrapped;
    }
}
