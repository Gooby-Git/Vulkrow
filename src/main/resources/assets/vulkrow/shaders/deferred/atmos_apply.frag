#version 450
// SPDX-License-Identifier: LGPL-3.0-only
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT atmosphere), WORLD_END priority 880 (after the weather, before the storm fog
// 900, the bloom source 950 and the hand). One full-screen draw with Blend.UNDER: out = (L, T), the scene becomes
// L + scene x T. CPU twin: dev.elemore.vulkrow.nav.atmos.AtmosModel.shade (the offline tests compare them pixel for pixel).
//  1. light shafts: the sun / moon scattered along the view ray, each sample's visibility from the No-RT shadow map(s)
//     (the cascades, or Navidson's one distorted map), Henyey-Greenstein phase, squared steps (dense near the eye), a
//     per-pixel per-frame dither that FSR's accumulation resolves (shadow-map-marched single scattering, Mitchell 2004 /
//     Wronski 2014; own formulation);
//  2. coloured light fog: the light volume (nearest voxel) along the near ray, the air glows in the lights' hue (own);
//  3. the height fog (rt/height_fog.glsl) in the Overworld while Distant Terrain draws;
//  4. Nether / End haze: the same height law in the dimension's colour (own constants);
//  5. Navidson's NvFogWall (border-fog distance, softness in percent), off by default.
// Loops are bounded by constants: MAX_STEPS.

layout(std430, set = 0, binding = 0) readonly buffer Atmos {
    vec4 camFrac;   // xyz camera - floor(camera), w time (s)
    ivec4 camBlock; // xyz floor(camera), w dimension (0 overworld, 1 nether, 2 end)
    ivec4 cs;       // xyz light volume camera section, w flags (1 shadows, 2 volume, 4 Navidson map)
    vec4 fogC;      // rgb display fog colour, w height-fog opacity (0 = off)
    vec4 hfog0;     // x base altitude, y thickness, z density, w start distance
    vec4 hfog1;     // x patchiness, y far-haze amount, z far-haze distance, w weather response
    vec4 wall;      // x fog wall distance (0 = off), y softness fraction
    vec4 dimFog;    // x extinction per block, y height H, z opacity cap (0 = off), w layer base y
    vec4 dimC;      // rgb nether / end haze colour
    vec4 shaft;     // x strength (0 = off), y scattering per block, z range (blocks), w HG g
    vec4 shaftC;    // rgb light colour (display), w extinction per block
    vec4 lfog;      // x strength (0 = off), y range (blocks), z scattering per block, w level exponent
    vec4 steps;     // x shaft steps, y light fog steps, z dither offset
} at;

layout(std430, set = 0, binding = 1) readonly buffer Shadow { // the No-RT shadow block (ShadowPass, shadow_apply.frag layout)
    mat4 casc[4];
    vec4 info[4];   // x texel (world), y receiver bias (depth), z depth range (world), w tint maps
    vec4 light;     // xyz toward the light, w strength k
    vec4 splits;    // far end of cascades 0..3 along the view axis
    vec4 viewFwd;   // xyz unit view direction
    vec4 fog;
    vec4 lodFog;
    vec4 params;    // z cascade size (texels)
    vec4 nofs;
    vec4 nav;       // x 1 = Navidson's one map, z distortion bias
    vec4 camFrac;
    mat4 viewProj;
    vec4 contact;
} sh;
layout(std430, set = 0, binding = 2) readonly buffer Light { uint l[]; } vol;
layout(std430, set = 0, binding = 3) readonly buffer Tags { uint t[]; } tags;
layout(set = 0, binding = 4) uniform sampler2D depth; // main depth copy (now: terrain, LODs, entities, translucents)
layout(set = 0, binding = 5) uniform sampler2D sm0;
layout(set = 0, binding = 6) uniform sampler2D sm1;
layout(set = 0, binding = 7) uniform sampler2D sm2;
layout(set = 0, binding = 8) uniform sampler2D sm3;
#include "light_volume.glsl"
#include "rt/height_fog.glsl"

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (depth 0..1)
    vec4 size;        // width, height, 1/width, 1/height
} pc;

layout(location = 0) out vec4 fragColor;

