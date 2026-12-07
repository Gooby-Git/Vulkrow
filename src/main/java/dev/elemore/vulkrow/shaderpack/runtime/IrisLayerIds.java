// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/mixin/
//   entity_render_context/MixinCapeLayer, MixinElytraLayer, MixinHorseArmorLayer, MixinEnderDragonRenderer.java (minecraft:player_cape at the cape's pushPose; elytra_with_cape for a player with a shown cape else minecraft:elytra at the elytra's pushPose; the horse armor item at HEAD; item 0 at RETURN / TAIL; minecraft:end_crystal_beam around renderCrystalBeams, restored only when the saved id was not 0).
// Modified by Vulkrow contributors (2026-12-04): writes DrawIds instead of CapturedRenderingState, gated on
//   the world pass bit (Iris: item / entity map loaded); require = 0.
package dev.elemore.vulkrow.shaderpack.runtime;



import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.horse.Horse;
import net.minecraft.world.entity.player.PlayerModelPart;
import net.minecraft.world.item.AnimalArmorItem;

/** Vulkrow: the bodies of the layer mixins (VulkrowCapeIdsM, VulkrowElytraIdsM, VulkrowHorseArmorIdsM, VulkrowCrystalBeamIdsM). */
public final class IrisLayerIds {
    private IrisLayerIds() {}

    public static boolean on() {
        return (Substitution.HOOK & Substitution.WORLD) != 0 && DrawIds.itemIds != null;
    }

    public static void cape() {
        if (on())
            DrawIds.setItem(DrawIds.itemId("minecraft:player_cape"));
    }

    public static void elytra(LivingEntity e) {
        if (!on())
            return;
        if (e instanceof AbstractClientPlayer p && p.getSkin().capeTexture() != null && p.isModelPartShown(PlayerModelPart.CAPE))
            DrawIds.setItem(DrawIds.itemId("minecraft:elytra_with_cape"));
        else
            DrawIds.setItem(DrawIds.itemId("minecraft:elytra"));
    }

    public static void horseArmor(Horse h) {
        if (on() && h.getBodyArmorItem().getItem() instanceof AnimalArmorItem)
            DrawIds.setItem(DrawIds.itemId(BuiltInRegistries.ITEM.getKey(h.getBodyArmorItem().getItem()).toString()));
    }

    public static void itemEnd() {
        if ((Substitution.HOOK & Substitution.WORLD) != 0)
            DrawIds.setItem(0);
    }

    private static int previousEntity;

    public static void beamBegin() {
        if ((Substitution.HOOK & Substitution.WORLD) == 0 || DrawIds.entityIds == null)
            return;
        previousEntity = DrawIds.entity;
        DrawIds.setEntity(DrawIds.entityId("minecraft:end_crystal_beam"));
    }

    public static void beamEnd() {
        if (previousEntity != 0) { // Iris: restores only a non-zero saved id
            DrawIds.setEntity(previousEntity);
            previousEntity = 0;
        }
    }
}
