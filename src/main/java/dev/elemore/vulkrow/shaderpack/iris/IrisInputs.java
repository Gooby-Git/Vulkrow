// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.iris;

import dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;

import java.util.OptionalLong;

/**
 * (b) seam: the game state Iris's uniform providers read from Minecraft / CapturedRenderingState, supplied by
 * Vulkrow once per frame (runtime GameInputs; offline harnesses set their own). The ported providers call {@link #current()}
 * where Iris calls {@code Minecraft.getInstance()...}; every such line is marked VULKROW: in the provider.
 */
public interface IrisInputs {
    /** CapturedRenderingState.getTickDelta */
    float tickDelta();

    /** CapturedRenderingState.getGbufferModelView (the world model-view with the camera pose) */
    Matrix4fc gbufferModelView();

    /** ClientLevel.getTimeOfDay(tickDelta) */
    float timeOfDay(float tickDelta);

    /** ClientLevel.getDayTime */
    long dayTime();

    /** ClientLevel.dimensionType().fixedTime() */
    OptionalLong fixedTime();

    /** ClientLevel.getMoonPhase */
    int moonPhase();

    /** Iris.getCurrentDimension: the DimensionId.OVERWORLD / NETHER / END constants for the vanilla dimensions (Iris compares with ==) */
    NamespacedId dimension();

    /** Minecraft.getMainRenderTarget().width / height */
    int mainTargetWidth();

    int mainTargetHeight();

    // ---- slice (b2): CommonUniforms, IrisExclusiveUniforms, BiomeUniforms, IdMapUniforms, FogUniforms, MatrixUniforms.
    // Defaults are the "no level / no player / no camera entity" answers, so an implementation overrides what it has.

    /** CapturedRenderingState.getGbufferProjection */
    default Matrix4fc gbufferProjection() { return new Matrix4f(); }

    /** CameraUniforms.getUnshiftedCameraPosition (the main camera's position) */
    default Vector3d cameraPosition() { return new Vector3d(); }

    /** Minecraft.level != null */
    default boolean hasLevel() { return false; }

    /** options.hideGui */
    default boolean hideGui() { return false; }

    /** options.mainHand() == HumanoidArm.RIGHT */
    default boolean rightHanded() { return true; }

    /** options.gamma() */
    default double gamma() { return 0.5; }

    /** options.getCameraType().name(): FIRST_PERSON, THIRD_PERSON_BACK, THIRD_PERSON_FRONT */
    default String cameraType() { return "FIRST_PERSON"; }

    /** Camera.getFluidInCamera().name(): NONE, WATER, LAVA, POWDER_SNOW */
    default String fluidInCamera() { return "NONE"; }

    /** IrisVideoSettings.colorSpace.ordinal() */
    default int colorSpace() { return 0; }

    /** the camera entity, null without one */
    default CameraEntity cameraEntity() { return null; }

    /** Minecraft.player, null without one */
    default Player player() { return null; }

    /** gameMode.getPlayerMode().name() (SURVIVAL, CREATIVE, ADVENTURE, SPECTATOR); null without a game mode */
    default String gameMode() { return null; }

    /** ClientLevel.getRainLevel / getThunderLevel (only asked with a level) */
    default float rainLevel(float tickDelta) { return 0; }

    default float thunderLevel(float tickDelta) { return 0; }

    /** ClientLevel.getSkyColor(position, tickDelta) (only asked with a level and a camera entity) */
    default Vector3d skyColor(Vector3d position, float tickDelta) { return new Vector3d(); }

    /** block and sky light (0..15) of the level at a block position (only asked with a level) */
    default int[] lightAt(int x, int y, int z) { return new int[2]; }

    /** CapturedRenderingState: darknessLightFactor, cloudTime, fogDensity (-1 when the fog is not water fog) */
    default float darknessLightFactor() { return 0; }

    default float cloudTime() { return 0; }

    default float fogDensity() { return -1; }

    /** RenderSystem fog state: start, end, colour (rgba), shape CYLINDER */
    default float fogStart() { return 0; }

    default float fogEnd() { return 1; }

    default float[] fogColor() { return new float[4]; }

    default boolean fogCylinder() { return false; }

    /** the level's dimension type (null without a level) */
    default DimensionInfo dimensionInfo() { return null; }

    /** a LightningBolt among level.entitiesForRendering, its position at the timer's partial tick; null when none */
    default Vector3d lightningBolt() { return null; }

    /** the block the crosshair hits when the outline would render (GameRenderer.shouldRenderBlockOutline); null otherwise */
    default SelectedBlock selectedBlock() { return null; }

    /** the biome at the player's block position (only asked with a player) */
    default BiomeInfo playerBiome() { return null; }

