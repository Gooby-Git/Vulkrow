package dev.elemore.vulkrow.nav.post;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;

/**
 * the No-RT compute post chain skeleton as render-graph passes:
 * <ol>
 *   <li>{@value #GRADE} (compute): the scene colour, sampled, through tone map + grade into an FP16 image;</li>
 *   <li>{@value #SHARPEN} (compute, only when sharpening is on: a specialization of the permutation, absent otherwise):
 *       4-neighbour unsharp mask into an RGBA8 image;</li>
 *   <li>{@value #RESOLVE} (raster): a full-screen triangle writes the result back over the scene colour.</li>
 * </ol>
 * The scene is read by the first pass and overwritten by the last (write-after-read: the graph orders it). Pure
 * declarations; the Vulkan bodies are {@link PostChain}'s.
 */
public final class PostGraph {
    private PostGraph() {}

    public static final String GRADE = "post.toneGrade", SHARPEN = "post.sharpen", RESOLVE = "post.resolve";
    public static final String BLOOM_DOWN = "bloom.down", BLOOM_UP = "bloom.up";

    public static final String TONE = "post.tone", EXPOSURE_HIST = "exposure.hist", EXPOSURE_ADAPT = "exposure.adapt";

    public record Handles(Resource scene, Resource graded, Resource sharp, Pass grade, Pass sharpen, Pass resolve, Bloom bloom, Tone tone) {
        /** the image the resolve pass samples */
        public Resource result() {
            return sharp != null ? sharp : tone != null ? tone.toned() : graded;
        }
    }

    /**
     * the tone stage. {@code graded} then holds scene-referred light (OUT_HDR); {@value #EXPOSURE_HIST} +
     * {@value #EXPOSURE_ADAPT} (auto exposure only) build the 1 x 1 {@code exposure} history; {@value #TONE} writes the
     * RGBA8 display picture {@code toned}. Null fields: auto exposure off.
     */
    public record Tone(Resource toned, Resource tiles, Resource exposure, Pass hist, Pass adapt, Pass tone, int tilesX, int tilesY) {
        public boolean auto() {
            return exposure != null;
        }
    }

    /** tile grid of the exposure histogram for a w x h picture */
    public static int tilesX(int w) {
        return (w + ToneModel.TILE_PX - 1) / ToneModel.TILE_PX;
    }

    public static int tilesY(int h) {
        return (h + ToneModel.TILE_PX - 1) / ToneModel.TILE_PX;
    }

    /**
     * the pyramid over an imported half-res source ({@link BloomModel}): {@code down[k]} (k = 1..n) and
     * {@code up[k]} (k = 0..max(0, n-1); up[0] = the bloom image the grade pass composites). {@code levels[k]} = level k's size.
     */
    public record Bloom(Resource source, Resource[] down, Resource[] up, Pass[] downs, Pass[] ups, int[][] levels) {
        public int n() {
            return levels.length - 1;
        }

        public Resource result() {
            return up[0];
        }

        /** D_k: the source for k = 0 */
        public Resource d(int k) {
            return k == 0 ? source : down[k];
        }
    }

    public static Handles declare(RenderGraph g, Resource scene, boolean sharpen) {
        return declare(g, scene, sharpen, null, null);
    }

    /**
     * {@code bloomSource}: the imported half-res RGBA16F source, null = no bloom (no pyramid, BLOOM spec 0);
     * {@code bloomOut}: an imported image for the bloom result instead of a transient (harness readback), else null.
     */
    public static Handles declare(RenderGraph g, Resource scene, boolean sharpen, Resource bloomSource, Resource bloomOut) {
        return declare(g, scene, sharpen, bloomSource, bloomOut, false, false);
    }

