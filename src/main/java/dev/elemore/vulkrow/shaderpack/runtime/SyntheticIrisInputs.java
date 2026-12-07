// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.vulkrow.shaderpack.runtime;

import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.DimensionId;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;
import org.joml.Vector3f;

import java.util.OptionalLong;
import java.util.Set;

/**
 * a synthetic game state for Iris's ported uniform providers (offline tests and the conformance tool).
 * Every field is public and mutable; the defaults are a third-person survival player in a raining plains afternoon,
 * camera 4 blocks behind the eye, a torch in the off hand, a block selected. {@link #scene} is the state of the offline
 * replay world ({@link SyntheticScene}, {@link SyntheticFullScene}),: those scenes build
 * {@code IrisUniformTable.common} over it, so their uniform names and formulas are Iris's, as in game.
 */
public class SyntheticIrisInputs implements IrisInputs {
    public float tickDelta = 0.25f, timeOfDay = 0.1f, rain = 0.6f, thunder = 1.4f;
    public long dayTime = 25000;
    public OptionalLong fixedTime = OptionalLong.empty();
    public int moonPhase = 2, width = 1920, height = 1080, dhRenderDistance = 64;
    public NamespacedId dimension = DimensionId.OVERWORLD;
    public Matrix4f modelView = new Matrix4f().rotateX(0.3f).rotateY(-1.1f), projection = new Matrix4f().perspective(1.2f, 16f / 9f, 0.05f, 1024f);
    public Vector3d camera = new Vector3d(100.3, 74.6, -50.2);
    public boolean hasLevel = true, hideGui = false, rightHanded = true;
    public double gamma = 0.75;
    public String cameraType = "THIRD_PERSON_BACK", fluid = "NONE", gameMode = "SURVIVAL";
    public CameraEntity cameraEntity = new CameraEntity(new Vector3d(100.3, 70.0, -46.2), new Vector3d(100.3, 71.62, -46.2),
            new Vector3d(0, 0, -1), true, true, new Vector3d(0, -0.2, -0.98), new Effect(false, 10, 1f), null, 0f, 0.3f, 0.6f);
    public Player player = new Player(false, true, 3, false, false, true, 15f, 20f, 17, 8, 200, 300, 0.4f, true);
    public int blockLight = 7, skyLight = 12;
    public float darknessLightFactor = 0.1f, cloudTime = 123.5f, fogDensity = -1f, fogStart = 10f, fogEnd = 200f;
    public float[] fogColor = {0.5f, 0.6f, 0.7f, 1f};
    public boolean fogCylinder = true;
    public DimensionInfo dimensionInfo = new DimensionInfo(-64, 384, 384, false, true, 0f, 192.33f);
    public Vector3d lightningBolt = null;
    public SelectedBlock selectedBlock = new SelectedBlock(101, 69, -48, false, true, 10002);
    public BiomeInfo biome = new BiomeInfo("minecraft:plains", Set.of("HAS_VILLAGE_PLAINS"), "RAIN", 0.4f, 0.8f);
    public HeldItem mainHand = new HeldItem(new NamespacedId("minecraft", "stone"), 0, new Vector3f(1, 1, 1));
    public HeldItem offHand = new HeldItem(new NamespacedId("minecraft", "torch"), 14, new Vector3f(1, 1, 1));
    /** level sky colour; null = the default test gradient (varies with y) */
    public Vector3d skyColorFixed = null;
    /** lightAt adds (y & 1) to the block light (the provider tests use it to see which block was sampled) */
    public boolean lightParity = true;