const int MAX_STEPS = 32;
const int F_SHADOWS = 1, F_VOLUME = 2;

float heightIntegral(float y, float base, float H) {
    return y < base ? y - base - H : -H * exp((base - y) / H);
}

// mean density along the ray between heights yc and yp of the law "1 below base, exp((base - y) / H) above"
float heightDensity(float yc, float yp, float base, float H) {
    return abs(yp - yc) > 0.5 ? (heightIntegral(yp, base, H) - heightIntegral(yc, base, H)) / (yp - yc) : (yp < base ? 1.0 : exp((base - yp) / H));
}

// height fog: fills the shared HeightFogParams from the atmosphere block (rt/height_fog.glsl); o = camera, p = point, world
float heightFog(vec3 o, vec3 p, float viewDist) {
    HeightFogParams hp;
    hp.base = at.hfog0.x; hp.thickness = at.hfog0.y; hp.density = at.hfog0.z; hp.start = at.hfog0.w;
    hp.patchiness = at.hfog1.x; hp.hazeAmount = at.hfog1.y; hp.hazeDistance = at.hfog1.z; hp.weather = at.hfog1.w;
    hp.opacity = at.fogC.w; hp.time = at.camFrac.w;
    return heightFogAmount(hp, p, o, viewDist);
}

float hg4pi(float c, float g) {
    float d = 1.0 + g * g - 2.0 * g * c;
    return (1.0 - g * g) / (d * sqrt(d));
}

float smFetch(int c, vec2 uv) {
    if (c == 0) return texelFetch(sm0, clamp(ivec2(uv * vec2(textureSize(sm0, 0))), ivec2(0), textureSize(sm0, 0) - 1), 0).r;
    if (c == 1) return texelFetch(sm1, clamp(ivec2(uv * vec2(textureSize(sm1, 0))), ivec2(0), textureSize(sm1, 0) - 1), 0).r;
    if (c == 2) return texelFetch(sm2, clamp(ivec2(uv * vec2(textureSize(sm2, 0))), ivec2(0), textureSize(sm2, 0) - 1), 0).r;
    return texelFetch(sm3, clamp(ivec2(uv * vec2(textureSize(sm3, 0))), ivec2(0), textureSize(sm3, 0) - 1), 0).r;
}