    /**
     * {@code tone} = the tone stage (graded becomes scene-referred, {@value #TONE} writes the display picture);
     * {@code auto} = with the histogram auto exposure ({@code exposure} = a 1 x 1 RGBA16F history: x EV, y target EV, z mean log).
     */
    public static Handles declare(RenderGraph g, Resource scene, boolean sharpen, Resource bloomSource, Resource bloomOut, boolean tone, boolean auto) {
        Bloom bloom = bloomSource == null ? null : bloom(g, bloomSource, bloomOut);
        Resource graded = g.transientImage("post.graded", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        Pass grade = g.compute(GRADE).use(scene, Access.SAMPLED_COMPUTE);
        if (bloom != null) grade.use(bloom.result(), Access.SAMPLED_COMPUTE);
        grade.use(graded, Access.STORAGE_WRITE_COMPUTE);
        Tone t = null;
        if (tone) {
            Resource toned = g.transientImage("post.toned", VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL);
            Resource tiles = null, exposure = null;
            Pass hist = null, adapt = null;
            int tx = tilesX(scene.width), ty = tilesY(scene.height);
            if (auto) {
                tiles = g.transientImage("exposure.tiles", VK_FORMAT_R16G16B16A16_SFLOAT, ToneModel.BINS / 4, tx * ty);
                exposure = g.history("exposure", VK_FORMAT_R16G16B16A16_SFLOAT, 1, 1);
                // the meter reads the scene BEFORE the bloom (exposure_hist.comp decodes it): bloom / glow settings
                // never move the exposure
                hist = g.compute(EXPOSURE_HIST).use(scene, Access.SAMPLED_COMPUTE).use(tiles, Access.STORAGE_WRITE_COMPUTE);
                adapt = g.compute(EXPOSURE_ADAPT).use(tiles, Access.SAMPLED_COMPUTE).use(exposure.prev(), Access.SAMPLED_COMPUTE)
                        .use(exposure, Access.STORAGE_WRITE_COMPUTE);
            }
            Pass tp = g.compute(TONE).use(graded, Access.SAMPLED_COMPUTE);
            if (auto) tp.use(exposure, Access.SAMPLED_COMPUTE);
            tp.use(toned, Access.STORAGE_WRITE_COMPUTE);
            t = new Tone(toned, tiles, exposure, hist, adapt, tp, tx, ty);
        }
        Resource pre = t != null ? t.toned() : graded;
        Resource sharp = sharpen ? g.transientImage("post.sharp", VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL) : null;
        Pass sh = g.pass(SHARPEN, Pass.Kind.COMPUTE, sharpen);
        if (sharpen) sh.use(pre, Access.SAMPLED_COMPUTE).use(sharp, Access.STORAGE_WRITE_COMPUTE);
        Pass resolve = g.raster(RESOLVE).use(sharpen ? sharp : pre, Access.SAMPLED_FRAGMENT).use(scene, Access.COLOR_WRITE);
        return new Handles(scene, graded, sharp, grade, sh, resolve, bloom, t);
    }

    static Bloom bloom(RenderGraph g, Resource source, Resource out) {
        int[][] lv = BloomModel.levels(source.width, source.height);
        int n = lv.length - 1;
        Resource[] down = new Resource[n + 1], up = new Resource[Math.max(1, n)];
        Pass[] downs = new Pass[n + 1], ups = new Pass[Math.max(1, n)];
        for (int k = 1; k <= n; k++) {
            down[k] = g.transientImage("bloom.d" + k, VK_FORMAT_R16G16B16A16_SFLOAT, lv[k][0], lv[k][1]);
            downs[k] = g.compute(BLOOM_DOWN + k).use(k == 1 ? source : down[k - 1], Access.SAMPLED_COMPUTE).use(down[k], Access.STORAGE_WRITE_COMPUTE);
        }
        for (int k = up.length - 1; k >= 0; k--) {
            up[k] = k == 0 && out != null ? out : g.transientImage("bloom.u" + k, VK_FORMAT_R16G16B16A16_SFLOAT, lv[k][0], lv[k][1]);
            Pass p = g.compute(BLOOM_UP + k).use(k == 0 ? source : down[k], Access.SAMPLED_COMPUTE);
            if (n > 0) p.use(k == n - 1 ? down[n] : up[k + 1], Access.SAMPLED_COMPUTE);
            ups[k] = p.use(up[k], Access.STORAGE_WRITE_COMPUTE);
        }
        return new Bloom(source, down, up, downs, ups, lv);
    }
}
