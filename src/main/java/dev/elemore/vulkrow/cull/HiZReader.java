package dev.elemore.vulkrow.cull;

import dev.elemore.vulkrow.frame.MainGraph;
import dev.elemore.vulkrow.gpu.depth.DepthMath;
import net.vulkanmod.render.chunk.cull.HiZPyramid;

/**
 * the host-side reader of one view's Hi-Z pyramid ({@link SectionCull#hiz}) for another owner's passes in the same
 * plan (MainGraph.CullHook, the LOD lane). The image contract is {@link MainGraph.HiZSource}'s; the image itself is the plan's
 * {@code cull.hiz@<tag>} import ({@link CullGraph#pyramid}): bind it in a pass body through {@code PassContext.image(r).view}
 * (all levels, GENERAL) with a NEAREST sampler (or {@link #sampler}) and read it with texelFetch. No allocation per call.
 *
 * <p>Raw depth to view distance, the same arithmetic in GLSL (n = {@link #near}, S = {@link DepthMath#GAME_STD_SCALE}):
 * <pre>
 *   reversed:  z = d > 0 ? n / d : +inf
 *   standard:  r = 1 - d / S;  z = r > 0 ? n / r : +inf      (the game's JOML infinite zero-to-one projection, d = S (1 - n/z))
 * </pre>
 */
public record HiZReader(SectionCull cull, int view) implements MainGraph.HiZSource {
    private HiZPyramid p() {
        return this.cull.hiz(this.view);
    }

    @Override
    public boolean reversed() {
        return p().reversed();
    }

    @Override
    public int levels() {
        return p().levels();
    }

    @Override
    public int levelWidth(int k) {
        return p().levelWidth(k);
    }

    @Override
    public int levelHeight(int k) {
        return p().levelHeight(k);
    }

    @Override
    public int sourceWidth() {
        return p().sourceWidth();
    }

    @Override
    public int sourceHeight() {
        return p().sourceHeight();
    }

    @Override
    public boolean builtThisFrame() {
        return this.cull.builtThisFrame(this.view);
    }

    @Override
    public boolean previousValid() {
        return this.cull.previousValid(this.view);
    }

    @Override
    public float near() {
        return DepthMath.GAME_NEAR;
    }

    @Override
    public float viewDistance(float raw) {
        return viewDistance(raw, reversed(), DepthMath.GAME_NEAR);
    }

    /** the pyramid's NEAREST sampler (clamp to edge, no filtering), valid while the cull lives */
    public long sampler() {
        return p().sampler();
    }

    /** the pyramid's image and all-levels view right now (a size change recreates them: prefer the plan import's bound image) */
    public long image() {
        return p().image();
    }

    public long fullView() {
        return p().fullView();
    }

    /** raw device depth to view distance (camera-plane, blocks) for the main projection (infinite far plane) */
    public static float viewDistance(float raw, boolean reversed, float near) {
        if (Float.isNaN(raw)) return Float.POSITIVE_INFINITY;
        float r = reversed ? raw : 1f - raw / DepthMath.GAME_STD_SCALE; // n / z
        return r > 0f ? near / r : Float.POSITIVE_INFINITY;
    }
}
