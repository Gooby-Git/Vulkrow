package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.nav.light.LightApply;
import dev.elemore.vulkrow.nav.light.LightVolume;
import dev.elemore.vulkrow.nav.light.LightVoxels;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the coloured block light apply in the game frame. G-buffer frames, every dimension:
 * <ol>
 *   <li>AFTER_OPAQUE_TERRAIN (after the shadows): a main depth copy, unless the shadow pass made one this frame;</li>
 *   <li>AFTER_ENTITIES (after the shadow apply): the depth copy after the entities (or the shadow pass's), the G-buffer to
 *       SHADER_READ_ONLY when the shadow pass did not, then LightApply's two draws on the main colour.</li>
 * </ol>
 * {@code -Dvulkrow.deferred.view=lightvolume}: the volume's hue x level on the terrain instead. Failures turn the apply off for
 * the session with one log line (the volume keeps running).
 */
final class LightFrame implements AutoCloseable {
    static final String OWNER = "vulkrow-light-depth";
    private LightApply apply;
    private RenderTargetHandle own0, own1;
    /** holds a reference on the shared depth snapshots */
    private boolean snapshotRef;
    private boolean dead;
    private long own0Frame = -1, own1Frame = -1;
    private final double[] cam = new double[3], heldRel = new double[3];
    private final GpuTexture[] gbTex = new GpuTexture[DeferredRuntime.COMPACT ? 3 : 1];

    private boolean ready(GpuCore core) {
        if (dead) return false;
        if (apply != null) return true;
        try {
            apply = new LightApply(core, DeferredRuntime.COMPACT, DeferredRuntime.VIEW == DeferredRuntime.VIEW_LIGHT);
            RenderTargetHandle[] made = new RenderTargetHandle[2];
            if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) { // the shared world depth snapshots replace the private copies
                dev.elemore.vulkrow.gpu.depth.DepthSnapshots.acquire();
                snapshotRef = true;
                made[0] = dev.elemore.vulkrow.gpu.depth.DepthSnapshots.handle(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.TERRAIN);
                made[1] = dev.elemore.vulkrow.gpu.depth.DepthSnapshots.handle(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.ENTITIES);
            } else core.runOutsideMainPass(() -> { // a target's creation records a barrier: outside the main pass (ShadowPass rule)
                made[0] = core.createTarget(OWNER, "No-RT light depth after terrain", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                made[1] = core.createTarget(OWNER, "No-RT light depth after entities", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
            });
            own0 = made[0];
            own1 = made[1];
            if (own0 == null || own1 == null) throw new IllegalStateException("light depth copies refused: " + core.lastRefusal());
            dev.elemore.vulkrow.nav.light.HeldLight.active = true; // the first-person hand takes the held level too
            DeferredRuntime.LOG.info("Vulkrow: No-RT coloured light apply ready (saturation {}, intensity {}, {} cells per block, {})",
                    LightApply.saturation, LightApply.intensity, LightApply.cells,
                    dev.elemore.vulkrow.nav.light.LitModel.enabled ? "lit from albedo" : "relit");
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Vulkrow: No-RT coloured light apply off for this session ({})", e.toString());
        close();
        return false;
    }

    /** AFTER_OPAQUE_TERRAIN, after ShadowFrame (priority 500) */
    void opaqueDone(FrameContext c, boolean gbufferFrame) {
        LightVoxels lv = DeferredRuntime.lightVoxels();
        if (!gbufferFrame || lv == null || lv.volume() == null) return;
        GpuCore core = GpuCore.get();
        if (!ready(core)) return;
        if (DeferredRuntime.shadows().depth0(c.frameIndex()) != null) return;
        try {
            core.runOutsideMainPass(() -> {
                core.fitPhase(own0);
                core.fitPhase(own1);
                if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.take(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.TERRAIN, c.frameIndex()); // one copy per kind and frame
                else core.mainDepthCopy(own0);
            });
            own0Frame = c.frameIndex();
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** AFTER_ENTITIES, after ShadowFrame's apply (priority 0) */
    void entitiesDone(FrameContext c) {
        dev.elemore.vulkrow.nav.light.HeldLight.level = 0; // review: no apply this frame = no held light on the hand either
        LightVoxels lv = DeferredRuntime.lightVoxels();
        LightVolume vol = lv == null ? null : lv.volume();
        if (vol == null || apply == null || dead) return;
        long frame = c.frameIndex();
        ShadowFrame sf = DeferredRuntime.shadows();
        RenderTargetHandle d0 = sf.depth0(frame), d1 = sf.depth1(frame);
        if (d0 == null) d0 = own0Frame == frame ? own0 : null;
        if (d0 == null) return; // no copy after the terrain this frame (no G-buffer frame)
        try {
            GpuCore core = GpuCore.get();
            VulkanImage[] gbs = DeferredRuntime.gbufferOpaque();
            if (gbs.length == 0) return;
            boolean needRead = false;
            for (VulkanImage gb : gbs)
                if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED) needRead = true;
            if (d1 == null || needRead) {
                boolean copy = d1 == null;
                core.runOutsideMainPass(() -> {
                    if (copy) {
                        core.fitPhase(own1);
                        if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.take(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.ENTITIES, frame); // one copy per kind and frame
                        else core.mainDepthCopy(own1);
                    }
                    try (MemoryStack st = MemoryStack.stackPush()) { // readForView rule: sampled in SHADER_READ_ONLY
                        for (VulkanImage gb : gbs)
                            if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                                VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), gb, gb.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                    }
                });
                if (copy) {
                    d1 = own1;
                    own1Frame = frame;
                }
            }
            var cp = c.cameraPos();
            cam[0] = cp.x();
            cam[1] = cp.y();
            cam[2] = cp.z();
            var mc = net.minecraft.client.Minecraft.getInstance();
            dev.elemore.vulkrow.nav.light.HeldLight.update(mc.player);
            if (mc.player != null) {
                var eye = mc.player.getEyePosition(c.partialTick());
                heldRel[0] = eye.x - cam[0];
                heldRel[1] = eye.y - cam[1];
                heldRel[2] = eye.z - cam[2];
            }
            // the night ambient follows the sun's height (Level.getSunAngle: 0 at noon), none without sky light
            LightApply.night = mc.level != null && mc.level.dimensionType().hasSkyLight()
                    ? LightApply.nightFactor(Math.cos(mc.level.getSunAngle(c.partialTick()))) : 0f;
            LightApply.heldBoost = dev.elemore.vulkrow.nav.light.LitModel.boostLevels(dev.elemore.vulkrow.nav.light.HeldLight.boost);
            float[] fog = RenderSystem.getShaderFogColor();
            apply.writeBlock(cam, lv.cameraSection(), RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                    RenderSystem.getShaderFogShape().ordinal(), fog[3], c.projectionMatrix(), c.viewMatrix(),
                    heldRel, dev.elemore.vulkrow.nav.light.HeldLight.level, dev.elemore.vulkrow.nav.light.HeldLight.hue);
            gbTex[0] = core.externalTexture(DeferredRuntime.KEY_OPAQUE);
            if (gbTex.length == 3) {
                gbTex[1] = core.externalTexture(DeferredRuntime.KEY_W1);
                gbTex[2] = core.externalTexture(DeferredRuntime.KEY_W2);
            }
            // the main frame graph lights the entities too (nort.entity): nothing left for the apply in such a frame
            if (dev.elemore.vulkrow.nav.NortWorld.entityLightFrame(frame)) return;
            core.profileBegin(LightApply.OWNER, "apply");
            // in a nort frame the main frame graph relights the terrain (light.resolve + nort.composite): entities only here
            boolean terrain = !dev.elemore.vulkrow.nav.NortWorld.ranFrame(frame);
            apply.apply(c.projectionMatrix(), c.viewMatrix(), DeferredRuntime.VIEW == DeferredRuntime.VIEW_LIGHT, vol, gbTex, d0, d1,
                    core.externalTexture(GpuCore.LIGHTMAP), terrain);
            core.profileEnd(LightApply.OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** this frame's own depth copies (after the terrain / after the entities), or null when the shadow pass made them */
    RenderTargetHandle depth0(long frame) {
        return own0Frame == frame ? own0 : null;
    }

    RenderTargetHandle depth1(long frame) {
        return own1Frame == frame ? own1 : null;
    }

    @Override
    public void close() {
        dev.elemore.vulkrow.nav.light.HeldLight.active = false;
        try {
            if (apply != null) apply.close();
            apply = null;
            try {
                GpuCore.get().freeOwner(OWNER);
            } catch (RuntimeException ignored) {
                // api 4 already gone (shutdown)
            }
            own0 = own1 = null;
        } finally {
            if (snapshotRef) { // review: release even when apply.close throws
                snapshotRef = false;
                dev.elemore.vulkrow.gpu.depth.DepthSnapshots.release();
            }
        }
    }
}
