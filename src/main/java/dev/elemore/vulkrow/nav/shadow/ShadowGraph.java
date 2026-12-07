package dev.elemore.vulkrow.nav.shadow;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT sun shadows as render-graph passes (pure declarations; bodies in {@link ShadowChain}):
 * <ol>
 * <li>{@code shadow.c0..c3} (raster, depth only, standard depth LESS cleared to 1): the casters of each cascade into the
 * cached cascade images. Skippable per cascade (skip group {@code skipBase + c}): a cascade whose fit, light and casters did
 * not change is not drawn again, and the far cascades refresh at most every 2nd / 4th frame ({@link ShadowChain.Settings#plan});
 * the images are imported, so a skipped frame keeps the old map (never undefined);</li>
 * <li>the LOD lane's casters into the farthest cascade ({@link FarHook}: LodLaneGraph.shadow(cascade) declared here, in the
 * farthest cascade's skip group);</li>
 * <li>{@value #RESOLVE} (compute, half render res, WIDE): PCSS sun visibility + contact shadow + AO -> {@code shadow.half}
 * RGBA16F (r vis, g AO, b view distance, a N.L);</li>
 * <li>{@value #UP} (compute, render res, WIDE): joint bilateral upsample -> the RGBA8 mask light.resolve reads
 * (r sun visibility, g AO).</li>
 * </ol>
 */
public final class ShadowGraph {
    private ShadowGraph() {}

    public static final String RESOLVE = "shadow.resolve", UP = "shadow.up";
    static final String[] RASTERS = {"shadow.c0", "shadow.c1", "shadow.c2", "shadow.c3"};

    public static String raster(int cascade) {
        return RASTERS[cascade];
    }

    /**
     * {@code maps}: one imported D32 image per cascade (ShadowChain.Maps.declare); {@code depth}: the scene depth after the
     * opaque terrain (render res); {@code w0}: compact G-buffer word 0 (R32_UINT); {@code mask}: an image to write instead
     * of the declared transient {@code shadow.mask} (harness readback) or null; {@code half}: an RGBA16F half-res image to
     * write instead of the transient {@code shadow.half} (harness) or null; {@code skipBase}: skip group of cascade 0
     * (cascade c uses skipBase + c; -1 = never skipped).
     */
    public record Inputs(Resource[] maps, Resource depth, Resource w0, Resource mask, Resource half, int skipBase) {}

    /** the LOD lane's hook into the farthest cascade (declared between the rasters and the resolve) */
    @FunctionalInterface
    public interface FarHook {
        void declare(Resource cascade, int skipGroup);
    }

    public record Handles(Inputs in, int cascades, Pass[] rasters, Resource half, Resource mask, Pass resolve, Pass up) {}

    static Access sampled(Resource r) {
        return r.depthFormat() ? Access.SAMPLED_DEPTH_COMPUTE : Access.SAMPLED_COMPUTE;
    }

    public static Handles declare(RenderGraph g, Inputs in, int cascades, FarHook far) {
        if (cascades < 1 || cascades > 4 || in.maps().length < cascades) throw new IllegalArgumentException("shadow: " + cascades + " cascades");
        Pass[] r = new Pass[cascades];
        for (int c = 0; c < cascades; c++) {
            r[c] = g.raster(RASTERS[c]).use(in.maps()[c], Access.DEPTH_WRITE).clearDepth(1f);
            if (in.skipBase() >= 0) r[c].skippable(in.skipBase() + c);
        }
        if (far != null) far.declare(in.maps()[cascades - 1], in.skipBase() >= 0 ? in.skipBase() + cascades - 1 : -1);
        return resolveUp(g, in, cascades, r, Access.SAMPLED_DEPTH_COMPUTE);
    }

    /**
     * {@value #RESOLVE} + {@value #UP} only, over cascade maps drawn OUTSIDE the graph (the legacy
     * deferred.ShadowPass's api 4 maps: graph casters need a cull / draw split in WorldRenderer first, whose per-cascade GPU
     * cull is compute work between the cascade scopes). {@code mapAccess}: how the maps are read
     * ({@link Access#SAMPLED_GENERAL_COMPUTE} for api 4 targets, which rest in GENERAL and are sampled again by api 4 code
     * later in the frame; {@link Access#SAMPLED_DEPTH_COMPUTE} for graph-owned ones). {@code Handles.rasters} is empty.
     */
    public static Handles declareResolve(RenderGraph g, Inputs in, int cascades, Access mapAccess) {
        if (cascades < 1 || cascades > 4 || in.maps().length < cascades) throw new IllegalArgumentException("shadow: " + cascades + " cascades");
        return resolveUp(g, in, cascades, new Pass[0], mapAccess);
    }

    private static Handles resolveUp(RenderGraph g, Inputs in, int cascades, Pass[] r, Access mapAccess) {
        Resource half = in.half() != null ? in.half() : g.transientImage("shadow.half", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
        Resource mask = in.mask() != null ? in.mask() : g.transientImage("shadow.mask", VK_FORMAT_R8G8B8A8_UNORM, Resource.Size.FULL);
        Pass resolve = g.compute(RESOLVE).use(in.depth(), sampled(in.depth())).use(in.w0(), Access.SAMPLED_COMPUTE);
        for (int c = 0; c < cascades; c++) resolve.use(in.maps()[c], mapAccess);
        resolve.use(half, Access.STORAGE_WRITE_COMPUTE);
        Pass up = g.compute(UP).use(in.depth(), sampled(in.depth())).use(half, Access.SAMPLED_COMPUTE).use(in.w0(), Access.SAMPLED_COMPUTE)
                .use(mask, Access.STORAGE_WRITE_COMPUTE);
        return new Handles(in, cascades, r, half, mask, resolve, up);
    }
}
