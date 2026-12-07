// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.nav.atmos.AtmosApply;
import dev.elemore.vulkrow.nav.atmos.AtmosModel;
import dev.elemore.vulkrow.nav.light.LightVolume;
import dev.elemore.vulkrow.nav.light.LightVoxels;
import dev.elemore.vulkrow.nav.sky.SkyModel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;

/**
 * the No-RT atmosphere in the game frame, with the nav render graph on, every
 * dimension, at WORLD_END priority 880 (after the weather; before the storm fog 900, the bloom source 950 and
 * DeferredRuntime's own 1000): a main depth copy, this frame's block, then {@link AtmosApply}'s one draw. Inputs: the No-RT
 * shadow block + maps when the shadow pass ran this frame (shafts), the coloured light volume (light fog), the height
 * fog parameters (the look's mist then steps aside), the settings noRtShafts / noRtLightFog / noRtFogWall. Skipped with the
 * camera in a fluid (the water pass owns that view) and when nothing would change. {@code -Dvulkrow.nav.atmos=off} kills it;
 * a failure turns it off for the session with one log line.
 */
final class AtmosFrame implements AutoCloseable {
    static final String OWNER = "vulkrow-atmos-frame";
    static final boolean ENABLED = !"off".equals(System.getProperty("vulkrow.nav.atmos"));
    private AtmosApply apply;
    private RenderTargetHandle depth;
    private boolean dead;
    private final AtmosModel.Frame f = new AtmosModel.Frame();
    private final float[] sun = new float[3];
    private final GpuTexture[] maps = new GpuTexture[4];
    private float eyeSky = 1f;
    private long lastNanos, lastStatsLog;
    private Object easedDim;
    private long convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch(); // converge restarts the easing at its target

