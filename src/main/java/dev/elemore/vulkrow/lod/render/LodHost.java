// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.lod.render;

import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.api.FrameStage;
import dev.elemore.vulkrow.api.VulkrowFrame;
import dev.elemore.vulkrow.api.RenderPath;
import net.minecraft.client.Minecraft;

import java.util.EnumSet;

/**
 * Distant Terrain's two frame hooks and the session lifecycle. Installed only while the feature is active
 * ({@code LodFeature}); off = no hook at all. BEFORE_MAIN_PASS opens a {@link LodSession} for the current level (inside
 * the frame, as render targets need), closes it on a level change, a disconnect or when Vulkrow freed its GPU objects (world
 * unload), and runs the session's upload / mesh half; AFTER_OPAQUE_TERRAIN draws and composites. Raster path only (shader
 * packs:; ray tracing: LODs stay raster behind the RT image). Any exception switches the renderer off for
 * the game session with ONE log line (stack with {@code -Dvulkrow.lod.trace=true}); the data side keeps running.
 */
public final class LodHost {
    static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("Vulkrow");
    static final boolean TRACE = Boolean.getBoolean("vulkrow.lod.trace");
    private static final long RETRY_MS = 1000, START_RETRY_MS = 30_000;

    private static VulkrowFrame.Registration before, after, afterSky, worldEnd;
    private static LodSession session;
    private static String failure;
    private static long nextTry;
    private static boolean reloadListener, stopListener, chunkListener, netListener;
    private static String lastStartError;

    private LodHost() {}

