package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.gpu.VkGpuDevice;
import dev.elemore.vulkrow.nav.NavRuntime;
import dev.elemore.vulkrow.nav.post.BloomSource;
import dev.elemore.vulkrow.nav.sky.SkyModel;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the bloom source in the game frame, G-buffer frames with the nav render graph on:
 * <ol>
 *   <li>AFTER_OPAQUE_TERRAIN (after the shadows and the light): a main depth copy, unless the shadow pass made one this frame;</li>
 *   <li>AFTER_ENTITIES (after the light apply): the depth copy after the entities (or the shadow pass's);</li>
 *   <li>WORLD_END (priority 950, before DeferredRuntime's own 1000 ends the G-buffer frame): a copy of the main colour, the
 *       G-buffer to SHADER_READ_ONLY when nothing else did, then {@link BloomSource}'s draw into a half render-res RGBA16F
 *       target, handed to {@link NavRuntime#bloomSource} (the post segment's pyramid imports it at BEFORE_HUD).</li>
 * </ol>
 * Strength 0 ({@code noRtBloom}) or {@code -Dvulkrow.nav.bloom=off}: nothing runs, nothing is handed over. A failure turns the
 * source off for the session with one log line (the composite then gets no fresh source and adds nothing).
 */
final class BloomFrame implements AutoCloseable {
    static final String OWNER = "vulkrow-bloom-frame";
    /** -Dvulkrow.nav.bloom=off kills the bloom (source and pyramid) */
    static final boolean ENABLED = !"off".equals(System.getProperty("vulkrow.nav.bloom"));
    private BloomSource source;
    private RenderTargetHandle own0, own1, colour, target;
    private long own0Frame = -1, own1Frame = -1;
    private boolean dead;
    private final float[] sun = new float[3], fog = new float[4];
    private final GpuTexture[] gb = new GpuTexture[DeferredRuntime.COMPACT ? 3 : 1];

    static boolean wanted() {
        return ENABLED && dev.elemore.vulkrow.config.VulkrowOptions.config().noRtBloom > 0;
    }

    private boolean ready(GpuCore core) {
        if (dead) return false;
        if (source != null) return true;
        try {
            source = new BloomSource(core, DeferredRuntime.COMPACT);
            RenderTargetHandle[] made = new RenderTargetHandle[4];
            core.runOutsideMainPass(() -> { // a target's creation records a barrier: outside the main pass (ShadowPass rule)
                made[0] = core.createTarget(OWNER, "No-RT bloom depth after terrain", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                made[1] = core.createTarget(OWNER, "No-RT bloom depth after entities", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                made[2] = core.createTarget(OWNER, "No-RT bloom scene copy", core.mainColor().format(), 0, 0, 1);
                made[3] = core.createTarget(OWNER, "No-RT bloom source", VulkrowTargets.Format.RGBA16F, 0, 0, 0.5f);
                if (made[3] != null) source.clear(made[3]);
            });
            own0 = made[0];
            own1 = made[1];
            colour = made[2];
            target = made[3];
            if (own0 == null || own1 == null || colour == null || target == null)
                throw new IllegalStateException("bloom targets refused: " + core.lastRefusal());
            DeferredRuntime.LOG.info("Vulkrow: No-RT bloom source ready (emissive gain {}, sun lobe {}, moon lobe {}, lobe exponent {})",
                    BloomSource.emissiveGain, BloomSource.sunLobe, BloomSource.moonLobe, BloomSource.lobeExponent);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Vulkrow: No-RT bloom source off for this session ({})", e.toString());
        close();
        return false;
    }

    /** AFTER_OPAQUE_TERRAIN, after ShadowFrame (500) and LightFrame (510) */
    void opaqueDone(FrameContext c, boolean gbufferFrame) {
        if (!gbufferFrame || !wanted()) return;
        GpuCore core = GpuCore.get();
        if (!ready(core)) return;
        if (DeferredRuntime.shadows().depth0(c.frameIndex()) != null) return;
        try {
            core.runOutsideMainPass(() -> {
                core.fitPhase(own0);
                core.mainDepthCopy(own0);
            });
            own0Frame = c.frameIndex();
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** AFTER_ENTITIES, after the light apply (10) */
    void entitiesDone(FrameContext c) {
        if (source == null || dead || !wanted()) return;
        long frame = c.frameIndex();
        if (DeferredRuntime.shadows().depth1(frame) != null || own0Frame != frame) return;
        try {
            GpuCore core = GpuCore.get();
            core.runOutsideMainPass(() -> {
                core.fitPhase(own1);
                core.mainDepthCopy(own1);
            });
            own1Frame = frame;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** WORLD_END priority 950: the source for this frame */
    void worldEnd(FrameContext c, boolean gbufferFrame) {
        if (!gbufferFrame || source == null || dead || !wanted()) return;
        long frame = c.frameIndex();
        ShadowFrame sf = DeferredRuntime.shadows();
        RenderTargetHandle d0 = sf.depth0(frame), d1 = sf.depth1(frame);
        if (d0 == null) {
            d0 = own0Frame == frame ? own0 : null;
            d1 = own1Frame == frame ? own1 : null;
        }
        if (d0 == null || d1 == null) return;
        try {
            GpuCore core = GpuCore.get();
            if (!(core.device instanceof VkGpuDevice)) return;
            VulkanImage[] gbs = DeferredRuntime.gbufferOpaque();
            if (gbs.length == 0) return;
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (level == null) return;
            float pt = c.partialTick();
            // the sky segment draws Iris' tilted sun path; vanilla's sky (segment off / other skies) the untilted one
            SkyModel.sunDir(level.getTimeOfDay(pt), NavRuntime.skyDrawn(frame) ? SkyModel.SUN_PATH_DEG : 0, sun);
            boolean sky = level.dimensionType().hasSkyLight() && NavRuntime.overworldLike(level);
            float clear = 1f - level.getRainLevel(pt);
            float day = smooth(-0.05f, 0.10f, sun[1]), night = smooth(-0.05f, 0.10f, -sun[1]);
            var cfg = dev.elemore.vulkrow.config.VulkrowOptions.config();
            float threshold = dev.elemore.vulkrow.nav.post.BloomModel.thresholdOf(cfg.noRtBloomThreshold);
            float glow = dev.elemore.vulkrow.nav.post.BloomModel.glowOf(cfg.noRtGlow); // NavRuntime.postSettings reads the same
            float[] fc = RenderSystem.getShaderFogColor();
            fog[0] = RenderSystem.getShaderFogStart();
            fog[1] = RenderSystem.getShaderFogEnd();
            fog[2] = RenderSystem.getShaderFogShape().ordinal();
            fog[3] = fc[3];
            gb[0] = core.externalTexture(DeferredRuntime.KEY_OPAQUE);
            if (gb.length == 3) {
                gb[1] = core.externalTexture(DeferredRuntime.KEY_W1);
                gb[2] = core.externalTexture(DeferredRuntime.KEY_W2);
            }
            RenderTargetHandle dd0 = d0, dd1 = d1;
            core.runOutsideMainPass(() -> {
                try (MemoryStack st = MemoryStack.stackPush()) { // readForView rule: sampled in SHADER_READ_ONLY
                    for (VulkanImage im : gbs)
                        if (im.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && im.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                            VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), im, im.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                }
                core.fitPhase(colour);
                core.mainColorCopy(colour);
                core.profileBegin(BloomSource.OWNER, "source");
                source.draw(target, colour, dd0, dd1, gb, c.projectionMatrix(), c.viewMatrix(), sun,
                        sky ? BloomSource.sunLobe * day * clear : 0f, sky ? BloomSource.moonLobe * night * clear : 0f, threshold, fog, glow);
                core.profileEnd(BloomSource.OWNER);
            });
            VkGpuDevice.VkImg img = (VkGpuDevice.VkImg) core.nativeImage(target);
            NavRuntime.bloomSource(img.image, img.view, img.width, img.height, frame, sky ? night : 0f);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    static float smooth(float a, float b, float x) {
        float t = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    @Override
    public void close() {
        NavRuntime.bloomSource(0, 0, 0, 0, -1, 0f);
        if (source != null) source.close();
        source = null;
        try {
            GpuCore.get().freeOwner(OWNER);
        } catch (RuntimeException ignored) {
            // api 4 already gone (shutdown)
        }
        own0 = own1 = colour = target = null;
    }
}
