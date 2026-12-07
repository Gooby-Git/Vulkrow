package dev.elemore.vulkrow.nav.shadow;

import dev.elemore.vulkrow.deferred.ShadowMath;
import dev.elemore.vulkrow.deferred.ShadowSettings;
import dev.elemore.vulkrow.frame.ImageState;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;
import dev.elemore.vulkrow.frame.vk.GraphExecutor;
import dev.elemore.vulkrow.frame.vk.NavDevice;
import dev.elemore.vulkrow.frame.vk.NavPipelines;
import dev.elemore.vulkrow.frame.vk.ResourceHeap;
import dev.elemore.vulkrow.nav.NavUbo;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static dev.elemore.vulkrow.frame.vk.NavDevice.check;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK13.*;

/**
 * the Vulkan bodies of {@link ShadowGraph}. The cascade rasters call the caller's {@link Casters}
 * (in game: deferred.ShadowRaster's terrain and entity pipelines, whose depth-only pipelines already target dynamic
 * rendering; the graph opens the depth scope, clears it and sets the viewport). The resolve and upsample bind through the
 * WIDE binding with one {@link NavUbo} block per frame slot. Discrete choices (PCSS, contact, AO) are specializations of
 * prewarmed pipelines ({@link #permutations}).
 */
public final class ShadowChain {
    private ShadowChain() {}

    public static final String RESOLVE_SHADER = "shadow_resolve.comp", UP_SHADER = "shadow_up.comp";
    /** std140 byte size of shadow_common.glsl's ShadowBlock (+ vec4 tint) */
    public static final int BLOCK_BYTES = 560;
    public static final int DEPTH_FORMAT = VK_FORMAT_D32_SFLOAT;
    /** entities and block entities cast into this many nearest cascades (deferred.ShadowFrame.ENTITY_CASCADES) */
    public static final int ENTITY_CASCADES = 3;

    /** draws the casters of one cascade inside its open depth scope ({@code viewProj}: camera-relative world -> shadow clip) */
    @FunctionalInterface
    public interface Casters {
        void draw(GraphExecutor.PassContext c, int cascade, float[] viewProj);
    }

    /** the frame's shadow state (mutable, updated in place; no allocation per frame except ShadowMath.fit's temporaries) */
    public static final class Settings {
        public final Matrix4f invViewProj = new Matrix4f(), viewProj = new Matrix4f();
        /** unit vector toward the sun / moon; false when neither is above the horizon (mask r = 0) */
        public final float[] sunDir = {0, 1, 0};
        public boolean sunUp = true;
        /** unit view direction (camera-relative view distance = dot(pos, viewFwd)) and the depth the sky clears to */
        public final float[] viewFwd = {0, 0, -1};
        public float skyDepth = 1f;
        /** graph shape (a change rebuilds): declared at all, cascade count and size, PCSS / contact / AO specializations */
        public boolean enabled = true, pcss = true, contact = true, ao = true;
        /** NAVIDSON quality: one cascade reaching Navidson's 96 blocks (its distortion / pixelated lookup stay on the api-4 oracle) */
        public boolean navidson;
        private String qualityKey;
        private ShadowSettings.Quality quality = ShadowSettings.Quality.HIGH;
        public int cascades = 4, size = 2048;
        /** the shape the last {@link #apply} took (shared with the legacy maps), null before the first */
        public ShadowSettings.Shape shape;
        /** PCF taps (1..16), PCSS light-size tangent, PCF radius without PCSS (texels) */
        public int taps = 16;
        public float lightTan = 0.04f, pcfRadius = 1.5f;
        /** contact shadow strength 0..1, ray length, occluder thickness, max distance (blocks) */
        public float contactStrength = 1f, contactLength = 0.6f, contactThickness = 0.35f, contactMax = 48f;
        /** AO radius and fade-out distance (blocks) */
        public float aoRadius = 1.0f, aoFade = 64f;
        /** end of the near cascades (noRtShadowDistance) and of the farthest one (Distant Terrain) in blocks */
        public double nearDistance = 128, lastFar = 384;