    private boolean ready(GpuCore core) {
        if (dead) return false;
        if (apply != null) return true;
        try {
            apply = new AtmosApply(core);
            RenderTargetHandle[] made = new RenderTargetHandle[1];
            core.runOutsideMainPass(() -> made[0] = core.createTarget(OWNER, "No-RT atmosphere depth", VulkrowTargets.Format.DEPTH32F, 0, 0, 1));
            depth = made[0];
            if (depth == null) throw new IllegalStateException("atmosphere depth copy refused: " + core.lastRefusal());
            DeferredRuntime.LOG.info("Vulkrow: No-RT atmosphere ready (shafts {} steps over {} blocks, light fog {} steps over {} blocks)",
                    AtmosModel.SHAFT_STEPS, AtmosModel.SHAFT_RANGE, AtmosModel.LIGHT_FOG_STEPS, AtmosModel.LIGHT_FOG_RANGE);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Vulkrow: No-RT atmosphere off for this session ({})", e.toString());
        close();
        return false;
    }

    static int dimension(ClientLevel level) {
        var fx = level.dimensionType().effectsLocation();
        if (net.minecraft.world.level.dimension.BuiltinDimensionTypes.NETHER_EFFECTS.equals(fx)) return AtmosModel.DIM_NETHER;
        if (net.minecraft.world.level.dimension.BuiltinDimensionTypes.END_EFFECTS.equals(fx)) return AtmosModel.DIM_END;
        return AtmosModel.DIM_OVERWORLD;
    }

    /** WORLD_END priority 880 */
    void worldEnd(FrameContext c, boolean gbufferFrame) {
        if (!gbufferFrame || dead || c.isShadowPass()) return;
        if (dev.elemore.vulkrow.nav.NortWorld.atmosRan(c.frameIndex())) return; // the main frame graph's atmos.* drew it
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        var camera = mc.gameRenderer.getMainCamera();
        if (LookInputs.cameraInFluid()) return;
        var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
        float pt = c.partialTick();
        var cam = c.cameraPos();
        long frame = c.frameIndex();

        // eased eye sky light (1.5 s), restarted per dimension
        long now = System.nanoTime();
        float target = level.getBrightness(LightLayer.SKY, BlockPos.containing(cam.x(), cam.y(), cam.z())) / 15f;
        if (easedDim != level.dimension() || convergeSeen != dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch()) {
            easedDim = level.dimension();
            convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();
            eyeSky = target;
        } else {
            float dt = dev.elemore.vulkrow.frame.Rw.heldDt(Math.min(0.25f, (now - lastNanos) / 1e9f), 0.25f);
            eyeSky += (target - eyeSky) * Math.min(1f, dt / 1.5f);
        }
        lastNanos = now;

        f.dimension = dimension(level);
        f.camBlockX = (int) Math.floor(cam.x());
        f.camBlockY = (int) Math.floor(cam.y());
        f.camBlockZ = (int) Math.floor(cam.z());
        f.camFracX = (float) (cam.x() - f.camBlockX);
        f.camFracY = (float) (cam.y() - f.camBlockY);
        f.camFracZ = (float) (cam.z() - f.camBlockZ);
        f.time = (level.getGameTime() % 72000L + pt) / 20f;
        f.ditherOffset = dev.elemore.vulkrow.frame.Rw.HOLD ? 0f : (float) ((frame * 0.6180339887498949) % 1.0); // oracle time hold
        f.flags = 0;
        float[] skyTint = LookPasses.elementTint(cam.x(), cam.z(), 0.7f), lightTint = LookPasses.elementTint(cam.x(), cam.z(), 0.6f); // Navidson NV_ELEMENT_SKY 0.70 (shipped), light 0.6
        float[] fc = RenderSystem.getShaderFogColor();
        for (int i = 0; i < 3; i++) f.fog[i] = clamp01(fc[i] * skyTint[i]);

        // shafts: the sky's sun (Navidson's tilted path), the moon opposite; rain thins them
        SkyModel.sunDir(level.getTimeOfDay(pt), SkyModel.SUN_PATH_DEG, sun);
        float rain = level.getRainLevel(pt);
        boolean moon = sun[1] < 0f;
        float h = Math.abs(sun[1]);
        float lightUp = AtmosModel.smooth(0.0f, 0.08f, h) * (moon ? 0.5f : 1f);
        ShadowPass sp = DeferredRuntime.shadows().pass(frame);
        // this frame's main plan reads the maps in atmos.march (DEPTH_READ_ONLY from the WORLD_END slot to the
        // frame end): an api 4 draw sampling them in GENERAL now would see the wrong layout, so no shafts on this fallback
        if (dev.elemore.vulkrow.nav.NortWorld.atmosMapsPlanned()) sp = null;
        f.shaftStrength = sp == null || sp.block() == null ? 0f : Math.max(0, Math.min(200, cfg.noRtShafts)) / 100f * lightUp;
        if (f.shaftStrength > 0f) {
            f.flags |= AtmosModel.F_SHADOWS | (sp.quality.navidson() ? AtmosModel.F_NAVIDSON : 0);
            f.shaftSigma = AtmosModel.shaftSigma(AtmosModel.SHAFT_SIGMA, sun[1], eyeSky, rain);
            f.shaftExt = 0.5f * AtmosModel.shaftSigma(AtmosModel.SHAFT_SIGMA, sun[1], 1f, rain); // review: no shade boost in the extinction (no flat veil in caves)
            float[] col = AtmosModel.shaftColour(h, moon, rain);
            for (int i = 0; i < 3; i++) f.shaftColour[i] = col[i] * lightTint[i];
            for (int i = 0; i < 4; i++) maps[i] = sp.cascades[Math.min(i, sp.cascades.length - 1)];
        }

        // coloured light fog: the volume when it runs; quieter in daylight in the open (it adds light)
        LightVoxels lv = DeferredRuntime.lightVoxels();
        LightVolume vol = lv == null ? null : lv.volume();
        float day = AtmosModel.smooth(-0.10f, 0.12f, sun[1]);
        boolean skyDim = f.dimension == AtmosModel.DIM_OVERWORLD;
        f.lightFog = vol == null ? 0f : Math.max(0, Math.min(200, cfg.noRtLightFog)) / 100f * 0.85f * (1f - 0.6f * eyeSky * (skyDim ? day : 0f)); // Navidson COLORED_LIGHT_FOG_I 0.85
        if (f.lightFog > 0f) {
            int[] cs = lv.cameraSection();
            f.csX = cs[0];
            f.csY = cs[1];
            f.csZ = cs[2];
            f.flags |= AtmosModel.F_VOLUME;
        }

        // distance fogs
        f.fogOpacity = 0f;
        LookPasses look = DeferredRuntime.look();
        if (f.dimension == AtmosModel.DIM_OVERWORLD && look.mist(f)) look.atmosMistFrame = frame;
        f.wall = f.dimension == AtmosModel.DIM_OVERWORLD && cfg.noRtFogWall > 0 ? Math.max(64, Math.min(1024, cfg.noRtFogWall)) : 0f;
        f.wallSoft = 0.8f; // Navidson NV_FOG_WALL_SOFTNESS 80 (shipped)
        dimFog(f, fc);

        if (f.idle()) {
            look.atmosMistFrame = -1;
            return;
        }
        GpuCore core = GpuCore.get();
        if (!ready(core)) {
            look.atmosMistFrame = -1;
            return;
        }
        try {
            core.runOutsideMainPass(() -> {
                core.fitPhase(depth);
                core.mainDepthCopy(depth);
            });
            apply.writeBlock(f);
            boolean shadows = (f.flags & AtmosModel.F_SHADOWS) != 0, volume = (f.flags & AtmosModel.F_VOLUME) != 0;
            core.profileBegin(AtmosApply.OWNER, "atmosphere");
            apply.draw(c.projectionMatrix(), c.viewMatrix(), depth, shadows ? sp.block() : null, shadows ? maps : null,
                    volume ? vol.current() : null, volume ? vol.tags : null);
            core.profileEnd(AtmosApply.OWNER);
            if (DeferredRuntime.STATS && now - lastStatsLog > 5_000_000_000L) {
                lastStatsLog = now;
                DeferredRuntime.LOG.info("Vulkrow: No-RT atmosphere: dim {} shafts {} (sigma {}, {}) light fog {} mist {} wall {} eye sky {}; GPU ms {}",
                        f.dimension, fmt(f.shaftStrength), fmt(f.shaftSigma), (f.flags & AtmosModel.F_NAVIDSON) != 0 ? "navidson map" : "cascades",
                        fmt(f.lightFog), fmt(f.fogOpacity), fmt(f.wall), fmt(eyeSky), fmt(core.profileMs(AtmosApply.OWNER, "atmosphere")));
            }
        } catch (RuntimeException e) {
            look.atmosMistFrame = -1;
            die(e);
        }
    }

    /** Nether: a hot haze lying on the lava sea; End: a violet haze round the islands (own constants) */
    static void dimFog(AtmosModel.Frame f, float[] fc) {
        f.dimCap = 0f;
        if (f.dimension == AtmosModel.DIM_NETHER) {
            f.dimExt = 0.012f;
            f.dimHeight = 24f;
            f.dimCap = 0.35f;
            f.dimBase = 40f; // the lava sea is at y 31
            for (int i = 0; i < 3; i++) f.dimColour[i] = clamp01(fc[i] + (LAVA[i] - fc[i]) * 0.45f);
        } else if (f.dimension == AtmosModel.DIM_END) {
            f.dimExt = 0.008f;
            f.dimHeight = 48f;
            f.dimCap = 0.45f;
            f.dimBase = 40f;
            System.arraycopy(END_HAZE, 0, f.dimColour, 0, 3);
        }
    }

    /** the Nether haze's lava colour (display) */
    static final float[] LAVA = {0.85f, 0.32f, 0.10f};

    // ------------------------------------------------------------------------------------------------ graph path

    private final net.minecraft.core.BlockPos.MutableBlockPos eyePos = new net.minecraft.core.BlockPos.MutableBlockPos();
    private final float[] tintW = new float[4], skyTint = new float[3], lightTint = new float[3], graphSun = new float[3];

    /**
     * the main frame graph's atmosphere settings for this frame (nav.NortWorld, WORLD_END before this pass's own
     * hook): what {@link #worldEnd} computes before its draw, the shaft / light-fog rules through {@code s.conditions}, no
     * allocation. The caller sets the camera matrices, apply(cfg) first and checks the camera fluid. Returns true when the
     * look's height fog is in the frame (the caller marks it drawn once the graph pass really recorded).
     */
    boolean fillGraph(dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings s, long frame, float pt, double cx, double cy, double cz,
                      boolean shadowsOn, boolean volumeOn, int[] cs) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        AtmosModel.Frame f = s.frame;
        if (level == null) {
            f.flags = 0;
            f.shaftStrength = f.lightFog = f.fogOpacity = f.dimCap = f.wall = 0f;
            return false;
        }
        long now = System.nanoTime();
        float target = level.getBrightness(LightLayer.SKY, eyePos.set(cx, cy, cz)) / 15f;
        if (easedDim != level.dimension() || convergeSeen != dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch()) {
            easedDim = level.dimension();
            convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();
            eyeSky = target;
        } else {
            float dt = dev.elemore.vulkrow.frame.Rw.heldDt(Math.min(0.25f, (now - lastNanos) / 1e9f), 0.25f);
            eyeSky += (target - eyeSky) * Math.min(1f, dt / 1.5f);
        }
        lastNanos = now;
        f.dimension = dimension(level);
        f.camBlockX = (int) Math.floor(cx);
        f.camBlockY = (int) Math.floor(cy);
        f.camBlockZ = (int) Math.floor(cz);
        f.camFracX = (float) (cx - f.camBlockX);
        f.camFracY = (float) (cy - f.camBlockY);
        f.camFracZ = (float) (cz - f.camBlockZ);
        f.time = (level.getGameTime() % 72000L + pt) / 20f;
        f.ditherOffset = (float) ((dev.elemore.vulkrow.frame.Rw.heldFrame(frame) * 0.6180339887498949) % 1.0); // graph path held too
        dev.elemore.vulkrow.nav.NortModel.elementTint(cx, cz, 0.7f, tintW, skyTint); // Navidson NV_ELEMENT_SKY 0.70, light 0.6 (as worldEnd)
        dev.elemore.vulkrow.nav.NortModel.elementTint(cx, cz, 0.6f, tintW, lightTint);
        float[] fc = RenderSystem.getShaderFogColor();
        for (int i = 0; i < 3; i++) f.fog[i] = clamp01(fc[i] * skyTint[i]);
        SkyModel.sunDir(level.getTimeOfDay(pt), SkyModel.SUN_PATH_DEG, graphSun);
        s.conditions(graphSun, eyeSky, level.getRainLevel(pt), shadowsOn, volumeOn, cs, lightTint);
        f.fogOpacity = 0f;
        boolean mist = f.dimension == AtmosModel.DIM_OVERWORLD && DeferredRuntime.look().mist(f);
        dimFog(f, fc);
        s.skyFogStrength = f.dimension == AtmosModel.DIM_OVERWORLD ? 1f : 0f; // the sky chain's fog strength (NavRuntime.sky)
        return mist;
    }

