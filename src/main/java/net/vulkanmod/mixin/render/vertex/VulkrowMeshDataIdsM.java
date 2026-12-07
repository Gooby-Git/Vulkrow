package net.vulkanmod.mixin.render.vertex;

import com.mojang.blaze3d.vertex.MeshData;
import dev.elemore.vulkrow.shaderpack.runtime.IdCarrier;
import dev.elemore.vulkrow.shaderpack.runtime.IdRecord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Vulkrow: the IdRecord of the BufferBuilder this mesh was built from (null = none). */
@Mixin(MeshData.class)
public abstract class VulkrowMeshDataIdsM implements IdCarrier {
    @Unique private IdRecord vulkrow$record;

    @Override
    public IdRecord vulkrow$ids() {
        return vulkrow$record;
    }

    @Override
    public void vulkrow$setIds(IdRecord r) {
        vulkrow$record = r;
    }
}
