// aurora (own code). Method: curtains in a thin slab above the camera, sampled where the view ray crosses a stack of
// horizontal planes (planar projection d.xz / d.y, the usual cheap layered-sky trick); each plane reads ridged 2D value noise
// stretched across the curtain direction, green low in the slab and violet high. Navidson ships AURORA_STYLE 1 with
// AURORA_CONDITION 3, i.e. only on full-moon nights in snowy biomes: the CPU folds that into `gate` (0 = skip, the usual case).
// Not Complementary's GetAuroraBorealis: own sample layout, noise, colours and visibility curve.
#include "sky_hash.glsl" // Vulkrow's own hash (lowbias32 mixer)
float skyHash2(vec2 p) {
    return vkrSkyHash12(p);
}

float skyNoise2(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(skyHash2(i), skyHash2(i + vec2(1, 0)), f.x), mix(skyHash2(i + vec2(0, 1)), skyHash2(i + vec2(1, 1)), f.x), f.y);
}

const int SKY_AURORA_LAYERS = 20;

// gate: the CPU's condition (snowy biome x full moon), night: 0..1 (no aurora by day)
vec3 skyAurora(vec3 d, vec2 drift, float gate, float night) {
    if (gate * night <= 0.0 || d.y < 0.08) return vec3(0.0);
    float vis = gate * night * smoothstep(0.08, 0.35, d.y) * (1.0 - 0.85 * d.y);
    vec2 base = d.xz / d.y;
    vec3 acc = vec3(0.0);
    for (int i = 0; i < SKY_AURORA_LAYERS; i++) {
        float t = float(i) / float(SKY_AURORA_LAYERS - 1);
        vec2 p = base * (0.9 + 0.5 * t) + drift;
        float warp = skyNoise2(p * 0.35 + 7.1) * 2.0;
        float n = skyNoise2(vec2(p.x * 0.45 + warp, p.y * 3.2 + warp * 0.5));
        float r = 1.0 - abs(2.0 * n - 1.0);
        r *= r; r *= r; r *= r; // thin bright folds
        float body = smoothstep(0.25, 0.75, skyNoise2(p * 0.22 + 3.3));
        vec3 col = mix(vec3(0.08, 1.0, 0.42), vec3(0.50, 0.22, 0.95), t * t);
        acc += col * (r * body * (1.0 - t));
    }
    return acc * (vis * 0.035);
}