        /** per cascade: the matrix the map was drawn with, the camera then, its absolute snapped centre, radius and light */
        final float[][] rendered = new float[4][16];
        final double[][] renderedCam = new double[4][3], renderedCentre = new double[4][3], renderedLight = new double[4][3];
        final double[] renderedRadius = new double[4];
        final long[] renderedGen = new long[4];
        final boolean[] valid = new boolean[4];
        final ShadowMath.Cascade[] fit = {new ShadowMath.Cascade(), new ShadowMath.Cascade(), new ShadowMath.Cascade(), new ShadowMath.Cascade()};
        /** this frame: sampling matrices (rendered matrix + the camera move since), texel size, depth range, far split */
        public final float[][] sample = new float[4][16];
        public final float[] texel = new float[4], range = new float[4], split = new float[4];
        /** this frame's skip bits (bit c = cascade c not drawn) and the frame counter {@link #plan} advances */
        public int skip;
        public long frame;
        /** cascades drawn since the start (tests, timing lines) */
        public long drawn;
        /**
         * the entity casters' generation, folded into the cascades entities cast into ({@link #ENTITY_CASCADES}
         * nearest, only with more than one cascade: Navidson's single map has no entity casters). nav.NortChain bumps it when the
         * casting entities moved or a cached cascade holds other entities than this frame's (its {@code shadow.entities} pass).
         */
        public long entityGen;
        /**
         * coloured translucent shadows: this many nearest cascades get a tint map (the preset's
         * {@link dev.elemore.vulkrow.nav.NortPreset#tintCascades}, 0 with one cascade, NAVIDSON or {@link #TINT} off); plan-level
         */
        public int tintCascades;
        /** the water's extinction per block under a water surface in a tint map (light.water's, LightChain.Settings.waterSigma) */
        public final float[] waterSigma = {0.42f, 0.11f, 0.07f};

        /**
         * The Vulkrow options (noRtShadows, noRtShadowDistance, noRtShadowSoftness, noRtAo) once per frame, no allocation;
         * {@code lod}: Distant Terrain draws (the farthest cascade reaches it), {@code renderDistanceBlocks}: the view distance.
         * A size or cascade-count change needs new {@link Maps} ({@link #mapsFit}); OFF keeps the shape and invalidates.
         */
        public void apply(net.vulkanmod.config.Config cfg, boolean lod, int renderDistanceBlocks) {
            if (cfg.noRtShadows != qualityKey) { // parse only on a change (Quality.parse allocates)
                qualityKey = cfg.noRtShadows;
                quality = ShadowSettings.Quality.parse(qualityKey);
            }
            ShadowSettings.Quality q = quality;
            enabled = q != ShadowSettings.Quality.OFF;
            if (!enabled) {
                invalidate(); // re-enabling must not sample maps drawn before (or never)
                return;
            }
            navidson = q.navidson();
            // the preset is the ceiling of the quality's shape / taps / PCSS / contact (HIGH: no change);
            // one table for both paths (ShadowSettings.shape: the legacy ShadowPass is sized from the same instance)
            dev.elemore.vulkrow.nav.NortPreset preset = dev.elemore.vulkrow.nav.NortPreset.of(cfg);
            ShadowSettings.Shape sh = ShadowSettings.shape(q, preset);
            shape = sh;
            if (sh.cascades != cascades || sh.size != size) invalidate();
            cascades = sh.cascades;
            size = sh.size;
            taps = sh.taps;
            lightTan = 0.04f * Math.max(0, Math.min(200, cfg.noRtShadowSoftness)) / 100f;
            pcss = sh.pcss && lightTan > 0;
            contact = sh.contact;
            contactMax = sh.contactMax;
            int near = ShadowSettings.distance(cfg.noRtShadowDistance);
            nearDistance = near;
            lastFar = ShadowSettings.lastFar(near, lod, renderDistanceBlocks);
            ao = cfg.noRtAo > 0;
            tintCascades = TINT && cascades > 1 ? Math.min(cascades, preset.tintCascades()) : 0; // (n = the shape's cascades)
        }

        /** false when {@code m} cannot serve this shape (null, smaller cascade count, other size): build new Maps first */
        public boolean mapsFit(Maps m) {
            return m != null && m.size == size && m.count >= cascades;
        }

        /** every cascade redraws on the next {@link #plan} (resize, world change, quality change) */
        public void invalidate() {
            java.util.Arrays.fill(valid, false);
        }

