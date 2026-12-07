package dev.elemore.vulkrow.nav.water;

import dev.elemore.vulkrow.api.GpuBuffer;
import dev.elemore.vulkrow.api.GpuTexture;
import dev.elemore.vulkrow.api.IndirectPipelineHandle;
import dev.elemore.vulkrow.api.VulkrowCompute;
import dev.elemore.vulkrow.api.VulkrowTargets;
import dev.elemore.vulkrow.deferred.DeferredShaders;
import dev.elemore.vulkrow.gpu.GpuCore;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * the water surface re-shade (deferred/water_apply.frag), Minecraft-free: the game's WaterFrame and the lavapipe
 * WaterReplay drive the same object. Owner {@value #OWNER} on api 4: one {@value #BLOCK_BYTES}-byte block per frame slot,
 * the water material bitset (one bit per material id, zero at creation) and the draw pipeline built against the main
 * colour / depth formats. Reads the compact translucent word, two depth copies (after the entities / after the translucent
 * layer) and two colour copies (same moments). Writes only water pixels of the main colour; with the camera under
 * water, every pixel (absorption toward the water fog colour).
 */
public final class WaterApply implements AutoCloseable {
    public static final String OWNER = "vulkrow-water-apply";
    public static final int BLOCK_BYTES = 176, PUSH_BYTES = 80, WET_PUSH_BYTES = 96, STORM_BYTES = 48, MATERIAL_WORDS = 65536 / 32;
    /** the top of the cloud layer the storm fog fades above (the pack's nvMaximumCloudsHeight - 5 = Cloud Altitude) */
    public static final float CLOUD_TOP = Float.parseFloat(System.getProperty("vulkrow.nav.cloudAlt", "720"));

    /** tuned look values; -Dvulkrow.nav.water.* overrides for the Iris + Navidson pair tuning */
    public static final WaterModel.Look LOOK = look();
    /** wetness look values; -Dvulkrow.nav.wet.dark|puddles|coverage */
    public static final WetModel.Look WET = wetLook();

    static WetModel.Look wetLook() {
        WetModel.Look l = new WetModel.Look();
        l.dark = Float.parseFloat(System.getProperty("vulkrow.nav.wet.dark", String.valueOf(l.dark)));
        l.puddles = Float.parseFloat(System.getProperty("vulkrow.nav.wet.puddles", String.valueOf(l.puddles)));
        l.coverage = Float.parseFloat(System.getProperty("vulkrow.nav.wet.coverage", String.valueOf(l.coverage)));
        return l;
    }

    static WaterModel.Look look() {
        WaterModel.Look l = new WaterModel.Look();
        l.surfaceAlpha = Float.parseFloat(System.getProperty("vulkrow.nav.water.alpha", String.valueOf(l.surfaceAlpha)));
        l.extinction = Float.parseFloat(System.getProperty("vulkrow.nav.water.extinction", String.valueOf(l.extinction)));
        l.bump = Float.parseFloat(System.getProperty("vulkrow.nav.water.bump", String.valueOf(l.bump)));
        l.glint = Float.parseFloat(System.getProperty("vulkrow.nav.water.glint", String.valueOf(l.glint)));
        l.reflect = Float.parseFloat(System.getProperty("vulkrow.nav.water.reflect", String.valueOf(l.reflect)));
        l.foam = Float.parseFloat(System.getProperty("vulkrow.nav.water.foam", String.valueOf(l.foam)));
        l.caustics = Float.parseFloat(System.getProperty("vulkrow.nav.water.caustics", String.valueOf(l.caustics)));
        float absorb = Float.parseFloat(System.getProperty("vulkrow.nav.water.absorb", "1"));
        for (int i = 0; i < 3; i++) l.absorb[i] *= absorb;
        return l;
    }

    private final GpuCore core;
    private final IndirectPipelineHandle pipe, wetMul, wetRefl, stormPipe;
    private final GpuBuffer[] blocks, storms;
    private final GpuBuffer materials;
    private final GpuTexture[] tex = new GpuTexture[5], wetTex = new GpuTexture[4], stormTex = new GpuTexture[4];
    private final VulkrowCompute.Binding[] bind1 = new VulkrowCompute.Binding[1];
    private final ByteBuffer storm = MemoryUtil.memCalloc(STORM_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer wetPush = MemoryUtil.memCalloc(WET_PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private int stormWritten = -1;
    private final VulkrowCompute.Binding[] bind = new VulkrowCompute.Binding[2];
    private final ByteBuffer block = MemoryUtil.memCalloc(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private int written = -1, waterCount;
    private boolean closed;

    public WaterApply(GpuCore core) {
        this.core = core;
        ByteBuffer zero = null;
        try {
            VulkrowTargets.Format c = core.mainColor().format(), dz = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert"), fs = DeferredShaders.source("water_apply.frag");
            pipe = core.indirectPipeline(OWNER, "water apply", vs, fs, 2, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
            String wfs = DeferredShaders.source("wet_apply.frag");
            wetMul = core.indirectPipeline(OWNER, "wet multiply", vs, wfs, 1, wetTex.length, WET_PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.MULTIPLY);
            wetRefl = core.indirectPipeline(OWNER, "wet puddles", vs, wfs, 1, wetTex.length, WET_PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.ALPHA);
            stormPipe = core.indirectPipeline(OWNER, "storm fog", vs, DeferredShaders.source("storm_apply.frag"), 1, stormTex.length, PUSH_BYTES, c, dz,
                    VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE);
            int frames = Math.max(1, core.framesInFlight());
            blocks = new GpuBuffer[frames];
            storms = new GpuBuffer[frames];
            for (int i = 0; i < frames; i++) {
                blocks[i] = core.createBuffer(OWNER, "water block " + i, BLOCK_BYTES, GpuCore.STORAGE);
                storms[i] = core.createBuffer(OWNER, "storm block " + i, STORM_BYTES, GpuCore.STORAGE);
                if (blocks[i] == null || storms[i] == null) throw new IllegalStateException("water block refused: " + core.lastRefusal());
            }
            materials = core.createBuffer(OWNER, "water materials", MATERIAL_WORDS * 4L, GpuCore.STORAGE);
            if (materials == null) throw new IllegalStateException("water materials refused: " + core.lastRefusal());
            zero = MemoryUtil.memCalloc(MATERIAL_WORDS * 4); // GPU HANG RULE: a new buffer is zero before any read
            core.upload(materials, 0, zero);
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(block);
            MemoryUtil.memFree(push);
            MemoryUtil.memFree(storm);
            MemoryUtil.memFree(wetPush);
            throw e;
        } finally {
            if (zero != null) MemoryUtil.memFree(zero);
        }
    }

    /** the material ids that are water (bits set; every other id cleared); call when the material snapshot changes */
    public void setWaterMaterials(int[] ids, int count) {
        ByteBuffer bits = MemoryUtil.memCalloc(MATERIAL_WORDS * 4).order(ByteOrder.LITTLE_ENDIAN);
        try {
            int n = 0;
            for (int i = 0; i < count; i++) {
                int id = ids[i];
                if (id < 0 || id >= 65536) continue;
                int word = bits.getInt((id >> 5) * 4);
                if ((word & 1 << (id & 31)) == 0) n++;
                bits.putInt((id >> 5) * 4, word | 1 << (id & 31));
            }
            core.upload(materials, 0, bits);
            waterCount = n;
        } finally {
            MemoryUtil.memFree(bits);
        }
    }

    /** the water material bitset (65536 bits; the No-RT graph's light.resolve / nort.encode read it) */
    public GpuBuffer materials() {
        return materials;
    }

    public int waterMaterials() {
        return waterCount;
    }

    /** this frame's block (the global wet look) */
    public void writeBlock(WaterModel.Frame f, WaterModel.Look look) {
        writeBlock(f, look, WET);
    }

    /** this frame's block */
    public void writeBlock(WaterModel.Frame f, WaterModel.Look look, WetModel.Look wet) {
        ByteBuffer b = block;
        b.clear();
        b.putInt(0, f.camBlockX).putInt(4, 0).putInt(8, f.camBlockZ).putInt(12, f.under ? 1 : 0);
        b.putFloat(16, f.camFracX).putFloat(20, 0).putFloat(24, f.camFracZ).putFloat(28, f.wrappedTime());
        b.putFloat(32, f.sun[0]).putFloat(36, f.sun[1]).putFloat(40, f.sun[2]).putFloat(44, f.rain);
        b.putFloat(48, f.fogStart).putFloat(52, f.fogEnd).putFloat(56, f.fogShape).putFloat(60, f.fogColor[3]);
        b.putFloat(64, f.fogColor[0]).putFloat(68, f.fogColor[1]).putFloat(72, f.fogColor[2]).putFloat(76, f.sky);
        b.putFloat(80, look.surfaceAlpha).putFloat(84, look.extinction).putFloat(88, look.bump).putFloat(92, look.glint);
        b.putFloat(96, look.tint[0]).putFloat(100, look.tint[1]).putFloat(104, look.tint[2]).putFloat(108, look.reflect);
        b.putFloat(112, f.fogBand).putFloat(116, f.fogStrength).putFloat(120, 0).putFloat(124, 0);
        b.putFloat(128, look.foamDepth).putFloat(132, look.foam).putFloat(136, look.caustics).putFloat(140, 0);
        b.putFloat(144, look.absorb[0]).putFloat(148, look.absorb[1]).putFloat(152, look.absorb[2]).putFloat(156, 0);
        b.putFloat(160, f.wetRain).putFloat(164, wet.dark).putFloat(168, wet.puddles).putFloat(172, wet.coverage);
        b.position(0).limit(BLOCK_BYTES);
        int slot = Math.floorMod(core.frameSlot(), blocks.length);
        core.upload(blocks[slot], 0, b);
        written = slot;
    }

    /**
     * The re-shade on the main colour (a pass of its own: begin/endRendering). {@code translucent}: the compact translucent
     * word; {@code depthFloor} / {@code colorOpaque}: copies after the entities; {@code depthSurf} / {@code colorTrans}: copies
     * after the translucent layer (all SHADER_READ_ONLY by now).
     */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, GpuTexture translucent, GpuTexture depthFloor, GpuTexture depthSurf,
                      GpuTexture colorOpaque, GpuTexture colorTrans) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        tex[0] = translucent;
        tex[1] = depthFloor;
        tex[2] = depthSurf;
        tex[3] = colorOpaque;
        tex[4] = colorTrans;
        bind[0] = VulkrowCompute.Binding.read(blocks[written]);
        bind[1] = VulkrowCompute.Binding.read(materials);
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        var mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        push.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        push.position(0).limit(PUSH_BYTES);
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, blocks[written], materials);
        try { // review: a failed draw must not leave the pass open (every later runOutsideMainPass would throw)
            core.draw(pipe, bind, tex, push, 3, 1);
        } finally {
            core.endRendering();
        }
    }

    private void viewPush(ByteBuffer p, Matrix4fc projection, Matrix4fc viewMatrix, int bytes) {
        m.set(projection).mul(viewMatrix).invert();
        p.clear();
        m.get(0, p);
        var mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        p.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        p.position(0).limit(bytes);
    }

    /**
     * wetness + puddles on the main colour (two draws in one pass: MULTIPLY, then the puddle reflection ALPHA) from
     * this frame's block; {@code gbuf} / {@code gbuf1}: compact w0 / w1; {@code depth0} after the terrain, {@code depth1} now.
     */
    public void wet(Matrix4fc projection, Matrix4fc viewMatrix, GpuTexture gbuf, GpuTexture gbuf1, GpuTexture depth0, GpuTexture depth1) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        wetTex[0] = gbuf;
        wetTex[1] = gbuf1;
        wetTex[2] = depth0;
        wetTex[3] = depth1;
        bind1[0] = VulkrowCompute.Binding.read(blocks[written]);
        viewPush(wetPush, projection, viewMatrix, WET_PUSH_BYTES);
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, blocks[written]);
        try {
            wetPush.putFloat(80, 0).putFloat(84, 0).putFloat(88, 0).putFloat(92, 0);
            core.draw(wetMul, bind1, wetTex, wetPush, 3, 1);
            wetPush.putFloat(80, 1);
            core.draw(wetRefl, bind1, wetTex, wetPush, 3, 1);
        } finally {
            core.endRendering();
        }
    }

    /** this frame's storm block (the per-frame terms of StormModel) */
    public void writeStorm(StormModel.Frame s) {
        float[] fc = StormModel.fogColor(s);
        float night = 1f - s.sunVis2;
        float solidAt = StormModel.mix(StormModel.BLIZZARD_DISTANCE, Math.min(StormModel.BLIZZARD_DISTANCE, StormModel.BLIZZARD_NIGHT_DISTANCE), night);
        float steep = StormModel.mix(3f, 8f, night);
        float amount = StormModel.amount(s);
        ByteBuffer b = storm;
        b.clear();
        b.putFloat(0, amount).putFloat(4, StormModel.density(s)).putFloat(8, s.thunder * s.snowy * s.snowy).putFloat(12, s.snowy);
        b.putFloat(16, fc[0]).putFloat(20, fc[1]).putFloat(24, fc[2]).putFloat(28, s.flash);
        b.putFloat(32, solidAt).putFloat(36, steep).putFloat(40, 1f / (1f - (float) Math.exp(-steep))).putFloat(44, amount >= 0.002f ? 1f : 0f);
        b.position(0).limit(STORM_BYTES);
        int slot = Math.floorMod(core.frameSlot(), storms.length);
        core.upload(storms[slot], 0, b);
        stormWritten = slot;
    }

    /** storm fog + flash over the main colour from copies of it and the depth (made right before) */
    public void storm(Matrix4fc projection, Matrix4fc viewMatrix, GpuTexture color, GpuTexture depth, GpuTexture gbuf, GpuTexture gbuf1) {
        if (stormWritten != Math.floorMod(core.frameSlot(), storms.length)) return;
        stormTex[0] = color;
        stormTex[1] = depth;
        stormTex[2] = gbuf;
        stormTex[3] = gbuf1;
        bind1[0] = VulkrowCompute.Binding.read(storms[stormWritten]);
        viewPush(push, projection, viewMatrix, PUSH_BYTES);
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, storms[stormWritten]);
        try {
            core.draw(stormPipe, bind1, stormTex, push, 3, 1);
        } finally {
            core.endRendering();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        MemoryUtil.memFree(block);
        MemoryUtil.memFree(push);
        MemoryUtil.memFree(storm);
        MemoryUtil.memFree(wetPush);
    }
}