    /**
     * the stats line of a frame whose atmosphere the main frame graph drew (this frame steps aside then, so its own
     * line never came: lanenort-atmos-vt waits for "No-RT atmosphere: dim 0"). Same fields, same 5 s period, -Dvulkrow.deferred.stats.
     */
    void graphStats(dev.elemore.vulkrow.nav.atmos.AtmosChain.Settings s) {
        if (!DeferredRuntime.STATS) return;
        long now = System.nanoTime();
        if (now - lastStatsLog <= 5_000_000_000L) return;
        lastStatsLog = now;
        AtmosModel.Frame f = s.frame;
        DeferredRuntime.LOG.info("Vulkrow: No-RT atmosphere: dim {} shafts {} (sigma {}, {}) light fog {} mist {} wall {} eye sky {}; main frame graph (atmos.* passes)",
                f.dimension, fmt(f.shaftStrength), fmt(f.shaftSigma), "cascades", fmt(f.lightFog), fmt(f.fogOpacity), fmt(f.wall), fmt(eyeSky));
    }

    /** the End haze colour (display), the End sky's horizon */
    static final float[] END_HAZE = {0.16f, 0.10f, 0.24f};

    static float clamp01(float x) {
        return Math.max(0f, Math.min(1f, x));
    }

    static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    @Override
    public void close() {
        if (apply != null) apply.close();
        apply = null;
        try {
            GpuCore.get().freeOwner(OWNER);
        } catch (RuntimeException ignored) {
            // api 4 already gone (shutdown)
        }
        depth = null;
    }
}
