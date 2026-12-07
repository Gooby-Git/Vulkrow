package dev.elemore.vulkrow.deferred;

import dev.elemore.vulkrow.api.GpuBuffer;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.IndirectPipelineHandle;
import dev.elemore.vulkrow.api.VulkrowCompute;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.api.RenderTargetHandle;
import dev.elemore.vulkrow.gpu.GpuCore;
import dev.elemore.vulkrow.gpu.VkGpuDevice;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * the No-RT shadow resources and the apply pass, Minecraft-free (the game's {@link ShadowFrame} and the lavapipe
 * shadowReplay drive the same object). Owner {@link #OWNER} on api 4: four cascade depth targets (format from
 * DepthFormats.pickShadow, never the main depth's), two main-depth copies (after the opaque terrain / after the entities),
 * one 448-byte shadow block per frame slot, the three draw pipelines of shadow_apply.frag (subtract, multiply, view) built
 * against the main colour / depth formats as the device has them. Casters are drawn by {@link #raster} (raw Vulkan).
 */
public final class ShadowPass implements AutoCloseable {
    public static final String OWNER = "vulkrow-shadows";
    public static final int BLOCK_BYTES = 544, PUSH_BYTES = 96; // + nav, camFrac; + viewProj, contact

    private final GpuCore core;
    private final VkGpuDevice vk;
    public final ShadowRaster raster;
    public final ShadowSettings.Quality quality;
    /** the shape the maps were made for (ShadowSettings.shape: quality capped by the No-RT preset, as the graph cascades) */
    public final ShadowSettings.Shape shape;
    public final VulkrowTargets.Format format;
    public final int size;
    /** the maps: four cascades, or Navidson's one */
    public final RenderTargetHandle[] cascades;
    public final RenderTargetHandle depth0, depth1;
    /** holds a reference on the shared depth snapshots (released by close / a failed build) */
    private boolean snapshotRef;
    /** coloured translucent shadow maps of cascades 0 and 1 (RGBA16F, cascade size; 1x1 stand-ins for NAVIDSON) */
    public final RenderTargetHandle[] tint = new RenderTargetHandle[TINT_CASCADES];
    public static final int TINT_CASCADES = 2;
    /** set by the caller before writeBlock: the translucent passes ran this frame (the apply reads the tint maps) */
    public boolean tintFrame;
    /** set before writeBlock: the LOD shadow trace's max length in blocks while Distant Terrain draws (0 = off) */
    public float lodTrace;
    private final IndirectPipelineHandle sub, mul, view;
    private final GpuBuffer[] blocks;
    private final VulkrowCompute.Binding[][] bind;
    /** the apply shader reads the compact G-buffer (three words at bindings 1, 9, 10) instead of the wide texel */
    public final boolean compactGb;
    private final GpuTexture[] tex;
    private final ByteBuffer block = MemoryUtil.memCalloc(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    public final ShadowMath.Cascade[] fit = new ShadowMath.Cascade[ShadowMath.CASCADES];
    public final float[][] viewProj = new float[ShadowMath.CASCADES][];
    public final float[] splits = new float[4];
    private final Matrix4f m = new Matrix4f();
    private int written = -1;
    private boolean closed;

    public ShadowPass(GpuCore core, ShadowSettings.Quality quality, int vkFormat, boolean withView) {
        this(core, quality, vkFormat, withView, false);
    }

    public ShadowPass(GpuCore core, ShadowSettings.Quality quality, int vkFormat, boolean withView, boolean compactGb) {
        this(core, ShadowSettings.shape(quality, dev.elemore.vulkrow.nav.NortPreset.HIGH), vkFormat, withView, compactGb);
    }

    /** maps of {@code shape} (cascade count and size from the shared preset table) */
    public ShadowPass(GpuCore core, ShadowSettings.Shape shape, int vkFormat, boolean withView, boolean compactGb) {
        ShadowSettings.Quality quality = shape.quality;
        this.shape = shape;
        this.compactGb = compactGb;
        this.tex = new GpuTexture[(compactGb ? 10 : 8) + TINT_CASCADES];
        if (!(core.device instanceof VkGpuDevice d)) throw new IllegalStateException("No-RT shadows need a Vulkan api 4 device");
        this.core = core;
        this.vk = d;
        this.quality = quality;
        this.size = shape.size;
        this.cascades = new RenderTargetHandle[Math.max(1, shape.cascades)];
        this.format = VulkrowTargets.Format.of(vkFormat);
        if (format == null || !format.depth) throw new IllegalArgumentException("shadow format " + vkFormat);
        for (int i = 0; i < fit.length; i++) {
            fit[i] = new ShadowMath.Cascade();
            viewProj[i] = fit[i].viewProj;
        }
        ShadowRaster r = null;
        try {
            // a pass break: creating a target records its UNDEFINED -> GENERAL barrier, and the game builds this pass inside
            // the main render pass
            RenderTargetHandle[] made = new RenderTargetHandle[cascades.length + 2 + TINT_CASCADES];
            core.runOutsideMainPass(() -> {
                for (int i = 0; i < cascades.length; i++)
                    made[i] = core.createTarget(OWNER, quality.navidson() ? "No-RT shadow map (Navidson)" : "No-RT shadow cascade " + i, format, size, size, 0);
                if (!dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) { // the shared world depth snapshots replace the private copies
                    made[cascades.length] = core.createTarget(OWNER, "No-RT depth after terrain", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                    made[cascades.length + 1] = core.createTarget(OWNER, "No-RT depth after entities", VulkrowTargets.Format.DEPTH32F, 0, 0, 1);
                }
                for (int i = 0; i < TINT_CASCADES; i++) // cascade-sized for the cascaded qualities, a stand-in for Navidson's map
                    made[cascades.length + 2 + i] = core.createTarget(OWNER, "No-RT translucent shadow " + i, VulkrowTargets.Format.RGBA16F,
                            quality.navidson() ? 1 : size, quality.navidson() ? 1 : size, 0);
            });
            for (int i = 0; i < cascades.length; i++) {
                cascades[i] = made[i];
                if (cascades[i] == null) throw new IllegalStateException("cascade refused: " + core.lastRefusal());
            }
            if (dev.elemore.vulkrow.gpu.depth.DepthSnapshots.ON) {
                dev.elemore.vulkrow.gpu.depth.DepthSnapshots.acquire();
                snapshotRef = true;
                made[cascades.length] = dev.elemore.vulkrow.gpu.depth.DepthSnapshots.handle(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.TERRAIN);
                made[cascades.length + 1] = dev.elemore.vulkrow.gpu.depth.DepthSnapshots.handle(dev.elemore.vulkrow.gpu.depth.DepthSnapshots.Kind.ENTITIES);
            }
            depth0 = made[cascades.length];
            depth1 = made[cascades.length + 1];
            if (depth0 == null || depth1 == null) throw new IllegalStateException("depth copies refused: " + core.lastRefusal());
            for (int i = 0; i < TINT_CASCADES; i++) {
                tint[i] = made[cascades.length + 2 + i];
                if (tint[i] == null) throw new IllegalStateException("translucent shadow map refused: " + core.lastRefusal());
            }
            VulkrowTargets.Format c = core.mainColor().format(), dz = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert"), fs = compactGb ? DeferredShaders.source("shadow_apply.frag", dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.DEFINE)
                    : DeferredShaders.source("shadow_apply.frag");
            int nTex = tex.length;
            sub = core.indirectPipeline(OWNER, "shadow subtract", vs, fs, 1, nTex, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.SUBTRACT);
            mul = core.indirectPipeline(OWNER, "shadow multiply", vs, fs, 1, nTex, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.MULTIPLY);
            view = withView ? core.indirectPipeline(OWNER, "shadow view", vs, fs, 1, nTex, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE) : null;
            int frames = Math.max(1, core.framesInFlight());
            blocks = new GpuBuffer[frames];
            bind = new VulkrowCompute.Binding[frames][];
            for (int i = 0; i < frames; i++) {
                blocks[i] = core.createBuffer(OWNER, "shadow block " + i, BLOCK_BYTES, GpuCore.STORAGE);
                if (blocks[i] == null) throw new IllegalStateException("shadow block refused: " + core.lastRefusal());
                bind[i] = new VulkrowCompute.Binding[]{VulkrowCompute.Binding.read(blocks[i])};
            }
            r = new ShadowRaster(d.rawDevice(), vkFormat, frames, d.pipes()); // the device service under -Dvulkrow.rw.pipes=graph
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            if (snapshotRef) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.release();
            MemoryUtil.memFree(block);
            MemoryUtil.memFree(push);
            throw e;
        }
        raster = r;
    }

    /** the block the last {@link #writeBlock} uploaded (this frame's light, cascades, splits), or null before the first */
    public GpuBuffer block() {
        return written < 0 ? null : blocks[written];
    }

    public int cascadeCount() {
        return cascades.length;
    }

    /** Navidson's one map this frame ({@link #fitNavidson}); cascades 1..3 then hold a matrix nothing touches */
    private boolean navFrame;
    private final double[] camFrac = new double[3];

    /**
     * fits Navidson's map (ShadowMath.fitNavidson with the ShadowSettings NAV_* values) and returns the light
     * direction the map is drawn along in {@code light} (from the shadow camera's own rotation, so lighting and map agree).
     */
    public void fitNavidson(double timeOfDay, double[] cam, double[] light) {
        ShadowMath.fitNavidson(fit[0], timeOfDay, cam, ShadowSettings.NAV_DISTANCE, ShadowSettings.NAV_SUN_PATH_ROTATION,
                ShadowSettings.NAV_INTERVAL, ShadowSettings.NAV_NEAR, ShadowSettings.NAV_FAR, size);
        ShadowMath.navLight(fit[0].viewProj, light);
        for (int i = 1; i < fit.length; i++) {
            java.util.Arrays.fill(fit[i].viewProj, 0f);
            fit[i].viewProj[12] = 4f; // x = 4 everywhere: outside, touches() is false for every box
            fit[i].viewProj[15] = 1f;
        }
        for (int i = 0; i < 4; i++) splits[i] = (float) ShadowSettings.NAV_DISTANCE;
        for (int i = 0; i < 3; i++) camFrac[i] = cam[i] - Math.floor(cam[i]);
        navFrame = true;
    }

    /**
     * NAVIDSON in a frame whose shadows the main frame graph resolves (nav.NortWorld): ONE
     * undistorted cascade fitted to Navidson's 96 blocks (ShadowMath.fit, as nav.shadow.ShadowChain.Settings models NAVIDSON),
     * so the graph's shadow.resolve samples exactly what the raster draws (the raster's distortion must be 0). The light is the
     * caller's ({@code ShadowMath.lightDirTilted} with no step). Cascades 1..3 get the matrix nothing touches.
     */
    public void fitOne(double[] cam, double[] fwd, double tanX, double tanY, double[] light) {
        navFrame = false;
        ShadowMath.fit(fit[0], cam, fwd, tanX, tanY, 1.0, ShadowMath.FIRST_NEAR, ShadowSettings.NAV_DISTANCE, light, size);
        for (int i = 1; i < fit.length; i++) {
            java.util.Arrays.fill(fit[i].viewProj, 0f);
            fit[i].viewProj[12] = 4f;
            fit[i].viewProj[15] = 1f;
        }
        for (int i = 0; i < 4; i++) splits[i] = (float) ShadowSettings.NAV_DISTANCE;
    }

    public long bytes() {
        return core.ownerBytes(OWNER);
    }

    /** the attachment view of cascade {@code c} (depth-only formats: also the sampled view) */
    public long cascadeView(int c) {
        return ((VkGpuDevice.VkImg) core.nativeImage(cascades[c])).view;
    }

    /** the colour attachment view of translucent shadow map {@code i} (cascade i) */
    public long tintView(int i) {
        return ((VkGpuDevice.VkImg) core.nativeImage(tint[i])).view;
    }

    public org.lwjgl.vulkan.VkCommandBuffer commands() {
        return vk.rawCommandBuffer();
    }

    public void rawBound() {
        vk.rawPipelineBound();
    }

    /**
     * Fits the four cascades (ShadowMath.fit) to this camera: {@code cam} absolute, {@code fwd} the unit view direction,
     * slopes from the projection, cascades 0..2 to {@code nearDistance}, cascade 3 to {@code lastFar}.
     */
    public void fitCascades(double[] cam, double[] fwd, double tanX, double tanY, double overscan, double nearDistance, double lastFar, double[] light) {
        navFrame = false;
        // the shape's count; the last drawn cascade reaches lastFar (the graph's plan uses the same splits)
        ShadowMath.fitCascades(fit, splits, cascades.length, cam, fwd, tanX, tanY, overscan, nearDistance, lastFar, light, size);
    }

    private final float[] camVp = new float[16];
    private float contactStrength;

    /** the game camera's projection x view (camera-relative) for the contact shadows of the next {@link #writeBlock}; strength 0 = off */
    public void setContact(Matrix4fc projection, Matrix4fc viewMatrix, float strength) {
        m.set(projection).mul(viewMatrix).get(camVp);
        contactStrength = navFrame ? 0f : strength;
    }

    /** The shadow block (shadow_apply.frag "Shadow") for this frame slot; upload lands before the frame's GPU work. */
    public void writeBlock(double[] light, float strength, double[] fwd, float fogStart, float fogEnd, int fogShape, float fogAlpha) {
        ByteBuffer b = block;
        b.clear();
        for (int c = 0; c < 4; c++)
            for (int i = 0; i < 16; i++) b.putFloat(c * 64 + i * 4, viewProj[c][i]);
        for (int c = 0; c < 4; c++) {
            int o = 256 + c * 16;
            b.putFloat(o, (float) fit[c].texelWorld).putFloat(o + 4, (float) ShadowMath.receiverBias(fit[c].texelWorld, fit[c].depthRange))
                    .putFloat(o + 8, (float) fit[c].depthRange).putFloat(o + 12, tintFrame && c < TINT_CASCADES && !navFrame ? 1f : 0f); // w: translucent map valid
        }
        b.putFloat(320, (float) light[0]).putFloat(324, (float) light[1]).putFloat(328, (float) light[2]).putFloat(332, strength);
        for (int i = 0; i < 4; i++) b.putFloat(336 + i * 4, splits[i]);
        b.putFloat(352, (float) fwd[0]).putFloat(356, (float) fwd[1]).putFloat(360, (float) fwd[2]).putFloat(364, 0);
        b.putFloat(368, fogStart).putFloat(372, fogEnd).putFloat(376, fogShape).putFloat(380, fogAlpha);
        b.putFloat(384, lodTrace > 0 ? 1 : 0).putFloat(388, lodTrace).putFloat(392, 0).putFloat(396, 0); // LOD shadow trace
        b.putFloat(400, shape.taps).putFloat(404, shape.pcss ? 1 : 0).putFloat(408, size).putFloat(412, 1.5f);
        b.putFloat(416, (float) ShadowMath.NORMAL_OFFSET_BASE).putFloat(420, (float) ShadowMath.NORMAL_OFFSET_SLOPE)
                .putFloat(424, (float) ShadowMath.NORMAL_OFFSET_TAN_MAX).putFloat(428, 0);
        b.putFloat(432, navFrame ? 1 : 0).putFloat(436, navFrame ? ShadowSettings.NAV_PIXEL_CELLS : 0).putFloat(440, navFrame ? ShadowSettings.NAV_DISTORT : 0)
                .putFloat(444, 0);
        b.putFloat(448, (float) camFrac[0]).putFloat(452, (float) camFrac[1]).putFloat(456, (float) camFrac[2]).putFloat(460, 0);
        for (int i = 0; i < 16; i++) b.putFloat(464 + i * 4, camVp[i]);
        b.putFloat(528, contactStrength).putFloat(532, ShadowSettings.CONTACT_LENGTH).putFloat(536, ShadowSettings.CONTACT_THICKNESS)
                .putFloat(540, shape.contactMax); // the preset's reach (HIGH 48 = CONTACT_RANGE)
        b.position(0).limit(BLOCK_BYTES);
        int slot = Math.floorMod(core.frameSlot(), blocks.length);
        core.upload(blocks[slot], 0, b);
        written = slot;
    }

    /**
     * The apply draws on the main colour (inside the main pass: api 4 joins it): SUBTRACT then MULTIPLY, or the view.
     * {@code gbuffer} = the opaque G-buffer texture (SHADER_READ_ONLY by now), {@code lightmap} the game's lightmap.
     */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, boolean debugView, GpuTexture gbuffer, GpuTexture lightmap) {
        apply(projection, viewMatrix, debugView, new GpuTexture[]{gbuffer}, lightmap);
    }

    /** {@code gbuffer}: the wide texel, or (compactGb) the compact words w0, w1, w2 */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, boolean debugView, GpuTexture[] gbuffer, GpuTexture lightmap) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        if (gbuffer.length != (compactGb ? 3 : 1)) throw new IllegalArgumentException("G-buffer images " + gbuffer.length + " for the " + (compactGb ? "compact" : "wide") + " layout");
        tex[0] = gbuffer[0];
        if (compactGb) {
            tex[8] = gbuffer[1];
            tex[9] = gbuffer[2];
        }
        tex[1] = depth0;
        tex[2] = depth1;
        tex[3] = lightmap;
        for (int c = 0; c < 4; c++) tex[4 + c] = cascades[Math.min(c, cascades.length - 1)]; // one map fills every binding
        int t0 = compactGb ? 10 : 8; // the translucent maps follow the G-buffer words
        for (int i = 0; i < TINT_CASCADES; i++) tex[t0 + i] = tint[i];
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        RenderTargetHandle mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        push.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, blocks[written]);
        if (debugView && view != null) {
            draw(view, 2);
        } else {
            draw(sub, 0);
            draw(mul, 1);
        }
        core.endRendering();
    }

    private void draw(IndirectPipelineHandle p, int mode) {
        push.putFloat(80, mode).putFloat(84, 0).putFloat(88, 0).putFloat(92, 0);
        push.position(0).limit(PUSH_BYTES);
        core.draw(p, bind[written], tex, push, 3, 1);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        if (snapshotRef) dev.elemore.vulkrow.gpu.depth.DepthSnapshots.release();
        ShadowRaster r = raster;
        vk.rawDeferFree(r::close);
        MemoryUtil.memFree(block);
        MemoryUtil.memFree(push);
    }
}
