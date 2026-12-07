// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris), LGPL-3.0-only (NOTICE)
// Derived from Iris 12ea3bf1: common/src/main/java/net/irisshaders/iris/api/v0/item/IrisItemLightProvider.java (default
//   light emission of a held block item), mixin/MixinFogRenderer.java (captured water fog density), mixin/MixinLightTexture.java
//   (captured darknessLightFactor), mixin/MixinLevelRenderer.java (cloudTime).
// Modified by Vulkrow contributors (was runtime/IrisUniformSources, Iris's formulas over Minecraft state).
// Modified by Vulkrow contributors ((b2), 2026-12-03): the formulas moved back into Iris's own ported providers
//   (shaderpack.iris.uniforms); this class is now only the IrisInputs seam answered from Minecraft's client state.
package dev.elemore.vulkrow.shaderpack.runtime;

import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.shaderpack.iris.IrisInputs;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.DimensionId;
import dev.elemore.vulkrow.shaderpack.iris.shaderpack.materialmap.NamespacedId;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;
import org.joml.Vector3f;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * the {@link IrisInputs} seam answered from the running game for one frame (render thread). Iris's
 * own providers (ported under shaderpack.iris.uniforms) read it; nothing here computes a uniform. A new instance per frame
 * memoises the camera entity, player, biome and hit block of that frame.
 */
final class GameIrisInputs implements IrisInputs {
    private final Minecraft mc = Minecraft.getInstance();
    private final ClientLevel level = mc.level;
    private final float pt;
    private final Matrix4f modelView, projection;
    private final Vector3d camera;
    private final int width, height, dhRenderDistance;

    GameIrisInputs(float partialTick, double[] modelView, double[] projection, double[] cameraPos, int width, int height, int dhRenderDistance) {
        this.pt = partialTick;
        this.modelView = modelView == null ? new Matrix4f() : PackCamera.irisModelView(modelView); // Iris's ORTHONORMAL flag (transpose inverse)
        this.projection = mat(projection);
        this.camera = new Vector3d(cameraPos[0], cameraPos[1], cameraPos[2]);
        this.width = width;
        this.height = height;
        this.dhRenderDistance = dhRenderDistance;
    }

    private static Matrix4f mat(double[] d) {
        float[] f = new float[16];
        for (int i = 0; i < 16 && d != null; i++) f[i] = (float) d[i];
        return d == null ? new Matrix4f() : new Matrix4f().set(f);
    }

    private static Vector3d v(Vec3 v) {
        return new Vector3d(v.x, v.y, v.z);
    }

    // ---- slice (b)
    public float tickDelta() { return pt; }
    public Matrix4fc gbufferModelView() { return modelView; }
    public float timeOfDay(float td) { return level == null ? 0 : level.getTimeOfDay(td); }
    public long dayTime() { return level == null ? 0 : level.getDayTime(); }
    public OptionalLong fixedTime() { return level == null ? OptionalLong.empty() : level.dimensionType().fixedTime(); }
    public int moonPhase() { return level == null ? 0 : level.getMoonPhase(); }

    public NamespacedId dimension() {
        String d = level == null ? "minecraft:overworld" : level.dimension().location().toString();
        return switch (d) {
            case "minecraft:the_nether" -> DimensionId.NETHER;
            case "minecraft:the_end" -> DimensionId.END;
            case "minecraft:overworld" -> DimensionId.OVERWORLD;
            default -> new NamespacedId(d);
        };
    }

    public int mainTargetWidth() { return width; } // the size Vulkrow renders the pack at (Iris: the main render target)
    public int mainTargetHeight() { return height; }

