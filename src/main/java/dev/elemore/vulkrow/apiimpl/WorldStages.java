package dev.elemore.vulkrow.apiimpl;

import dev.elemore.vulkrow.api.FrameStage;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.world.phys.Vec3;

/**
 * Vulkrow internal: world-pass frame stages come from Fabric's WorldRenderEvents (bundled fabric-rendering-v1),
 * so Vulkrow adds no second set of LevelRenderer injections and the order is the one every Fabric mod already sees.
 * START -> WORLD_START, AFTER_SETUP (after the sky in 1.21.1) -> AFTER_SKY, BEFORE_ENTITIES -> AFTER_OPAQUE_TERRAIN,
 * AFTER_ENTITIES, AFTER_TRANSLUCENT, LAST (after weather and the Fabulous composite) -> AFTER_WEATHER, END -> WORLD_END.
 * One listener per event, registered once; each costs one array-length test when no hook is registered.
 */
public final class WorldStages {
    private WorldStages() {
    }

    public static void register() {
        WorldRenderEvents.START.register(ctx -> {
            Vec3 c = ctx.camera().getPosition();
            FrameHooks.setWorld(c.x, c.y, c.z, ctx.positionMatrix(), ctx.projectionMatrix());
            if (dev.elemore.vulkrow.temporal.TemporalFrame.IN_WORLD) // camera history for motion vectors
                dev.elemore.vulkrow.temporal.TemporalRuntime.onWorldStart(c.x, c.y, c.z, ctx.positionMatrix(), ctx.projectionMatrix());
            FrameHooks.setInWorld(true);
            dev.elemore.vulkrow.deferred.DeferredRuntime.worldStart(); // No-RT G-buffer variants this frame (off: one check)
            dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.onWorldStart(); // full mode: raster terrain skip flag
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_START, FrameStage.WORLD_START); // Vulkrow's subscribers in the slot
        });
        WorldRenderEvents.AFTER_SETUP.register(ctx -> {
            dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.onAfterSky(); // world pass (default off: one volatile read)
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_SKY, FrameStage.AFTER_SKY); // Vulkrow's subscribers in the slot
        });
        WorldRenderEvents.BEFORE_ENTITIES.register(ctx -> {
            if (dev.elemore.vulkrow.deferred.DeferredRuntime.active()) // opaque terrain done: close the G-buffer phase first
                dev.elemore.vulkrow.deferred.DeferredRuntime.afterOpaqueTerrain();
            dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.onBeforeEntities(); // full mode (default off)
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_OPAQUE_TERRAIN, FrameStage.AFTER_OPAQUE_TERRAIN); // Vulkrow's subscribers in the slot
        });
        WorldRenderEvents.AFTER_ENTITIES.register(ctx -> {
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_ENTITIES, FrameStage.AFTER_ENTITIES); // Vulkrow's subscribers in the slot
            if (dev.elemore.vulkrow.temporal.TemporalFrame.IN_WORLD) // opaque copy for the reactive / T&C masks
                dev.elemore.vulkrow.temporal.TemporalRuntime.onAfterEntities();
        });
        WorldRenderEvents.AFTER_TRANSLUCENT.register(ctx -> {
            if (dev.elemore.vulkrow.temporal.TemporalFrame.IN_WORLD) // phase depth copy (Voxel-Aware reactive mode only)
                dev.elemore.vulkrow.temporal.TemporalRuntime.onAfterTranslucent();
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_TRANSLUCENT, FrameStage.AFTER_TRANSLUCENT); // Vulkrow's subscribers in the slot
        });
        WorldRenderEvents.LAST.register(ctx -> dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.AFTER_WEATHER, FrameStage.AFTER_WEATHER));
        WorldRenderEvents.END.register(ctx -> {
            // the Navidson pack path (default off: one volatile read)
            dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.onWorldEnd();
            dev.elemore.vulkrow.render.MainSlots.dispatch(dev.elemore.vulkrow.frame.MainGraph.Slot.WORLD_END, FrameStage.WORLD_END); // Vulkrow's subscribers in the slot
            FrameHooks.setInWorld(false);
        });
    }
}
