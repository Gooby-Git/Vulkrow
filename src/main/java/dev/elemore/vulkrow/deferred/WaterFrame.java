package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.material.MaterialRecord;
import dev.elemore.vulkrow.material.MaterialSnapshot;
import dev.elemore.vulkrow.nav.sky.SkyModel;
import dev.elemore.vulkrow.nav.water.StormModel;
import dev.elemore.vulkrow.nav.water.WaterApply;
import dev.elemore.vulkrow.nav.water.WaterModel;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT water and weather passes in the game frame. Compact G-buffer
 * frames, every dimension; water and every translucent stay drawn sorted forward (D11):
 * <ol>
 *   <li>AFTER_ENTITIES (priority 20, after the light apply): this frame's block; wetness + puddles on sky-lit terrain
 *       texels while it rains; then copies of the main colour (C_o) and, unless the shadow pass made one this frame, the main
 *       depth (the floor behind the water);</li>
 *   <li>AFTER_TRANSLUCENT (only when the translucent phase wrote the front-surface word: not under Fabulous): copies of the
 *       main colour (C_t) and depth (the surface), the word to SHADER_READ_ONLY, then {@link WaterApply}'s re-shade (:
 *       every pixel while the camera is under water);</li>
 *   <li>WORLD_END (priority 900, before the look's mist): storm fog + lightning flash from copies of the colour and
 *       depth, drawn only while a storm or a flash is on.</li>
 * </ol>
 * The water material set (bitset) follows the material snapshot's generation; rain / snow / thunder / eye brightness are
 * eased over seconds as the pack's smoothed uniforms. {@code -Dvulkrow.nav.water=off} kills all of it; failures turn it off for
 * the session with one log line.
 */
final class WaterFrame implements AutoCloseable {
    static final String OWNER = "vulkrow-water-copies";
    private WaterApply apply;
    private RenderTargetHandle colorOpaque, colorTrans, depthFloor, depthSurf;
    private boolean dead;
    private long copiedFrame = -1, blockFrame = -1;
    private RenderTargetHandle floorUsed;
    private int materialGen = -1;
    private final WaterModel.Frame frame = new WaterModel.Frame();
    private final StormModel.Frame storm = new StormModel.Frame();
    private int[] ids = new int[64];
    /** eased inputs (the pack's smooth() uniforms) and the time of the last update */
    private float rainBiome, snowy, thunder, eyeBright = 1f;
    private long lastNanos;
    private boolean eased;
    /** the dimension the eased values belong to (review: a dimension change restarts them instead of easing across) */
    private Object easedDim;
    private long convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch(); // converge restarts the easing at its target

    private boolean ready(GpuCore core) {
        if (dead) return false;
        if (apply != null) return true;
        try {
            apply = new WaterApply(core);
            VulkrowTargets.Format cf = core.mainColor().format();
            RenderTargetHandle[] made = new RenderTargetHandle[4];
            core.runOutsideMainPass(() -> { // a target's creation records a barrier: outside the main pass (ShadowPass rule)
                made[0] = core.createTarget(OWNER, "No-RT water colour after entities", cf, 0, 0, 1);
                made[1] = core.createTarget(OWNER, "No-RT water colour after translucents", cf, 0, 0, 1);
                made[2] = core.createTarget(OWNER, "No-RT water depth after entities", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                made[3] = core.createTarget(OWNER, "No-RT water depth after translucents", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
            });
            for (RenderTargetHandle h : made)
                if (h == null) throw new IllegalStateException("water copies refused: " + core.lastRefusal());
            colorOpaque = made[0];
            colorTrans = made[1];
            depthFloor = made[2];
            depthSurf = made[3];
            WaterModel.Look l = WaterApply.LOOK;
            DeferredRuntime.LOG.info("Vulkrow: No-RT water re-shade ready (opacity {}, extinction {}/block, bump {}, glint {}, reflection {}, foam {}, caustics {}; wet dark {}, puddles {})",
                    l.surfaceAlpha, l.extinction, l.bump, l.glint, l.reflect, l.foam, l.caustics, WaterApply.WET.dark, WaterApply.WET.puddles);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Vulkrow: No-RT water re-shade off for this session ({})", e.toString());
        close();
        return false;
    }

    static float ease(float v, float target, float dt, float seconds) {
        return v + (target - v) * (1f - (float) Math.exp(-dt / seconds));
    }

    /** this frame's water / wet / storm inputs (camera, sun, fog, eased weather) */
    private void frameInputs(FrameContext c, net.minecraft.client.multiplayer.ClientLevel level) {
        var mc = net.minecraft.client.Minecraft.getInstance();
        var cp = c.cameraPos();
        int bx = (int) Math.floor(cp.x()), bz = (int) Math.floor(cp.z());
        WaterModel.Frame f = frame;
        f.camBlockX = bx;
        f.camBlockZ = bz;
        f.camFracX = (float) (cp.x() - bx);
        f.camFracZ = (float) (cp.z() - bz);
        float pt = c.partialTick();
        f.time = (level.getGameTime() + pt) / 20.0;
        SkyModel.sunDir(level.getTimeOfDay(pt), SkyModel.SUN_PATH_DEG, f.sun);
        f.rain = level.getRainLevel(pt);
        f.sky = level.effects().skyType() == net.minecraft.client.renderer.DimensionSpecialEffects.SkyType.NORMAL ? 1f : 0f;
        float[] fog = RenderSystem.getShaderFogColor();
        f.fogStart = RenderSystem.getShaderFogStart();
        f.fogEnd = RenderSystem.getShaderFogEnd();
        f.fogShape = RenderSystem.getShaderFogShape().ordinal();
        for (int i = 0; i < 4; i++) f.fogColor[i] = fog[i];
        f.under = mc.gameRenderer.getMainCamera().getFluidInCamera() == net.minecraft.world.level.material.FogType.WATER;
        // eased weather (the pack: rainFactor 3 s, inRainy / inSnowy 10-20 s, eyeBrightnessM 5 s)
        long now = System.nanoTime();
        float dt = dev.elemore.vulkrow.frame.Rw.heldDt(lastNanos == 0 ? 1f : Math.min(1f, (now - lastNanos) * 1e-9f), 1f);
        lastNanos = now;
        var pos = net.minecraft.core.BlockPos.containing(cp.x(), cp.y(), cp.z());
        var precip = level.getBiome(pos).value().getPrecipitationAt(pos);
        float rainHere = precip == net.minecraft.world.level.biome.Biome.Precipitation.RAIN ? 1f : 0f;
        float snowHere = precip == net.minecraft.world.level.biome.Biome.Precipitation.SNOW ? 1f : 0f;
        float sky = level.dimensionType().hasSkyLight() ? level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos) / 15f : 0f;
        if (easedDim != level.dimension() || convergeSeen != dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch()) {
            eased = false;
            easedDim = level.dimension();
            convergeSeen = dev.elemore.vulkrow.debug.VulkrowTestHooks.epoch();
        }
        if (!eased) {
            rainBiome = rainHere;
            snowy = snowHere;
            eyeBright = sky;
            thunder = level.getThunderLevel(pt);
            eased = true;
        } else {
            rainBiome = ease(rainBiome, rainHere, dt, 15f);
            snowy = ease(snowy, snowHere, dt, 15f);
            eyeBright = ease(eyeBright, sky, dt, 5f);
            thunder = ease(thunder, level.getThunderLevel(pt), dt, 3f);
        }
        f.wetRain = f.sky > 0.5f && !f.under ? f.rain * rainBiome : 0f; // under water the absorption pass owns the look
        StormModel.Frame s = storm;
        s.thunder = f.sky > 0.5f ? thunder : 0f;
        s.snowy = snowy;
        s.eyeBright = eyeBright;
        s.heightRel = Math.min(1f, Math.max(0f, 1f - ((float) cp.y() - (WaterApply.CLOUD_TOP + 5f)) / 20f));
        float sv = smooth(-0.10f, 0.30f, f.sun[1]);
        s.sunVis2 = sv * sv;
        s.clock = (float) (f.time % 3600.0);
        s.underWater = f.under;
        float fl = level.getSkyFlashTime() - pt;
        s.flash = f.sky > 0.5f && !f.under && fl > 0f ? Math.min(fl, 1f) * 0.45f : 0f;
    }

    static float smooth(float e0, float e1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    /** AFTER_ENTITIES, after the light apply (priority 10) */
    void entitiesDone(FrameContext c, boolean gbufferFrame) {
        copiedFrame = -1;
        blockFrame = -1;
        if (!gbufferFrame) return;
        var level = net.minecraft.client.Minecraft.getInstance().level;
        if (level == null) return;
        GpuCore core = GpuCore.get();
        if (!ready(core)) return;
        try {
            frameInputs(c, level);
            apply.writeBlock(frame, WaterApply.LOOK);
            blockFrame = c.frameIndex();
            long fi = c.frameIndex();
            ShadowFrame sf = DeferredRuntime.shadows();
            RenderTargetHandle sd = sf.depth1(fi);
            // wetness before the opaque copy (the water re-shade must blend over the wet floor, as vanilla did)
            if (frame.wetRain > 0.002f) {
                RenderTargetHandle d0 = sf.depth0(fi), d1 = sd;
                LightFrame lf = DeferredRuntime.lightFrameIfAny();
                if (d0 == null && lf != null) d0 = lf.depth0(fi);
                if (d1 == null && lf != null) d1 = lf.depth1(fi);
                VulkanImage[] gbs = DeferredRuntime.gbufferOpaque();
                if (d0 != null && d1 != null && gbs.length == 3) {
                    readable(core, gbs);
                    core.profileBegin(WaterApply.OWNER, "wet");
                    apply.wet(c.projectionMatrix(), c.viewMatrix(), core.externalTexture(DeferredRuntime.KEY_OPAQUE),
                            core.externalTexture(DeferredRuntime.KEY_W1), d0, d1);
                    core.profileEnd(WaterApply.OWNER);
                }
            }
            core.runOutsideMainPass(() -> {
                core.fitPhase(colorTrans);
                core.fitPhase(depthSurf);
                core.mainColorCopy(colorOpaque);
                if (sd == null) core.mainDepthCopy(depthFloor);
            });
            floorUsed = sd != null ? sd : depthFloor;
            copiedFrame = fi;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** the opaque G-buffer words to SHADER_READ_ONLY (readForView rule), outside the main pass */
    private static void readable(GpuCore core, VulkanImage[] gbs) {
        boolean need = false;
        for (VulkanImage gb : gbs)
            if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED) need = true;
        if (!need) return;
        core.runOutsideMainPass(() -> {
            try (MemoryStack st = MemoryStack.stackPush()) {
                for (VulkanImage gb : gbs)
                    if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                        VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), gb, gb.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            }
        });
    }

    /** AFTER_TRANSLUCENT; {@code wordWritten} = this frame's translucent phase wrote the front-surface word */
    void translucentDone(FrameContext c, boolean wordWritten) {
        if (dev.elemore.vulkrow.nav.NortWorld.waterRan(c.frameIndex())) { // the graph's light.resolve shaded the water
            if (apply != null && !dead) updateMaterials(); // its water set is this bitset: keep it current
            return;
        }
        if (!wordWritten || apply == null || dead || copiedFrame != c.frameIndex()) return;
        try {
            GpuCore core = GpuCore.get();
            VulkanImage word = DeferredRuntime.gbufferImage(DeferredRuntime.KEY_TRANSLUCENT);
            if (word == null) return;
            updateMaterials();
            if (apply.waterMaterials() == 0) return;
            core.runOutsideMainPass(() -> {
                core.mainColorCopy(colorTrans);
                core.mainDepthCopy(depthSurf);
                if (word.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && word.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                    try (MemoryStack st = MemoryStack.stackPush()) { // readForView rule: sampled in SHADER_READ_ONLY
                        VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), word, word.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                    }
            });
            core.profileBegin(WaterApply.OWNER, "apply");
            apply.apply(c.projectionMatrix(), c.viewMatrix(), core.externalTexture(DeferredRuntime.KEY_TRANSLUCENT), floorUsed, depthSurf,
                    colorOpaque, colorTrans);
            core.profileEnd(WaterApply.OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** WORLD_END, before the look's mist: storm fog + lightning flash while either is on */
    void worldEnd(FrameContext c, boolean gbufferFrame) {
        if (!gbufferFrame || apply == null || dead || blockFrame != c.frameIndex()) return;
        if (StormModel.amount(storm) < 0.002f && storm.flash <= 0f) return;
        try {
            GpuCore core = GpuCore.get();
            VulkanImage[] gbs = DeferredRuntime.gbufferOpaque();
            if (gbs.length != 3) return;
            readable(core, gbs);
            core.runOutsideMainPass(() -> { // the translucent copies are free again by now: reuse them for "now"
                core.mainColorCopy(colorTrans);
                core.mainDepthCopy(depthSurf);
            });
            apply.writeStorm(storm);
            core.profileBegin(WaterApply.OWNER, "storm");
            apply.storm(c.projectionMatrix(), c.viewMatrix(), colorTrans, depthSurf, core.externalTexture(DeferredRuntime.KEY_OPAQUE),
                    core.externalTexture(DeferredRuntime.KEY_W1));
            core.profileEnd(WaterApply.OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** the water material bitset buffer (null before the first G-buffer frame / after a failure) */
    dev.elemore.vulkrow.api.GpuBuffer materials() {
        return apply == null || dead ? null : apply.materials(); // kept current by translucentDone (also in nort frames)
    }

    /** the water bitset from the material snapshot (only when its generation changed) */
    private void updateMaterials() {
        int gen = MaterialGpu.generation();
        if (gen == materialGen) return;
        materialGen = gen;
        MaterialSnapshot s = MaterialGpu.host().system().snapshot();
        int n = 0;
        for (int id = 0; id < s.materialCount(); id++) {
            if ((s.record(id).flags() & MaterialRecord.F_WATER) == 0) continue;
            if (n == ids.length) ids = java.util.Arrays.copyOf(ids, n * 2);
            ids[n++] = id;
        }
        apply.setWaterMaterials(ids, n);
        DeferredRuntime.LOG.info("Vulkrow: No-RT water re-shade: {} water materials (material generation {})", n, gen);
    }

    @Override
    public void close() {
        try {
            if (apply != null) apply.close();
        } catch (RuntimeException ignored) {
            // api 4 already gone (shutdown): release() must still reach the light volume and the render graph
        }
        apply = null;
        try {
            GpuCore.get().freeOwner(OWNER);
        } catch (RuntimeException ignored) {
            // api 4 already gone (shutdown)
        }
        colorOpaque = colorTrans = depthFloor = depthSurf = floorUsed = null;
        copiedFrame = blockFrame = -1;
    }
}
