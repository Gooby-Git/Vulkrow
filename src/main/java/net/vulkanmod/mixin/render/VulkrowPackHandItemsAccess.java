package net.vulkanmod.mixin.render;

import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** the items the hand renderer shows (they lag the inventory during the swap animation) */
@Mixin(ItemInHandRenderer.class)
public interface VulkrowPackHandItemsAccess {
    @Accessor("mainHandItem")
    ItemStack vulkrow$mainHandItem();

    @Accessor("offHandItem")
    ItemStack vulkrow$offHandItem();
}
