// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinEntityRenderDispatcher.java (entity id after pushPose: current_player for the camera player when
//   mapped, zombie_villager_converting when mapped, else the type's id; entity and item 0 at popPose) and
//   mixin/MixinEntityRenderDispatcher.java (entity_shadow around renderShadow, entity_flame around renderFlame).
// Modified by Vulkrow contributors (2026-12-04): writes DrawIds instead of CapturedRenderingState, gated on
//   the world pass bit (Iris: entity map loaded and isRenderingLevel); the vanilla-shadow suppression stays where it was;
//   require = 0.
// Iris's BufferSourceWrapper after pushPose (ModifyVariable), reduced to the
//   chunk-layer types (PhaseRenderType.entities: the only ones whose routing the ENTITIES phase changes, MOVING_BLOCK).
package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.ZombieVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LevelReader;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Vulkrow: the captured entity id (DrawIds) with Iris semantics while the pack's world pass runs. Nothing is
 * cancelled or changed. One volatile read per call when the pack is off.
 */
@Mixin(value = EntityRenderDispatcher.class, priority = 1500)
public abstract class VulkrowDrawIdsM {
    private static final String RENDER = "render(Lnet/minecraft/world/entity/Entity;DDDFFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V";
    private static final String SHADOW = "renderShadow(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/Entity;FFLnet/minecraft/world/level/LevelReader;F)V";
    private static final String FLAME = "renderFlame(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/Entity;Lorg/joml/Quaternionf;)V";

    /** entity type -> pack id, rebuilt when the pack's map changes (no registry string per entity per frame) */
    @Unique private static final Map<EntityType<?>, Integer> VULKROW_IDS = new IdentityHashMap<>();
    @Unique private static Object vulkrowIdsFor;
    @Unique private static int vulkrowCachedId;

    @Unique
    private static int vulkrow$typeId(EntityType<?> type) {
        Object f = DrawIds.entityIds;
        if (f != vulkrowIdsFor) {
            VULKROW_IDS.clear();
            vulkrowIdsFor = f;
        }
        Integer id = VULKROW_IDS.get(type);
        if (id == null)
            VULKROW_IDS.put(type, id = DrawIds.entityId(BuiltInRegistries.ENTITY_TYPE.getKey(type).toString()));
        return id;
    }

    @Inject(method = RENDER, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER), require = 0)
    private void vulkrow$entityBegin(Entity entity, double x, double y, double z, float yaw, float partial, PoseStack poseStack,
                                  MultiBufferSource buffers, int light, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.entityIds == null)
            return;
        int id;
        if (entity instanceof ZombieVillager zv && zv.isConverting() && DrawIds.villagerConversionId)
            id = DrawIds.entityId("minecraft:zombie_villager_converting");
        else if (entity instanceof Player && Minecraft.getInstance().getCameraEntity() == entity) {
            int cp = DrawIds.entityId("minecraft:current_player");
            id = cp != -1 ? cp : vulkrow$typeId(entity.getType());
        } else
            id = vulkrow$typeId(entity.getType());
        DrawIds.setEntity(id);
    }

    /** Iris MixinEntityRenderDispatcher (entity_render_context) wrapBufferSource: falling blocks reach gbuffers_block (MOVING_BLOCK) */
    @ModifyVariable(method = RENDER, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;pushPose()V", shift = At.Shift.AFTER),
            argsOnly = true, require = 0)
    private MultiBufferSource vulkrow$entityPhase(MultiBufferSource buffers) {
        return (Substitution.HOOK & Substitution.WORLD) != 0 ? dev.elemore.vulkrow.shaderpack.runtime.PhaseRenderType.entities(buffers) : buffers;
    }

    @Inject(method = RENDER, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;popPose()V"), require = 0)
    private void vulkrow$entityEnd(Entity entity, double x, double y, double z, float yaw, float partial, PoseStack poseStack,
                                MultiBufferSource buffers, int light, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0)
            return;
        DrawIds.setEntity(0);
        DrawIds.setItem(0);
    }

    @Inject(method = SHADOW, at = @At("HEAD"), require = 0)
    private static void vulkrow$shadowBegin(PoseStack poseStack, MultiBufferSource buffers, Entity entity, float opacity, float partial,
                                         LevelReader level, float radius, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.entityIds == null)
            return;
        vulkrowCachedId = DrawIds.entity;
        DrawIds.setEntity(DrawIds.entityId("minecraft:entity_shadow"));
    }

    @Inject(method = SHADOW, at = @At("RETURN"), require = 0)
    private static void vulkrow$shadowEnd(PoseStack poseStack, MultiBufferSource buffers, Entity entity, float opacity, float partial,
                                       LevelReader level, float radius, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0)
            return;
        DrawIds.setEntity(vulkrowCachedId); // Iris restores unconditionally (cachedId 0 when no map)
        vulkrowCachedId = 0;
    }

    @Inject(method = FLAME, at = @At("HEAD"), require = 0)
    private void vulkrow$flameBegin(PoseStack poseStack, MultiBufferSource buffers, Entity entity, Quaternionf q, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.entityIds == null)
            return;
        vulkrowCachedId = DrawIds.entity;
        DrawIds.setEntity(DrawIds.entityId("minecraft:entity_flame"));
    }

    @Inject(method = FLAME, at = @At("RETURN"), require = 0)
    private void vulkrow$flameEnd(PoseStack poseStack, MultiBufferSource buffers, Entity entity, Quaternionf q, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) == 0)
            return;
        DrawIds.setEntity(vulkrowCachedId);
        vulkrowCachedId = 0;
    }
}
