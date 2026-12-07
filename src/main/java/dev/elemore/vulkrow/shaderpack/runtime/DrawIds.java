// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/
//   CapturedRenderingState.java (currentRenderedEntity -1 / currentRenderedBlockEntity 0 / currentRenderedItem -1 start
//   values), helpers/EntityState.java (interposeItemId / restoreItemId), mixin/vertices/MixinBufferBuilder.java (the three
//   ids written per vertex as SHORTs into iris_Entity), pipeline/transform/transformer/EntityPatcher.java (entityColor =
//   (overlay.rgb, 1 - overlay.a), rgb zeroed when that alpha is 0) and uniforms/CommonUniforms.java (the uniform fallback
//   for draws without iris_Entity: entityId = the captured entity, blockEntityId / currentRenderedItemId -1, entityColor 0).
// Modified by Vulkrow contributors (2026-12-04): CapturedRenderingState's id fields as statics with the
//   packed per-vertex key; Vulkrow records the key per vertex range (IdRecord) instead of a vertex attribute and draws each
//   range with its own uniform values (IdRuns); the overlay texel is computed from vanilla OverlayTexture's fill formula
//   instead of sampled.
package dev.elemore.vulkrow.shaderpack.runtime;

/**
 * The ids of what the renderer is drawing, with Iris 1.21.1 semantics (was the per-draw HEAD/RETURN
 * ids, which every batched draw read as -1). Render thread only.
 * <p>State (Iris CapturedRenderingState): {@link #entity}, {@link #blockEntity}, {@link #item}, set by the entity-context
 * mixins (EntityRenderDispatcher, BlockEntityRenderDispatcher, ItemRenderer, armor / elytra / cape / horse armor layers,
 * name tags, entity shadow, fire, end crystal beams). Iris never resets them per frame: entity starts at -1 and goes back
 * to 0 after each entity, block entity starts at 0, item at -1 and goes back to 0.
 * <p>Per vertex: Iris writes the three values as SHORTs into the iris_Entity attribute of every NEW_ENTITY and
 * POSITION_COLOR_TEX_LIGHTMAP vertex (formats it extends while a pack is in use) and the pack reads entityId /
 * blockEntityId / currentRenderedItemId from it, entityColor from the overlay texel at the vertex's UV1. Vulkrow keeps the
 * vertex formats unchanged: BufferBuilder records the packed {@link #key} where it changes (IdRecord), and a substituted
 * draw of such a buffer is drawn in runs of equal (key, overlay) with the run's values in its uniform block (IdRuns). The
 * values a shader sees are the same as long as the ids are constant per primitive, which they are (one render call per
 * primitive).
 */
public final class DrawIds {

    private DrawIds() {}

    /** Iris CapturedRenderingState start values */
    public static int entity = -1, blockEntity = 0, item = -1;
    /** (short) entity | (short) blockEntity << 16 | (short) item << 32, as Iris writes iris_Entity (read back as USHORT) */
    public static long key = key(-1, 0, -1);

    /** inside LevelRenderer.renderSnowAndRain (rain/snow use the particle shader): draws are class weather */
    public static boolean weather;

    /**
     * Iris's phase of the draw being flushed, set by {@link PhaseRenderType} around the wrapped type's draw:
     * {@link dev.elemore.vulkrow.shaderpack.iris.pipeline.IrisShaderRouting#BLOCK_ENTITIES} or {@code ENTITIES}, 0 = none.
     * The world pass reads it at the bind (routing ctx + renderStage).
     */
    public static int phase;
    private static int phaseDepth;

    public static void enterPhase(int p) {
        phase = p;
        phaseDepth++;
    }

    public static void exitPhase(int p) {
        if (--phaseDepth <= 0) {
            phaseDepth = 0;
            phase = 0;
        }
    }

    /**
     * The values of the substituted draw (or run) being bound, set by the run splitter before the bind; {@code runSet}
     * false = the draw has no recorded ids (format Iris does not extend, or recorded outside the world pass): the uniform
     * fallback of Iris CommonUniforms applies.
     */
    public static boolean runSet;
    public static int runEntity = -1, runBlockEntity = -1, runItem = -1;
    public static final float[] runColor = new float[4];

    /** entity id lookup installed when the pack loads (registry name -> pack id, -1 = unmapped), null = none */
    public static volatile java.util.function.ToIntFunction<String> entityIds;
    /** item id lookup (item.properties), null = none */
    public static volatile java.util.function.ToIntFunction<String> itemIds;
    /** Iris WorldRenderingSettings.hasVillagerConversionId (the entity map lists minecraft:zombie_villager_converting) */
    public static volatile boolean villagerConversionId;

