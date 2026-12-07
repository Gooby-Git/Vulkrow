package dev.elemore.vulkrow.deferred;

import dev.elemore.vulkrow.rt.RtLookModel;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.material.FogType;

/**
 * the game state the look needs ({@link RtLookModel.Inputs}), read on the render thread. Sun: vanilla's celestial
 * transform puts the sun at (-sin a, cos a, 0) for a = timeOfDay * 2 pi, i.e. elevation asin(cos a), azimuth -90 / +90 degrees in RtLookModel's convention (x = cos e sin az).
 */
final class LookInputs {
    private LookInputs() {}

    static final boolean MIST_ALWAYS = "always".equals(System.getProperty("vulkrow.deferred.mist"));

    static void fill(RtLookModel.Inputs in, ClientLevel level, Camera camera, float partialTick) {
        double a = level.getTimeOfDay(partialTick) * Math.PI * 2.0;
        in.sunElevationDeg = (float) Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, Math.cos(a)))));
        in.sunAzimuthDeg = Math.sin(a) > 0.0 ? -90f : 90f;
        in.rain = level.getRainLevel(partialTick);
        in.thunder = level.getThunderLevel(partialTick);
        in.underwater = camera.getFluidInCamera() == FogType.WATER;
        in.timeSeconds = (level.getGameTime() % 72000L + partialTick) / 20f;
        var p = camera.getPosition();
        float[] w = RtLookModel.elementWeights(p.x, p.z);
        System.arraycopy(w, 0, in.elementWeights, 0, 4);
        in.exposure = RtLookModel.EXPOSURE_DAY;
    }

    /** The look sky replaces vanilla's only where vanilla draws its normal (overworld) sky: not the Nether, the End or a mod sky. */
    static boolean lookSkyDimension(ClientLevel level) {
        return level.effects().skyType() == net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.NORMAL
                && net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD_EFFECTS.equals(level.dimensionType().effectsLocation());
    }

    /** the main camera sits in water or lava (the same input the atmosphere pass uses to step aside) */
    static boolean cameraInFluid() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        return mc.gameRenderer.getMainCamera().getFluidInCamera() != FogType.NONE;
    }

    /** Gate: height fog only with far terrain (Distant Terrain on). */
    static boolean heightFogWanted() {
        return MIST_ALWAYS || dev.elemore.vulkrow.lod.LodFeature.active();
    }

    static void vanillaFog(float[] out) {
        float[] c = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        out[0] = c[0];
        out[1] = c[1];
        out[2] = c[2];
        out[3] = c[3];
    }
}
