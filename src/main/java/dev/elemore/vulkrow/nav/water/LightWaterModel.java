package dev.elemore.vulkrow.nav.water;

import dev.elemore.vulkrow.nav.gbuffer.GBufferCompact;
import dev.elemore.vulkrow.nav.light.LightChain;
import dev.elemore.vulkrow.nav.light.ResolveModel;
import org.joml.Vector4f;

/**
 * CPU twin of the pass {@code light.water} (light_resolve.comp spec WATER, FLOOR), the water seen
 * from above at AFTER_TRANSLUCENT over a colour snapshot of the picture after the entities. Same maths in float, in the
 * shader's order; the surface composite itself is {@link WaterLightModel#shade} (shared with the WATER spec of light.resolve).
 * Per pixel:
 * <ol>
 * <li>ownership: the translucent word is a water material, and nothing (opaque terrain, an entity) lies nearer than the
 *     surface: |floor|^2 >= |surface|^2 x 0.9999 (camera-relative positions from the two depths, convention-free); else
 *     (0, 0, 0, 0);</li>
 * <li>the floor: depth after the entities {@code df} (a submerged entity is the floor its water shades); its light =
 *     the snapshot decoded with post_grade's inverse, lin = clamp(c, 0, 0.999)^2.2, H = -ln(1 - lin) per channel; sky light
 *     and block light from the opaque G-buffer words when valid (block = the volume at the floor + the normal x 0.5,
 *     as light.resolve), else sky 1 and no block light;</li>
 * <li>NO FLOOR: where {@code df} is the sky depth (nothing behind the water within the view, e.g. open sea
 *     at the horizon) the floor is not a point: the shader used to unproject it (infinite-far projections give inf / NaN
 *     positions on both depth conventions) and now shades it as the WATER spec shades water over the sky: valid = false
 *     (path 10^4 blocks, so the body colour; sky visibility 1);</li>
 * <li>the surface (WaterLightModel.shade): absorption T = exp(-sigma x path), path = |floor| - |surface| along the view
 *     ray; single scatter body = albedo x (sky E x skyS^2 + sun E x max(sun.y, 0) x 0.5 x lit + block E) with the depth fade
 *     skyS = clamp(floor sky + max(surface.y - floor.y, 0) / 15, 0, 1) (a shallow floor near the shore keeps the sky light),
 *     lit = smoothstep(0.3, 0.9, skyS); under = floor x T + body x (1 - T); the wave normal (four sines, up-facing water
 *     only); Schlick Fresnel with F0; reflection = SSR (bilinear over water texels) or the sky octa map x smoothstep(0.2, 0.8, skyS);
 *     out = mix(under, reflection, F) + sun glint x F; clamped to [0, 60000], a = 1.</li>
 * </ol>
 * The output is RGBA16F (world H units); {@link #display} is nort.water.encode's display value the replays compare at 1/255.
 */
public final class LightWaterModel {
    private LightWaterModel() {}

    /** post_grade's inverse of one display channel (0..1) of the colour snapshot: scene-referred H */
    public static float decodeH(float c) {
        float lin = (float) Math.pow(Math.max(0f, Math.min(0.999f, c)), 2.2);
        return (float) -Math.log(1 - lin);
    }

    /** nort.water.encode: H -> display (pow(1 - exp(-H), 1 / 2.2)) */
    public static float display(float h) {
        return (float) Math.pow(1 - Math.exp(-Math.max(0f, h)), 1 / 2.2);
    }

    static float[] worldAt(LightChain.Settings s, int px, int py, int w, int h, float d) {
        Vector4f p = new Vector4f((px + 0.5f) / w * 2 - 1, (py + 0.5f) / h * 2 - 1, d, 1).mul(s.invViewProj);
        return new float[]{p.x / p.w, p.y / p.w, p.z / p.w};
    }

    static float dot(float[] a) {
        return a[0] * a[0] + a[1] * a[1] + a[2] * a[2];
    }

    /**
     * One pixel of light.water. {@code g}: the opaque G-buffer words; {@code trans}: the translucent word; {@code water}:
     * its material is in the water set; {@code df}: depth after the entities; {@code dt}: depth after the translucent layer;
     * {@code snap}: the colour snapshot rgb 0..1; {@code refl}: the bilinear SSR value or null (sky map); {@code octa} / {@code n}:
     * the sky map; {@code words} / {@code tags}: the light volume. Returns rgba (H units; all 0 = not owned).
     */
    public static float[] pixel(LightChain.Settings s, int px, int py, int w, int h, int[] g, int trans, boolean water, float df, float dt,
                                float[] snap, float[] refl, float[][] octa, int n, int[] words, int[] tags) {
        if (!water) return new float[4];
        boolean floor = df != s.skyDepth; // no floor behind the water (sky depth)
        float[] pw = worldAt(s, px, py, w, h, dt);
        float[] fp = floor ? worldAt(s, px, py, w, h, df) : null;
        if (floor && dot(fp) < dot(pw) * 0.9999f) return new float[4]; // opaque or an entity in front of the surface
        float[] fr = new float[3];
        for (int c = 0; c < 3; c++) fr[c] = decodeH(snap[c]);
        boolean fv = (GBufferCompact.flags(g) & ResolveModel.GB_VALID) != 0;
        float fsky = fv ? GBufferCompact.skyLight(g) : 1f;
        float[] fBlk = new float[3];
        if (fv && floor) {
            float fblk = GBufferCompact.blockLight(g);
            float[] nn = GBufferCompact.normal(g);
            float[] v = ResolveModel.volumeAt(words, tags, s, fp[0] + nn[0] * 0.5f, fp[1] + nn[1] * 0.5f, fp[2] + nn[2] * 0.5f);
            float fle = Math.max(fblk * 15f, v[3] > 0 ? Math.max(0, Math.min(15, v[3] * 15f + v[4])) : 0);
            float[] tint = ResolveModel.blockTint(s, fblk, v);
            float e = ResolveModel.curveAt(s.curve, fle) * s.blockIntensity;
            for (int c = 0; c < 3; c++) fBlk[c] = e * tint[c];
        }
        float[] o = WaterLightModel.shade(s, pw, GBufferCompact.translucentNormal(trans), floor, floor ? fp : new float[3], fr, fsky, fBlk, refl, octa, n);
        return new float[]{o[0], o[1], o[2], 1f};
    }
}
