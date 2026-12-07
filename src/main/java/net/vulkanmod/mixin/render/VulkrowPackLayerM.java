package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.PackMeshSettings;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * block.properties {@code layer.<type> = blocks} chooses the block's chunk layer while a pack meshes the
 * world (Iris MixinItemBlockRenderTypes on getChunkRenderType, HEAD, cancellable; same result for every caller of
 * getChunkRenderType, as in Iris). Complementary / Navidson move glass, panes and beacons to translucent so their
 * gbuffers_water draws connected glass. Names resolve to blocks once per settings instance (any thread).
 */
@Mixin(value = ItemBlockRenderTypes.class, priority = 1500)
public abstract class VulkrowPackLayerM {
    /** one immutable pair, published in one volatile write: builder threads never see a map of another settings instance */
    @Unique
    private static volatile Object[] vulkrow$resolved = {null, Map.of()};

    @Inject(method = "getChunkRenderType", at = @At("HEAD"), cancellable = true)
    private static void vulkrow$packLayer(BlockState state, CallbackInfoReturnable<RenderType> cir) {
        PackMeshSettings s = PackMeshSettings.active();
        if (s == null || s.layers.isEmpty())
            return;
        Object[] r = vulkrow$resolved;
        if (r[0] != s) {
            r = new Object[]{s, vulkrow$resolve(s)};
            vulkrow$resolved = r;
        }
        @SuppressWarnings("unchecked")
        RenderType t = ((Map<Object, RenderType>) r[1]).get(state.getBlock());
        if (t != null)
            cir.setReturnValue(t);
    }

    @Unique
    private static Map<Object, RenderType> vulkrow$resolve(PackMeshSettings s) {
        Map<Object, RenderType> m = new IdentityHashMap<>();
        s.layers.forEach((id, layer) -> {
            net.minecraft.resources.ResourceLocation rl = net.minecraft.resources.ResourceLocation.tryParse(id);
            if (rl == null || !BuiltInRegistries.BLOCK.containsKey(rl))
                return; // Iris: an unknown name resolves to AIR, which never meshes
            RenderType t = switch (layer) {
                case "solid" -> RenderType.solid();
                case "cutout" -> RenderType.cutout();
                case "cutout_mipped" -> RenderType.cutoutMipped();
                case "translucent" -> RenderType.translucent();
                default -> null;
            };
            if (t != null)
                m.put(BuiltInRegistries.BLOCK.get(rl), t);
        });
        return m;
    }
}