        /**
         * Once per frame before recording: fits the cascades to the camera ({@code cam} absolute, {@code fwd} unit view
         * direction, {@code tanX/tanY} the projection slopes, {@code light} unit vector toward the light), decides which
         * cascades redraw and computes the sampling matrices. A cascade redraws when it was never drawn, or when its fit, the
         * light or the casters ({@code casterGen}, bumped by the caller when sections near enough to cast change) changed and
         * its period allows: cascades 0 and 1 every frame, 2 on odd frames, 3 every 4th frame. Returns the skip bits.
         */
        public int plan(double[] cam, double[] fwd, double tanX, double tanY, double[] light, long casterGen) {
            return plan(cam, fwd, tanX, tanY, light, casterGen, 0L);
        }

        /**
         * {@code farGen} is an extra caster generation of the FARTHEST cascade only (the LOD casters'
         * epoch: LOD streaming redraws the far cascade, never the near ones).
         */
        public int plan(double[] cam, double[] fwd, double tanX, double tanY, double[] light, long casterGen, long farGen) {
            // fewer cascades: the last one reaches the far end (NAVIDSON: Navidson's 96 blocks), not the 4-split boundary
            // (the same function the legacy ShadowPass.fitCascades uses)
            ShadowMath.splits(cascades, nearDistance, lastFar, navidson ? ShadowSettings.NAV_DISTANCE : lastFar, split);
            for (int i = 0; i < 3; i++) viewFwd[i] = (float) fwd[i];
            skip = 0;
            for (int c = 0; c < cascades; c++) {
                ShadowMath.Cascade f = fit[c];
                ShadowMath.fit(f, cam, fwd, tanX, tanY, 1.0, c == 0 ? ShadowMath.FIRST_NEAR : split[c - 1], split[c], light, size);
                long gen = c == cascades - 1 ? casterGen ^ farGen * 0x9E3779B97F4A7C15L : casterGen;
                if (c < ENTITY_CASCADES && cascades > 1) gen ^= entityGen * 0xC2B2AE3D27D4EB4FL; // entity casters
                boolean same = valid[c] && renderedGen[c] == gen && Math.abs(f.radius - renderedRadius[c]) < 1e-9;
                for (int i = 0; i < 3 && same; i++)
                    same = Math.abs(f.center[i] + cam[i] - renderedCentre[c][i]) < 1e-6 && Math.abs(light[i] - renderedLight[c][i]) < 1e-12;
                boolean eligible = c < 2 || (c == 2 ? (frame & 1) == 1 : (frame & 3) == 0);
                if (!valid[c] || !same && eligible) {
                    System.arraycopy(f.viewProj, 0, rendered[c], 0, 16);
                    for (int i = 0; i < 3; i++) {
                        renderedCam[c][i] = cam[i];
                        renderedCentre[c][i] = f.center[i] + cam[i];
                        renderedLight[c][i] = light[i];
                    }
                    renderedRadius[c] = f.radius;
                    renderedGen[c] = gen;
                    texel[c] = (float) f.texelWorld;
                    range[c] = (float) f.depthRange;
                    valid[c] = false; // set by the raster body when it records: a frame planned but never recorded redraws next time
                } else skip |= 1 << c;
                // camera-relative world now -> as rendered: p_then = p_now + (cam_now - cam_then); M' = M x T(cam_now - cam_then)
                float[] m = rendered[c], o = sample[c];
                System.arraycopy(m, 0, o, 0, 16);
                float dx = (float) (cam[0] - renderedCam[c][0]), dy = (float) (cam[1] - renderedCam[c][1]), dz = (float) (cam[2] - renderedCam[c][2]);
                for (int r = 0; r < 4; r++) o[12 + r] = m[12 + r] + m[r] * dx + m[4 + r] * dy + m[8 + r] * dz;
            }
            frame++;
            return skip;
        }

        /** the raster body of cascade {@code c} recorded its draw */
        void drawn(int c) {
            valid[c] = true;
            drawn++;
        }

        /** a raster outside this class (nav.NortChain's graph cascades) recorded cascade {@code c} */
        public void markDrawn(int c) {
            drawn(c);
        }

        /** the matrix cascade {@code c} was last drawn with (camera-relative to the camera of that frame; read only) */
        public float[] renderedMatrix(int c) {
            return rendered[c];
        }

