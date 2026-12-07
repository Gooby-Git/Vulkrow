package dev.elemore.vulkrow.nav.light;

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
 * the coloured block light apply (light_apply.frag), Minecraft-free (the game's LightFrame and the lavapipe
 * LightReplay drive the same object). Owner {@value #OWNER} on api 4: one 80-byte block per frame slot and the draw
 * pipelines (ADD, SUBTRACT, view) built against the main colour / depth formats. Reads the light volume of a
 * {@link LightVolume} (its current buffer + tags), the opaque G-buffer (wide texel or the three compact words), two main
 * depth copies (after the terrain / now) and the lightmap.
 */
public final class LightApply implements AutoCloseable {
    public static final String OWNER = "vulkrow-light-apply";
    public static final int BLOCK_BYTES = 416, PUSH_BYTES = 96;
    /** tuned look values: hue saturation (Navidson ships COLORED_LIGHT_SATURATION 120), block light
     *  intensity, pixel cells per block (PIXELATED_BLOCKLIGHT at PIXEL_SCALE 2, the shadow's 8) */
    public static float saturation = Float.parseFloat(System.getProperty("vulkrow.nav.light.saturation", "1.2")),
            intensity = Float.parseFloat(System.getProperty("vulkrow.nav.light.intensity", "1.0")),
            cells = Float.parseFloat(System.getProperty("vulkrow.nav.light.cells", "8")),
    /** SSAO strength k (ao = 1 - k x occluded / 4; 0 = no AO draw); Navidson ships SSAO_I 140 */
            aoStrength = Float.parseFloat(System.getProperty("vulkrow.nav.ao", "0.65")),
    /** SSAO sample radius in blocks (the reference darkens a wider band along wall / floor contacts) */
            aoRadius = Math.max(0.1f, Math.min(4f, Float.parseFloat(System.getProperty("vulkrow.nav.ao.radius", "1.25"))));
    /** multiplier on vanilla's sky share at full night (rgb), from the nv3light L3 pairs (unlit grass at midnight; run1 GPU: 0.59,0.53,0.63 still 1.5x bright);
     *  {@code -Dvulkrow.nav.light.night=r,g,b}, 1,1,1 = vanilla's night */
    public static final float[] nightTint = parse3(System.getProperty("vulkrow.nav.light.night", "0.38,0.35,0.48"), new float[]{0.38f, 0.35f, 0.48f});
    /** block-light gain per level 0..15 on the recoloured block share, MEASURED from rendered output (nv3falloff
     *  pairs); {@code -Dvulkrow.nav.light.gain=g0,...,g15} */
    // fitted from nv3falloff (Iris / Vulkrow block share per level, levels 1..9 measured at >= 6 blocks from the
    // emitter, 10..15 tapered: the near-source rows were too few and carried the emitter sprite and bloom)
    static final float[] GAIN_DEFAULT = {1.0f, 1.0f, 1.05f, 1.05f, 1.1f, 1.12f, 1.2f, 1.3f, 1.45f, 1.5f, 1.5f, 1.45f, 1.4f, 1.35f, 1.3f, 1.25f};
    public static final float[] gain = parseN(System.getProperty("vulkrow.nav.light.gain", ""), GAIN_DEFAULT);

    /** CPU twin of light_apply.frag gainAt: linear between the per-level entries, b = level / 15 */
    public static float gainAt(double b) {
        double x = Math.max(0, Math.min(1, b)) * 15;
        int i = Math.min((int) x, 14);
        return (float) (gain[i] + (gain[i + 1] - gain[i]) * (x - i));
    }

    static float[] parseN(String v, float[] def) {
        String[] p = v.split(",");
        if (p.length != def.length) return def.clone();
        float[] o = new float[def.length];
        try {
            for (int i = 0; i < o.length; i++) {
                o[i] = Float.parseFloat(p[i].trim());
                if (Float.isNaN(o[i])) return def.clone();
                o[i] = Math.max(0f, Math.min(8f, o[i]));
            }
        } catch (RuntimeException e) {
            return def.clone();
        }
        return o;
    }

    /** the held light's boost in levels (LitModel.boostLevels of HeldLight.boost; LightFrame sets it) */
    public static double heldBoost;

    /** this frame's night factor 0..1 (LightFrame: the sun height, 0 without sky light) */
    public static float night;

    /** r,g,b (or one grey number), each clamped to 0..2; anything unparsable or NaN = def */
    static float[] parse3(String v, float[] def) {
        try {
            String[] p = v.split(",");
            float[] o = p.length == 1 ? new float[]{Float.parseFloat(p[0].trim()), 0, 0} : new float[]{Float.parseFloat(p[0].trim()),
                    Float.parseFloat(p[1].trim()), Float.parseFloat(p[2].trim())};
            if (p.length == 1) o[1] = o[2] = o[0];
            for (int i = 0; i < 3; i++) {
                if (Float.isNaN(o[i])) return def;
                o[i] = Math.max(0f, Math.min(2f, o[i]));
            }
            return o;
        } catch (RuntimeException e) {
            return def;
        }
    }

    /** the night factor from the sun's height (sin of its elevation): 0 by day, 1 once it is 12 degrees below */
    public static float nightFactor(double sunHeight) {
        double t = Math.max(0, Math.min(1, (0.05 - sunHeight) / 0.25));
        return (float) (t * t * (3 - 2 * t));
    }

    private final GpuCore core;
    private final IndirectPipelineHandle add, sub, view, ao, entMul, entBoost;
    private final GpuBuffer[] blocks;
    private final boolean compactGb;
    private final GpuTexture[] tex;
    private final VulkrowCompute.Binding[] bind = new VulkrowCompute.Binding[3];
    private final ByteBuffer block = MemoryUtil.memCalloc(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private int written = -1;
    private boolean closed;

    public LightApply(GpuCore core, boolean compactGb, boolean withView) {
        this.core = core;
        this.compactGb = compactGb;
        this.tex = new GpuTexture[compactGb ? 6 : 4];
        try {
            VulkrowTargets.Format c = core.mainColor().format(), dz = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert"), fs = compactGb
                    ? DeferredShaders.source("light_apply.frag", dev.elemore.vulkrow.nav.gbuffer.GBufferCompact.DEFINE)
                    : DeferredShaders.source("light_apply.frag");
            add = core.indirectPipeline(OWNER, "light add", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.ADD);
            sub = core.indirectPipeline(OWNER, "light subtract", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.SUBTRACT);
            ao = core.indirectPipeline(OWNER, "light ao", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.MULTIPLY);
            entMul = core.indirectPipeline(OWNER, "light entity multiply", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.MULTIPLY);
            entBoost = core.indirectPipeline(OWNER, "light entity boost", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.BOOST);
            view = withView ? core.indirectPipeline(OWNER, "light view", vs, fs, 3, tex.length, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, VulkrowTargets.Blend.NONE) : null;
            int frames = Math.max(1, core.framesInFlight());
            blocks = new GpuBuffer[frames];
            for (int i = 0; i < frames; i++) {
                blocks[i] = core.createBuffer(OWNER, "light block " + i, BLOCK_BYTES, GpuCore.STORAGE);
                if (blocks[i] == null) throw new IllegalStateException("light block refused: " + core.lastRefusal());
            }
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(block);
            MemoryUtil.memFree(push);
            throw e;
        }
    }

    private final Matrix4f vpm = new Matrix4f();

    /** this frame's block: camera (absolute), the volume's camera section, vanilla fog, the view-projection (AO) */
    public void writeBlock(double[] cam, int[] cs, float fogStart, float fogEnd, int fogShape, float fogAlpha, Matrix4fc projection, Matrix4fc viewMatrix) {
        writeBlock(cam, cs, fogStart, fogEnd, fogShape, fogAlpha, projection, viewMatrix, null, 0, null);
    }

    /** with the held light: {@code heldRel} its camera-relative position, {@code heldLevel} 0..15, {@code heldHue} rgb 0..255 */
    public void writeBlock(double[] cam, int[] cs, float fogStart, float fogEnd, int fogShape, float fogAlpha, Matrix4fc projection, Matrix4fc viewMatrix,
                           double[] heldRel, int heldLevel, int[] heldHue) {
        ByteBuffer b = block;
        b.clear();
        int bx = (int) Math.floor(cam[0]), by = (int) Math.floor(cam[1]), bz = (int) Math.floor(cam[2]);
        b.putInt(0, bx).putInt(4, by).putInt(8, bz).putInt(12, 0);
        b.putFloat(16, (float) (cam[0] - bx)).putFloat(20, (float) (cam[1] - by)).putFloat(24, (float) (cam[2] - bz)).putFloat(28, 0);
        b.putInt(32, cs[0]).putInt(36, cs[1]).putInt(40, cs[2]).putInt(44, 0);
        b.putFloat(48, fogStart).putFloat(52, fogEnd).putFloat(56, fogShape).putFloat(60, fogAlpha);
        b.putFloat(64, saturation).putFloat(68, intensity).putFloat(72, cells).putFloat(76, aoStrength);
        vpm.set(projection).mul(viewMatrix).get(80, b);
        boolean held = heldLevel > 0 && heldRel != null && heldHue != null;
        b.putFloat(144, held ? (float) heldRel[0] : 0).putFloat(148, held ? (float) heldRel[1] : 0).putFloat(152, held ? (float) heldRel[2] : 0)
                .putFloat(156, held ? heldLevel : 0);
        b.putFloat(160, held ? heldHue[0] / 255f : 1).putFloat(164, held ? heldHue[1] / 255f : 1).putFloat(168, held ? heldHue[2] / 255f : 1).putFloat(172, aoRadius);
        b.putFloat(176, Math.max(0f, Math.min(1f, night))).putFloat(180, nightTint[0]).putFloat(184, nightTint[1]).putFloat(188, nightTint[2]);
        for (int i = 0; i < 16; i++) b.putFloat(192 + 4 * i, gain[i]);
        // the albedo model (LitModel) switch and parameters, the held light's boost, the energy curve
        b.putFloat(256, LitModel.enabled ? 1f : 0f).putFloat(260, LitModel.knee).putFloat(264, LitModel.dayK).putFloat(268, LitModel.ambient);
        b.putFloat(272, LitModel.satA).putFloat(276, LitModel.satB).putFloat(280, LitModel.litIntensity()).putFloat(284, held ? (float) heldBoost : 0f);
        for (int i = 0; i < 16; i++) b.putFloat(288 + 4 * i, LitModel.curve[i]);
        b.putFloat(352, LitModel.moonE[0]).putFloat(356, LitModel.moonE[1]).putFloat(360, LitModel.moonE[2]).putFloat(364, LitModel.desat);
        // saturation cap, emissive gain, GI strength / radius (lit path only), bent-normal AO
        boolean lit = LitModel.enabled;
        b.putFloat(368, LitModel.satMax).putFloat(372, lit ? LitModel.emissiveGain : 1f).putFloat(376, lit ? LitModel.giK : 0f).putFloat(380, LitModel.giRadius);
        b.putFloat(384, lit && LitModel.aoBent && aoStrength > 0f ? 1f : 0f).putFloat(388, Boolean.getBoolean("vulkrow.nav.light.viewconst") ? 1f : 0f).putFloat(392, 0).putFloat(396, 0);
        b.position(0).limit(BLOCK_BYTES);
        int slot = Math.floorMod(core.frameSlot(), blocks.length);
        core.upload(blocks[slot], 0, b);
        written = slot;
    }

    /**
     * The apply draws on the main colour (a pass of its own: begin/endRendering): ADD then SUBTRACT, or the view.
     * {@code gbuffer}: the wide texel, or the compact words w0, w1, w2 (SHADER_READ_ONLY by now).
     */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, boolean debugView, LightVolume volume, GpuTexture[] gbuffer,
                      GpuTexture depth0, GpuTexture depth1, GpuTexture lightmap) {
        apply(projection, viewMatrix, debugView, volume, gbuffer, depth0, depth1, lightmap, true);
    }

    /**
     * {@code terrain} false = the entity draws only (modes 4 and 5): in a frame whose terrain the main frame graph
     * relights (nav.NortWorld), entities and block entities keep their coloured light from here.
     */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, boolean debugView, LightVolume volume, GpuTexture[] gbuffer,
                      GpuTexture depth0, GpuTexture depth1, GpuTexture lightmap, boolean terrain) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        if (gbuffer.length != (compactGb ? 3 : 1)) throw new IllegalArgumentException("G-buffer images " + gbuffer.length);
        tex[0] = gbuffer[0];
        tex[1] = depth0;
        tex[2] = depth1;
        tex[3] = lightmap;
        if (compactGb) {
            tex[4] = gbuffer[1];
            tex[5] = gbuffer[2];
        }
        bind[0] = VulkrowCompute.Binding.read(blocks[written]);
        bind[1] = VulkrowCompute.Binding.read(volume.current());
        bind[2] = VulkrowCompute.Binding.read(volume.tags);
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        var mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        push.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, blocks[written], volume.current(), volume.tags);
        if (debugView && view != null) draw(view, 2);
        else {
            if (terrain) {
                draw(add, 0);
                draw(sub, 1);
                if (aoStrength > 0f && !(LitModel.enabled && LitModel.aoBent)) draw(ao, 3); // bent AO lives in 0 / 1
            }
            draw(entMul, 4); // entities and block entities over the terrain
            draw(entBoost, 5);
        }
        core.endRendering();
    }

    private void draw(IndirectPipelineHandle p, int mode) {
        push.putFloat(80, mode).putFloat(84, 0).putFloat(88, 0).putFloat(92, 0);
        push.position(0).limit(PUSH_BYTES);
        core.draw(p, bind, tex, push, 3, 1);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        MemoryUtil.memFree(block);
        MemoryUtil.memFree(push);
    }
}
