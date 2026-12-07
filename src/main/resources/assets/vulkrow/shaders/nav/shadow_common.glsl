// the sun shadow segment on the WIDE binding (nav.shadow.ShadowChain; CPU twin nav.shadow.ShadowModel).
// One std140 block per frame slot. Cascade matrices map camera-relative world of THIS frame to the shadow clip of the map
// as it was rendered (the camera move since a cached cascade's last refresh is folded in on the CPU).
#include "nav_wide.glsl"

layout(std140, set = 0, binding = 4) uniform ShadowBlock {
    mat4 invViewProj;  // ndc -> camera-relative world
    mat4 viewProj;     // camera-relative world -> clip (contact shadows, AO)
    mat4 cascade[4];   // camera-relative world (this frame) -> shadow clip (x, y -1..1, z 0..1, standard depth: LESS, cleared 1)
    vec4 cinfo[4];     // x texel size (blocks), y depth range (blocks per unit z), z far split (view distance), w map size (texels)
    vec4 sunDir;       // xyz unit vector toward the light, w 1 = light above the horizon
    vec4 viewFwd;      // xyz unit view direction, w the scene depth of the sky (1 standard, 0 reversed)
    vec4 size;         // render w, h; half w, h
    vec4 look;         // x cascades, y light-size tangent (PCSS), z PCF taps, w fixed PCF radius (texels, no PCSS)
    vec4 contact;      // x strength, y ray length (blocks), z thickness (blocks), w max distance (blocks)
    vec4 ao;           // x radius (blocks), y fade distance (blocks), zw 0
    vec4 tint;         // xyz water extinction per block (light.water's), w 0
} S;

const uint GB_VALID = 1u;

vec3 unoct12(uint v) {
    vec2 o = clamp((vec2(float(v & 4095u), float((v >> 12) & 4095u)) - 2048.0) / 2047.0, -1.0, 1.0);
    vec3 n = vec3(o, 1.0 - abs(o.x) - abs(o.y));
    if (n.z < 0.0) n.xy = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return normalize(n);
}

// camera-relative world position of the centre of render pixel p at depth d
vec3 worldAt(vec2 p, float d) {
    vec2 ndc = (p + 0.5) / S.size.xy * 2.0 - 1.0;
    vec4 w = S.invViewProj * vec4(ndc, d, 1.0);
    return w.xyz / w.w;
}

// interleaved gradient noise (Jimenez 2014, published formula): frame-static, so the half-res mask does not shimmer
float ign(vec2 p) { return fract(52.9829189 * fract(0.06711056 * p.x + 0.00583715 * p.y)); }

// sample i of n on a Vogel (golden-angle) disc of radius 1, rotated by r turns
vec2 vogel(int i, int n, float r) {
    float a = float(i) * 2.39996323 + r * 6.28318531, d = sqrt((float(i) + 0.5) / float(n));
    return vec2(cos(a), sin(a)) * d;
}
