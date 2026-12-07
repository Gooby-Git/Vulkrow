// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.

package dev.elemore.vulkrow.nav.atmos;

import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;
import dev.elemore.vulkrow.nav.NavUbo;
import dev.elemore.vulkrow.nav.shadow.ShadowChain;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the Vulkan bodies of {@link AtmosGraph}. The march and the upsample bind through the WIDE binding with
 * one {@link NavUbo} block per frame slot ({@link #BLOCK_BYTES}, written by the march, read by both); the apply is a
 * premultiplied-OVER full-screen draw on the heap binding. Discrete choices (shafts through shadow maps, aerial perspective
 * from the sky map) are specializations of prewarmed pipelines ({@link #permutations}). No allocation per frame once the
 * pipelines exist: bind arrays and descriptor records are kept per declared chain.
 */
public final class AtmosChain {
    private AtmosChain() {}

    public static final String MARCH_SHADER = "atmos_march.comp", UP_SHADER = "atmos_up.comp", APPLY_SHADER = "atmos_over.frag";
    /** std140 byte size of atmos_common.glsl's AtmosBlock */
    public static final int BLOCK_BYTES = 656;

    /**
     * The frame's atmosphere state (mutable, updated in place, no allocation). Per frame the caller: {@link #apply} (options),
     * fills {@link #frame}'s camera / time / dither / fog colour / mist (LookPasses.mist) / dimension haze fields as
     * deferred.AtmosFrame does, calls {@link #conditions} (the shaft and light-fog rules), sets {@link #invViewProj},
     * {@link #viewFwd}, {@link #skyDepth} and {@link #shadow}; declares the chain only while {@link #active}.
     */
    public static final class Settings {
        /** the per-frame parameters (AtmosModel's oracle block, same meaning) */
        public final AtmosModel.Frame frame = new AtmosModel.Frame();
        /** ndc (depth 0..1) -> camera-relative world */
        public final Matrix4f invViewProj = new Matrix4f();
        /** unit view direction and the depth the sky clears to (1 standard, 0 reversed) */
        public final float[] viewFwd = {0, 0, -1};
        public float skyDepth = 1f;
        /** unit vector toward the light the shafts scatter (the sun, or the moon at night) */
        public final float[] lightDir = {0, 1, 0};
        /** this frame's planned shadow chain (sampling matrices, splits; null = no shafts) */
        public ShadowChain.Settings shadow;
        /** aerial perspective 0..1 (with a sky map), and sky.compose's horizon band + fog strength (the seam-free horizon) */
        public float skyMix = SKY_MIX, skyBand = 0.12f, skyFogStrength = 1f;
        /** options: shafts and light fog 0..2 (noRtShafts / noRtLightFog %), fog wall distance (noRtFogWall, 0 = off) */
        public float shafts = 1f, lightFog = 1f;
        public int wall;
        /** kill switch -Dvulkrow.nav.atmos=off */
        public boolean enabled = ENABLED;

        /** the Vulkrow options once per frame (no allocation) */
        public void apply(net.vulkanmod.config.Config cfg) {
            dev.elemore.vulkrow.nav.NortPreset preset = dev.elemore.vulkrow.nav.NortPreset.of(cfg); // shafts ceiling, march steps
            shafts = preset.shafts ? Math.max(0, Math.min(200, cfg.noRtShafts)) / 100f : 0f;
            frame.shaftSteps = preset.shaftSteps;
            frame.lightFogSteps = preset.lightFogSteps;
            lightFog = Math.max(0, Math.min(200, cfg.noRtLightFog)) / 100f;
            wall = cfg.noRtFogWall > 0 ? Math.max(64, Math.min(1024, cfg.noRtFogWall)) : 0;
        }

        /**
         * deferred.AtmosFrame's per-frame rules on plain inputs (no Minecraft, no allocation): {@code sun} unit vector toward
         * the sun (y below 0: the moon is up, opposite), {@code eyeSky} the eased eye sky light 0..1, {@code rain} 0..1,
         * {@code shadowsOn}: the shadow chain runs this frame (maps declared), {@code volumeOn}: the light volume is live,
         * {@code cs} its camera section, {@code lightTint}: the element light tint (LookPasses.elementTint(x, z, 0.6)).
         * Call after {@link #frame}'s dimension is set. Sets flags, shaft and light-fog strengths, the light direction and
         * the fog wall.
         */
        public void conditions(float[] sun, float eyeSky, float rain, boolean shadowsOn, boolean volumeOn, int[] cs, float[] lightTint) {
            AtmosModel.Frame f = frame;
            boolean moon = sun[1] < 0f;
            float h = Math.abs(sun[1]);
            for (int i = 0; i < 3; i++) lightDir[i] = moon ? -sun[i] : sun[i];
            float lightUp = AtmosModel.smooth(0f, 0.08f, h) * (moon ? 0.5f : 1f);
            f.flags = 0;
            f.shaftStrength = shadowsOn ? shafts * lightUp : 0f;
            if (f.shaftStrength > 0f) {
                f.flags |= AtmosModel.F_SHADOWS;
                f.shaftSigma = AtmosModel.shaftSigma(AtmosModel.SHAFT_SIGMA, sun[1], eyeSky, rain);
                f.shaftExt = 0.5f * AtmosModel.shaftSigma(AtmosModel.SHAFT_SIGMA, sun[1], 1f, rain);
                shaftColour(h, moon, rain, f.shaftColour);
                for (int i = 0; i < 3; i++) f.shaftColour[i] *= lightTint[i];
            }
            float day = AtmosModel.smooth(-0.10f, 0.12f, sun[1]);
            boolean skyDim = f.dimension == AtmosModel.DIM_OVERWORLD;
            f.lightFog = volumeOn ? lightFog * 0.85f * (1f - 0.6f * eyeSky * (skyDim ? day : 0f)) : 0f; // Navidson COLORED_LIGHT_FOG_I 0.85
            if (f.lightFog > 0f) {
                f.csX = cs[0];
                f.csY = cs[1];
                f.csZ = cs[2];
                f.flags |= AtmosModel.F_VOLUME;
            }
            f.wall = skyDim ? wall : 0f;
            f.wallSoft = 0.8f; // Navidson NV_FOG_WALL_SOFTNESS 80 (shipped)
        }

        /** the chain changes the picture this frame (else do not declare it: the scene stays as it is) */
        public boolean active() {
            return enabled && !frame.idle();
        }

        /** compare bias of cascade {@code c} in z units: half a block plus 1.5 texels of the map (an air point has no slope) */
        public float bias(int c) {
            ShadowChain.Settings s = shadow;
            float range = s == null ? 0f : s.range[c];
            return range > 0f ? (0.5f + 1.5f * s.texel[c]) / range : 0f;
        }

        /** cascades the march samples (0 without a shadow chain) */
        public int cascades() {
            return shadow == null || !shadow.enabled ? 0 : shadow.cascades;
        }

        /** fills {@code b} (little endian, >= {@link #BLOCK_BYTES}) for a render size */
        public void pack(ByteBuffer b, int w, int h) {
            AtmosModel.Frame f = frame;
            invViewProj.get(0, b);
            int n = cascades();
            for (int c = 0; c < 4; c++) {
                int k = Math.min(c, Math.max(n, 1) - 1);
                for (int i = 0; i < 16; i++) b.putFloat(64 + 64 * c + 4 * i, n > 0 ? shadow.sample[k][i] : 0f);
                b.putFloat(320 + 16 * c, n > 0 ? shadow.texel[k] : 0f).putFloat(324 + 16 * c, n > 0 ? shadow.range[k] : 0f)
                        .putFloat(328 + 16 * c, n > 0 ? shadow.split[k] : 0f).putFloat(332 + 16 * c, n > 0 ? bias(k) : 0f);
            }
            b.putFloat(384, f.camFracX).putFloat(388, f.camFracY).putFloat(392, f.camFracZ).putFloat(396, f.time);
            b.putInt(400, f.camBlockX).putInt(404, f.camBlockY).putInt(408, f.camBlockZ).putInt(412, f.dimension);
            b.putInt(416, f.csX).putInt(420, f.csY).putInt(424, f.csZ).putInt(428, f.flags);
            b.putFloat(432, f.fog[0]).putFloat(436, f.fog[1]).putFloat(440, f.fog[2]).putFloat(444, f.fogOpacity);
            b.putFloat(448, f.fogBase).putFloat(452, f.fogThickness).putFloat(456, f.fogDensity).putFloat(460, f.fogStart);
            b.putFloat(464, f.fogPatchiness).putFloat(468, f.fogHazeAmount).putFloat(472, f.fogHazeDist).putFloat(476, f.fogWeather);
            b.putFloat(480, f.wall).putFloat(484, f.wallSoft).putFloat(488, 0).putFloat(492, 0);
            b.putFloat(496, f.dimExt).putFloat(500, f.dimHeight).putFloat(504, f.dimCap).putFloat(508, f.dimBase);
            b.putFloat(512, f.dimColour[0]).putFloat(516, f.dimColour[1]).putFloat(520, f.dimColour[2]).putFloat(524, 0);
            b.putFloat(528, f.shaftStrength).putFloat(532, f.shaftSigma).putFloat(536, f.shaftRange).putFloat(540, f.shaftG);
            b.putFloat(544, f.shaftColour[0]).putFloat(548, f.shaftColour[1]).putFloat(552, f.shaftColour[2]).putFloat(556, f.shaftExt);
            b.putFloat(560, f.lightFog).putFloat(564, f.lightFogRange).putFloat(568, f.lightFogSigma).putFloat(572, f.lightFogExp);
            b.putFloat(576, f.shaftSteps).putFloat(580, f.lightFogSteps).putFloat(584, f.ditherOffset).putFloat(588, 0);
            b.putFloat(592, lightDir[0]).putFloat(596, lightDir[1]).putFloat(600, lightDir[2]).putFloat(604, n);
            b.putFloat(608, viewFwd[0]).putFloat(612, viewFwd[1]).putFloat(616, viewFwd[2]).putFloat(620, skyDepth);
            b.putFloat(624, w).putFloat(628, h).putFloat(632, (w + 1) / 2).putFloat(636, (h + 1) / 2);
            b.putFloat(640, skyMix).putFloat(644, skyBand).putFloat(648, skyFogStrength).putFloat(652, 0);
        }
    }

    static final boolean ENABLED = !"off".equals(System.getProperty("vulkrow.nav.atmos"));
    /** default aerial perspective (by eye; -Dvulkrow.nav.atmos.skyMix) */
    public static final float SKY_MIX = AtmosModel.prop("skyMix", 0.6f);

    /** AtmosModel.shaftColour into {@code out} (no allocation) */
    static void shaftColour(float sunHeight, boolean moon, float rain, float[] out) {
        if (moon) {
            out[0] = 0.30f;
            out[1] = 0.38f;
            out[2] = 0.62f;
        } else {
            float t = AtmosModel.smooth(0.02f, 0.35f, sunHeight);
            out[0] = 1.0f;
            out[1] = AtmosModel.mix(0.55f, 0.92f, t);
            out[2] = AtmosModel.mix(0.25f, 0.80f, t);
        }
        float k = 1f - 0.85f * rain;
        for (int i = 0; i < 3; i++) out[i] *= k;
    }

    private static final NavPipelines.Spec[] SPECS = new NavPipelines.Spec[4];

    static {
        for (int i = 0; i < 4; i++) SPECS[i] = new NavPipelines.Spec(0, i & 1, 1, (i >> 1) & 1);
    }

    /** every pipeline the chain can need for a scene colour format: prewarm these and no option change compiles */
    public static List<NavPipelines.Wanted> permutations(int sceneFormat) {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        for (NavPipelines.Spec sp : SPECS) w.add(NavPipelines.Wanted.computeWide(MARCH_SHADER, sp));
        w.add(NavPipelines.Wanted.computeWide(UP_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.fullscreenOver(APPLY_SHADER, NavPipelines.Spec.NONE, sceneFormat));
        return w;
    }

    /** the bind arrays, descriptor records and pipeline handles of one declared chain, filled in place while recording */
    static final class Scratch {
        final long[] marchPipe = new long[4];
        long upPipe, applyPipe;
        final ResourceHeap.Img[] maS = new ResourceHeap.Img[6], maO = new ResourceHeap.Img[1];
        final ResourceHeap.Img[] upS = new ResourceHeap.Img[2], upO = new ResourceHeap.Img[1], apS = new ResourceHeap.Img[1];
        final long[] vol = new long[2];
    }

    /** the step's descriptor record of {@code r}, reused while the image (view) is the same: PassContext.use allocates */
    static ResourceHeap.Img img(GraphExecutor.PassContext c, Resource r, ResourceHeap.Img prev) {
        return prev != null && prev.view() == c.image(r).view ? prev : c.use(r);
    }

    public static AtmosGraph.Handles declare(RenderGraph g, AtmosGraph.Inputs in, Settings s, NavPipelines pipes, NavUbo ubo) {
        AtmosGraph.Handles h = AtmosGraph.declare(g, in);
        Scratch k = new Scratch();
        h.march().body(ctx -> march((GraphExecutor.PassContext) ctx, h, s, pipes, ubo, k));
        h.up().body(ctx -> up((GraphExecutor.PassContext) ctx, h, pipes, ubo, k));
        h.apply().body(ctx -> apply((GraphExecutor.PassContext) ctx, h, pipes, k));
        return h;
    }

    private static void march(GraphExecutor.PassContext c, AtmosGraph.Handles h, Settings s, NavPipelines pipes, NavUbo ubo, Scratch k) {
        AtmosGraph.Inputs in = h.in();
        GraphExecutor.Img o = c.image(h.atmos());
        s.pack(ubo.block(c.frameSlot), o.width, o.height);
        boolean shafts = in.shafts(), sky = in.sky() != null;
        int si = (shafts ? 1 : 0) | (sky ? 2 : 0);
        if (k.marchPipe[si] == 0) k.marchPipe[si] = pipes.computeWide(MARCH_SHADER, SPECS[si]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.marchPipe[si]);
        // unused slots repeat the depth (a statically used binding must be complete; the spec skips the read)
        k.maS[0] = img(c, in.depth(), k.maS[0]);
        for (int i = 0; i < 4; i++) {
            Resource m = shafts ? in.maps()[Math.min(i, in.maps().length - 1)] : in.depth();
            k.maS[1 + i] = img(c, m, k.maS[1 + i]);
        }
        k.maS[5] = img(c, sky ? in.sky() : in.depth(), k.maS[5]);
        k.maO[0] = img(c, h.half(), k.maO[0]);
        k.vol[0] = c.buffer(in.volume());
        k.vol[1] = c.buffer(in.tags());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.maS, null, k.maO, k.vol, ubo.buffer(c.frameSlot));
        GraphExecutor.Img hf = c.image(h.half());
        vkCmdDispatch(c.cb, (hf.width + 7) / 8, (hf.height + 7) / 8, 1);
    }

    private static void up(GraphExecutor.PassContext c, AtmosGraph.Handles h, NavPipelines pipes, NavUbo ubo, Scratch k) {
        AtmosGraph.Inputs in = h.in();
        if (k.upPipe == 0) k.upPipe = pipes.computeWide(UP_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.upPipe);
        k.upS[0] = img(c, in.depth(), k.upS[0]);
        k.upS[1] = img(c, h.half(), k.upS[1]);
        k.upO[0] = img(c, h.atmos(), k.upO[0]);
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.upS, null, k.upO, null, ubo.buffer(c.frameSlot)); // written by this frame's march
        GraphExecutor.Img o = c.image(h.atmos());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private static void apply(GraphExecutor.PassContext c, AtmosGraph.Handles h, NavPipelines pipes, Scratch k) {
        if (k.applyPipe == 0) k.applyPipe = pipes.fullscreenOver(APPLY_SHADER, NavPipelines.Spec.NONE, h.in().scene().format);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_GRAPHICS, k.applyPipe);
        k.apS[0] = img(c, h.atmos(), k.apS[0]);
        c.bind(VK_PIPELINE_BIND_POINT_GRAPHICS, k.apS, null);
        c.pushConstants(16);
        vkCmdDraw(c.cb, 3, 1, 0, 0);
    }
}
