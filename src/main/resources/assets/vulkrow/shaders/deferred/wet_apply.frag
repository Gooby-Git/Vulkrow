#version 450
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT rain wetness + puddles), AFTER_ENTITIES after the light apply and
// before the water pass's opaque copy, on opaque terrain texels (G-buffer valid, depth unchanged since the terrain phase):
//   wet  = rain x smoothstep(0.86, 0.97, sky light) x (1 - fog)      (only what is under the open sky)
//   mask = smoothstep(cov, cov + 0.12, puddle noise) x wet           (up-facing texels; two-octave value noise, 1/16 cells)
//   draw 0 (MULTIPLY): 1 - dark x wet - 0.25 x mask
//   draw 1 (ALPHA): the sky along the view ray mirrored at the flat puddle, fogged; alpha = Schlick x mask x strength
// Own formulation; Java twin dev.elemore.vulkrow.nav.water.WetModel. No rain = nothing drawn (WaterFrame skips the draws).
#include "vk/gbuffer.glsl"
#include "nav/sky_common.glsl"
#include "water_common.glsl"

layout(set = 0, binding = 1) uniform usampler2D gbuf;   // compact w0: normal | flags
layout(set = 0, binding = 2) uniform usampler2D gbuf1;  // compact w1: albedo | sky light
layout(set = 0, binding = 3) uniform sampler2D depth0;  // main depth after the opaque terrain
layout(set = 0, binding = 4) uniform sampler2D depth1;  // main depth now (AFTER_ENTITIES)

layout(push_constant) uniform P {
    mat4 invViewProj;
    vec4 size;
    vec4 mode; // x: 0 multiply, 1 puddle reflection
} pc;

layout(location = 0) out vec4 fragColor;

float lattice(ivec2 c) {
    return float(hashCell(uvec2(c)) & 0xFFFFu) / 65535.0;
}

float valueNoise(vec2 q, float s, int cellsMask) {
    vec2 g = q / s;
    ivec2 i = ivec2(floor(g));
    vec2 fr = g - vec2(i);
    fr = fr * fr * (3.0 - 2.0 * fr);
    float a = lattice(i & cellsMask), b = lattice((i + ivec2(1, 0)) & cellsMask);
    float c = lattice((i + ivec2(0, 1)) & cellsMask), d = lattice((i + ivec2(1, 1)) & cellsMask);
    float ab = a + (b - a) * fr.x, cd = c + (d - c) * fr.x;
    return ab + (cd - ab) * fr.y;
}

float puddleNoise(vec3 p) {
    vec2 q = floor(torusXZ(p) * CELLS) / CELLS + 0.5 / CELLS;
    return (valueNoise(q, 2.0, 31) + 0.35 * valueNoise(q, 0.5, 127)) / 1.35;
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float d1 = vulkrowStdDepth(texelFetch(depth1, px, 0).r);
    if (d1 >= 1.0) discard;
    float d0 = vulkrowStdDepth(texelFetch(depth0, px, 0).r);
    uint w0 = texelFetch(gbuf, px, 0).r;
    if ((gbcFlags(w0) & GB_VALID) == 0u || d1 < d0) discard; // terrain texels only (entities drew nearer)
    vec4 hp = pc.invViewProj * vec4(gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0, d1, 1.0);
    vec3 p = hp.xyz / hp.w;
    float fog = fogFactor(fogDist(p));
    float wet = blk.wet.x * smoothstep(0.86, 0.97, gbcSkyLight(texelFetch(gbuf1, px, 0).r)) * (1.0 - fog);
    if (wet <= 0.0) discard;
    vec3 n = gbcNormal(w0);
    float mask = 0.0;
    if (n.y > 0.9) mask = smoothstep(blk.wet.w, blk.wet.w + 0.12, puddleNoise(p)) * wet;
    if (pc.mode.x < 0.5) {
        fragColor = vec4(vec3(1.0 - blk.wet.y * wet - 0.25 * mask), 1.0);
        return;
    }
    if (mask <= 0.0) discard;
    float dist = length(p);
    vec3 v = p / dist;
    vec3 r = vec3(v.x, abs(v.y), v.z);
    vec3 c = mix(reflection(r), blk.fogColor.rgb, fog);
    fragColor = vec4(c, fresnelOf(-v.y) * mask * blk.wet.z);
}
