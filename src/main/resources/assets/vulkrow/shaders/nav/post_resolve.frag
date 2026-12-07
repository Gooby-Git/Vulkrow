#version 450
// compute post chain, last pass (render graph "post.resolve"): the chain's result over the scene colour, texel for
// texel (same size; texelFetch: no filtering).
#include "nav_bind.glsl"
layout(push_constant) uniform P {
    uvec4 idx;    // sampled 0: result
    uint dither;  // 1: the result is FP16 (no sharpen pass): dither down to the RGBA8 scene colour here
} pc;
layout(location = 0) out vec4 fragColor;

// triangular-PDF dither before the store to an 8-bit target (breaks banding in dark gradients and sky).
// Two independent uniforms from an integer hash of the pixel; their sum - 1 is triangular on [-1, 1], scaled to 0.4 of an
// 8-bit step (FP16 error included, under half a step) so a value that is already exactly 8-bit (identity grade of an 8-bit scene) is stored unchanged.
uint navHash(uint x) {
    x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
    return x;
}
vec3 navTpdf8(ivec2 p) {
    uint h = navHash(uint(p.x) * 1973u + uint(p.y) * 9277u + 26699u);
    vec3 a = vec3(uvec3(h, h >> 8, h >> 16) & 255u) / 255.0;
    uint g = navHash(h ^ 0x9e3779b9u);
    vec3 b = vec3(uvec3(g, g >> 8, g >> 16) & 255u) / 255.0;
    return (a + b - 1.0) * (0.4 / 255.0);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec4 c = texelFetch(NAV_TEX(0), p, 0);
    if (pc.dither != 0u)
        c.rgb = clamp(c.rgb + navTpdf8(p), 0.0, 1.0);
    fragColor = c;
}
