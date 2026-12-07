package net.vulkanmod.mixin.render.vertex;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.elemore.vulkrow.shaderpack.runtime.DrawIds;
import dev.elemore.vulkrow.shaderpack.runtime.IdCarrier;
import dev.elemore.vulkrow.shaderpack.runtime.IdRecord;
import dev.elemore.vulkrow.shaderpack.runtime.Substitution;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vulkrow: Iris extends NEW_ENTITY and POSITION_COLOR_TEX_LIGHTMAP with iris_Entity (entity, block entity,
 * item id per vertex) when a BufferBuilder is created while a pack is in use (MixinBufferBuilder). Vulkrow keeps the vertex
 * format and bytes unchanged and records DrawIds.key per vertex range in an IdRecord that build() hands to the MeshData;
 * the substituted draw is then split per run (BufferUploaderM, IdRuns). Decided once per builder at construction (the
 * world pass bit), so the pack-off path pays one field read per vertex and allocates nothing.
 */
@Mixin(BufferBuilder.class)
public abstract class VulkrowEntityIdBufferM implements IdCarrier {
    @Shadow private int vertices;

    @Unique private IdRecord vulkrow$record;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vulkrow$decide(ByteBufferBuilder buffer, VertexFormat.Mode mode, VertexFormat format, CallbackInfo ci) {
        if ((Substitution.HOOK & Substitution.WORLD) != 0
                && (format == DefaultVertexFormat.NEW_ENTITY || format == DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
                && (mode == VertexFormat.Mode.QUADS || mode == VertexFormat.Mode.TRIANGLES))
            vulkrow$record = new IdRecord();
    }

    @ModifyReturnValue(method = "beginVertex", at = @At("RETURN"))
    private long vulkrow$vertex(long ptr) {
        IdRecord r = vulkrow$record;
        if (r != null)
            r.vertex(vertices - 1, DrawIds.key);
        return ptr;
    }

    @ModifyReturnValue(method = "build", at = @At("RETURN"))
    private MeshData vulkrow$hand(MeshData mesh) {
        if (vulkrow$record != null && mesh != null)
            ((IdCarrier) (Object) mesh).vulkrow$setIds(vulkrow$record);
        vulkrow$record = null;
        return mesh;
    }

    @Override
    public IdRecord vulkrow$ids() {
        return vulkrow$record;
    }

    @Override
    public void vulkrow$setIds(IdRecord r) {
        vulkrow$record = r;
    }
}
