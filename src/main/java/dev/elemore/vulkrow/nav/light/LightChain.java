package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;

/**
 * the Vulkan bodies of {@link LightGraph} (light.resolve, gi.trace, gi.filter) on the WIDE binding.
 * One parameter block per frame slot ({@link Params}, std140 480 B, host-visible and coherent, written while recording;
 * the slot's previous frame has finished, as for every per-slot resource of the executor). Discrete choices are
 * specializations of a prewarmed pipeline (GI on/off, shadow mask present), everything else is in the block.
 */
public final class LightChain {
    private LightChain() {}

    public static final String RESOLVE_SHADER = "light_resolve.comp", TRACE_SHADER = "gi_trace.comp", FILTER_SHADER = "gi_filter.comp";

    /** the frame's light state (mutable, updated in place by the runtime; no allocation per frame) */
    public static final class Settings {
        public final Matrix4f invViewProj = new Matrix4f(), viewProj = new Matrix4f(), prevViewProj = new Matrix4f();
        public final int[] camBlock = new int[3], cs = new int[3];
        public final float[] camFrac = new float[3];
        /** unit vector toward the sun / moon; direct irradiance; sky ambient at sky 15 (scene-referred H units) */
        public final float[] sunDir = {0, 1, 0}, sunE = {2.0f, 1.9f, 1.75f}, skyE = {0.55f, 0.62f, 0.75f};
        /** vanilla's warm block-light colour (max 1) and the block-light intensity */
        public final float[] blockColour = {1.0f, 0.86f, 0.66f};
        public float blockIntensity = 1.0f;
        /** hue saturation 0..1, GI strength, emissive gain, AO strength 0..1 */
        public float saturation = 0.85f, giStrength = 1.0f, emissiveGain = 1.6f, aoStrength = 1.0f;
        /** GI ray length and thickness (blocks), bounce albedo of a miss, temporal blend of a new frame */
        public float giRay = 6f, giThickness = 0.6f, giBounce = 0.35f, giAlpha = 0.2f;
        /** block-light energy per level 0..15 (LitModel's measured curve) */
        public final float[] curve = LitModel.CURVE_DEFAULT.clone();
        /** water: extinction per block (rgb), wave strength, single-scatter albedo of the body, F0 */
        public final float[] waterSigma = {0.42f, 0.11f, 0.07f}, waterAlbedo = {0.06f, 0.22f, 0.30f};
        public float waveStrength = 1f, waterF0 = 0.02f;
        /** seconds (any range: packed on the 600 s torus), SSR ray length and thickness (blocks), SSR march steps (<= 64) */
        public double seconds;
        public float ssrDistance = 64f, ssrThickness = 0.6f;
        public int ssrSteps = 48;
        /** graph shape (a change rebuilds): GI passes on, shadow mask present; water composite (caller passes Water inputs) + SSR */
        public boolean gi = true, shadow = true, ssr = true;
        public int frame;
        /** the scene depth of the sky (1 standard, 0 reversed: DepthPhase.worldReversed; params frame.z) */
        public float skyDepth = 1f;
        /**
         * the shadow mask carries the sun's transmission through translucent casters (r, b, a = vis x T) and the
         * entity light reads shadow.tintAt (params frame.w). Set per frame by the tinted shadow.up body before the light
         * passes record (nav.NortChain), reset at frame start; false = the old reads exactly.
         */
        public boolean tint;
        /**
         * the open-shade bounce (params skyE.w): share of the horizontal sun irradiance the sunlit surroundings
         * give a surface in open shade (light_common.glsl ambientE). 0 = the ambient; bound 0.1 (see the shader).
         */
        public float openShade = OPEN_SHADE_DEFAULT;
        private String shadowsKey;
        private boolean shadowsOff;

