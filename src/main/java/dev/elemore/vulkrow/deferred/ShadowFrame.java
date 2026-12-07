package dev.elemore.vulkrow.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.vulkrow.api.FrameContext;
import dev.elemore.vulkrow.gpu.DepthFormats;
import dev.elemore.vulkrow.gpu.GpuCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.buffer.IndirectBuffer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT tier's cascaded sun shadows in the game frame. Raster path, overworld-like dimensions (sky light, no ceiling), G-buffer frames only.
 * <ol>
 *   <li>AFTER_OPAQUE_TERRAIN (after the LOD composite): fit the cascades, copy the main depth (terrain + LODs), draw every
 *       built section touching a cascade (WorldRenderer.forShadowSections: CPU box test per cascade; per-area indirect
 *       commands of the light-facing buckets) into the four cascades, start capturing entity batches;</li>
 *   <li>AFTER_ENTITIES: replay the captured entity batches into cascades 0 to 2, copy the main depth again, G-buffer to
 *       SHADER_READ_ONLY, then the apply pass (ShadowPass.apply: relight delta on the forward colour) in the main pass.</li>
 * </ol>
 * Translucent terrain, particles, clouds, weather and the hand come later and are not darkened (water then blends over
 * the shadowed bottom). Failures turn shadows off for the session with one log line; the tier keeps its other passes.
 */
public final class ShadowFrame implements AutoCloseable {
    private ShadowPass pass;
    /** the frame whose main depth copies (after the terrain / after the entities) the pass holds */
    private long depth0Frame = -1, depth1Frame = -1;

    /** this frame's depth copy after the opaque terrain, or null (no shadow work this frame) */
    dev.elemore.vulkrow.api.RenderTargetHandle depth0(long frame) {
        return pass != null && depth0Frame == frame ? pass.depth0 : null;
    }

    /** the pass whose block and maps hold THIS frame's shadows (the apply ran: block written, maps drawn), or null */
    ShadowPass pass(long frame) {
        return pass != null && depth1Frame == frame ? pass : null;
    }

    /** the pass of the current quality whatever the frame (its maps: the No-RT graph imports them), or null */
    ShadowPass current() {
        return pass;
    }

    /** the light direction the last {@link #opaqueDone} fitted the maps along (read only) */
    double[] light() {
        return light;
    }

    /** this frame's depth copy after the entities, or null */
    dev.elemore.vulkrow.api.RenderTargetHandle depth1(long frame) {
        return pass != null && depth1Frame == frame ? pass.depth1 : null;
    }
    private boolean dead, active, loggedArena;
    private int format = -1;
    private final double[] light = new double[3], cam = new double[3], fwd = new double[3];
    private final Matrix4f invView = new Matrix4f(), tmp = new Matrix4f();
    /** stats (F3 / log): sections and draws last frame */
    int sectionsLast, terrainDrawsLast, entityDrawsLast;
    boolean lodDrawn;
    private long lastStatsLog;

    /** the LOD shadow trace's longest march toward the light (blocks); -Dvulkrow.nav.lodShadow=0 turns it off */
    static final float LOD_TRACE = Float.parseFloat(System.getProperty("vulkrow.nav.lodShadow", "256"));

    public static boolean shadowDimension(ClientLevel level) {
        return level.dimensionType().hasSkyLight() && !level.dimensionType().hasCeiling();
    }