    /** Render thread / init: registers the hooks (idempotent). */
    public static synchronized void install() {
        if (before != null) return;
        failure = null;
        EnumSet<RenderPath> raster = EnumSet.of(RenderPath.RASTER);
        try {
            before = VulkrowFrame.addHook(FrameStage.BEFORE_MAIN_PASS, 0, raster, LodHost::beforeMainPass);
            after = VulkrowFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 0, raster, LodHost::afterOpaque);
            // with a shader pack in full mode the pack's gbuffers run at BEFORE_ENTITIES, BEFORE AFTER_OPAQUE_TERRAIN
            // is dispatched: the LOD cull runs after the sky instead, and a pack without LOD programs gets the composite
            // after its picture (WORLD_END follows the pack's present)
            afterSky = VulkrowFrame.addHook(FrameStage.AFTER_SKY, 0, raster, LodHost::afterSky);
            worldEnd = VulkrowFrame.addHook(FrameStage.WORLD_END, 0, raster, LodHost::worldEnd);
        } catch (RuntimeException | LinkageError e) { // all or nothing: a half-installed feature is not inert
            uninstall();
            throw e;
        }
        // two sections in the -Dvulkrow.profile line: render-thread CPU per LOD scope and CPU seconds of the vulkrow-lod-* threads
        dev.elemore.vulkrow.apiimpl.FrameProfiler.addSection("lodcpu ms/frame", dev.elemore.vulkrow.lod.debug.LodCpu::take);
        dev.elemore.vulkrow.apiimpl.FrameProfiler.addSection("lodthreads cpu", frames -> dev.elemore.vulkrow.lod.threads.LodThreadCpu.take());
        if (!stopListener) {
            stopListener = true;
            try {
                ServerStop.register();
            } catch (Throwable t) { // no Fabric lifecycle API: then the LOD server half is off too (LodMain checks it)
                LOG.debug("Distant Terrain: no server-stop hook ({})", t.toString());
            }
        }
        if (!chunkListener) {
            chunkListener = true;
            try {
                ChunkHook.register();
            } catch (Throwable t) { // no Fabric client chunk events: unloaded columns keep their mask until the section resets clear it
                LOG.debug("Distant Terrain: no client chunk events ({})", t.toString());
            }
        }
        if (!netListener) {
            netListener = true;
            try {
                LodClientNet.register(); // far-player and landmark packets, name tags
            } catch (Throwable t) { // no Fabric client networking / HUD events: no far figures or tags, everything else unchanged
                LOG.debug("Distant Terrain: no far-player receiver ({})", t.toString());
            }
        }
        if (!reloadListener) {
            reloadListener = true;
            try {
                ReloadHook.register();
            } catch (Throwable t) { // no Fabric resource loader: materials are rebuilt at the next level instead
                LOG.debug("Distant Terrain: no resource reload hook ({})", t.toString());
            }
        }
    }

    /**
     * the feature was switched on in game. In singleplayer the renderer reads the integrated server's store, which
     * only exists while the server half runs; a world joined with Distant Terrain off never started it, so the renderer waited
     * forever ("vulkrowlod client: off (null)"). Posts {@code LodServer.startLate} to the server thread; nothing without an
     * integrated server (title screen, multiplayer: the remote half answers over the network) or when the half already runs.
     */
    public static void startIntegratedServerHalf() {
        if (dev.elemore.vulkrow.lod.server.LodServer.running()) return;
        Minecraft mc = Minecraft.getInstance();
        var server = mc == null ? null : mc.getSingleplayerServer();
        if (server == null) return;
        server.execute(() -> dev.elemore.vulkrow.lod.server.LodServer.startLate(server));
    }

    /** The feature was switched off: hooks removed, the session closed. Render thread. */
    public static synchronized void uninstall() {
        if (before != null) before.close();
        if (after != null) after.close();
        if (afterSky != null) afterSky.close();
        if (worldEnd != null) worldEnd.close();
        before = after = afterSky = worldEnd = null;
        closeSession();
        failure = null;
        lastStartError = null;
    }

    /**
     * World unload (GpuLifecycle, render thread), BEFORE Vulkrow frees every owner's GPU objects: the session's reader threads
     * stop (they write into the mapped staging), then the session closes and frees its own objects.
     */
    public static void beforeWorldUnload() {
        LodSession s = session;
        if (s == null) return;
        try {
            s.stopReaders();
        } catch (RuntimeException e) {
            LOG.warn("Distant Terrain: stopping the readers at world unload: {}", e.toString());
        }
        closeSession();
    }

    /** One line for debug output: the session's state. */
    public static String status() {
        LodSession s = session;
        if (failure != null) return "off for this session: " + failure;
        return s == null ? "no session" : s.stats();
    }

    public static LodSession session() {
        return session;
    }

    static void reloadMaterials() {
        LodSession s = session;
        if (s != null) s.reloadMaterials();
    }

    private static void closeSession() {
        LodSession s = session;
        session = null;
        LodFog.drawing(false); // the game's fog is vanilla's again
        dev.elemore.vulkrow.shaderpack.runtime.PackLod.Hub.source = null; // no LODs for the pack
        if (s == null) return;
        try {
            s.close();
        } catch (RuntimeException e) {
            LOG.warn("Distant Terrain: closing the renderer: {}", e.toString());
        }
    }

    private static void fail(String where, Throwable t) {
        failure = where + ": " + t;
        LOG.error("Distant Terrain: renderer off for this session after an error at {}: {} (data side keeps running)", where, t.toString());
        if (TRACE) LOG.error("Distant Terrain: stack", t);
        closeSession();
    }

    private static void beforeMainPass(FrameContext ctx) {
        if (failure != null) return;
        Minecraft mc = Minecraft.getInstance();
        LodSession s = session;
        if (s != null && (mc.level != s.level || !s.alive())) {
            if (!s.alive()) LOG.info("Distant Terrain: Vulkrow released the renderer's GPU objects (world unload); renderer closed");
            closeSession();
            s = null;
        }
        if (mc.level == null) return;
        long now = System.currentTimeMillis();
        if (s == null) {
            if (now < nextTry) return;
            nextTry = now + RETRY_MS;
            try {
                s = session = LodSession.open(mc.level);
                lastStartError = null;
                publish(s);
            } catch (Throwable t) {
                // a start can fail for a passing reason (memory refused at join, no rung fits now): retry later, log each new reason once
                nextTry = now + START_RETRY_MS;
                String why = t.toString();
                if (!why.equals(lastStartError)) {
                    LOG.warn("Distant Terrain: renderer could not start, retrying in {} s: {}", START_RETRY_MS / 1000, why);
                    if (TRACE) LOG.warn("Distant Terrain: stack", t);
                }
                lastStartError = why;
                return;
            }
            if (s == null) return;
        }
        try {
            s.driver.renderer.laneHosted = true; // the lane may take the frame (-Dvulkrow.rw.lod=graph, the default)
            s.beforeMainPass(now);
        } catch (Throwable t) {
            fail("BEFORE_MAIN_PASS", t);
        }
    }

    /** a shader pack draws the world this frame (full mode): the game's fog stays the pack's input */
    static boolean packDrawsWorld() {
        return dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.packFrameActive();
    }

    /**
     * Distant Terrain was switched on or off in game. A running shader pack chose its LOD programs and macros
     * (DISTANT_HORIZONS / VISTA) at load from LodFeature.active(): reload it so they follow (a DH pack without the macro
     * fogs LOD pixels with {@code far} = the render distance: white). Render thread (the options screen).
     */
    public static void reloadRunningPack() {
        if (dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.active()) dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.reload();
    }

    /** the shader-pack path reads this frame's lists and values from the session's renderer */
    private static void publish(LodSession s) {
        if (s == null) return;
        LodFog.drawing(true); // far fog from the next terrain fog setup on
        LodRenderer r = s.driver.renderer;
        dev.elemore.vulkrow.shaderpack.runtime.PackLod.Hub.source = new dev.elemore.vulkrow.shaderpack.runtime.PackLod.Source() {
            @Override
            public dev.elemore.vulkrow.shaderpack.runtime.PackLod current() {
                return session == s && r.compositeMode() == LodRenderer.Composite.PACK ? r.packLists() : null;
            }

            @Override
            public dev.elemore.vulkrow.shaderpack.runtime.PackLod.Frame frame(double[] cam, double[] proj, double[] prev, double realNear, double realFar) {
                return session == s ? r.packFrame(cam, proj, prev, realNear, realFar) : null;
            }
        };
    }

    /** a pack in full mode draws the world: cull (and Vulkrow's own LOD draws, which build the Hi-Z) before its gbuffers */
    private static void afterSky(FrameContext ctx) {
        if (!dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.packFrameActive()) return;
        LodSession s = session;
        if (s == null || failure != null || !ctx.inWorld() || ctx.isShadowPass()) return;
        if (Minecraft.getInstance().level != s.level) return;
        s.driver.renderer.compositeMode(dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.lodByPack() ? LodRenderer.Composite.PACK : LodRenderer.Composite.LATE);
        try {
            s.afterOpaque(ctx, System.currentTimeMillis()); // once per frame index: AFTER_OPAQUE_TERRAIN then does nothing
        } catch (Throwable t) {
            fail("AFTER_SKY", t);
        }
    }

    /** a pack without LOD programs presented its picture: Vulkrow's own LOD shading goes under it now */
    private static void worldEnd(FrameContext ctx) {
        LodSession s = session;
        if (s == null || failure != null || !ctx.inWorld() || ctx.isShadowPass()) return;
        LodRenderer r = s.driver.renderer;
        if (r.compositeMode() != LodRenderer.Composite.LATE) return;
        try {
            r.compositeLate();
        } catch (Throwable t) {
            fail("WORLD_END", t);
        }
    }

    private static boolean shadowFailLogged;

    /**
     * the LOD shadow-caster epoch (LodLaneHost.shadowEpoch): changes whenever the LOD casters a cached No-RT
     * graph cascade holds may be stale. NortWorld folds it into the farthest cascade's caster generation.
     */
    public static long shadowEpoch() {
        return LodLaneHost.shadowEpoch;
    }

    /**
     * Distant Terrain into a No-RT shadow cascade (LodRenderer.renderShadow); false when no LOD drew this frame. A
     * failure is logged once and leaves the LODs running (the cascade keeps the near terrain only).
     */
    public static boolean drawShadow(float[] lightViewProj, dev.elemore.vulkrow.api.RenderTargetHandle target, dev.elemore.vulkrow.api.VulkrowTargets.Format format) {
        LodSession s = session;
        if (s == null || failure != null || Minecraft.getInstance().level != s.level) return false;
        try {
            return s.driver.renderer.renderShadow(lightViewProj, target, format);
        } catch (RuntimeException e) {
            if (!shadowFailLogged) {
                shadowFailLogged = true;
                LOG.warn("Vulkrow: Distant Terrain shadows off ({})", e.toString());
            }
            return false;
        }
    }

    private static void afterOpaque(FrameContext ctx) {
        LodSession s = session;
        if (s == null || failure != null || !ctx.inWorld() || ctx.isShadowPass()) return;
        if (Minecraft.getInstance().level != s.level) return;
        if (!dev.elemore.vulkrow.shaderpack.runtime.PackRuntime.packFrameActive())
            s.driver.renderer.compositeMode(LodRenderer.Composite.NOW);
        try {
            s.afterOpaque(ctx, System.currentTimeMillis());
        } catch (Throwable t) {
            fail("AFTER_OPAQUE_TERRAIN", t);
        }
    }

    /**
     * The integrated server's stop: the LOD server half closes its stores in SERVER_STOPPING, so the client's readers of
     * those stores (residency thread, seed LODs) stop first, in an earlier phase of the same event. Server thread.
     */
    static final class ServerStop {
        static void register() {
            var early = net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("vulkrow", "lod_client_readers");
            var event = net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING;
            event.addPhaseOrdering(early, net.fabricmc.fabric.api.event.Event.DEFAULT_PHASE);
            event.register(early, server -> {
                LodSession s = session;
                if (s != null) s.stopReaders();
            });
        }
    }

    /** Client chunk load / unload for the hand-off mask: an unload gives the column back to the LOD at once. Render thread. */
    static final class ChunkHook {
        static void register() {
            net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
                LodSession s = session;
                if (s != null && s.level == level) LodSession.chunkLoaded(level, s.coverage, chunk.getPos().x, chunk.getPos().z);
            });
            net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
                LodSession s = session;
                if (s != null && s.level == level) s.coverage.column(chunk.getPos().x, chunk.getPos().z, false, y -> false);
            });
        }
    }

    /** Fabric's client resource reload: every material entry is rebuilt (atlas coordinates move). */
    static final class ReloadHook {
        static void register() {
            net.fabricmc.fabric.api.resource.ResourceManagerHelper.get(net.minecraft.server.packs.PackType.CLIENT_RESOURCES)
                    .registerReloadListener(new net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener() {
                        @Override
                        public net.minecraft.resources.ResourceLocation getFabricId() {
                            return net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("vulkrow", "lod_materials");
                        }

                        @Override
                        public void onResourceManagerReload(net.minecraft.server.packs.resources.ResourceManager manager) {
                            Minecraft.getInstance().execute(LodHost::reloadMaterials);
                        }
                    });
        }
    }
}