        /** the executor's skip mask for this frame's {@link #skip} bits at {@code skipBase} */
        public long skipMask(int skipBase) {
            return skipBase < 0 ? 0L : (long) skip << skipBase;
        }

        /** fills {@code b} (little endian, >= {@link #BLOCK_BYTES}) for a render size */
        public void pack(ByteBuffer b, int w, int h) {
            invViewProj.get(0, b);
            viewProj.get(64, b);
            for (int c = 0; c < 4; c++) {
                int k = Math.min(c, cascades - 1);
                for (int i = 0; i < 16; i++) b.putFloat(128 + 64 * c + 4 * i, sample[k][i]);
                b.putFloat(384 + 16 * c, texel[k]).putFloat(388 + 16 * c, range[k]).putFloat(392 + 16 * c, split[k]).putFloat(396 + 16 * c, size);
            }
            b.putFloat(448, sunDir[0]).putFloat(452, sunDir[1]).putFloat(456, sunDir[2]).putFloat(460, sunUp ? 1 : 0);
            b.putFloat(464, viewFwd[0]).putFloat(468, viewFwd[1]).putFloat(472, viewFwd[2]).putFloat(476, skyDepth);
            b.putFloat(480, w).putFloat(484, h).putFloat(488, (w + 1) / 2).putFloat(492, (h + 1) / 2);
            b.putFloat(496, cascades).putFloat(500, lightTan).putFloat(504, taps).putFloat(508, pcfRadius);
            b.putFloat(512, contactStrength).putFloat(516, contactLength).putFloat(520, contactThickness).putFloat(524, contactMax);
            b.putFloat(528, aoRadius).putFloat(532, aoFade).putFloat(536, 0).putFloat(540, 0);
            b.putFloat(544, waterSigma[0]).putFloat(548, waterSigma[1]).putFloat(552, waterSigma[2]).putFloat(556, 0);
        }
    }

    /**
     * the tint maps of the nearest cascades (device-local RGBA16F, colour attachment + sampled), owned outside the
     * graph like {@link Maps}: a cached cascade keeps its tint map too. Rest layout SHADER_READ_ONLY (shadow.up samples them).
     */
    public static final class TintMaps implements AutoCloseable {
        private final NavDevice dev;
        public final int count, size;
        public final long[] images, views, memories;
        private final ImageState[] states;