// visibility of a camera-relative point in the air (1 lit, 0 shadowed; outside every map = lit). Navidson map: shadow_apply's
// distortion-scaled receiver bias and its 0.9..1 fade at the map edge; cascades: the first cascade (from the view-depth one on)
// whose box holds the point, as shadow_apply's visibility().
float airVis(vec3 p) {
    if (sh.nav.x > 0.5) {
        vec4 lc = sh.casc[0] * vec4(p, 1.0);
        float r = length(lc.xy), b = sh.nav.z;
        if (r >= 1.0 || lc.z <= 0.0 || lc.z >= 1.0) return 1.0;
        float df = r * b + (1.0 - b);
        vec2 uv = lc.xy / df * 0.5 + 0.5;
        float bias = sh.info[0].y * df * df / max(1.0 - b, 1e-3);
        float v = lc.z - bias <= smFetch(0, uv) ? 1.0 : 0.0;
        return mix(v, 1.0, smoothstep(0.9, 1.0, r));
    }
    float viewZ = dot(p, sh.viewFwd.xyz);
    if (viewZ > sh.splits.w) return 1.0;
    int c0 = viewZ < sh.splits.x ? 0 : viewZ < sh.splits.y ? 1 : viewZ < sh.splits.z ? 2 : 3;
    for (int c = c0; c < 4; c++) {
        vec4 lc = sh.casc[c] * vec4(p, 1.0);
        if (any(greaterThan(abs(lc.xy), vec2(1.0))) || lc.z >= 1.0 || lc.z <= 0.0) continue;
        return lc.z - sh.info[c].y <= smFetch(c, lc.xy * 0.5 + 0.5) ? 1.0 : 0.0;
    }
    return 1.0;
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float z = vulkrowStdDepth(texelFetch(depth, px, 0).r);
    bool sky = z >= 1.0;
    vec2 ndc = gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0;
    vec3 dir;
    float dist = 0.0;
    vec3 pos = vec3(0.0);
    if (sky) {
        vec4 a = pc.invViewProj * vec4(ndc, 0.0, 1.0);
        vec4 b = pc.invViewProj * vec4(ndc, 1.0, 1.0);
        dir = normalize(b.xyz * a.w - a.xyz * b.w);
    } else {
        vec4 p = pc.invViewProj * vec4(ndc, z, 1.0);
        pos = p.xyz / p.w;
        dist = length(pos);
        dir = pos / max(dist, 1e-6);
    }
    float jitter = fract(fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) + at.steps.z);
    vec3 L = vec3(0.0);
    float T = 1.0;
    int dim = at.camBlock.w, flags = at.cs.w;

    if (at.shaft.x > 0.0 && (flags & F_SHADOWS) != 0) {
        float tEnd = sky ? at.shaft.z : min(dist, at.shaft.z);
        int n = clamp(int(at.steps.x), 1, MAX_STEPS);
        float acc = 0.0, nn = float(n * n);
        for (int i = 0; i < MAX_STEPS; i++) {
            if (i >= n) break;
            float u = (float(i) + jitter) / float(n);
            float t = tEnd * u * u;
            float dt = tEnd * float(2 * i + 1) / nn;
            acc += airVis(dir * t) * exp(-at.shaftC.w * t) * dt;
        }
        float ph = mix(1.0, hg4pi(dot(dir, sh.light.xyz), at.shaft.w), 0.7);
        L += at.shaftC.rgb * (at.shaft.x * at.shaft.y * ph * acc);
        T *= exp(-at.shaftC.w * tEnd);
    }

    if (at.lfog.x > 0.0 && (flags & F_VOLUME) != 0) {
        float tEnd = sky ? at.lfog.y : min(dist, at.lfog.y);
        int n = clamp(int(at.steps.y), 1, MAX_STEPS);
        vec3 acc = vec3(0.0);
        float nn = float(n * n);
        for (int i = 0; i < MAX_STEPS; i++) {
            if (i >= n) break;
            float u = (float(i) + jitter) / float(n);
            float t = tEnd * u * u;
            float dt = tEnd * float(2 * i + 1) / nn;
            ivec3 b = at.camBlock.xyz + ivec3(floor(at.camFrac.xyz + dir * t));
            int k = lvLookup(b, at.cs.xyz, false);
            if (k < 0) continue;
            uint w = vol.l[k];
            uint lev = w & 240u;
            if (lev == 0u) continue;
            float e = pow(float(lev) / 240.0, at.lfog.w) * dt;
            acc += e * vec3(float((w >> 8) & 255u), float((w >> 16) & 255u), float(w >> 24)) / 255.0;
        }
        L += acc * (at.lfog.x * at.lfog.z);
    }

    if (!sky) {
        if (at.fogC.w > 0.0 && dim == 0) {
            vec3 o = vec3(at.camBlock.xyz) + at.camFrac.xyz;
            float m = clamp(heightFog(o, o + pos, dist), 0.0, 1.0);
            L = L * (1.0 - m) + at.fogC.rgb * m;
            T *= 1.0 - m;
        }
        if (at.dimFog.z > 0.0 && (dim == 1 || dim == 2)) {
            float camY = float(at.camBlock.y) + at.camFrac.y;
            float density = heightDensity(camY, camY + pos.y, at.dimFog.w, at.dimFog.y);
            float m = clamp((1.0 - exp(-max(0.0, dist - 8.0) * density * at.dimFog.x)) * at.dimFog.z, 0.0, 1.0);
            L = L * (1.0 - m) + at.dimC.rgb * m;
            T *= 1.0 - m;
        }
        if (at.wall.x > 0.0 && dim == 0) {
            float l = max(length(pos.xz), abs(pos.y));
            float w = smoothstep(at.wall.x * (1.0 - at.wall.y), at.wall.x, l);
            L = L * (1.0 - w) + at.fogC.rgb * w;
            T *= 1.0 - w;
        }
    }
    if (T >= 0.9995 && max(L.r, max(L.g, L.b)) < 0.0005) discard; // nothing to add here: no blend traffic
    fragColor = vec4(L, T);
}