    // ---- slice (b2)
    public Matrix4fc gbufferProjection() { return projection; }
    public Vector3d cameraPosition() { return new Vector3d(camera); }
    public boolean hasLevel() { return level != null; }
    public boolean hideGui() { return mc.options.hideGui; }
    public boolean rightHanded() { return mc.options.mainHand().get() == net.minecraft.world.entity.HumanoidArm.RIGHT; }
    public double gamma() { return mc.options.gamma().get(); }
    public String cameraType() { return mc.options.getCameraType().name(); }
    public String fluidInCamera() { return mc.gameRenderer.getMainCamera().getFluidInCamera().name(); }
    public int colorSpace() { return 0; } // Iris video setting ColorSpace.SRGB (Vulkrow has no colour space option)
    public String gameMode() { return mc.gameMode == null ? null : mc.gameMode.getPlayerMode().name(); }
    public float rainLevel(float td) { return level.getRainLevel(td); }
    public float thunderLevel(float td) { return level == null ? 0 : level.getThunderLevel(td); }
    public Vector3d skyColor(Vector3d p, float td) { return v(level.getSkyColor(new Vec3(p.x, p.y, p.z), td)); }
    public int dhRenderDistance() { return dhRenderDistance; }

    public int[] lightAt(int x, int y, int z) {
        BlockPos b = new BlockPos(x, y, z);
        return new int[]{level.getBrightness(LightLayer.BLOCK, b), level.getBrightness(LightLayer.SKY, b)};
    }

    public float fogStart() { return RenderSystem.getShaderFogStart(); }
    public float fogEnd() { return RenderSystem.getShaderFogEnd(); }
    public float[] fogColor() { return RenderSystem.getShaderFogColor(); }
    public boolean fogCylinder() { return RenderSystem.getShaderFogShape() == FogShape.CYLINDER; }

    /**
     * Iris MixinFogRenderer.setupFog head: with the eye in water 0.05 - waterVision^2 x 0.03 (+0.005 in a
     * HAS_CLOSER_WATER_FOG biome at the player's block), else -1.
     */
    public float fogDensity() {
        if (mc.gameRenderer.getMainCamera().getFluidInCamera() != FogType.WATER)
            return -1.0F;
        float d = 0.05F;
        if (mc.gameRenderer.getMainCamera().getEntity() instanceof LocalPlayer p) {
            d -= p.getWaterVision() * p.getWaterVision() * 0.03F;
            if (p.level().getBiome(p.blockPosition()).is(BiomeTags.HAS_CLOSER_WATER_FOG))
                d += 0.005F;
        }
        return d;
    }

    /**
     * LightTexture.updateLightTexture: h = darknessGamma x scale; calculateDarknessScale(player, h, pt) = max(0, cos((tickCount
     * - pt) x PI x 0.025) x 0.45 x h); Iris captures that return value times darknessEffectScale (MixinLightTexture), 0 without
     * a player.
     */
    public float darknessLightFactor() {
        LocalPlayer player = mc.player;
        if (player == null)
            return 0;
        double scale = mc.options.darknessEffectScale().get();
        MobEffectInstance dk = player.getEffect(MobEffects.DARKNESS);
        double gamma = (dk != null ? dk.getBlendFactor(player, pt) : 0) * scale;
        double dl = Math.max(0, Math.cos((player.tickCount - pt) * Math.PI * 0.025) * 0.45 * gamma);
        return (float) (dl * scale);
    }

    /** client ticks counted here (LevelRenderer.ticks is private): Iris cloudTime = (ticks + tickDelta) x 0.03 */
    private static long clientTicks, lastGameTime = Long.MIN_VALUE;

    public float cloudTime() {
        if (level == null)
            return 0;
        long gt = level.getGameTime();
        if (gt != lastGameTime) {
            if (lastGameTime != Long.MIN_VALUE)
                clientTicks += Math.max(0, Math.min(20, gt - lastGameTime));
            lastGameTime = gt;
        }
        return (clientTicks + pt) * 0.03F;
    }

    public DimensionInfo dimensionInfo() {
        if (level == null)
            return null;
        var t = level.dimensionType();
        return new DimensionInfo(t.minY(), t.height(), t.logicalHeight(), t.hasCeiling(), t.hasSkyLight(), t.ambientLight(),
                level.effects().getCloudHeight());
    }

    public Vector3d lightningBolt() {
        if (level == null)
            return null;
        for (Entity e : level.entitiesForRendering())
            if (e instanceof net.minecraft.world.entity.LightningBolt)
                return v(e.getPosition(mc.getTimer().getGameTimeDeltaPartialTick(true)));
        return null;
    }

    private CameraEntity cameraEntity;
    private boolean cameraEntityDone;