        public TintMaps(NavDevice dev, int count, int size, int extraUsage) {
            this.dev = dev;
            this.count = count;
            this.size = size;
            images = new long[count];
            views = new long[count];
            memories = new long[count];
            states = new ImageState[count];
            try (MemoryStack s = MemoryStack.stackPush()) {
                var p = s.mallocLong(1);
                for (int c = 0; c < count; c++) {
                    check(vkCreateImage(dev.device, VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(TINT_FORMAT)
                            .extent(e -> e.set(size, size, 1)).mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                            .usage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | extraUsage)
                            .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED), null, p), "tint map");
                    images[c] = p.get(0);
                    VkMemoryRequirements r = VkMemoryRequirements.malloc(s);
                    vkGetImageMemoryRequirements(dev.device, images[c], r);
                    check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size())
                            .memoryTypeIndex(dev.memoryType(r.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)), null, p), "tint map memory");
                    memories[c] = p.get(0);
                    check(vkBindImageMemory(dev.device, images[c], memories[c], 0), "tint map bind");
                    check(vkCreateImageView(dev.device, VkImageViewCreateInfo.calloc(s).sType$Default().image(images[c]).viewType(VK_IMAGE_VIEW_TYPE_2D)
                            .format(TINT_FORMAT).subresourceRange(sr -> sr.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)), null, p),
                            "tint map view");
                    views[c] = p.get(0);
                    states[c] = new ImageState(VK_IMAGE_LAYOUT_UNDEFINED);
                }
            }
        }

        public ImageState state(int c) {
            return states[c];
        }

        @Override
        public void close() {
            for (int c = 0; c < count; c++) {
                vkDestroyImageView(dev.device, views[c], null);
                vkDestroyImage(dev.device, images[c], null);
                vkFreeMemory(dev.device, memories[c], null);
            }
        }
    }

    /** the import of tint map {@code c} (written by its raster, sampled by shadow.up: rest SHADER_READ_ONLY) */
    public static Resource importTint(RenderGraph g, int c, int size) {
        return g.importImage(TINT_MAP + c, TINT_FORMAT, size, size, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, 0,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, false);
    }

    /**
     * coloured translucent shadows on the upsample {@code h.up()} of a declared resolve: it also reads the tint maps
     * {@code tints} (cascades 0..n-1, n <= 3) and {@code ents} (the depth after the entities), tints the mask (r, b, a = vis x T)
     * and writes {@value #TINT_AT} (RGBA8, full render res: rgb = T at the depth after the entities) or {@code out}. {@code onRecord}
     * runs in the body each frame it records (the caller sets the light block's tinted-mask flag there). Returns the tint image.
     */
    public static Resource declareTint(RenderGraph g, ShadowGraph.Handles h, Resource[] tints, Resource ents, Resource out, Settings s, NavPipelines pipes,
                                       NavUbo ubo, Runnable onRecord) {
        int n = Math.min(3, tints.length);
        if (n < 1) throw new IllegalArgumentException("tint: no maps");
        Resource at = out != null ? out : g.transientImage(TINT_AT, VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL);
        Pass up = h.up();
        for (int c = 0; c < n; c++) up.use(tints[c], dev.elemore.vulkrow.frame.Access.SAMPLED_COMPUTE);
        up.use(ents, dev.elemore.vulkrow.frame.Access.SAMPLED_DEPTH_COMPUTE).use(at, dev.elemore.vulkrow.frame.Access.STORAGE_WRITE_COMPUTE);
        Scratch k = new Scratch();
        up.body(ctx -> {
            if (onRecord != null) onRecord.run();
            upTint((GraphExecutor.PassContext) ctx, h, tints, n, ents, at, pipes, ubo, k);
        });
        return at;
    }

    private static void upTint(GraphExecutor.PassContext c, ShadowGraph.Handles h, Resource[] tints, int n, Resource ents, Resource at, NavPipelines pipes,
                               NavUbo ubo, Scratch k) {
        ShadowGraph.Inputs in = h.in();
        long b = ubo.buffer(c.frameSlot); // written by the resolve of this frame
        if (k.upTintPipe[n] == 0) k.upTintPipe[n] = pipes.computeWide(UP_SHADER, UP_TINT_SPECS[n]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.upTintPipe[n]);
        k.utS[0] = k.tintImg.use(c, 0, in.depth());
        k.utS[1] = k.tintImg.use(c, 1, h.half());
        for (int i = 0; i < 3; i++) k.utS[2 + i] = k.tintImg.use(c, 2 + Math.min(i, n - 1), tints[Math.min(i, n - 1)]);
        k.utS[5] = k.tintImg.use(c, 5, ents);
        k.upU[0] = k.tintImg.use(c, 6, in.w0());
        k.utO[0] = k.img.use(c, 10, h.mask());
        k.utO[1] = k.tintImg.use(c, 7, at);
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.utS, k.upU, k.utO, null, b);
        GraphExecutor.Img o = c.image(h.mask());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    /** the cached cascade images (device-local D32, sampled + depth attachment), owned outside the graph so skips keep them */
    public static final class Maps implements AutoCloseable {
        private final NavDevice dev;
        public final int count, size;
        public final long[] images, views, memories;
        private final ImageState[] states;

        public Maps(NavDevice dev, int count, int size, int extraUsage) {
            this.dev = dev;
            this.count = count;
            this.size = size;
            images = new long[count];
            views = new long[count];
            memories = new long[count];
            states = new ImageState[count];
            try (MemoryStack s = MemoryStack.stackPush()) {
                var p = s.mallocLong(1);
                for (int c = 0; c < count; c++) {
                    check(vkCreateImage(dev.device, VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(DEPTH_FORMAT)
                            .extent(e -> e.set(size, size, 1)).mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                            .usage(VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | extraUsage)
                            .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED), null, p), "shadow map");
                    images[c] = p.get(0);
                    VkMemoryRequirements r = VkMemoryRequirements.malloc(s);
                    vkGetImageMemoryRequirements(dev.device, images[c], r);
                    check(vkAllocateMemory(dev.device, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size())
                            .memoryTypeIndex(dev.memoryType(r.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)), null, p), "shadow map memory");
                    memories[c] = p.get(0);
                    check(vkBindImageMemory(dev.device, images[c], memories[c], 0), "shadow map bind");
                    check(vkCreateImageView(dev.device, VkImageViewCreateInfo.calloc(s).sType$Default().image(images[c]).viewType(VK_IMAGE_VIEW_TYPE_2D)
                            .format(DEPTH_FORMAT).subresourceRange(sr -> sr.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1)), null, p),
                            "shadow map view");
                    views[c] = p.get(0);
                    states[c] = new ImageState(VK_IMAGE_LAYOUT_UNDEFINED);
                }
            }
        }

        /** the imports for one graph: rest layout read-only depth; the previous frame's compute reads order before the redraw */
        public Resource[] declare(RenderGraph g) {
            Resource[] r = new Resource[count];
            for (int c = 0; c < count; c++)
                r[c] = g.importImage("shadow.map" + c, DEPTH_FORMAT, size, size, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, 0,
                        VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
                        VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT, false);
            return r;
        }

        /** the tracked layout of cascade {@code c} (the import's ImageState) */
        public ImageState state(int c) {
            return states[c];
        }

        /** once per frame after the build: the images and their tracked layouts (UNDEFINED until the first frame) */
        public void bind(GraphExecutor ex, Resource[] r) {
            for (int c = 0; c < count; c++) ex.bindImport(r[c], images[c], views[c], size, size, states[c]);
        }

        @Override
        public void close() {
            for (int c = 0; c < count; c++) {
                vkDestroyImageView(dev.device, views[c], null);
                vkDestroyImage(dev.device, images[c], null);
                vkFreeMemory(dev.device, memories[c], null);
            }
        }
    }

    /** {@code -Dvulkrow.rw.nort.tint=off} keeps the graph cascades without tint maps (the in-game A/B switch) */
    public static final boolean TINT = !"off".equals(System.getProperty("vulkrow.rw.nort.tint", "on"));
    /** the tint maps (RGBA16F: rgb transmission, negative = water above; a = nearest translucent light depth) */
    public static final int TINT_FORMAT = VK_FORMAT_R16G16B16A16_SFLOAT;
    /** tint map imports, the per-cascade translucent raster, the full-res sun tint at the depth after the entities */
    public static final String TINT_MAP = "shadow.tint", TINT_RASTER = "shadow.t", TINT_AT = "shadow.tintAt";
    /** shadow.up with N tint maps bound (spec 0 TINT = N) */
    static final NavPipelines.Spec[] UP_TINT_SPECS = {NavPipelines.Spec.NONE, new NavPipelines.Spec(0, 1), new NavPipelines.Spec(0, 2), new NavPipelines.Spec(0, 3)};

    private static final NavPipelines.Spec[] SPECS = new NavPipelines.Spec[8];

    static {
        for (int i = 0; i < 8; i++) SPECS[i] = new NavPipelines.Spec(0, i & 1, 1, (i >> 1) & 1, 2, (i >> 2) & 1);
    }

    /** every pipeline the chain can need: prewarm these and no option change compiles */
    public static List<NavPipelines.Wanted> permutations() {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        for (NavPipelines.Spec sp : SPECS) w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, sp));
        w.add(NavPipelines.Wanted.computeWide(UP_SHADER, NavPipelines.Spec.NONE));
        for (int i = 1; i < UP_TINT_SPECS.length; i++) w.add(NavPipelines.Wanted.computeWide(UP_SHADER, UP_TINT_SPECS[i]));
        return w;
    }

    /** the bind arrays of one declared chain, filled in place while recording */
    static final class Scratch {
        /** pipeline handles by spec index (NavPipelines.computeWide builds a key string per call) */
        final long[] resolvePipe = new long[8];
        long upPipe;
        final ResourceHeap.Img[] reS = new ResourceHeap.Img[5], reU = new ResourceHeap.Img[1], reO = new ResourceHeap.Img[1];
        final ResourceHeap.Img[] upS = new ResourceHeap.Img[2], upU = new ResourceHeap.Img[1], upO = new ResourceHeap.Img[1];
        /** the descriptor forms, allocation-free per frame (PassContext.use allocates); indices below */
        final dev.elemore.vulkrow.nav.ImgCache img = new dev.elemore.vulkrow.nav.ImgCache(11);
        /** the entity mask pass (its own Scratch: slots 0..8) */
        final long[] entityPipe = new long[4];
        final ResourceHeap.Img[] enS = new ResourceHeap.Img[6];
        /** the tinted upsample (spec by tint count), its bind forms (ImgCache slots 11..17) */
        final long[] upTintPipe = new long[4];
        final ResourceHeap.Img[] utS = new ResourceHeap.Img[6], utO = new ResourceHeap.Img[2];
        final dev.elemore.vulkrow.nav.ImgCache tintImg = new dev.elemore.vulkrow.nav.ImgCache(8);
    }

    public static ShadowGraph.Handles declare(RenderGraph g, ShadowGraph.Inputs in, Settings s, Casters casters, ShadowGraph.FarHook far,
                                              NavPipelines pipes, NavUbo ubo) {
        ShadowGraph.Handles h = ShadowGraph.declare(g, in, s.cascades, far);
        Scratch k = new Scratch();
        for (int c = 0; c < h.cascades(); c++) {
            int cc = c;
            h.rasters()[c].body(ctx -> {
                casters.draw((GraphExecutor.PassContext) ctx, cc, s.rendered[cc]);
                s.drawn(cc);
            });
        }
        h.resolve().body(ctx -> resolve((GraphExecutor.PassContext) ctx, h, s, pipes, ubo, k));
        h.up().body(ctx -> up((GraphExecutor.PassContext) ctx, h, s, pipes, ubo, k));
        return h;
    }

    /**
     * the resolve + upsample bodies over maps drawn outside the graph
     * ({@link ShadowGraph#declareResolve}). The caller fills {@code s} each frame (sampling matrices = the matrices the maps
     * were drawn with this frame, texel, range, splits, cascades, size, light, camera); {@link Settings#plan} is not used.
     */
    public static ShadowGraph.Handles declareResolve(RenderGraph g, ShadowGraph.Inputs in, Settings s, dev.elemore.vulkrow.frame.Access mapAccess,
                                                     NavPipelines pipes, NavUbo ubo) {
        ShadowGraph.Handles h = ShadowGraph.declareResolve(g, in, s.cascades, mapAccess);
        Scratch k = new Scratch();
        h.resolve().body(ctx -> resolve((GraphExecutor.PassContext) ctx, h, s, pipes, ubo, k));
        h.up().body(ctx -> up((GraphExecutor.PassContext) ctx, h, s, pipes, ubo, k));
        return h;
    }

    /** the entity mask pass's name and its transient (RGBA16F, r = sun visibility, g = 1 on entity pixels) */
    public static final String ENTITY = "shadow.entity", ENTITY_MASK = "shadow.entityMask";
    /** spec index bits: 1 PCSS, 2 contact; ENTITY on, AO off */
    private static final NavPipelines.Spec[] ENTITY_SPECS = new NavPipelines.Spec[4];

    static {
        for (int i = 0; i < 4; i++) ENTITY_SPECS[i] = new NavPipelines.Spec(0, i & 1, 1, (i >> 1) & 1, 2, 0, 3, 1);
    }

    /** the entity mask's pipelines (prewarm with {@link #permutations}) */
    public static List<NavPipelines.Wanted> entityPermutations() {
        List<NavPipelines.Wanted> w = new ArrayList<>();
        for (NavPipelines.Spec sp : ENTITY_SPECS) w.add(NavPipelines.Wanted.computeWide(RESOLVE_SHADER, sp));
        return w;
    }

    /**
     * {@value #ENTITY} after the resolve {@code h} (same maps, same block: the resolve wrote it this frame): the sun
     * visibility of every pixel drawn over the opaque terrain after its phase ({@code ents} = the depth after the entities,
     * compared with the resolve's opaque depth) -> {@value #ENTITY_MASK} (full render res; {@code maskOut}: a harness tap instead).
     * shadow_resolve.comp spec ENTITY.
     */
    public static Resource declareEntity(RenderGraph g, ShadowGraph.Handles h, Resource ents, Resource maskOut, Settings s,
                                         dev.elemore.vulkrow.frame.Access mapAccess, NavPipelines pipes, NavUbo ubo) {
        ShadowGraph.Inputs in = h.in();
        Resource mask = maskOut != null ? maskOut : g.transientImage(ENTITY_MASK, VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        Pass p = g.compute(ENTITY).use(ents, dev.elemore.vulkrow.frame.Access.SAMPLED_DEPTH_COMPUTE).use(in.depth(), dev.elemore.vulkrow.frame.Access.SAMPLED_DEPTH_COMPUTE)
                .use(in.w0(), dev.elemore.vulkrow.frame.Access.SAMPLED_COMPUTE).use(mask, dev.elemore.vulkrow.frame.Access.STORAGE_WRITE_COMPUTE);
        for (int c = 0; c < h.cascades(); c++) p.use(in.maps()[c], mapAccess);
        Scratch k = new Scratch();
        p.body(ctx -> entity((GraphExecutor.PassContext) ctx, h, ents, mask, s, pipes, ubo, k));
        return mask;
    }

    private static void entity(GraphExecutor.PassContext c, ShadowGraph.Handles h, Resource ents, Resource mask, Settings s, NavPipelines pipes, NavUbo ubo,
                               Scratch k) {
        ShadowGraph.Inputs in = h.in();
        long b = ubo.buffer(c.frameSlot); // written by the resolve of this frame (same settings, same mask size)
        int si = (s.pcss ? 1 : 0) | (s.contact ? 2 : 0);
        if (k.entityPipe[si] == 0) k.entityPipe[si] = pipes.computeWide(RESOLVE_SHADER, ENTITY_SPECS[si]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.entityPipe[si]);
        k.enS[0] = k.img.use(c, 0, ents);
        for (int i = 0; i < 4; i++) k.enS[1 + i] = k.img.use(c, 1 + i, in.maps()[Math.min(i, h.cascades() - 1)]);
        k.enS[5] = k.img.use(c, 7, in.depth());
        k.reU[0] = k.img.use(c, 5, in.w0());
        k.reO[0] = k.img.use(c, 8, mask);
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.enS, k.reU, k.reO, null, b);
        GraphExecutor.Img o = c.image(mask);
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private static long block(GraphExecutor.PassContext c, ShadowGraph.Handles h, Settings s, NavUbo ubo) {
        GraphExecutor.Img o = c.image(h.mask());
        s.pack(ubo.block(c.frameSlot), o.width, o.height);
        return ubo.buffer(c.frameSlot);
    }

    private static void resolve(GraphExecutor.PassContext c, ShadowGraph.Handles h, Settings s, NavPipelines pipes, NavUbo ubo, Scratch k) {
        ShadowGraph.Inputs in = h.in();
        long b = block(c, h, s, ubo);
        int si = (s.pcss ? 1 : 0) | (s.contact ? 2 : 0) | (s.ao ? 4 : 0);
        if (k.resolvePipe[si] == 0) k.resolvePipe[si] = pipes.computeWide(RESOLVE_SHADER, SPECS[si]);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.resolvePipe[si]);
        k.reS[0] = k.img.use(c, 0, in.depth());
        for (int i = 0; i < 4; i++) k.reS[1 + i] = k.img.use(c, 1 + i, in.maps()[Math.min(i, h.cascades() - 1)]);
        k.reU[0] = k.img.use(c, 5, in.w0());
        k.reO[0] = k.img.use(c, 6, h.half());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.reS, k.reU, k.reO, null, b);
        GraphExecutor.Img o = c.image(h.half());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }

    private static void up(GraphExecutor.PassContext c, ShadowGraph.Handles h, Settings s, NavPipelines pipes, NavUbo ubo, Scratch k) {
        ShadowGraph.Inputs in = h.in();
        long b = ubo.buffer(c.frameSlot); // written by the resolve of this frame
        if (k.upPipe == 0) k.upPipe = pipes.computeWide(UP_SHADER, NavPipelines.Spec.NONE);
        vkCmdBindPipeline(c.cb, VK_PIPELINE_BIND_POINT_COMPUTE, k.upPipe);
        k.upS[0] = k.img.use(c, 7, in.depth());
        k.upS[1] = k.img.use(c, 8, h.half());
        k.upU[0] = k.img.use(c, 9, in.w0());
        k.upO[0] = k.img.use(c, 10, h.mask());
        c.bindWide(VK_PIPELINE_BIND_POINT_COMPUTE, k.upS, k.upU, k.upO, null, b);
        GraphExecutor.Img o = c.image(h.mask());
        vkCmdDispatch(c.cb, (o.width + 7) / 8, (o.height + 7) / 8, 1);
    }
}
