package net.vulkanmod.mixin.render;

import dev.elemore.vulkrow.shaderpack.runtime.PackMeshSettings;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * a shader pack without {@code oldLighting=true} turns vanilla's directional face shade off (Iris
 * MixinClientLevel semantics: getShade's {@code shaded} flag becomes false, every face reads 1.0, 0.9 in the Nether).
 * Only while sections are meshed in the pack format ({@link PackMeshSettings#active}); it edits the argument only, so
 * other mods' getShade hooks still run.
 */
@Mixin(ClientLevel.class)
public abstract class VulkrowPackMeshM {
    @ModifyVariable(method = "getShade", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private boolean vulkrow$packShade(boolean shaded) {
        return PackMeshSettings.shaded(shaded);
    }
}
