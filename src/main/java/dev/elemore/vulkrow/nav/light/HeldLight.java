package dev.elemore.vulkrow.nav.light;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * the local player's held light (render thread). Both hands, through the api's HeldLightProvider chain
 * ({@code HeldLights.lightSource}: a lantern worn in a Trinkets slot counts as held); a block item lights at its block's
 * emission level with the volume's colour for that block (LightVoxels.info), a lava bucket as lava. The brighter hand
 * sets the level, the hues mix by level. Read by the apply (terrain + entities) and, through {@link #handLight}, by the
 * first-person hand's packed light (GameRenderer.renderItemInHand, mixin VulkrowHeldLightHandM).
 */
public final class HeldLight {
    private HeldLight() {}

    /** this frame's level (0..15) and hue (rgb 0..255, max 255 x the emitter's LightColours strength); set by {@link #update} */
    public static int level;
    public static final int[] hue = {255, 255, 255};
    /** the held emitter's boost code (LitModel; the brighter hand's), 8 = none */
    public static int boost = LightModel.BOOST_NONE;
    /** the held light is applied (the No-RT light apply runs this session) */
    public static volatile boolean active;

    public static void update(Player player) {
        level = 0;
        boost = LightModel.BOOST_NONE;
        if (player == null) return;
        int r = 0, g = 0, b = 0, w = 0;
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack s = dev.elemore.vulkrow.apiimpl.HeldLights.lightSource(player, hand, player.getItemInHand(hand));
            BlockState st = stateOf(s);
            if (st == null) continue;
            int word = LightVoxels.info(st), l = word >>> 24 & 15;
            if (l == 0) continue;
            if (l > level) boost = LightModel.voxelBoost(word);
            level = Math.max(level, l);
            r += LightModel.voxelR8(word) * l; // voxel hue is rgb565
            g += LightModel.voxelG8(word) * l;
            b += LightModel.voxelB8(word) * l;
            w += l;
        }
        if (w > 0) {
            hue[0] = r / w;
            hue[1] = g / w;
            hue[2] = b / w;
        }
    }

    static BlockState stateOf(ItemStack s) {
        if (s == null || s.isEmpty()) return null;
        if (s.getItem() instanceof BlockItem bi) return bi.getBlock().defaultBlockState();
        if (s.is(Items.LAVA_BUCKET)) return Blocks.LAVA.defaultBlockState();
        return null;
    }

    /** the first-person hand's packed light with the held level as its block light floor */
    public static int handLight(int packed) {
        if (!active || level == 0) return packed;
        int block = LightTexture.block(packed), sky = LightTexture.sky(packed);
        return block >= level ? packed : LightTexture.pack(level, sky);
    }

    /** render-thread convenience for the frame hook */
    public static void updateFromGame() {
        Minecraft mc = Minecraft.getInstance();
        update(mc.player);
    }
}