    /** the item in a hand of the player (only asked with a player) */
    default HeldItem heldItem(boolean mainHand) { return HeldItem.AIR; }

    /** DHCompat.getRenderDistance (Vulkrow: its LOD distance in chunks) */
    default int dhRenderDistance() { return 0; }

    /** the camera entity's state as Iris's providers read it */
    record CameraEntity(Vector3d position, Vector3d eyePosition, Vector3d forward, boolean living, boolean localPlayer,
                        Vector3d viewVector, Effect blindness, Effect darkness, float nightVisionScale, float mood,
                        float constantMood) {}

    /** a MobEffectInstance: infinite duration, remaining duration in ticks, getBlendFactor(entity, tickDelta) */
    record Effect(boolean infinite, int duration, float blendFactor) {}

    /** LocalPlayer state as Iris's providers read it */
    record Player(boolean crouching, boolean sprinting, int hurtTime, boolean invisible, boolean onFire, boolean onGround,
                  float health, float maxHealth, int foodLevel, int armor, int air, int maxAir, float waterVision,
                  boolean conduitPower) {}

    /** DimensionType minY / height / logicalHeight / hasCeiling / hasSkyLight / ambientLight and effects().getCloudHeight() */
    record DimensionInfo(int minY, int height, int logicalHeight, boolean hasCeiling, boolean hasSkyLight, float ambientLight,
                         float cloudHeight) {}

    /** the hit block: position, BlockState.isAir, worldBorder.isWithinBounds, the pack's block state id (getBlockStateIds) */
    record SelectedBlock(int x, int y, int z, boolean air, boolean withinBorder, int stateId) {}

    /**
     * the biome at the player: its registry key ("minecraft:plains"; null when unbound), the tags it is in (BiomeTags
     * names, e.g. "IS_OCEAN"), getPrecipitationAt (NONE / RAIN / SNOW), downfall, base temperature
     */
    record BiomeInfo(String key, java.util.Set<String> tags, String precipitation, float downfall, float baseTemperature) {}

    /** a held stack: item registry id, IrisItemLightProvider light emission and colour */
    record HeldItem(NamespacedId id, int lightEmission, org.joml.Vector3f lightColor) {
        public static final HeldItem AIR = new HeldItem(new NamespacedId("minecraft", "air"), 0, new org.joml.Vector3f(1, 1, 1));
    }

    /**
     * The PackDirectives getters Iris's providers read (VULKROW: Iris passes PackDirectives; Vulkrow's runtime holds the same
     * Iris-folded values as directive strings, so the providers take this view of them).
     */
    interface Directives {
        float getSunPathRotation();

        float getEyeBrightnessHalfLife();

        float getWetnessHalfLife();

        float getDrynessHalfLife();

        boolean isOldHandLight();

        float getShadowIntervalSize();

        float getShadowNearPlane();

        float getShadowFarPlane();

        float getShadowDistance();

        /** PackDirectives defaults (PackDirectives / PackShadowDirectives field initialisers) */
        Directives DEFAULTS = of(0, 10, 600, 200, true, 2, -100.05f, 156, 160);

        static Directives of(float sunPath, float eyeHalf, float wetHalf, float dryHalf, boolean oldHandLight, float interval,
                             float near, float far, float distance) {
            return new Directives() {
                public float getSunPathRotation() { return sunPath; }
                public float getEyeBrightnessHalfLife() { return eyeHalf; }
                public float getWetnessHalfLife() { return wetHalf; }
                public float getDrynessHalfLife() { return dryHalf; }
                public boolean isOldHandLight() { return oldHandLight; }
                public float getShadowIntervalSize() { return interval; }
                public float getShadowNearPlane() { return near; }
                public float getShadowFarPlane() { return far; }
                public float getShadowDistance() { return distance; }
            };
        }
    }

    IrisInputs NONE = new IrisInputs() {
        public float tickDelta() { return 0; }
        public Matrix4fc gbufferModelView() { return new Matrix4f(); }
        public float timeOfDay(float td) { return 0; }
        public long dayTime() { return 0; }
        public OptionalLong fixedTime() { return OptionalLong.empty(); }
        public int moonPhase() { return 0; }
        public NamespacedId dimension() { return new NamespacedId("minecraft", "overworld"); }
        public int mainTargetWidth() { return 1; }
        public int mainTargetHeight() { return 1; }
    };

    static IrisInputs current() {
        return Holder.current;
    }

    static void set(IrisInputs in) {
        Holder.current = in == null ? NONE : in;
    }

    final class Holder {
        static volatile IrisInputs current = NONE;

        private Holder() {}
    }
}