    public CameraEntity cameraEntity() {
        if (!cameraEntityDone) {
            cameraEntityDone = true;
            Entity e = mc.getCameraEntity();
            if (e != null) {
                boolean living = e instanceof LivingEntity;
                Effect blind = null, dark = null;
                float night = 0;
                Vector3d look = new Vector3d();
                if (e instanceof LivingEntity le) {
                    MobEffectInstance b = le.getEffect(MobEffects.BLINDNESS);
                    if (b != null)
                        blind = new Effect(b.isInfiniteDuration(), b.getDuration(), b.getBlendFactor(le, pt));
                    MobEffectInstance d = le.getEffect(MobEffects.DARKNESS);
                    if (d != null)
                        dark = new Effect(d.isInfiniteDuration(), d.getDuration(), d.getBlendFactor(le, pt));
                    if (le.hasEffect(MobEffects.NIGHT_VISION)) // vanilla getNightVisionScale needs the effect (Iris's mixin makes it 0 without)
                        night = net.minecraft.client.renderer.GameRenderer.getNightVisionScale(le, pt);
                    look = v(le.getViewVector(pt));
                }
                LocalPlayer lp = e instanceof LocalPlayer p ? p : null;
                // constantMood: Iris's BiomeAmbientSoundsHandler moodiness without the reset (VulkrowConstantMoodM -> ConstantMood)
                cameraEntity = new CameraEntity(v(e.position()), v(e.getEyePosition(pt)), v(e.getForward()), living, lp != null,
                        look, blind, dark, night, lp != null ? lp.getCurrentMood() : 0, ConstantMood.of(lp));
            }
        }
        return cameraEntity;
    }

    private Player player;
    private boolean playerDone;

    public Player player() {
        if (!playerDone) {
            playerDone = true;
            LocalPlayer p = mc.player;
            if (p != null)
                player = new Player(p.isCrouching(), p.isSprinting(), p.hurtTime, p.isInvisible(), p.isOnFire(), p.onGround(),
                        p.getHealth(), p.getMaxHealth(), p.getFoodData().getFoodLevel(), p.getArmorValue(), p.getAirSupply(),
                        p.getMaxAirSupply(), p.getWaterVision(), p.hasEffect(MobEffects.CONDUIT_POWER));
        }
        return player;
    }

    private static final Map<String, TagKey<Biome>> CATEGORY_TAGS = Map.ofEntries(
            Map.entry("WITHOUT_WANDERING_TRADER_SPAWNS", BiomeTags.WITHOUT_WANDERING_TRADER_SPAWNS),
            Map.entry("HAS_VILLAGE_SNOWY", BiomeTags.HAS_VILLAGE_SNOWY), Map.entry("IS_HILL", BiomeTags.IS_HILL),
            Map.entry("IS_TAIGA", BiomeTags.IS_TAIGA), Map.entry("IS_OCEAN", BiomeTags.IS_OCEAN), Map.entry("IS_JUNGLE", BiomeTags.IS_JUNGLE),
            Map.entry("IS_FOREST", BiomeTags.IS_FOREST), Map.entry("IS_BADLANDS", BiomeTags.IS_BADLANDS),
            Map.entry("IS_NETHER", BiomeTags.IS_NETHER), Map.entry("IS_END", BiomeTags.IS_END), Map.entry("IS_BEACH", BiomeTags.IS_BEACH),
            Map.entry("HAS_DESERT_PYRAMID", BiomeTags.HAS_DESERT_PYRAMID), Map.entry("IS_RIVER", BiomeTags.IS_RIVER),
            Map.entry("HAS_CLOSER_WATER_FOG", BiomeTags.HAS_CLOSER_WATER_FOG),
            Map.entry("PLAYS_UNDERWATER_MUSIC", BiomeTags.PLAYS_UNDERWATER_MUSIC),
            Map.entry("WITHOUT_ZOMBIE_SIEGES", BiomeTags.WITHOUT_ZOMBIE_SIEGES), Map.entry("IS_MOUNTAIN", BiomeTags.IS_MOUNTAIN));

    private BiomeInfo biome;

