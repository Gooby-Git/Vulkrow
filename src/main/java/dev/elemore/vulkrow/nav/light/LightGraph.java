package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.frame.Access;
import dev.elemore.vulkrow.frame.Pass;
import dev.elemore.vulkrow.frame.RenderGraph;
import dev.elemore.vulkrow.frame.Resource;

import static org.lwjgl.vulkan.VK10.*;

/**
 * the No-RT world light as render-graph passes (pure declarations; bodies in {@link LightChain}):
 * <ol>
 *   <li>{@value #GI_TRACE} (compute, half render res, only with GI): screen-space one-bounce rays against the depth,
 *       hits read {@code world.hdr@prev}, misses the coloured light volume -> transient {@code gi.raw} RGBA16F;</li>
 *   <li>{@value #GI_FILTER} (compute, half res): joint bilateral 3 x 3 + temporal onto {@code gi@prev} -> history {@code gi};</li>
 *   <li>{@value #RESOLVE} (compute, render res): albedo x (sun x shadow + sky x AO + coloured block light + GI) from the
 *       compact G-buffer -> {@code world.hdr} RGBA16F (a = G-buffer coverage).</li>
 * </ol>
 * All three bind through the WIDE binding (frame.vk.WideBinding): the G-buffer is three R32_UINT words and the light
 * volume two storage buffers, past the heap's 2 + 2 images. The caller owns every input (wires them to MainGraph's
 * G-buffer, depth snapshot after the opaque terrain, shadow mask and light-volume buffers); null {@code hdr} declares a
 * {@code world.hdr} history here (its {@code @prev} feeds gi.trace), null {@code hdrPrev} uses that history's prev.
 */
public final class LightGraph {
    private LightGraph() {}

    public static final String RESOLVE = "light.resolve", GI_TRACE = "gi.trace", GI_FILTER = "gi.filter";
    /** the water-only resolve's pass name (Water.floor set: a second resolve in the same graph) */
    public static final String WATER_RESOLVE = "light.water";

    /**
     * {@code w0..w2}: compact G-buffer words (R32_UINT, render res); {@code depth}: depth after the opaque terrain (a depth
     * format or R32_SFLOAT); {@code shadow}: RGBA8 mask (r sun visibility, g AO) or null (lit everywhere); {@code volume},
     * {@code tags}: the light volume buffers; {@code hdr}: an image to write instead of the declared history (harness
     * readback; then {@code hdrPrev} must be given for GI); {@code hdrPrev}: last frame's world light; {@code giCopy}: an
     * RGBA16F half-res image gi.filter also writes (harness readback only, else null).
     */
    public record Inputs(Resource w0, Resource w1, Resource w2, Resource depth, Resource shadow, Resource volume, Resource tags,
                         Resource hdr, Resource hdrPrev, Resource giCopy, Water water) {
        public Inputs(Resource w0, Resource w1, Resource w2, Resource depth, Resource shadow, Resource volume, Resource tags, Resource hdr, Resource hdrPrev) {
            this(w0, w1, w2, depth, shadow, volume, tags, hdr, hdrPrev, null, null);
        }

        public Inputs(Resource w0, Resource w1, Resource w2, Resource depth, Resource shadow, Resource volume, Resource tags, Resource hdr, Resource hdrPrev,
                      Resource giCopy) {
            this(w0, w1, w2, depth, shadow, volume, tags, hdr, hdrPrev, giCopy, null);
        }
    }

    /**
     * water + reflections. {@code depth}: the scene depth after the translucent layer (water surfaces);
     * {@code trans}: the compact translucent word (R32_UINT: normal oct 8 + 8 | material id << 16); {@code waterSet}: the
     * water material bitset buffer (65536 bits, WaterApply's); {@code sky}: SkyChain's octahedral sky map (RGBA16F);
     * {@code hiz}: an RGBA16F half-res image to read instead of declaring ssr.hiz (harness mutants) or null; {@code reflCopy}:
     * an RGBA16F half-res image ssr.trace also writes (harness readback) or null. {@code ssr} false = no ssr passes (the
     * composite reflects the sky map only).
     */
    public record Water(Resource depth, Resource trans, Resource waterSet, Resource sky, Resource hiz, Resource reflCopy, boolean ssr, Resource floor) {
        public Water(Resource depth, Resource trans, Resource waterSet, Resource sky, Resource hiz, Resource reflCopy, boolean ssr) {
            this(depth, trans, waterSet, sky, hiz, reflCopy, ssr, null);
        }
    }
    // {@code floor}: a display-referred colour snapshot of the picture after the entities; non-null = the water-only
    // resolve (spec FLOOR): Inputs.depth is then the depth after the entities, GI must be off, light.resolve writes only water

    public record Handles(Inputs in, Resource hdr, Resource giRaw, Resource gi, Pass trace, Pass filter, Pass resolve, Resource hiz, Resource refl,
                          Pass hizPass, Pass ssrPass) {
        public boolean giOn() {
            return gi != null;
        }

        public boolean waterOn() {
            return in.water() != null;
        }
    }

    public static final String SSR_HIZ = "ssr.hiz", SSR_TRACE = "ssr.trace";

