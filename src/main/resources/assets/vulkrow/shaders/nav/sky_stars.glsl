// SPDX-License-Identifier: LGPL-3.0-only
// Navidson starfield and galaxy (lib/navidson/starfield.glsl, owner-written, licensed to Vulkrow by
// its owner under LGPL-3.0-only; NOTICE). Changes for Vulkrow: the shipped options are constants (NV_STARFIELD 1, size 0.8,
// twinkle 0.25, colour 0.70, rotation 1.0, galaxy brightness 0.6, width 1.0, tilt 55, dust 0.70, galaxy colour 0.62 / 0.72 /
// 1.00); the base pack's Noise3D (a 128^2 noise texture) is replaced by Vulkrow's own hashed value noise at the same feature
// size; the day/night/rain inputs come from the sky segment (nightFactor from the untilted sun height, sun visibility = the
// sky model's day factor). Needs fwidth: fragment stage only.
const float NV_STARFIELD_SIZE = 0.80, NV_STARFIELD_TWINKLE = 0.25, NV_STARFIELD_COLOR = 0.70, NV_STARFIELD_BRIGHTNESS = 1.0;
const float NV_GALAXY_BRIGHTNESS = 0.60, NV_GALAXY_WIDTH = 1.0, NV_GALAXY_TILT = 55.0, NV_GALAXY_DUST = 0.70;
const vec3 NV_GALAXY_RGB = vec3(0.62, 0.72, 1.00);

#include "sky_hash.glsl" // Vulkrow's own hash (lowbias32 mixer)
vec3 NvHash33(vec3 p) {
    return vkrSkyHash33(p);
}

// Vulkrow's value noise (own): smooth trilinear interpolation of lattice hashes; lattice step 1/128 of the argument, the
// feature size of the base pack's 128-texel noise texture Navidson's scales were tuned for
float skyNoise3(vec3 p) {
    p *= 128.0;
    vec3 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float n000 = NvHash33(i).x, n100 = NvHash33(i + vec3(1, 0, 0)).x, n010 = NvHash33(i + vec3(0, 1, 0)).x, n110 = NvHash33(i + vec3(1, 1, 0)).x;
    float n001 = NvHash33(i + vec3(0, 0, 1)).x, n101 = NvHash33(i + vec3(1, 0, 1)).x, n011 = NvHash33(i + vec3(0, 1, 1)).x, n111 = NvHash33(i + vec3(1, 1, 1)).x;
    return mix(mix(mix(n000, n100, f.x), mix(n010, n110, f.x), f.y), mix(mix(n001, n101, f.x), mix(n011, n111, f.x), f.y), f.z);
}

// World direction turned back by the sun's angle (timeAngle = worldTime / 24000, rotation 1.0)
vec3 NvCelestialDirection(vec3 direction, float timeAngle) {
    float angle = fract(timeAngle) * 6.28318530718;
    float angleSin = sin(angle), angleCos = cos(angle);
    direction.xy = vec2(direction.x * angleCos + direction.y * angleSin, direction.y * angleCos - direction.x * angleSin);
    return direction;
}

