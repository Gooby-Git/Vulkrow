#version 450
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// "bloom.source": the scene-referred energy the bloom pyramid spreads, written once per
// frame at WORLD_END into a HALF render-res RGBA16F target (one fragment = the plain mean of its 2x2 render texels, energy
// kept; a texel past an odd edge counts as 0). Per render texel, linear light, white = 1:
//   emissive terrain: G-buffer GB_VALID + GB_EMISSIVE and visible (depth after entities >= depth after the opaque terrain):
//     E = lin(G-buffer albedo) x emissive gain x (1 - vanilla fog). From the ALBEDO, not the scene colour: the No-RT light
//     passes may already brighten emissive texels in the picture, the bloom must not compound that.
//   sky (both depth copies at the far plane: the sky segment's sky, clouds, sun, moon):
//     E = lin(scene) x (1 + sun x ((1 + mu) / 2)^n + moon x ((1 - mu) / 2)^n), mu = cos(angle to the sun)
//   everything else: lin(scene) <= 1.
// Threshold: soft knee of half width K = clamp(min(T, |T - 1|), 0, 0.5) on the max channel (nav.post.BloomModel.above):
// energy <= 1 gives exactly 0 for T >= 1, so lit terrain never blooms then. NaN / Inf / negative -> 0, capped at E_MAX.
// lin = x^2.2. Out = max(0, A(E) - A(lin)) + g A(lin) (BloomModel.glowSource): the
// part of the light already in the picture enters with share g only, and post_grade takes s g A(lin) back out at the pixel
// (the glow moves light, it adds none); light beyond the picture (emissive gain, sun / moon lobes) is added as before.
#include "vk/gbuffer.glsl"

layout(set = 0, binding = 0) uniform sampler2D scene;    // copy of the main colour at WORLD_END
layout(set = 0, binding = 1) uniform sampler2D depth0;   // main depth after the opaque terrain
layout(set = 0, binding = 2) uniform sampler2D depth1;   // main depth after the entities
layout(set = 0, binding = 3) uniform usampler2D gbuf;    // wide texel, or compact w0
#ifdef VULKROW_GB_COMPACT
layout(set = 0, binding = 4) uniform usampler2D gbuf1;
layout(set = 0, binding = 5) uniform usampler2D gbuf2;
#endif
#include "gbuffer_read.glsl"

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (depth 0..1)
    vec4 sun;         // xyz the sun direction (camera-relative world), w sun lobe strength (x day x clear)
    vec4 p;           // x moon lobe strength, y threshold T, z emissive gain, w lobe exponent n
    vec4 fog;         // vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour alpha
    vec4 q;           // x glow share g (0 .. 1)
} pc;

layout(location = 0) out vec4 fragColor;

const float E_MAX = 64.0;

float fogFactor(float dist) {
    if (dist <= pc.fog.x) return 0.0;
    return (dist < pc.fog.y ? smoothstep(pc.fog.x, pc.fog.y, dist) : 1.0) * pc.fog.w;
}

float above(float m) {
    float t = pc.p.y, k = clamp(min(t, abs(t - 1.0)), 0.0, 0.5);
    if (k <= 0.0) return max(0.0, m - t);
    if (m <= t - k) return 0.0;
    if (m < t + k) {
        float d = m - t + k;
        return d * d / (4.0 * k);
    }
    return m - t;
}

vec3 thresholded(vec3 e) {
    e = mix(e, vec3(0.0), bvec3(isnan(e.r) || isinf(e.r), isnan(e.g) || isinf(e.g), isnan(e.b) || isinf(e.b)));
    e = clamp(e, 0.0, E_MAX);
    float m = max(e.r, max(e.g, e.b));
    return m > 0.0 ? e * (above(m) / m) : vec3(0.0);
}

vec3 energy(ivec2 q, vec2 size) {
    float d0 = vulkrowStdDepth(texelFetch(depth0, q, 0).r), d1 = vulkrowStdDepth(texelFetch(depth1, q, 0).r);
    vec2 ndc = (vec2(q) + 0.5) / size * 2.0 - 1.0;
    vec3 lin = pow(clamp(texelFetch(scene, q, 0).rgb, 0.0, 1.0), vec3(2.2));
    vec3 e = lin;
    if (d0 >= 1.0 && d1 >= 1.0) {
        vec4 a = pc.invViewProj * vec4(ndc, 0.0, 1.0), b = pc.invViewProj * vec4(ndc, 1.0, 1.0);
        vec3 dir = normalize(b.xyz / b.w - a.xyz / a.w);
        float mu = dot(dir, pc.sun.xyz);
        float g = 1.0 + pc.sun.w * pow(clamp(0.5 + 0.5 * mu, 0.0, 1.0), pc.p.w) + pc.p.x * pow(clamp(0.5 - 0.5 * mu, 0.0, 1.0), pc.p.w);
        e = lin * g;
    } else {
        uint fl = gbFlagsAt(q);
        if ((fl & GB_VALID) != 0u && (fl & GB_EMISSIVE) != 0u && d1 >= d0) {
            vec4 hp = pc.invViewProj * vec4(ndc, d0, 1.0);
            vec3 pos = hp.xyz / hp.w;
            float dist = pc.fog.z < 0.5 ? length(pos) : max(length(pos.xz), abs(pos.y));
            e = pow(clamp(gbAlbedoAt(q), 0.0, 1.0), vec3(2.2)) * (pc.p.z * (1.0 - fogFactor(dist)));
        }
        // lit terrain, entities, water, particles: lin(scene) <= 1, which the threshold (T >= 1) passes as 0
    }
    vec3 ap = thresholded(lin);
    return max(thresholded(e) - ap, vec3(0.0)) + clamp(pc.q.x, 0.0, 1.0) * ap;
}

void main() {
    ivec2 size = textureSize(depth0, 0);
    ivec2 base = ivec2(gl_FragCoord.xy) * 2;
    vec3 s = vec3(0.0);
    for (int j = 0; j < 2; j++)
        for (int i = 0; i < 2; i++) {
            ivec2 q = base + ivec2(i, j);
            if (q.x < size.x && q.y < size.y) s += energy(q, vec2(size));
        }
    fragColor = vec4(s * 0.25, 1.0);
}
