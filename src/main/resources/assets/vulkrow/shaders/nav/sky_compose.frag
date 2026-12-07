#version 450
// render graph "sky.compose": every pixel of the scene colour at AFTER_SKY (terrain draws over it afterwards):
//  - the octahedral sky map (sky.octa) with a seam-correct manual bilinear (four texelFetch through octWrap; the graph's
//    sampler is nearest),
//  - vanilla's sun and moon quads where vanilla puts them (30 / 20 units at distance 100 on the celestial frame, Iris'
//    tilted sun path) from the celestial atlas (sky.celestial), added like vanilla's additive blend,
//  - to display sRGB, then vanilla's fog colour near and below the horizon (the forward terrain still fogs to it: no seam).
// The pixel's ray is the far point minus the near point (view bobbing translates the eye off the origin).
#include "nav_bind.glsl"
#include "sky_common.glsl"
#include "sky_stars.glsl"
#include "sky_timeline.glsl"
layout(constant_id = 0) const int SUN_PATH_DEG = -40;
layout(constant_id = 1) const int OCTA_N = 256;
layout(constant_id = 2) const int CELL = 32;
// 0 overworld sky, 1 Outside of Time (Navidson's timeline sky replaces all of it); 2 the End (own sky)
layout(constant_id = 3) const int DIMENSION = 0;

layout(push_constant) uniform P {
    uvec4 idx;     // sampled 0: octahedral sky, sampled 1: celestial atlas (2 CELL x CELL)
    mat4 fragToWorld; // inverse(projection * rotation-only view) * (pixel -> NDC): (x, y, depth, 1) -> homogeneous world
    vec4 sun;      // xyz sun direction, w rain
    vec4 fog;      // rgb vanilla fog colour, a horizon band (sin of the elevation where the blend ends)
    vec4 misc;     // x fog strength, y celestial atlas present (1/0), z real time (s, twinkle), w timeAngle (worldTime / 24000)
} pc;
layout(location = 0) out vec4 fragColor;

vec3 octSky(vec3 d) {
    vec2 f = octEncode(d) * float(OCTA_N) - 0.5;
    ivec2 i = ivec2(floor(f));
    vec2 w = f - vec2(i);
    vec3 a = texelFetch(NAV_TEX(0), octWrap(i, OCTA_N), 0).rgb;
    vec3 b = texelFetch(NAV_TEX(0), octWrap(i + ivec2(1, 0), OCTA_N), 0).rgb;
    vec3 c = texelFetch(NAV_TEX(0), octWrap(i + ivec2(0, 1), OCTA_N), 0).rgb;
    vec3 e = texelFetch(NAV_TEX(0), octWrap(i + ivec2(1, 1), OCTA_N), 0).rgb;
    return mix(mix(a, b, w.x), mix(c, e, w.x), w.y);
}

vec3 toLinear(vec3 s) { return pow(s, vec3(2.2)); }

// the End sky (own): a violet void, brightest at the horizon ring (the haze the atmosphere pass draws over the islands
// has the same colour: deferred.AtmosFrame.END_HAZE), a slow nebula of two hues drifting through it, stars all round
// (Navidson's star layer, no horizon fade: the End has no ground to hide them). Scene-linear, converted at the end.
const vec3 END_HORIZON = vec3(0.16, 0.10, 0.24), END_ZENITH = vec3(0.035, 0.020, 0.060);
vec3 endSky(vec3 d, float time) {
    vec3 hz = toLinear(END_HORIZON), zn = toLinear(END_ZENITH);
    float ring = pow(1.0 - abs(d.y), 3.0);
    vec3 c = mix(zn, hz, ring);
    float a = time * (6.28318530718 / 3600.0); // one turn per hour about the vertical: seamless where realTime wraps (3600 s)
    vec3 dr = vec3(d.x * cos(a) - d.z * sin(a), d.y, d.x * sin(a) + d.z * cos(a));
    vec3 q = dr * 2.2;
    float n = skyNoise3(q) * 0.55 + skyNoise3(q * 2.1 + 3.7) * 0.30 + skyNoise3(q * 4.3 - 1.3) * 0.15;
    float hue = skyNoise3(d * 1.3 + 11.0);
    vec3 neb = mix(vec3(0.55, 0.14, 0.60), vec3(0.10, 0.42, 0.50), smoothstep(0.35, 0.65, hue));
    c += neb * (0.045 * smoothstep(0.48, 0.85, n));
    c += NvStarLayer(d, 50.0, 0.45, 0.0, time) * 1.2;
    return max(c, vec3(0.0));
}

