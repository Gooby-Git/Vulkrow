package dev.elemore.vulkrow.nav.post;

import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the Vulkan bodies of the compute post chain ({@link PostGraph}): tone map + grade (compute), sharpen (compute),
 * resolve (full-screen raster). Discrete settings pick a specialization (a prewarmed pipeline), continuous ones go in the
 * push block, so changing any of them never compiles anything on the render thread.
 */
public final class PostChain {
    private PostChain() {}

    public static final String GRADE_SHADER = "post_grade.comp", SHARPEN_SHADER = "post_sharpen.comp", RESOLVE_SHADER = "post_resolve.frag";
    public static final String DOWN_SHADER = "bloom_down.comp", UP_SHADER = "bloom_up.comp";
    public static final String HIST_SHADER = "exposure_hist.comp", ADAPT_SHADER = "exposure_adapt.comp", TONE_SHADER = "post_tone.comp";
    public static final int TONEMAP_IDENTITY = 0, TONEMAP_DISPLAY = 1, TONEMAP_RT_CURVE = 2;

    /** the chain's settings for one frame (mutable: the runtime updates it in place, no allocation per frame) */
    public static final class Settings {
        public int tonemap = TONEMAP_IDENTITY;
        public boolean grade, sharpen;
        public float exposure = 1f, contrast = 1f, saturation = 1f, sharpness = 0f;
        /** post.comp's grade vectors (element weights; exposure/saturation/amount/strength; curve) */
        public final float[] g0 = new float[4], g1 = {1, 1, 0, 0}, g2 = {1.4f, 0.97f, 8f, 0.18f};
        /** composite strength s this frame (0 = the composite is skipped), level-weight radius 0..1 */
        public float bloomStrength, bloomRadius = 0.5f;
        /** the glow share g the bloom source used (0 = additive halo only) and its threshold T (post.toneGrade takes s g A(lin) back out) */
        public float bloomGlow, bloomThreshold = 1.5f;
        /** the graph was declared with a pyramid (set by {@link #declare}) */
        public boolean bloom;
        /**
         * {@code tone} = the tone stage (scene-referred graded + post.tone),
         * {@code autoExposure} = with the histogram exposure (needs tone). Per frame: {@code agx} (else the classic shoulder),
         * {@code exposureBias} EV (fixed exposure when auto is off), {@code dt} seconds since the last frame. {@code karis}:
         * Karis-weighted first bloom downsample.
         */
        public boolean tone, autoExposure, agx = true, karis;
        public float exposureBias, dt = 1f / 60f;
        /** the sharpen pass is RCAS (else the unsharp mask); tone debug view id (ToneModel.viewId) */
        public boolean rcas;
        public int view;

        /**
         * the No-RT preset's ceiling over the graph-shape flags the runtime filled from the options (call after them,
         * before declaring; no allocation): RCAS only where the preset allows it. HIGH / ULTRA change nothing.
         */
        public void apply(net.vulkanmod.config.Config cfg) {
            if (!dev.elemore.vulkrow.nav.NortPreset.of(cfg).sharpen) sharpen = false;
        }
    }

    public static NavPipelines.Spec gradeSpec(Settings s) {
        if (s.tone) return new NavPipelines.Spec(0, 0, 1, 0, 2, s.bloom ? 1 : 0, 3, 1);
        return new NavPipelines.Spec(0, s.tonemap, 1, s.grade ? 1 : 0, 2, s.bloom ? 1 : 0);
    }

    public static NavPipelines.Spec toneSpec(Settings s) {
        return new NavPipelines.Spec(0, s.agx ? 1 : 0, 1, s.autoExposure ? 1 : 0, 2, s.grade ? 1 : 0);
    }