    public static long key(int entity, int blockEntity, int item) {
        return (entity & 0xFFFFL) | (blockEntity & 0xFFFFL) << 16 | (item & 0xFFFFL) << 32;
    }

    /*
     * the values a shader reads from iris_Entity. Iris stores (short) ids but IrisVertexFormats.ENTITY_ID_ELEMENT
     * is Type.USHORT / Usage.UV, which vanilla binds with glVertexAttribIPointer(GL_UNSIGNED_SHORT): zero-extended into the
     * ivec3 (EntityPatcher), so -1 reads 65535 and Complementary's item.45020 / entity.50017 read as written. Vulkrow decoded them
     * as signed SHORTs (45020 -> -20516: the held diamond sword lost its material).
     */
    public static int keyEntity(long k) {
        return (int) (k & 0xFFFF);
    }

    public static int keyBlockEntity(long k) {
        return (int) (k >>> 16 & 0xFFFF);
    }

    public static int keyItem(long k) {
        return (int) (k >>> 32 & 0xFFFF);
    }

    public static void setEntity(int id) {
        entity = id;
        key = key(entity, blockEntity, item);
    }

    public static void setBlockEntity(int id) {
        blockEntity = id;
        key = key(entity, blockEntity, item);
    }

    public static void setItem(int id) {
        item = id;
        key = key(entity, blockEntity, item);
    }

    private static int backupItem;
    private static boolean hasBackup;

    /** Iris EntityState.interposeItemId (armor trims): once until restored */
    public static void interposeItem(int id) {
        if (hasBackup)
            return;
        backupItem = item;
        hasBackup = true;
        setItem(id);
    }

    public static void restoreItem() {
        if (hasBackup) {
            hasBackup = false;
            setItem(backupItem);
        }
    }

    /** the pack's id for an entity registry name; -1 when unmapped or no pack (Iris IdMap default) */
    public static int entityId(String name) {
        var f = entityIds;
        return f == null ? -1 : f.applyAsInt(name);
    }

    public static int itemId(String name) {
        var f = itemIds;
        return f == null ? -1 : f.applyAsInt(name);
    }

    /** Iris LightningRenderStateShard: a lightning draw (no iris_Entity) reads entityId = minecraft:lightning_bolt */
    public static int lightningId() {
        return entityId("minecraft:lightning_bolt");
    }

    /** Iris starting state (a pack load; tests) */
    public static void resetState() {
        entity = -1;
        blockEntity = 0;
        item = -1;
        hasBackup = false;
        key = key(entity, blockEntity, item);
        runSet = false;
        phase = phaseDepth = 0;
    }

    /** end of a world frame: per-draw flags only (the Iris id state persists across frames, as Iris's does) */
    public static void reset() {
        runSet = false;
        phase = phaseDepth = 0; // a wrapper whose draw threw must not leave its phase on the next frame
    }

    /** sentinel overlay: the format has no UV1 (text): entityColor is Iris's ONCE uniform (0, 0, 0, 0) */
    public static final int NO_OVERLAY_ELEMENT = Integer.MIN_VALUE;

    /**
     * Iris EntityPatcher for one vertex: overlay = texelFetch(iris_overlay, iris_UV1) of vanilla's 16x16 OverlayTexture
     * (rows v < 8: red with alpha 0xB2; rows v >= 8: white with alpha (int) ((1 - u / 15 x 0.75) x 255)); entityColor =
     * (overlay.rgb, 1 - overlay.a), rgb x float(a != 0). UV1 is two SHORTs (u low, v high). A texel outside the texture
     * reads (0, 0, 0, 0) (robust access), so entityColor (0, 0, 0, 1).
     */
    public static void overlayColor(int overlay, float[] out) {
        if (overlay == NO_OVERLAY_ELEMENT) {
            out[0] = out[1] = out[2] = out[3] = 0;
            return;
        }
        int u = (short) overlay, v = (short) (overlay >>> 16);
        float r, g, b, a;
        if (u < 0 || u > 15 || v < 0 || v > 15) {
            r = g = b = a = 0;
        } else if (v < 8) {
            r = 1;
            g = b = 0;
            a = 0xB2 / 255f;
        } else {
            r = g = b = 1;
            a = (int) ((1.0F - (float) u / 15.0F * 0.75F) * 255.0F) / 255f;
        }
        float ea = 1.0f - a;
        float m = ea != 0 ? 1 : 0;
        out[0] = r * m;
        out[1] = g * m;
        out[2] = b * m;
        out[3] = ea;
    }
}