void main() {
    vec4 a = pc.fragToWorld * vec4(gl_FragCoord.xy, 0.0, 1.0);
    vec4 b = pc.fragToWorld * vec4(gl_FragCoord.xy, 1.0, 1.0);
    vec3 d = normalize(b.xyz * a.w - a.xyz * b.w);
    if (DIMENSION == 1) {
        frameTimeCounter = pc.misc.z;
        vec3 t = NvTimelineSky(d);
        fragColor = vec4(clamp(pow(max(t, vec3(0.0)), vec3(1.0 / 2.2)), 0.0, 1.0), 1.0);
        return;
    }
    if (DIMENSION == 2) {
        vec3 e = endSky(d, pc.misc.z);
        fragColor = vec4(clamp(pow(e, vec3(1.0 / 2.2)), 0.0, 1.0), 1.0);
        return;
    }
    vec3 sun = pc.sun.xyz;
    float rain = pc.sun.w;
    vec3 c = octSky(d);
    // Navidson's starfield + galaxy per pixel (point features do not survive the octahedral map)
    float r0 = radians(float(SUN_PATH_DEG));
    float night = max(-sun.y / cos(r0), 0.0); // the untilted sun height, as the pack's nightFactor
    c += NvStarfield(d, dot(d, sun), smoothstep(-0.10, 0.30, sun.y), night, rain, pc.misc.w, pc.misc.z);
    if (pc.misc.y > 0.5) {
        float r = radians(float(SUN_PATH_DEG));
        vec3 u = vec3(0.0, sin(r), cos(r));
        vec3 z = cross(u, sun);
        float dn = dot(d, sun);
        float vis = (1.0 - rain) * smoothstep(-0.05, 0.02, d.y);
        vec2 q = vec2(dot(d, u), dot(d, z)) / dn; // tan offsets on the quad's plane (dn > 0: sun side, < 0: moon side)
        if (dn > 0.0 && max(abs(q.x), abs(q.y)) < 0.3) {
            ivec2 t = min(ivec2((q / 0.6 + 0.5) * float(CELL)), ivec2(CELL - 1));
            vec3 s = toLinear(texelFetch(NAV_TEX(1), t, 0).rgb);
            c += vec3(1.0, 0.80, 0.55) * (2.5 * smoothstep(0.25, 0.95, dot(s, SKY_LUMA)) * vis);
        } else if (dn < 0.0 && max(abs(q.x), abs(q.y)) < 0.2) {
            // moon vertex uvs: local x -20 -> cell u 1, +20 -> 0; local z -20 -> v 0, +20 -> 1; local = -100 q
            vec2 m = vec2(0.5 + q.x / 0.4, 0.5 - q.y / 0.4);
            ivec2 t = min(ivec2(m * float(CELL)), ivec2(CELL - 1)) + ivec2(CELL, 0);
            c += toLinear(texelFetch(NAV_TEX(1), t, 0).rgb) * (1.1 * vis);
        }
    }
    vec3 o = pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
    float band = max(pc.fog.a, 1e-3);
    float h = 1.0 - smoothstep(-0.02, band, d.y);
    o = mix(o, pc.fog.rgb, h * pc.misc.x);
    fragColor = vec4(clamp(o, 0.0, 1.0), 1.0);
}