    public BiomeInfo playerBiome() {
        LocalPlayer p = mc.player;
        if (biome == null && p != null) {
            BlockPos pos = p.blockPosition();
            net.minecraft.core.Holder<Biome> h = p.level().getBiome(pos);
            Set<String> tags = new LinkedHashSet<>();
            CATEGORY_TAGS.forEach((n, t) -> {
                if (h.is(t)) tags.add(n);
            });
            biome = new BiomeInfo(h.unwrapKey().map(k -> k.location().toString()).orElse(null), tags,
                    h.value().getPrecipitationAt(pos).name(), downfall(h.value()), h.value().getBaseTemperature());
        }
        return biome;
    }

    public HeldItem heldItem(boolean mainHand) {
        LocalPlayer p = mc.player;
        if (p == null)
            return null;
        ItemStack s = p.getItemInHand(mainHand ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND);
        if (s == null)
            return null;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(s.getItem());
        int light = 0;
        if (s.getItem() instanceof BlockItem bi) { // IrisItemLightProvider.getLightEmission default
            BlockState st = bi.getBlock().defaultBlockState();
            var props = s.getComponents().get(DataComponents.BLOCK_STATE);
            if (props != null)
                st = props.apply(st);
            light = st.getLightEmission();
        }
        return new HeldItem(new NamespacedId(id.getNamespace(), id.getPath()), light, new Vector3f(1, 1, 1));
    }

    private SelectedBlock selected;
    private boolean selectedDone;

    public SelectedBlock selectedBlock() {
        if (!selectedDone) {
            selectedDone = true;
            HitResult hit = mc.hitResult;
            if (level != null && outlineShown() && hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK) {
                BlockPos bp = bh.getBlockPos();
                BlockState st = level.getBlockState(bp);
                selected = new SelectedBlock(bp.getX(), bp.getY(), bp.getZ(), st.isAir(), level.getWorldBorder().isWithinBounds(bp),
                        PackBlockStates.id(st)); // the pack's block.properties id per state, -1 unmapped (Iris's default)
            }
        }
        return selected;
    }

    /**
     * GameRenderer.shouldRenderBlockOutline (private; Iris reads it through an accessor): a player camera entity with the GUI
     * shown that may build, or a spectator looking at a block with a menu. UNVERIFIED approximation: the adventure-mode
     * can-break / can-place item predicates count as false.
     */
    private boolean outlineShown() {
        if (!(mc.getCameraEntity() instanceof net.minecraft.world.entity.player.Player pl) || mc.options.hideGui)
            return false;
        if (pl.getAbilities().mayBuild)
            return true;
        if (mc.hitResult instanceof BlockHitResult bh && mc.hitResult.getType() == HitResult.Type.BLOCK && mc.gameMode != null
                && mc.gameMode.getPlayerMode() == net.minecraft.world.level.GameType.SPECTATOR)
            return level.getBlockState(bh.getBlockPos()).getMenuProvider(level, bh.getBlockPos()) != null;
        return false;
    }

    private static final Map<Biome, Float> DOWNFALL = new java.util.WeakHashMap<>();
    private static java.lang.reflect.Field climate;
    private static java.lang.reflect.Method downfallGetter;

    /**
     * Biome.climateSettings and its record type are private (Iris reads them through a mixin): the field is found once
     * by being the record-typed field, the downfall as the record's second float component (hasPrecipitation,
     * temperature, temperatureModifier, downfall); cached per biome. Mapping-independent (no names).
     */
    static float downfall(Biome b) {
        Float f = DOWNFALL.get(b);
        if (f != null)
            return f;
        float v = 0;
        try {
            if (climate == null)
                for (java.lang.reflect.Field fl : Biome.class.getDeclaredFields())
                    if (fl.getType().isRecord() && fl.getType().getEnclosingClass() == Biome.class) {
                        int floats = 0;
                        for (java.lang.reflect.RecordComponent rc : fl.getType().getRecordComponents())
                            if (rc.getType() == float.class && ++floats == 2) {
                                fl.setAccessible(true);
                                downfallGetter = rc.getAccessor();
                                downfallGetter.setAccessible(true);
                                climate = fl;
                            }
                    }
            if (climate != null)
                v = (Float) downfallGetter.invoke(climate.get(b));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        DOWNFALL.put(b, v);
        return v;
    }
}
