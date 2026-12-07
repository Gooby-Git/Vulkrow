package net.vulkanmod.mixin.render.particle;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.elemore.vulkrow.shaderpack.runtime.ParticlePhase;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * the sheets one ParticleEngine.render call draws follow {@link ParticlePhase#current}
 * (MIXED: opaque sheets early, the rest at vanilla's call; BEFORE: all early). EVERYTHING (no pack frame, AFTER packs)
 * returns vanilla's list unchanged. ModifyExpressionValue (MixinExtras) chains with other mods' changes to the same read.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticlePhaseM {
    /** the sheets Iris treats as opaque (opaque, lit, custom, no-render); terrain and translucent sheets are not */
    @Unique private static final List<ParticleRenderType> VULKROW$OPAQUE = List.of(ParticleRenderType.PARTICLE_SHEET_OPAQUE,
            ParticleRenderType.PARTICLE_SHEET_LIT, ParticleRenderType.CUSTOM, ParticleRenderType.NO_RENDER);

    @ModifyExpressionValue(method = "render", at = @At(value = "FIELD",
            target = "Lnet/minecraft/client/particle/ParticleEngine;RENDER_ORDER:Ljava/util/List;"))
    private List<ParticleRenderType> vulkrow$phaseSheets(List<ParticleRenderType> order) {
        ParticlePhase.Phase p = ParticlePhase.current;
        return p == ParticlePhase.Phase.EVERYTHING ? order : ParticlePhase.select(order, VULKROW$OPAQUE, p);
    }
}