    static Access sampled(Resource r) {
        int f = r.format;
        return f == VK_FORMAT_D32_SFLOAT || f == VK_FORMAT_D24_UNORM_S8_UINT || f == VK_FORMAT_D32_SFLOAT_S8_UINT || f == VK_FORMAT_D16_UNORM
                ? Access.SAMPLED_DEPTH_COMPUTE : Access.SAMPLED_COMPUTE;
    }

    public static Handles declare(RenderGraph g, Inputs in, boolean gi) {
        Resource hdr = in.hdr() != null ? in.hdr() : g.history("world.hdr", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.FULL);
        Resource giRaw = null, giOut = null;
        Pass trace = null, filter = null;
        if (gi) {
            Resource prev = in.hdrPrev() != null ? in.hdrPrev() : hdr.prev();
            giRaw = g.transientImage("gi.raw", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
            giOut = g.history("gi", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
            trace = g.compute(GI_TRACE).use(in.depth(), sampled(in.depth())).use(prev, Access.SAMPLED_COMPUTE).use(in.w0(), Access.SAMPLED_COMPUTE)
                    .use(in.volume(), Access.BUFFER_READ_COMPUTE).use(in.tags(), Access.BUFFER_READ_COMPUTE).use(giRaw, Access.STORAGE_WRITE_COMPUTE);
            filter = g.compute(GI_FILTER).use(giRaw, Access.SAMPLED_COMPUTE).use(giOut.prev(), Access.SAMPLED_COMPUTE)
                    .use(in.depth(), sampled(in.depth())).use(in.w0(), Access.SAMPLED_COMPUTE).use(giOut, Access.STORAGE_WRITE_COMPUTE);
            if (in.giCopy() != null) filter.use(in.giCopy(), Access.STORAGE_WRITE_COMPUTE);
        }
        Water wt = in.water();
        Resource hiz = null, refl = null;
        Pass hizPass = null, ssrPass = null;
        if (wt != null && wt.ssr()) {
            Resource prev = in.hdrPrev() != null ? in.hdrPrev() : hdr.prev();
            hiz = wt.hiz();
            if (hiz == null) {
                hiz = g.transientImage("ssr.hiz", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
                hizPass = g.compute(SSR_HIZ).use(in.depth(), sampled(in.depth())).use(in.w0(), Access.SAMPLED_COMPUTE).use(hiz, Access.STORAGE_WRITE_COMPUTE);
            }
            refl = g.transientImage("ssr.refl", VK_FORMAT_R16G16B16A16_SFLOAT, Resource.Size.HALF);
            ssrPass = g.compute(SSR_TRACE).use(in.depth(), sampled(in.depth())).use(wt.depth(), sampled(wt.depth())).use(hiz, Access.SAMPLED_COMPUTE)
                    .use(prev, Access.SAMPLED_COMPUTE).use(wt.sky(), Access.SAMPLED_COMPUTE).use(wt.trans(), Access.SAMPLED_COMPUTE)
                    .use(in.w0(), Access.SAMPLED_COMPUTE).use(in.w1(), Access.SAMPLED_COMPUTE).use(in.volume(), Access.BUFFER_READ_COMPUTE)
                    .use(in.tags(), Access.BUFFER_READ_COMPUTE).use(wt.waterSet(), Access.BUFFER_READ_COMPUTE).use(refl, Access.STORAGE_WRITE_COMPUTE);
            if (wt.reflCopy() != null) ssrPass.use(wt.reflCopy(), Access.STORAGE_WRITE_COMPUTE);
        }
        Pass resolve = g.compute(wt != null && wt.floor() != null ? WATER_RESOLVE : RESOLVE).use(in.w0(), Access.SAMPLED_COMPUTE).use(in.w1(), Access.SAMPLED_COMPUTE).use(in.w2(), Access.SAMPLED_COMPUTE)
                .use(in.depth(), sampled(in.depth()));
        if (in.shadow() != null) resolve.use(in.shadow(), Access.SAMPLED_COMPUTE);
        if (gi) resolve.use(giOut, Access.SAMPLED_COMPUTE);
        if (wt != null) {
            resolve.use(wt.depth(), sampled(wt.depth())).use(wt.sky(), Access.SAMPLED_COMPUTE).use(wt.trans(), Access.SAMPLED_COMPUTE)
                    .use(wt.waterSet(), Access.BUFFER_READ_COMPUTE);
            if (refl != null) resolve.use(refl, Access.SAMPLED_COMPUTE);
            if (wt.floor() != null) {
                if (gi) throw new IllegalArgumentException("light.resolve: the water-only resolve (floor) runs without GI");
                resolve.use(wt.floor(), Access.SAMPLED_COMPUTE);
            }
        }
        resolve.use(in.volume(), Access.BUFFER_READ_COMPUTE).use(in.tags(), Access.BUFFER_READ_COMPUTE).use(hdr, Access.STORAGE_WRITE_COMPUTE);
        return new Handles(in, hdr, giRaw, giOut, trace, filter, resolve, hiz, refl, hizPass, ssrPass);
    }
}
