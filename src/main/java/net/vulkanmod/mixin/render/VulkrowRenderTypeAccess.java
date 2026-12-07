package net.vulkanmod.mixin.render;

import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** the sort flag a phase wrapper (PhaseRenderType) copies from the type it wraps */
@Mixin(RenderType.class)
public interface VulkrowRenderTypeAccess {
    @Accessor("sortOnUpload")
    boolean vulkrow$sortOnUpload();
}