        /** the Vulkrow options (noRtGi, noRtLightSaturation, noRtAo, noRtReflections, noRtWaterWaves); the wiring calls it once per frame (no allocation) */
        public void apply(net.vulkanmod.config.Config cfg) {
            dev.elemore.vulkrow.nav.NortPreset preset = dev.elemore.vulkrow.nav.NortPreset.of(cfg); // GI ceiling, SSR step scale
            int g = Math.max(0, Math.min(200, cfg.noRtGi));
            gi = g > 0 && preset.gi;
            giStrength = g / 100f;
            saturation = Math.max(0, Math.min(100, cfg.noRtLightSaturation)) / 100f;
            aoStrength = Math.max(0, Math.min(100, cfg.noRtAo)) / 100f; // the mask's g is shadow.resolve's AO
            // no shadow chain = no mask (light.resolve must not read an unwritten one); AO goes with it until AO gets its own pass
            if (cfg.noRtShadows != shadowsKey) { // parse only on a change (Quality.parse allocates)
                shadowsKey = cfg.noRtShadows;
                shadowsOff = dev.elemore.vulkrow.deferred.ShadowSettings.Quality.parse(shadowsKey) == dev.elemore.vulkrow.deferred.ShadowSettings.Quality.OFF;
            }
            shadow = !shadowsOff;
            int r = Math.max(0, Math.min(100, cfg.noRtReflections));
            ssr = r > 0;
            ssrSteps = preset.ssrSteps(16 + Math.round(48 * r / 100f));
            ssrDistance = 24f + 40f * r / 100f;
            waveStrength = Math.max(0, Math.min(200, cfg.noRtWaterWaves)) / 100f;
        }
    }

    /** default open-shade bounce (nortLookBench sweep) */
    public static final float OPEN_SHADE_DEFAULT = 0.08f;

    /** std140 byte layout of light_common.glsl's LightBlock */
    public static final int BLOCK_BYTES = 480;

    /** fills {@code b} (little endian, >= {@link #BLOCK_BYTES}) from the settings for a render size and history state */
    public static void pack(ByteBuffer b, Settings s, int w, int h, boolean historyValid) {
        s.invViewProj.get(0, b);
        s.viewProj.get(64, b);
        s.prevViewProj.get(128, b);
        b.putInt(192, s.camBlock[0]).putInt(196, s.camBlock[1]).putInt(200, s.camBlock[2]).putInt(204, 0);
        b.putFloat(208, s.camFrac[0]).putFloat(212, s.camFrac[1]).putFloat(216, s.camFrac[2]).putFloat(220, 0);
        b.putInt(224, s.cs[0]).putInt(228, s.cs[1]).putInt(232, s.cs[2]).putInt(236, 0);
        vec4(b, 240, s.sunDir, 0);
        vec4(b, 256, s.sunE, 0);
        vec4(b, 272, s.skyE, s.openShade); // skyE.w = the open-shade bounce share
        vec4(b, 288, s.blockColour, s.blockIntensity);
        b.putFloat(304, s.saturation).putFloat(308, s.giStrength).putFloat(312, s.emissiveGain).putFloat(316, s.aoStrength);
        b.putFloat(320, w).putFloat(324, h).putFloat(328, (w + 1) / 2).putFloat(332, (h + 1) / 2);
        b.putFloat(336, s.giRay).putFloat(340, s.giBounce).putFloat(344, s.giAlpha).putFloat(348, s.giThickness);
        b.putFloat(352, s.frame & 0xFFFF).putFloat(356, historyValid ? 1 : 0).putFloat(360, s.skyDepth).putFloat(364, s.tint ? 1 : 0);
        for (int i = 0; i < 16; i++) b.putFloat(368 + 4 * i, s.curve[i]);
        vec4(b, 432, s.waterSigma, s.waveStrength);
        vec4(b, 448, s.waterAlbedo, s.waterF0);
        b.putFloat(464, (float) (((s.seconds % 600.0) + 600.0) % 600.0)).putFloat(468, s.ssrDistance).putFloat(472, s.ssrThickness)
                .putFloat(476, Math.max(1, Math.min(64, s.ssrSteps)));
    }

    private static void vec4(ByteBuffer b, int at, float[] v, float w) {
        b.putFloat(at, v[0]).putFloat(at + 4, v[1]).putFloat(at + 8, v[2]).putFloat(at + 12, w);
    }

    /** the per-frame-slot parameter blocks (one VkBuffer each: the WIDE binding binds a whole buffer) */
    public static final class Params implements AutoCloseable {
        final NavDevice dev;
        final long[] buffers, memories;
        final ByteBuffer[] mapped;

