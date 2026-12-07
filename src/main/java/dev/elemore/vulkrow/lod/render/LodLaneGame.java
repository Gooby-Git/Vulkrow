// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.render;

import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.lod.frame.LodLaneSource;
import dev.elemore.vulkrow.shaderpack.runtime.PackLod;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.texture.VulkanImage;

import java.util.function.Consumer;

/**
 * the game side of {@link LodLaneHost}: the frame's command buffer and slot, the world images of the main pass
 * (with their ImageStates), the sampled game textures, the Graveyard for deferred frees. Only the game runs this class;
 * offline harnesses drive {@link LodLaneHost} directly.
 */
final class LodLaneGame implements AutoCloseable {
    private static dev.elemore.vulkrow.frame.vk.NavDevice device;

    private final GpuCore core;
    private final Consumer<String> off;
    private LodLaneHost host;
    private boolean closed;
    // the frame being recorded (fields, not a capturing lambda: no allocation per frame)
    private LodLaneSource src;
    private LodView view;
    private boolean pack, ok;
    private GpuTexture ground, data;
    private final Runnable record = this::recordOutside;
    private int depthLogged = -1;
    static final boolean CROSS_SHADOW = "graph".equals(System.getProperty("vulkrow.rw.nort.casters", "legacy"));

    LodLaneGame(GpuCore core, Consumer<String> off) {
        this.core = core;
        this.off = off;
    }

    private static synchronized dev.elemore.vulkrow.frame.vk.NavDevice device() {
        if (device == null) {
            dev.elemore.vulkrow.vk.DeviceProfile caps = dev.elemore.vulkrow.vk.DeviceProfile.game();
            device = new dev.elemore.vulkrow.frame.vk.NavDevice(net.vulkanmod.vulkan.Vulkan.getVkDevice(), true, caps.bindless(), caps.gpl(),
                    net.vulkanmod.vulkan.queue.Queue.getQueueFamilies().graphicsFamily, r -> net.vulkanmod.vulkan.queue.GpuClock.graveyard().retire(r));
        }
        return device;
    }

    /** records this frame's LOD work through the lane; false: nothing recorded, the legacy path draws this frame */
    boolean frame(LodLaneSource source, LodView v, boolean packMode, GpuTexture tempestGround, GpuTexture tempestData) {
        if (closed) return false;
        src = source;
        view = v;
        pack = packMode;
        ground = tempestGround;
        data = tempestData;
        ok = false;
        core.runOutsideMainPass(record);
        view = null;
        if (!ok) LodLaneHost.shadowEpoch++; // a frame the lane did not take: cached cascades redraw their LOD casters once it is back
        return ok;
    }

    private void recordOutside() {
        var mp = Renderer.getInstance().getMainPass();
        var ca = mp.getColorAttachment();
        var da = mp.getDepthAttachment();
        VulkanImage ci = ca == null ? null : ca.getVulkanImage(), di = da == null ? null : da.getVulkanImage();
        if (ci == null || di == null) return;
        if (!LodLaneHost.depthOk(di.format)) { // per frame (a pack / resize may change it): legacy for this frame, logged once per format
            if (di.format != depthLogged) {
                depthLogged = di.format;
                LodHost.LOG.info("Vulkrow: Distant Terrain lane: world depth format {} is not D32F, legacy LOD path while it is", di.format);
            }
            return;
        }
        if (host == null) {
            try {
                host = new LodLaneHost(net.vulkanmod.vulkan.Vulkan.getVkDevice(), device(), Renderer.getFramesNum(),
                        r -> net.vulkanmod.vulkan.queue.GpuClock.graveyard().retire(r), line -> LodHost.LOG.info("Vulkrow: {}", line));
                // the No-RT graph cascades (-Dvulkrow.rw.nort.casters=graph) take the LOD casters through the frame API's hook
                if (CROSS_SHADOW) dev.elemore.vulkrow.frame.ShadowCasters.register(host.shadowHook());
            } catch (RuntimeException | LinkageError e) {
                fail("lane start", e);
                return;
            }
        }
        long[] t = host.texNow();
        if (!core.vkSampled(core.externalTexture(GpuCore.BLOCK_ATLAS), t, 0) || !core.vkSampled(core.externalTexture(GpuCore.LIGHTMAP), t, 3))
            return; // textures not loaded yet: legacy this frame
        if (ground == null || !core.vkSampled(ground, t, 6)) System.arraycopy(t, 0, t, 6, 3); // tempestOn = 0: never sampled, any valid image
        if (data == null || !core.vkSampled(data, t, 9)) System.arraycopy(t, 0, t, 9, 3);
        try {
            host.prepare(Renderer.getCurrentFrame(), src, view, pack, ci.getId(), ci.getImageView(), ci.format, ci.state(),
                    di.getId(), di.getImageView(), di.format, di.state(), ci.width, ci.height);
        } catch (RuntimeException | LinkageError e) { // nothing recorded yet: legacy from now on, this frame included
            fail("lane prepare", e);
            return;
        }
        // the api-4 route (VulkrowGpuDevice.cmd): never inside the pack's world pass attachments, the recording buffer
        if ((dev.elemore.vulkrow.shaderpack.runtime.Substitution.HOOK & dev.elemore.vulkrow.shaderpack.runtime.Substitution.WORLD) != 0)
            dev.elemore.vulkrow.shaderpack.runtime.SubstitutionHook.closeForForeign();
        var cb = Renderer.recordingCommandBuffer("lod-lane");
        if (cb == null) throw new IllegalStateException("LOD lane: no frame is recording");
        host.recordNow(cb, Renderer.getCurrentFrame()); // a failure here is the frame's (LodHost.fail)
        ok = true;
    }

    private void fail(String why, Throwable t) {
        String w = why + (t == null ? "" : ": " + t);
        LodHost.LOG.warn("Vulkrow: Distant Terrain lane off for this session, legacy LOD path from now on ({})", w);
        if (t != null) LodHost.LOG.warn("Vulkrow: Distant Terrain lane", t);
        off.accept(w);
        closed = true;
        // a lane that is off must not keep its shadow passes in the consumer's plan (they would never record and
        // the far cascade would redraw every eligible frame through the epoch)
        if (host != null) dev.elemore.vulkrow.frame.ShadowCasters.unregister(host.shadowHook());
    }

    PackLod packLists() {
        return host == null ? null : host.packLists();
    }

    @Override
    public void close() {
        closed = true;
        if (host != null) host.close();
        host = null;
    }
}