    private boolean ready(ShadowSettings.Shape q) {
        if (dead) return false;
        if (pass != null && pass.shape == q) return true; // a quality OR preset change rebuilds the maps (live, no restart)
        if (pass != null) {
            pass.close();
            pass = null;
        }
        try {
            if (format < 0) {
                GpuCore core = GpuCore.get(); // the api 4 target rule (attachment, sampled, transfer): what createTarget accepts
                format = DepthFormats.pickShadow(core.device::supportsDepthTarget);
                DeferredRuntime.LOG.info("Vulkrow: No-RT shadow cascades {}", format == 0 ? "off (no sampled depth format)" : DepthFormats.name(format));
            }
            if (format == 0) {
                dead = true;
                return false;
            }
            pass = new ShadowPass(GpuCore.get(), q, format, DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW, DeferredRuntime.COMPACT);
            DeferredRuntime.LOG.info("Vulkrow: No-RT shadows ready ({}, {} x {}^2 {}, {} MiB)", q, pass.cascadeCount(), pass.size, DepthFormats.name(format), pass.bytes() >> 20);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private final java.util.Set<String> skipLogged = new java.util.HashSet<>();

    private void skipped(String why) {
        if (skipLogged.add(why)) DeferredRuntime.LOG.info("Vulkrow: No-RT shadows skipped ({}); logged once per reason", why);
    }

        private boolean die(Throwable e) {
        dead = true;
        active = false;
        ShadowCasters.end();
        DeferredRuntime.LOG.warn("Vulkrow: No-RT shadows off for this session ({})", e.toString());
        if (pass != null) pass.close();
        pass = null;
        return false;
    }

    // ------------------------------------------------------------------------------------------------ AFTER_OPAQUE_TERRAIN

    void opaqueDone(FrameContext c, boolean gbufferFrame) {
        active = false;
        // -Dvulkrow.deferred.shadows=<quality> overrides the row for a run
        ShadowSettings.Quality q = ShadowSettings.Quality.parse(System.getProperty("vulkrow.deferred.shadows", net.vulkanmod.Initializer.CONFIG.noRtShadows));
        if (q == ShadowSettings.Quality.OFF) {
            if (pass != null) {
                pass.close();
                pass = null;
            }
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        // a frame without shadows says why, once per reason (in-game runs could not tell the silent exits apart)
        if (!gbufferFrame) { skipped("no G-buffer this frame"); return; }
        if (level == null) { skipped("no level"); return; }
        if (!shadowDimension(level)) { skipped("dimension without sky light or with a ceiling"); return; }
        // sized from the shared shape table (quality capped by noRtPreset), as the graph cascades
        if (!ready(ShadowSettings.shape(q, dev.elemore.vulkrow.nav.NortPreset.of(net.vulkanmod.Initializer.CONFIG)))) { skipped("cascades not ready"); return; }
        WorldRenderer wr = WorldRenderer.getInstance();
        try {
            boolean nav = q.navidson(); // Navidson's one map (default); else the cascades
            // the cascades follow the No-RT sky's sun (SkyModel: Navidson's sunPathRotation -40), as Navidson's own map does:
            // the sun in the sky and the shadows agree; the cascades keep their 1 degree light steps (texel stability)
            boolean sun = ShadowMath.lightDirTilted(level.getTimeOfDay(c.partialTick()), nav ? 0 : ShadowMath.SUN_STEP_DEG,
                    ShadowSettings.NAV_SUN_PATH_ROTATION, light);
            float k = ShadowMath.strength(light[1], sun ? ShadowSettings.SUN_SHARE : ShadowSettings.MOON_SHARE,
                    level.getRainLevel(c.partialTick()), level.getThunderLevel(c.partialTick()));
            boolean debugView = DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW;
            if (k <= 1e-3f && !debugView) { // nothing to darken (low sun, storm): no shadow work at all
                skipped("light too low or overcast");
                return;
            }
            var cp = c.cameraPos();
            cam[0] = cp.x();
            cam[1] = cp.y();
            cam[2] = cp.z();
            Matrix4fc v = c.viewMatrix(), p = c.projectionMatrix();
            double fx = -v.m02(), fy = -v.m12(), fz = -v.m22(), fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
            fwd[0] = fx / fl;
            fwd[1] = fy / fl;
            fwd[2] = fz / fl;
            if (nav && dev.elemore.vulkrow.nav.NortWorld.ranFrame(c.frameIndex())) {
                // the main frame graph resolves this frame's shadows: one undistorted cascade it can sample
                pass.fitOne(cam, fwd, 1.0 / Math.abs(p.m00()), 1.0 / Math.abs(p.m11()), light);
                pass.raster.distort = 0f;
            } else if (nav) {
                pass.fitNavidson(level.getTimeOfDay(c.partialTick()), cam, light); // light: from the map's own camera
                pass.raster.distort = ShadowSettings.NAV_DISTORT;
            } else {
                int near = ShadowSettings.distance(net.vulkanmod.Initializer.CONFIG.noRtShadowDistance);
                double last = ShadowSettings.lastFar(near, dev.elemore.vulkrow.lod.LodFeature.active(), wr.getRenderDistance() * 16);
                pass.fitCascades(cam, fwd, 1.0 / Math.abs(p.m00()), 1.0 / Math.abs(p.m11()), 1.0, near, last, light);
                pass.raster.distort = 0f;
            }
            float[] fog = RenderSystem.getShaderFogColor();
            pass.tintFrame = !nav; // the translucent passes run every cascaded frame (cleared to white when empty)
            pass.setContact(p, v, ShadowSettings.contactStrength(pass.shape));
            pass.lodTrace = dev.elemore.vulkrow.lod.LodFeature.active() ? LOD_TRACE : 0f; // LOD shadows past the maps
            pass.writeBlock(light, k, fwd, RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                    RenderSystem.getShaderFogShape().ordinal(), fog[3]);
            GpuCore core = GpuCore.get();
            // armed AND drawn: an unarmed frame (sky not drawn, slot not entered) keeps the legacy relight, which needs these maps
            graphCasters = dev.elemore.vulkrow.nav.NortWorld.ranFrame(c.frameIndex()) && dev.elemore.vulkrow.nav.NortWorld.castersRan(c.frameIndex());
            core.runOutsideMainPass(() -> {
                core.fitPhase(pass.depth0);
                core.fitPhase(pass.depth1);
                if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.take(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.TERRAIN, c.frameIndex()); // shared snapshot
                else core.mainDepthCopy(pass.depth0);
                if (graphCasters) return; // the main plan drew this frame's cascades (nav.NortChain)
                core.profileBegin(ShadowPass.OWNER, "cascades"); // GPU ms (log with -Dvulkrow.deferred.stats=true)
                drawTerrain(wr);
                core.profileEnd(ShadowPass.OWNER);
            });
            depth0Frame = c.frameIndex(); // the light apply reads this copy too
            lodDrawn = false;
            if (graphCasters) { // no legacy cascades, LOD casters or entity casters this frame (the depth copies above stay)
                active = true;
                // the graph cascades take the entity casters (nav.NortChain shadow.e<c>): capture them, with the signature
                if (!nav && dev.elemore.vulkrow.nav.NortWorld.entityCasterFrame(c.frameIndex())) ShadowCasters.begin(true);
                return;
            }
            if (!nav && dev.elemore.vulkrow.lod.LodFeature.active()) { // the farthest cascade: Distant Terrain casts too (its own pass break)
                int last = pass.cascadeCount() - 1; // a preset may draw fewer than four
                lodDrawn = dev.elemore.vulkrow.lod.render.LodHost.drawShadow(pass.viewProj[last], pass.cascades[last], pass.format);
            }
            if (!nav) ShadowCasters.begin(); // Navidson: ENTITY_SHADOW -1, entities do not cast
            active = true;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private static WorldRenderer wr() {
        return WorldRenderer.getInstance();
    }

    /** this frame's cascades are the main plan's (NortWorld.castersRan at the opaque hook) */
    private boolean graphCasters;
    private int openCascade = -1;
    private final boolean[] begun = new boolean[ShadowMath.CASCADES];
    private boolean multi, cutoutOk;
    private long atlasView, quadsId;
    private int quadsType;
    private IndirectBuffer ib;
    private VkCommandBuffer cb;

    private final WorldRenderer.ShadowAreaSink sink = this::area;
    /** the world-arena casters' sink: one pass per cascade, the world-decode caster pipelines */
    private final WorldRenderer.ShadowWorldSink worldSink = new WorldRenderer.ShadowWorldSink() {
        @Override
        public void cascade(int c) {
            if (openCascade >= 0) pass.raster.endPass(cb);
            pass.raster.beginPass(cb, pass.cascadeView(c), pass.size, true);
            begun[c] = true;
            openCascade = c;
        }

        @Override
        public boolean layer(int c, TerrainRenderType t, float ox, float oy, float oz) {
            boolean cut = t.alphaCutout > 0f && cutoutOk;
            if (!pass.raster.bindTerrainWorld(cb, cut, atlasView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) {
                cut = false;
                pass.raster.bindTerrainWorld(cb, false, 0L, 0);
            }
            pass.raster.push(cb, pass.viewProj[c], ox, oy, oz, cut ? t.alphaCutout : 0f);
            return true;
        }

        @Override
        public int translucentCascades() {
            return pass.cascadeCount() > 1 ? ShadowPass.TINT_CASCADES : 0; // not in Navidson's map
        }

        @Override
        public boolean translucentLayer(int c, float ox, float oy, float oz) {
            if (!cutoutOk || !pass.raster.bindTranslucent(cb, true, atlasView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) return false;
            pass.raster.push(cb, pass.viewProj[c], ox, oy, oz, 0f);
            return true;
        }
    };
    private final int[] masks = new int[512];
    private int lightMask;

    /** the light-facing buckets a caster needs (ShadowMath.lightFacingMask; moved it there for the offline replays) */
    static int lightFacingMask(double[] l) {
        return ShadowMath.lightFacingMask(l);
    }

    /** Inside a pass break: every cascade cleared and drawn (sections), then the barrier for the apply pass and later passes. */
    private void drawTerrain(WorldRenderer wr) {
        cb = pass.commands();
        pass.raster.beginFrame(GpuCore.get().frameSlot());
        ShadowRaster.barrierBeforeWrite(cb);
        VulkanImage atlas = blockAtlas();
        cutoutOk = atlas != null && atlas.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        atlasView = atlas == null ? 0L : atlas.getImageView();
        multi = net.vulkanmod.vulkan.device.IndirectDrawCaps.useTerrainIndirect();
        ib = wr.frameIndirectBuffer();
        var quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        quadsId = quads.getId();
        quadsType = quads.indexType.value;
        java.util.Arrays.fill(begun, false);
        openCascade = -1;
        lightMask = lightFacingMask(light);
        terrainDrawsLast = 0;
        // the world arena (terrain.mdi, default on) draws its casters through the per-cascade GPU cull
        int n = wr.drawShadowWorld(cb, pass.viewProj, pass.cascadeCount(), cam[0], cam[1], cam[2], lightMask, worldSink);
        if (n >= 0) {
            if (!loggedArena) {
                loggedArena = true;
                DeferredRuntime.LOG.info("Vulkrow: No-RT shadows: terrain casters from the world arena, {}", wr.shadowGpuLast
                        ? "per-cascade GPU cull" : "no GPU cull (every cascade draws the written list)");
            }
            terrainDrawsLast = wr.shadowCallsLast;
        } else n = ib == null ? -1 : wr.forShadowSections(pass.viewProj, pass.cascadeCount(), cam[0], cam[1], cam[2], sink);
        sectionsLast = Math.max(0, n);
        if (openCascade >= 0) pass.raster.endPass(cb);
        for (int c = 0; c < pass.cascadeCount(); c++)
            if (!begun[c]) { // nothing in it: cleared to "lit" all the same
                pass.raster.beginPass(cb, pass.cascadeView(c), pass.size, true);
                pass.raster.endPass(cb);
            }
        if (pass.tintFrame) { // coloured translucent shadows: near cascades, after their opaque depth is final
            ShadowRaster.barrierAfterWrite(cb);
            for (int c = 0; c < ShadowPass.TINT_CASCADES; c++) {
                pass.raster.beginTransPass(cb, pass.tintView(c), pass.cascadeView(c), pass.size);
                if (n >= 0) wr.drawShadowTranslucent(cb, c, worldSink);
                pass.raster.endPass(cb);
            }
        }
        ShadowRaster.barrierAfterWrite(cb);
        pass.rawBound();
    }

    private void area(int cascade, DrawBuffers db, int count, int[] idx) {
        if (cascade != openCascade) {
            if (openCascade >= 0) pass.raster.endPass(cb);
            pass.raster.beginPass(cb, pass.cascadeView(cascade), pass.size, true);
            begun[cascade] = true;
            openCascade = cascade;
        }
        java.util.Arrays.fill(masks, 0, count, lightMask);
        var o = db.origin();
        float ox = (float) (o.x + DrawBuffers.POS_OFFSET - cam[0]), oy = (float) (o.y + DrawBuffers.POS_OFFSET - cam[1]),
                oz = (float) (o.z + DrawBuffers.POS_OFFSET - cam[2]);
        var allowed = TerrainRenderType.drawnLayers(); // SOLID holds geometry in the pack format
        for (TerrainRenderType t : TerrainRenderType.VALUES) {
            if (t == TerrainRenderType.TRANSLUCENT || t == TerrainRenderType.TRIPWIRE || !allowed.contains(t)) continue;
            var buf = db.getAreaBuffer(t);
            if (buf == null) continue;
            int draws = db.writePackCommands(count, idx, masks, t);
            if (draws == 0) continue;
            int stride = DrawBuffers.packCommandStride();
            long off = 0;
            if (multi) {
                ib.recordCopyCmd(MemoryUtil.memByteBuffer(DrawBuffers.packCommandPtr(), draws * stride));
                off = ib.getOffset();
            }
            boolean cut = t.alphaCutout > 0f && cutoutOk;
            if (!pass.raster.bindTerrain(cb, cut, atlasView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) pass.raster.bindTerrain(cb, false, 0L, 0);
            pass.raster.push(cb, pass.viewProj[cascade], ox, oy, oz, cut ? t.alphaCutout : 0f);
            ShadowRaster.bindBuffers(cb, buf.getId(), 0L, quadsId, 0L, quadsType);
            ShadowRaster.drawIndexed(cb, multi, multi ? ib.getId() : 0L, off, DrawBuffers.packCommandPtr(), draws, stride);
            terrainDrawsLast += multi ? 1 : draws;
        }
    }

    public static VulkanImage blockAtlas() {
        var tex = Minecraft.getInstance().getTextureManager().getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS, null);
        var gl = tex == null ? null : net.vulkanmod.gl.VkGlTexture.getTexture(tex.getId());
        return gl == null ? null : gl.getVulkanImage();
    }

    // ------------------------------------------------------------------------------------------------ AFTER_ENTITIES

    /** reused per frame: the opaque G-buffer as api 4 textures (the wide texel, or the three compact words) */
    private final dev.elemore.vulkrow.api.GpuTexture[] gbTex = new dev.elemore.vulkrow.api.GpuTexture[DeferredRuntime.COMPACT ? 3 : 1];

    private dev.elemore.vulkrow.api.GpuTexture[] gbTextures(GpuCore core) {
        gbTex[0] = core.externalTexture(DeferredRuntime.KEY_OPAQUE);
        if (gbTex.length == 3) {
            gbTex[1] = core.externalTexture(DeferredRuntime.KEY_W1);
            gbTex[2] = core.externalTexture(DeferredRuntime.KEY_W2);
        }
        return gbTex;
    }

    void entitiesDone(FrameContext c) {
        ShadowCasters.end();
        if (!active || pass == null) return;
        active = false;
        try {
            GpuCore core = GpuCore.get();
            invView.set(c.viewMatrix()).invert();
            VulkanImage[] gbs = DeferredRuntime.gbufferOpaque(); // 1 wide texel or 3 compact words
            if (gbs.length == 0) return;
            core.runOutsideMainPass(() -> {
                if (pass.cascadeCount() > 1 && !graphCasters) drawEntities(); // no entity casters into Navidson's map
                if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.take(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.ENTITIES, c.frameIndex()); // shared snapshot
                else core.mainDepthCopy(pass.depth1);
                depth1Frame = c.frameIndex(); // the light apply reads this copy too
                try (MemoryStack st = MemoryStack.stackPush()) { // the opaque G-buffer is read below (readForView rule)
                    for (VulkanImage gb : gbs)
                        if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                            VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), gb, gb.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                }
            });
            if (graphCasters) return; // the legacy maps were not drawn this frame (entity receive: a graph gap)
            core.profileBegin(ShadowPass.OWNER, "apply");
            pass.apply(c.projectionMatrix(), c.viewMatrix(), DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW,
                    gbTextures(core), core.externalTexture(GpuCore.LIGHTMAP));
            core.profileEnd(ShadowPass.OWNER);
            long now = System.nanoTime();
            if (DeferredRuntime.STATS && now - lastStatsLog > 5_000_000_000L) {
                lastStatsLog = now;
                DeferredRuntime.LOG.info("Vulkrow: No-RT shadows: {} section-cascades, {} terrain draws, {} entity draws ({} dropped), LODs {}, {} sets refused, translucent calls {}; GPU ms cascades {} apply {}",
                        sectionsLast, terrainDrawsLast, entityDrawsLast, ShadowCasters.dropped, lodDrawn, pass.raster.setsRefused, wr().shadowTranslucentCallsLast,
                        String.format(java.util.Locale.ROOT, "%.3f", core.profileMs(ShadowPass.OWNER, "cascades")),
                        String.format(java.util.Locale.ROOT, "%.3f", core.profileMs(ShadowPass.OWNER, "apply")));
            }
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** entities and block entities cast into the three near cascades (to about the near distance: 128 blocks) */
    static final int ENTITY_CASCADES = 3;

    /** captured entity batches into cascades 0 .. ENTITY_CASCADES - 1 (LOAD), inside the pass break */
    private void drawEntities() {
        entityDrawsLast = 0;
        int n = ShadowCasters.count;
        if (n == 0) return;
        VkCommandBuffer cb = pass.commands();
        for (int c = 0; c < ENTITY_CASCADES && c < pass.cascadeCount(); c++) {
            pass.raster.beginPass(cb, pass.cascadeView(c), pass.size, false);
            tmp.set(pass.viewProj[c]).mul(invView);
            entityDrawsLast += ShadowCasters.drawInto(pass.raster, cb, tmp); // shared with the graph cascades
            pass.raster.endPass(cb);
        }
        ShadowRaster.barrierAfterWrite(cb);
        pass.rawBound();
    }

    @Override
    public void close() {
        ShadowCasters.end();
        active = false;
        if (pass != null) pass.close();
        pass = null;
    }
}