        public Params(NavDevice dev, int framesInFlight) {
            this.dev = dev;
            int n = Math.max(1, framesInFlight);
            buffers = new long[n];
            memories = new long[n];
            mapped = new ByteBuffer[n];
            try (MemoryStack s = MemoryStack.stackPush()) {
                var p = s.mallocLong(1);
                for (int i = 0; i < n; i++) {
                    check(vkCreateBuffer(dev.device, VkBufferCreateInfo.calloc(s).sType$Default().size(512).usage(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
                            .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, p), "light params");
                    buffers[i] = p.get(0);
                    VkMemoryRequirements r = VkMemoryRequirements.malloc(s);
                    vkGetBufferMemoryRequirements(dev.device, buffers[i], r);
                    check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size())
                            .memoryTypeIndex(dev.memoryType(r.memoryTypeBits(), VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)), null, p),
                            "light params memory");
                    memories[i] = p.get(0);
                    check(vkBindBufferMemory(dev.device, buffers[i], memories[i], 0), "light params bind");
                    var pp = s.mallocPointer(1);
                    check(vkMapMemory(dev.device, memories[i], 0, 512, 0, pp), "light params map");
                    mapped[i] = MemoryUtil.memByteBuffer(pp.get(0), 512).order(ByteOrder.LITTLE_ENDIAN);
                }
            }
        }

        long write(int slot, Settings s, int w, int h, boolean historyValid) {
            int i = Math.floorMod(slot, buffers.length);
            pack(mapped[i], s, w, h, historyValid);
            return buffers[i];
        }

        @Override
        public void close() {
            for (int i = 0; i < buffers.length; i++) {
                vkUnmapMemory(dev.device, memories[i]);
                vkDestroyBuffer(dev.device, buffers[i], null);
                vkFreeMemory(dev.device, memories[i], null);
            }
        }
    }

    private static final NavPipelines.Spec COPY_SPEC = new NavPipelines.Spec(0, 1);
    public static final String HIZ_SHADER = "ssr_hiz.comp", SSR_SHADER = "ssr_trace.comp";
    /** light.resolve: index = gi | shadow << 1 | water << 2 | ssr << 3 (ssr only with water) */
    /** spec index bits: 1 GI, 2 shadow mask, 4 WATER, 8 SSR, 16 FLOOR (water-only resolve over a colour snapshot) */
    private static final NavPipelines.Spec[] RESOLVE_SPECS = new NavPipelines.Spec[32];

    static {
        for (int i = 0; i < 32; i++)
            RESOLVE_SPECS[i] = new NavPipelines.Spec(0, i & 1, 1, (i >> 1) & 1, 2, (i >> 2) & 1, 3, (i >> 3) & 1, 4, (i >> 4) & 1);
    }



    /** every pipeline the chain can need: prewarm these and no option change compiles */
    public static List<NavPipelines.Wanted> permutations() {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        for (int i = 0; i < 16; i++) if ((i & 8) == 0 || (i & 4) != 0) w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, RESOLVE_SPECS[i]));
        w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, RESOLVE_SPECS[4 | 16])); // water-only (no GI, no mask)
        w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, RESOLVE_SPECS[4 | 8 | 16]));
        w.add(NavPipelines.Wanted.computeWide(HIZ_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.computeWide(SSR_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.computeWide(SSR_SHADER, COPY_SPEC));
        w.add(NavPipelines.Wanted.computeWide(TRACE_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.computeWide(FILTER_SHADER, NavPipelines.Spec.NONE));
        w.add(NavPipelines.Wanted.computeWide(FILTER_SHADER, COPY_SPEC));
        for (NavPipelines.Spec sp : ENTITY_SPECS) w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, sp));
        return w;
    }

    /** the entity light pass's name; spec index 1 = the entity mask (else lit), ENTITY on, GI / WATER / FLOOR off */
    public static final String ENTITY = "nort.entity";
    private static final NavPipelines.Spec[] ENTITY_SPECS = {new NavPipelines.Spec(0, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 1),
            new NavPipelines.Spec(0, 0, 1, 1, 2, 0, 3, 0, 4, 0, 5, 1)};

    /** what {@link #declareEntity} reads and writes ({@code mask} null = no entity shadow: lit) */
    public record EntityInputs(Resource ents, Resource mask, Resource colour, Resource opaque, Resource w0, Resource w1, Resource w2, Resource volume,
                               Resource tags, Resource out, Resource tint) {
        public EntityInputs(Resource ents, Resource mask, Resource colour, Resource opaque, Resource w0, Resource w1, Resource w2, Resource volume,
                            Resource tags, Resource out) {
            this(ents, mask, colour, opaque, w0, w1, w2, volume, tags, out, null);
        }
    }

    /**
     * {@value #ENTITY}, light_resolve.comp spec ENTITY: the light of every pixel drawn over the opaque terrain after
     * its phase, as a factor on its forward colour ({@code colour}: a snapshot), premultiplied into {@code out} (RGBA16F, a = 1 on
     * those pixels, 0 elsewhere; the caller composites it OVER). Writes {@code params} for its frame slot with the same values as
     * the light.resolve sharing the block (same settings, same size). CPU twin nav.NortModel.entityFactor.
     */
    public static Pass declareEntity(RenderGraph g, EntityInputs in, Settings s, NavPipelines pipes, Params params) {
        Pass p = g.compute(ENTITY).use(in.ents(), Access.SAMPLED_DEPTH_COMPUTE).use(in.opaque(), Access.SAMPLED_DEPTH_COMPUTE)
                .use(in.colour(), Access.SAMPLED_COMPUTE).use(in.w0(), Access.SAMPLED_COMPUTE).use(in.w1(), Access.SAMPLED_COMPUTE)
                .use(in.w2(), Access.SAMPLED_COMPUTE).use(in.volume(), Access.BUFFER_READ_COMPUTE).use(in.tags(), Access.BUFFER_READ_COMPUTE)
                .use(in.out(), Access.STORAGE_WRITE_COMPUTE);
        if (in.mask() != null) p.use(in.mask(), Access.SAMPLED_COMPUTE);
        if (in.tint() != null) p.use(in.tint(), Access.SAMPLED_COMPUTE); // shadow.tintAt (read while the block's frame.w is 1)
        EntityScratch k = new EntityScratch();
        p.body(ctx -> entity((GraphExecutor.PassContext) ctx, in, s, pipes, params, k));
        return p;
    }

    static final class EntityScratch {
        final long[] pipe = new long[2];
        final ResourceHeap.Img[] s = new ResourceHeap.Img[5], u = new ResourceHeap.Img[3], o = new ResourceHeap.Img[1];
        final long[] vol = new long[2];
        final dev.elemore.vulkrow.nav.ImgCache img = new dev.elemore.vulkrow.nav.ImgCache(9);
    }

    private static void entity(GraphExecutor.PassContext c, EntityInputs in, Settings s, NavPipelines pipes, Params params, EntityScratch k) {
        GraphExecutor.Img o = c.image(in.out());
        long ubo = params.write(c.frameSlot, s, o.width, o.height, c.historyValid());
        int si = in.mask() != null ? 1 : 0;
        if (k.pipe[si] == 0) k.pipe[si] = pipes.computeWide(RESOLVE_SHADER, ENTITY_SPECS[si]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.pipe[si]);
        ResourceHeap.Img d = k.img.use(c, 0, in.ents());
        k.s[0] = d;
        k.s[1] = in.mask() != null ? k.img.use(c, 1, in.mask()) : d; // unused without the mask (a statically used binding must be complete)
        k.s[2] = k.img.use(c, 2, in.colour());
        k.s[3] = k.img.use(c, 3, in.opaque());
        k.s[4] = in.tint() != null ? k.img.use(c, 8, in.tint()) : d; // (navW[4]); unused without it
        k.u[0] = k.img.use(c, 4, in.w0());
        k.u[1] = k.img.use(c, 5, in.w1());
        k.u[2] = k.img.use(c, 6, in.w2());
        k.o[0] = k.img.use(c, 7, in.out());
        k.vol[0] = c.buffer(in.volume());
        k.vol[1] = c.buffer(in.tags());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.s, k.u, k.o, k.vol, ubo);
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    public static LightGraph.Handles declare(RenderGraph g, LightGraph.Inputs in, Settings s, NavPipelines pipes, Params params) {
        return declare(g, in, s, pipes, params, s.gi);
    }

    /** as above with GI decided by the caller (the water-only resolve shares the settings but never runs GI) */
    public static LightGraph.Handles declare(RenderGraph g, LightGraph.Inputs in, Settings s, NavPipelines pipes, Params params, boolean gi) {
        LightGraph.Handles h = LightGraph.declare(g, in, gi);
        Scratch k = new Scratch(in.giCopy() != null, in.water());
        if (h.giOn()) {
            h.trace().body(c -> trace((GraphExecutor.PassContext) c, h, s, pipes, params, k));
            h.filter().body(c -> filter((GraphExecutor.PassContext) c, h, s, pipes, params, k));
        }
        if (h.hizPass() != null) h.hizPass().body(c -> hiz((GraphExecutor.PassContext) c, h, s, pipes, params, k));
        if (h.ssrPass() != null) h.ssrPass().body(c -> ssr((GraphExecutor.PassContext) c, h, s, pipes, params, k));
        h.resolve().body(c -> resolve((GraphExecutor.PassContext) c, h, s, pipes, params, k));
        return h;
    }

    /** the bind arrays of one declared chain, filled in place while recording (no array allocation per frame) */
    static final class Scratch {
        /** pipeline handles (NavPipelines.computeWide builds a key string per call): trace, filter, hiz, ssr, resolve by spec index */
        final long[] pipe = new long[4], resolvePipe = new long[32];
        final ResourceHeap.Img[] trS = new ResourceHeap.Img[2], trU = new ResourceHeap.Img[1], trO = new ResourceHeap.Img[1];
        final ResourceHeap.Img[] fiS = new ResourceHeap.Img[3], fiU = new ResourceHeap.Img[1], fiO;
        final ResourceHeap.Img[] reS, reU, reO = new ResourceHeap.Img[1];
        final long[] vol = new long[2], volW = new long[3];
        final ResourceHeap.Img[] hzS = new ResourceHeap.Img[1], hzU = new ResourceHeap.Img[1], hzO = new ResourceHeap.Img[1];
        final ResourceHeap.Img[] ssS = new ResourceHeap.Img[5], ssU = new ResourceHeap.Img[3], ssO;
        /** the descriptor forms, allocation-free per frame (PassContext.use allocates); one index per pass binding */
        final dev.elemore.vulkrow.nav.ImgCache img = new dev.elemore.vulkrow.nav.ImgCache(40);

        Scratch(boolean copy, LightGraph.Water w) {
            fiO = new ResourceHeap.Img[copy ? 2 : 1];
            reS = new ResourceHeap.Img[w != null ? 6 : 3];
            reU = new ResourceHeap.Img[w != null ? 4 : 3];
            ssO = new ResourceHeap.Img[w != null && w.reflCopy() != null ? 2 : 1];
        }
    }

    private static long ubo(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, Params params) {
        GraphExecutor.Img o = c.image(h.hdr());
        return params.write(c.frameSlot, s, o.width, o.height, c.historyValid());
    }

    private static void trace(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, NavPipelines pipes, Params params, Scratch k) {
        LightGraph.Inputs in = h.in();
        long ubo = ubo(c, h, s, params);
        if (k.pipe[0] == 0) k.pipe[0] = pipes.computeWide(TRACE_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.pipe[0]);
        k.trS[0] = k.img.use(c, 0, in.depth());
        k.trS[1] = k.img.use(c, 1, in.hdrPrev() != null ? in.hdrPrev() : h.hdr().prev());
        k.trU[0] = k.img.use(c, 2, in.w0());
        k.trO[0] = k.img.use(c, 3, h.giRaw());
        k.vol[0] = c.buffer(in.volume());
        k.vol[1] = c.buffer(in.tags());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.trS, k.trU, k.trO, k.vol, ubo);
        GraphExecutor.Img g = c.image(h.giRaw());
        vkCmdDispatch(c.cb, (g.width + 7) / 8, (g.height + 7) / 8, 1);
    }

    private static void filter(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, NavPipelines pipes, Params params, Scratch k) {
        LightGraph.Inputs in = h.in();
        long ubo = ubo(c, h, s, params);
        boolean copy = in.giCopy() != null;
        if (k.pipe[1] == 0) k.pipe[1] = pipes.computeWide(FILTER_SHADER, copy ? COPY_SPEC : NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.pipe[1]);
        k.fiS[0] = k.img.use(c, 4, h.giRaw());
        k.fiS[1] = k.img.use(c, 5, h.gi().prev());
        k.fiS[2] = k.img.use(c, 6, in.depth());
        k.fiU[0] = k.img.use(c, 7, in.w0());
        k.fiO[0] = k.img.use(c, 8, h.gi());
        if (copy) k.fiO[1] = k.img.use(c, 9, in.giCopy());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.fiS, k.fiU, k.fiO, null, ubo);
        GraphExecutor.Img g = c.image(h.gi());
        vkCmdDispatch(c.cb, (g.width + 7) / 8, (g.height + 7) / 8, 1);
    }

    private static void hiz(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, NavPipelines pipes, Params params, Scratch k) {
        LightGraph.Inputs in = h.in();
        long ubo = ubo(c, h, s, params);
        if (k.pipe[2] == 0) k.pipe[2] = pipes.computeWide(HIZ_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.pipe[2]);
        k.hzS[0] = k.img.use(c, 10, in.depth());
        k.hzU[0] = k.img.use(c, 11, in.w0());
        k.hzO[0] = k.img.use(c, 12, h.hiz());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.hzS, k.hzU, k.hzO, null, ubo);
        GraphExecutor.Img o = c.image(h.hiz());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private static void ssr(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, NavPipelines pipes, Params params, Scratch k) {
        LightGraph.Inputs in = h.in();
        LightGraph.Water w = in.water();
        long ubo = ubo(c, h, s, params);
        boolean copy = w.reflCopy() != null;
        if (k.pipe[3] == 0) k.pipe[3] = pipes.computeWide(SSR_SHADER, copy ? COPY_SPEC : NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.pipe[3]);
        k.ssS[0] = k.img.use(c, 13, in.depth());
        k.ssS[1] = k.img.use(c, 14, w.depth());
        k.ssS[2] = k.img.use(c, 15, h.hiz());
        k.ssS[3] = k.img.use(c, 16, in.hdrPrev() != null ? in.hdrPrev() : h.hdr().prev());
        k.ssS[4] = k.img.use(c, 17, w.sky());
        k.ssU[0] = k.img.use(c, 18, w.trans());
        k.ssU[1] = k.img.use(c, 19, in.w0());
        k.ssU[2] = k.img.use(c, 20, in.w1());
        k.ssO[0] = k.img.use(c, 21, h.refl());
        if (copy) k.ssO[1] = k.img.use(c, 22, w.reflCopy());
        k.volW[0] = c.buffer(in.volume());
        k.volW[1] = c.buffer(in.tags());
        k.volW[2] = c.buffer(w.waterSet());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.ssS, k.ssU, k.ssO, k.volW, ubo);
        GraphExecutor.Img o = c.image(h.refl());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private static void resolve(GraphExecutor.PassContext c, LightGraph.Handles h, Settings s, NavPipelines pipes, Params params, Scratch k) {
        LightGraph.Inputs in = h.in();
        long ubo = ubo(c, h, s, params);
        boolean gi = h.giOn(), sh = in.shadow() != null;
        LightGraph.Water w = in.water();
        boolean fl = w != null && w.floor() != null;
        int si = (gi ? 1 : 0) | (sh ? 2 : 0) | (w != null ? 4 : 0) | (w != null && h.refl() != null ? 8 : 0) | (fl ? 16 : 0);
        if (k.resolvePipe[si] == 0) k.resolvePipe[si] = pipes.computeWide(RESOLVE_SHADER, RESOLVE_SPECS[si]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.resolvePipe[si]);
        ResourceHeap.Img d = k.img.use(c, 23, in.depth());
        // unused slots repeat the depth (a statically used binding must be complete; the spec skips the read)
        k.reS[0] = d;
        k.reS[1] = sh ? k.img.use(c, 24, in.shadow()) : d;
        k.reS[2] = gi ? k.img.use(c, 25, h.gi()) : fl ? k.img.use(c, 34, w.floor()) : d; // FLOOR: the colour snapshot in the gi slot
        k.reU[0] = k.img.use(c, 26, in.w0());
        k.reU[1] = k.img.use(c, 27, in.w1());
        k.reU[2] = k.img.use(c, 28, in.w2());
        k.reO[0] = k.img.use(c, 29, h.hdr());
        if (w != null) {
            k.reS[3] = k.img.use(c, 30, w.depth());
            k.reS[4] = h.refl() != null ? k.img.use(c, 31, h.refl()) : d;
            k.reS[5] = k.img.use(c, 32, w.sky());
            k.reU[3] = k.img.use(c, 33, w.trans());
            k.volW[0] = c.buffer(in.volume());
            k.volW[1] = c.buffer(in.tags());
            k.volW[2] = c.buffer(w.waterSet());
            c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.reS, k.reU, k.reO, k.volW, ubo);
        } else {
            k.vol[0] = c.buffer(in.volume());
            k.vol[1] = c.buffer(in.tags());
            c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.reS, k.reU, k.reO, k.vol, ubo);
        }
        GraphExecutor.Img o = c.image(h.hdr());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }
}