    /** every pipeline the chain can need for a scene format: prewarm these and no option change compiles */
    public static List<NavPipelines.Wanted> permutations(int sceneFormat) {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        for (int t = 0; t <= 2; t++)
            for (int g = 0; g <= 1; g++)
                for (int b = 0; b <= 1; b++) w.add(NavPipelines.Wanted.compute(GRADE_SHADER, new NavPipelines.Spec(0, t, 1, g, 2, b)));
        for (int b = 0; b <= 1; b++) w.add(NavPipelines.Wanted.compute(GRADE_SHADER, new NavPipelines.Spec(0, 0, 1, 0, 2, b, 3, 1)));
        for (int a = 0; a <= 1; a++)
            for (int e = 0; e <= 1; e++)
                for (int g = 0; g <= 1; g++) w.add(NavPipelines.Wanted.compute(TONE_SHADER, new NavPipelines.Spec(0, a, 1, e, 2, g)));
        w.add(NavPipelines.Wanted.compute(HIST_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.compute(ADAPT_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.compute(DOWN_SHADER, new NavPipelines.Spec(0, 1, 1, 1))); // Karis first step
        for (int k = 0; k <= 1; k++) {
            w.add(NavPipelines.Wanted.compute(DOWN_SHADER, new NavPipelines.Spec(0, k)));
            for (int z = 0; z <= 1; z++) w.add(NavPipelines.Wanted.compute(UP_SHADER, new NavPipelines.Spec(0, k, 1, z)));
        }
        w.add(NavPipelines.Wanted.compute(SHARPEN_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.compute(SHARPEN_SHADER, RCAS_SPEC));
        w.add(NavPipelines.Wanted.fullscreen(RESOLVE_SHADER, NavPipelines.Spec.NONE, sceneFormat));
        return w;
    }

    /** declares the chain on {@code g} with its bodies; {@code settings} is read when the frame records */
    public static PostGraph.Handles declare(RenderGraph g, Resource scene, Settings settings, NavPipelines pipes) {
        return declare(g, scene, settings, pipes, null, null);
    }

    /** with the pyramid over {@code bloomSource} (null = none); {@code bloomOut} as in {@link PostGraph#declare} */
    public static PostGraph.Handles declare(RenderGraph g, Resource scene, Settings settings, NavPipelines pipes, Resource bloomSource, Resource bloomOut) {
        PostGraph.Handles h = PostGraph.declare(g, scene, settings.sharpen, bloomSource, bloomOut, settings.tone, settings.tone && settings.autoExposure);
        settings.bloom = h.bloom() != null;
        K kc = new K(pipes); // pipelines and descriptor arrays per declaration, looked up once (0 B per frame)
        if (h.bloom() != null) {
            PostGraph.Bloom b = h.bloom();
            for (int k = 1; k <= b.n(); k++) {
                int kk = k;
                b.downs()[k].body(c -> down((GraphExecutor.PassContext) c, b, kk, settings, kc));
            }
            for (int k = 0; k < b.ups().length; k++) {
                int kk = k;
                b.ups()[k].body(c -> up((GraphExecutor.PassContext) c, b, kk, settings, kc));
            }
        }
        h.grade().body(c -> grade((GraphExecutor.PassContext) c, h, settings, kc));
        PostGraph.Tone t = h.tone();
        if (t != null) {
            if (t.auto()) {
                t.hist().body(c -> hist((GraphExecutor.PassContext) c, h, kc));
                t.adapt().body(c -> adapt((GraphExecutor.PassContext) c, h, settings, kc));
            }
            t.tone().body(c -> tone((GraphExecutor.PassContext) c, h, settings, kc));
        }
        if (settings.sharpen) h.sharpen().body(c -> sharpen((GraphExecutor.PassContext) c, h, settings, kc));
        h.resolve().body(c -> resolve((GraphExecutor.PassContext) c, h, kc));
        return h;
    }

    /**
     * what the bodies of one declaration reuse every frame: the pipeline handles (NavPipelines' lookup builds a
     * key string per call) by spec index, and the descriptor arrays (the bodies run one after another on the render thread and
     * ResourceHeap.bind reads the arrays before it returns). A spec change (an option flip) looks up once.
     */
    private static final class K {
        final NavPipelines pipes;
        long grade, hist, adapt, resolve;
        int gradeKey = -1;
        final long[] down = new long[3], up = new long[4], tone = new long[8], sharpen = new long[2];
        final ResourceHeap.Img[] in1 = new ResourceHeap.Img[1], in2 = new ResourceHeap.Img[2], out1 = new ResourceHeap.Img[1];

        K(NavPipelines pipes) {
            this.pipes = pipes;
        }

        ResourceHeap.Img[] in(ResourceHeap.Img a) {
            in1[0] = a;
            return in1;
        }

        ResourceHeap.Img[] in(ResourceHeap.Img a, ResourceHeap.Img b) {
            in2[0] = a;
            in2[1] = b;
            return in2;
        }

        ResourceHeap.Img[] out(ResourceHeap.Img a) {
            out1[0] = a;
            return out1;
        }

        long compute(long[] cache, int i, String shader, NavPipelines.Spec sp) {
            long p = cache[i];
            if (p == 0) cache[i] = p = pipes.compute(shader, sp);
            return p;
        }
    }

    private static void grade(GraphExecutor.PassContext c, PostGraph.Handles h, Settings s, K k) {
        int key = (s.tone ? 1 : 0) | (s.grade ? 2 : 0) | (s.bloom ? 4 : 0) | s.tonemap << 3;
        if (key != k.gradeKey) { // an option flip: one lookup (gradeSpec allocates), then cached
            k.grade = k.pipes.compute(GRADE_SHADER, gradeSpec(s));
            k.gradeKey = key;
        }
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.grade);
        ResourceHeap.Img[] in = h.bloom() == null ? k.in(c.use(h.scene())) : k.in(c.use(h.scene()), c.use(h.bloom().result()));
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, in, k.out(c.use(h.graded())));
        GraphExecutor.Img out = c.image(h.graded());
        var b = c.push;
        for (int i = 0; i < 4; i++) {
            b.putFloat(16 + 4 * i, s.g0[i]);
            b.putFloat(32 + 4 * i, s.g1[i]);
            b.putFloat(48 + 4 * i, s.g2[i]);
        }
        b.putFloat(64, s.exposure).putFloat(68, s.contrast).putFloat(72, s.saturation).putFloat(76, 0);
        GraphExecutor.Img bl = h.bloom() == null ? null : c.image(h.bloom().result());
        b.putInt(80, out.width).putInt(84, out.height).putInt(88, bl == null ? 0 : bl.width).putInt(92, bl == null ? 0 : bl.height);
        b.putFloat(96, bl == null ? 0f : Math.max(0f, s.bloomStrength)).putFloat(100, Math.max(0f, Math.min(1f, s.bloomGlow)))
                .putFloat(104, Math.max(0f, s.bloomThreshold)).putFloat(108, 0);
        c.pushConstants(112);
        vkCmdDispatch(c.cb, (out.width + 7) / 8, (out.height + 7) / 8, 1);
    }

    private static final NavPipelines.Spec DOWN_FIRST = new NavPipelines.Spec(0, 1), DOWN_KARIS = new NavPipelines.Spec(0, 1, 1, 1),
            DOWN_REST = new NavPipelines.Spec(0, 0);

    private static void down(GraphExecutor.PassContext c, PostGraph.Bloom b, int k, Settings s, K kc) {
        int si = k != 1 ? 0 : s.karis ? 1 : 2;
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, kc.compute(kc.down, si, DOWN_SHADER, si == 0 ? DOWN_REST : si == 1 ? DOWN_KARIS : DOWN_FIRST));
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, kc.in(c.use(b.d(k - 1))), kc.out(c.use(b.down()[k])));
        int[] o = b.levels()[k], i = b.levels()[k - 1];
        c.push.putInt(16, o[0]).putInt(20, o[1]).putInt(24, i[0]).putInt(28, i[1]);
        c.pushConstants(32);
        vkCmdDispatch(c.cb, (o[0] + 7) / 8, (o[1] + 7) / 8, 1);
    }

    /**
     * Harness negative controls only (navBloomReplay sets it, the game never does): 1 = the coarsest level dropped,
     * 2 = level weights not normalised. Each must fail the harness's energy check.
     */
    public static int mutant;

    /** level weights of the current radius for a pyramid of {@code levels} levels (no allocation when unchanged) */
    private static float[] weights;
    private static float weightsRadius = Float.NaN;

    static float[] weights(float radius, int levels) {
        if (weights == null || weights.length != levels || radius != weightsRadius) {
            weights = BloomModel.weights(radius, levels);
            weightsRadius = radius;
        }
        return weights;
    }

    private static final NavPipelines.Spec[] UP_SPECS = {new NavPipelines.Spec(0, 0, 1, 0), new NavPipelines.Spec(0, 1, 1, 0),
            new NavPipelines.Spec(0, 0, 1, 1), new NavPipelines.Spec(0, 1, 1, 1)};

    private static void up(GraphExecutor.PassContext c, PostGraph.Bloom b, int k, Settings s, K kc) {
        int n = b.n();
        boolean coarse = n > 0;
        int si = (coarse ? 1 : 0) | (k == 0 ? 2 : 0);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, kc.compute(kc.up, si, UP_SHADER, UP_SPECS[si]));
        ResourceHeap.Img[] in = coarse ? kc.in(c.use(b.d(k)), c.use(k == n - 1 ? b.down()[n] : b.up()[k + 1])) : kc.in(c.use(b.d(k)));
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, in, kc.out(c.use(b.up()[k])));
        float[] w = weights(s.bloomRadius, n + 1);
        int[] o = b.levels()[k], q = coarse ? b.levels()[k + 1] : o;
        c.push.putInt(16, o[0]).putInt(20, o[1]).putInt(24, q[0]).putInt(28, q[1]);
        float wk = w[k], cs = !coarse ? 0f : k == n - 1 ? w[n] : 1f;
        if (mutant == 1 && k == n - 1) cs = 0f;
        if (mutant == 2) wk *= 1.5f;
        c.push.putFloat(32, wk).putFloat(36, cs).putFloat(40, 0).putFloat(44, 0);
        c.pushConstants(48);
        vkCmdDispatch(c.cb, (o[0] + 7) / 8, (o[1] + 7) / 8, 1);
    }

    private static final NavPipelines.Spec RCAS_SPEC = new NavPipelines.Spec(0, 1);
    private static final NavPipelines.Spec[] TONE_SPECS = new NavPipelines.Spec[8];

    static {
        for (int i = 0; i < 8; i++) TONE_SPECS[i] = new NavPipelines.Spec(0, i & 1, 1, (i >> 1) & 1, 2, (i >> 2) & 1);
    }

    private static void hist(GraphExecutor.PassContext c, PostGraph.Handles h, K k) {
        PostGraph.Tone t = h.tone();
        if (k.hist == 0) k.hist = k.pipes.compute(HIST_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.hist);
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, k.in(c.use(h.scene())), k.out(c.use(t.tiles()))); // pre-bloom meter
        GraphExecutor.Img in = c.image(h.scene());
        c.push.putInt(16, in.width).putInt(20, in.height).putInt(24, t.tilesX()).putInt(28, t.tilesY());
        c.pushConstants(32);
        vkCmdDispatch(c.cb, t.tilesX(), t.tilesY(), 1);
    }

    private static void adapt(GraphExecutor.PassContext c, PostGraph.Handles h, Settings s, K k) {
        PostGraph.Tone t = h.tone();
        if (k.adapt == 0) k.adapt = k.pipes.compute(ADAPT_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.adapt);
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, k.in(c.use(t.tiles()), c.use(t.exposure().prev())), k.out(c.use(t.exposure())));
        c.push.putFloat(16, Math.max(0f, Math.min(0.25f, s.dt))).putFloat(20, s.exposureBias).putFloat(24, c.historyValid() ? 1f : 0f).putFloat(28, 0);
        c.push.putInt(32, t.tilesX() * t.tilesY()).putInt(36, 0).putInt(40, 0).putInt(44, 0);
        c.pushConstants(48);
        vkCmdDispatch(c.cb, 1, 1, 1);
    }

    private static void tone(GraphExecutor.PassContext c, PostGraph.Handles h, Settings s, K k) {
        PostGraph.Tone t = h.tone();
        int i = (s.agx ? 1 : 0) | (t.auto() ? 2 : 0) | (s.grade ? 4 : 0);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.compute(k.tone, i, TONE_SHADER, TONE_SPECS[i]));
        ResourceHeap.Img[] in = t.auto() ? k.in(c.use(h.graded()), c.use(t.exposure())) : k.in(c.use(h.graded()));
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, in, k.out(c.use(t.toned())));
        GraphExecutor.Img out = c.image(t.toned());
        var b = c.push;
        for (int j = 0; j < 4; j++) {
            b.putFloat(16 + 4 * j, s.g0[j]);
            b.putFloat(32 + 4 * j, s.g1[j]);
        }
        b.putFloat(48, s.exposureBias).putFloat(52, s.view).putFloat(56, 0).putFloat(60, 0);
        b.putInt(64, out.width).putInt(68, out.height).putInt(72, 0).putInt(76, 0);
        c.pushConstants(80);
        vkCmdDispatch(c.cb, (out.width + 7) / 8, (out.height + 7) / 8, 1);
    }

    private static void sharpen(GraphExecutor.PassContext c, PostGraph.Handles h, Settings s, K k) {
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.compute(k.sharpen, s.rcas ? 1 : 0, SHARPEN_SHADER, s.rcas ? RCAS_SPEC : NavPipelines.Spec.NONE));
        c.bind(VK_PIPELINE_BIND_POINT_COMPUTE, k.in(c.use(h.tone() != null ? h.tone().toned() : h.graded())), k.out(c.use(h.sharp())));
        GraphExecutor.Img out = c.image(h.sharp());
        c.push.putFloat(16, s.sharpness).putFloat(20, 0).putFloat(24, 0).putFloat(28, 0);
        c.push.putInt(32, out.width).putInt(36, out.height).putInt(40, 0).putInt(44, 0);
        c.pushConstants(48);
        vkCmdDispatch(c.cb, (out.width + 7) / 8, (out.height + 7) / 8, 1);
    }

    private static void resolve(GraphExecutor.PassContext c, PostGraph.Handles h, K k) {
        if (k.resolve == 0) k.resolve = k.pipes.fullscreen(RESOLVE_SHADER, NavPipelines.Spec.NONE, h.scene().format);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_GRAPHICS, k.resolve);
        c.bind(VK_PIPELINE_BIND_POINT_GRAPHICS, k.in(c.use(h.result())), null);
        // the FP16 graded result is dithered into the RGBA8 scene here; the sharpen pass dithers its own store
        c.push.putInt(16, h.result().format == VK_FORMAT_R16G16B16A16_SFLOAT ? 1 : 0);
        c.pushConstants(20);
        vkCmdDraw(c.cb, 3, 1, 0, 0);
    }
}