vec3 NvStarLayer(vec3 direction, float scale, float density, float boost, float time) {
    vec3 p = direction * scale;
    float pixel = length(fwidth(p)); // taken before any early return
    vec3 cell = floor(p);
    vec3 seed = cell + 2048.0;
    vec3 random = NvHash33(seed);
    vec3 random2 = NvHash33(seed + 311.7);
    vec3 starPos = cell + 0.3 + 0.4 * random;
    float starPosLength = length(starPos);
    if (abs(starPosLength - scale) > 0.2) return vec3(0.0);
    starPos *= scale / starPosLength;
    if (random2.x > density * (1.0 + boost)) return vec3(0.0);
    float magnitude = random2.y * random2.y * random2.y;
    float radius = (0.035 + 0.07 * magnitude) * NV_STARFIELD_SIZE;
    float radiusM = clamp(max(radius, 0.7 * pixel), 0.001, 0.1);
    float energy = (radius / radiusM) * (radius / radiusM);
    float star = 1.0 - min(length(p - starPos) / radiusM, 1.0);
    star *= star * energy;
    float twinkle = sin(time * (1.5 + 5.0 * random.x) + random.y * 6.28318530718)
                  * sin(time * (0.7 + 2.3 * random2.z) + random.z * 6.28318530718);
    star *= max(1.0 + 0.6 * NV_STARFIELD_TWINKLE * twinkle, 0.0);
    vec3 starColor = random.z < 0.30 ? vec3(0.62, 0.76, 1.00) :
                     random.z < 0.62 ? vec3(1.00, 0.97, 0.92) :
                     random.z < 0.86 ? vec3(1.00, 0.84, 0.60) :
                                       vec3(1.00, 0.62, 0.46);
    starColor = mix(vec3(0.85, 0.9, 1.0), starColor, NV_STARFIELD_COLOR);
    return starColor * star * (0.3 + 2.2 * magnitude);
}

vec4 NvGalaxy(vec3 direction) {
    float tilt = radians(NV_GALAXY_TILT);
    float tiltSin = sin(tilt), tiltCos = cos(tilt);
    vec3 g = vec3(direction.x, direction.y * tiltCos - direction.z * tiltSin, direction.y * tiltSin + direction.z * tiltCos);
    float core = max(g.x * 0.5 + 0.5, 0.0);
    core *= core;
    float width = 0.2 * NV_GALAXY_WIDTH * (0.7 + 0.6 * core);
    float gw = g.y / width;
    float band = exp(-gw * gw);
    if (band < 0.004) return vec4(0.0);
    float n1 = skyNoise3(g * 0.047 + 0.37);
    float n2 = skyNoise3(g * 0.11 + 0.71);
    float n3 = skyNoise3(g * 0.26 + 0.13);
    float structure = n1 * 0.5 + n2 * 0.3 + n3 * 0.2;
    float lanes = smoothstep(0.42, 0.7, skyNoise3(g * vec3(0.08, 0.22, 0.08) + 0.53) * 0.65 + n3 * 0.35);
    float lw = g.y / (width * 0.5);
    lanes *= exp(-lw * lw) * NV_GALAXY_DUST;
    float glow = band * (0.12 + 3.4 * structure * structure * structure) * (0.5 + 1.1 * core) * (1.0 - 0.85 * lanes);
    vec3 galaxyColor = mix(NV_GALAXY_RGB, vec3(1.0, 0.8, 0.58), core * 0.65);
    galaxyColor = mix(galaxyColor, vec3(0.9, 0.42, 0.85), 0.35 * smoothstep(0.5, 0.8, n2));
    return vec4(galaxyColor * glow * 0.11 * NV_GALAXY_BRIGHTNESS, band * (1.0 - 0.7 * lanes));
}

// d world direction, up = d.y, mu = dot(d, sun); sunVisibility 0..1 (day), nightFactor 0..1, rain 0..1
vec3 NvStarfield(vec3 d, float mu, float sunVisibility, float nightFactor, float rain, float timeAngle, float time) {
    float visibility = (1.0 - sunVisibility) * (1.0 - sunVisibility) * smoothstep(0.0, 0.25, nightFactor + 0.05);
    visibility *= 1.0 - rain;
    visibility *= smoothstep(-0.03, 0.22, d.y);
    float m = max(-mu, 0.0);
    m *= m; m *= m; m *= m; m *= m;
    visibility *= 1.0 - m; // the moon washes out what is next to it
    if (visibility < 0.002) return vec3(0.0);
    vec3 direction = NvCelestialDirection(d, timeAngle);
    vec4 galaxy = NvGalaxy(direction);
    vec3 stars = NvStarLayer(direction, 60.0, 0.50, galaxy.a * 0.6, time) * 1.6; // NV_STARFIELD 1: one shell
    vec3 starfield = galaxy.rgb + stars * NV_STARFIELD_BRIGHTNESS * 0.9;
    return max(starfield * visibility, vec3(0.0));
}