    /**
     * the offline replay world: first-person survival player at {@code eye} looking through {@code view}
     * (column-major), clear weather, worldTime 4800 of day 3 with Iris's sunAngle 0.2, full sky light, plains, empty hands,
     * no selected block. The values match the hand-written set the scenes used before, where an input maps to one.
     */
    public static SyntheticIrisInputs scene(double[] view, double[] proj, double[] eye, double[] lookWorld, int width, int height) {
        SyntheticIrisInputs s = new SyntheticIrisInputs();
        s.tickDelta = 0;
        s.timeOfDay = 0.95f; // Iris sunAngle = timeOfDay - 0.75 = 0.2
        s.dayTime = 3 * 24000 + 4800;
        s.moonPhase = 0;
        s.width = width;
        s.height = height;
        s.dhRenderDistance = (int) Math.floor(SyntheticScene.FAR / 16); // Iris without DH = the render distance in chunks (was 32)
        s.modelView = new Matrix4f().set(f(view));
        s.projection = new Matrix4f().set(f(proj));
        s.camera = new Vector3d(eye[0], eye[1], eye[2]);
        s.gamma = 1.0;
        s.cameraType = "FIRST_PERSON";
        Vector3d look = new Vector3d(lookWorld[0], lookWorld[1], lookWorld[2]).normalize();
        s.cameraEntity = new CameraEntity(new Vector3d(eye[0], eye[1] - 1.62, eye[2]), new Vector3d(eye[0], eye[1], eye[2]),
                look, true, true, new Vector3d(look), null, null, 0f, 0f, 0f);
        s.player = new Player(false, false, 0, false, false, true, 20f, 20f, 20, 0, 300, 300, 0f, false);
        s.rain = 0;
        s.thunder = 0;
        s.blockLight = 0;
        s.skyLight = 15;
        s.lightParity = false;
        s.darknessLightFactor = 0;
        s.cloudTime = 0;
        s.fogDensity = 0;
        s.fogStart = 120;
        s.fogEnd = 192;
        s.fogColor = new float[]{0.63f, 0.74f, 0.86f, 1f};
        s.skyColorFixed = new Vector3d(0.47, 0.65, 1.0);
        s.dimensionInfo = new DimensionInfo(-64, 384, 384, false, true, 0f, 192f);
        s.selectedBlock = null;
        s.biome = new BiomeInfo("minecraft:plains", Set.of(), "RAIN", 0.4f, 0.8f);
        s.mainHand = HeldItem.AIR;
        s.offHand = HeldItem.AIR;
        return s;
    }

    private static float[] f(double[] m) {
        float[] r = new float[16];
        for (int i = 0; i < 16; i++)
            r[i] = (float) m[i];
        return r;
    }

    public float tickDelta() { return tickDelta; }
    public Matrix4fc gbufferModelView() { return modelView; }
    public float timeOfDay(float td) { return timeOfDay; }
    public long dayTime() { return dayTime; }
    public OptionalLong fixedTime() { return fixedTime; }
    public int moonPhase() { return moonPhase; }
    public NamespacedId dimension() { return dimension; }
    public int mainTargetWidth() { return width; }
    public int mainTargetHeight() { return height; }
    public Matrix4fc gbufferProjection() { return projection; }
    public Vector3d cameraPosition() { return new Vector3d(camera); }
    public boolean hasLevel() { return hasLevel; }
    public boolean hideGui() { return hideGui; }
    public boolean rightHanded() { return rightHanded; }
    public double gamma() { return gamma; }
    public String cameraType() { return cameraType; }
    public String fluidInCamera() { return fluid; }
    public CameraEntity cameraEntity() { return cameraEntity; }
    public Player player() { return player; }
    public String gameMode() { return gameMode; }
    public float rainLevel(float td) { return rain; }
    public float thunderLevel(float td) { return thunder; }
    public Vector3d skyColor(Vector3d p, float td) { return skyColorFixed != null ? new Vector3d(skyColorFixed) : new Vector3d(0.47 + p.y * 0.001, 0.65, 1.0); }
    public int[] lightAt(int x, int y, int z) { return new int[]{blockLight + (lightParity ? y & 1 : 0), skyLight}; }
    public float darknessLightFactor() { return darknessLightFactor; }
    public float cloudTime() { return cloudTime; }
    public float fogDensity() { return fogDensity; }
    public float fogStart() { return fogStart; }
    public float fogEnd() { return fogEnd; }
    public float[] fogColor() { return fogColor; }
    public boolean fogCylinder() { return fogCylinder; }
    public DimensionInfo dimensionInfo() { return hasLevel ? dimensionInfo : null; }
    public Vector3d lightningBolt() { return lightningBolt; }
    public SelectedBlock selectedBlock() { return selectedBlock; }
    public BiomeInfo playerBiome() { return biome; }
    public HeldItem heldItem(boolean main) { return main ? mainHand : offHand; }
    public int dhRenderDistance() { return dhRenderDistance; }
}
