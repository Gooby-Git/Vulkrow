// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.
//
// Height fog: a ground-hugging mist layer that fills lowlands and valleys and thins out with height, plus a
// faint height-independent far haze. One shared function for every path (RT look compose, No-RT deferred apply, atmosphere
// march, stand-alone mist pass); each caller fills a HeightFogParams from its own uniform block and passes world-space points.
// The CPU twin is AtmosModel.heightFogAmount (same operations in the same order, same integer hash).
//
// Model (textbook height fog with an analytic line integral, Beer-Lambert optical depth):
//  - Extinction density of the mist layer: constant (density) below the layer base, falling off exponentially above it with
//    scale height = thickness. Its integral over height has a closed form (linear below the base, exponential above), so the
//    MEAN density along the straight ray from the eye to the point is (column(yPoint) - column(yEye)) / (yPoint - yEye),
//    no marching; for a level ray it is the density at that height.
//  - Optical depth = mean density x the length of the ray past the start distance; the mist is opacity x (1 - exp(-depth)),
//    so it is exactly zero inside the start distance and saturates at the opacity far away.
//  - Patches: the layer base rises and falls (lumps) and the density varies (thicker and thinner patches), from two smooth
//    value-noise fields of the seen point's world x, z (own integer hash on the integer lattice, bilinear with a smoothstep
//    fade). They are anchored to the world and drift slowly around a closed circle over the hour of game time the callers'
//    clock covers, so the wrap of that clock never moves the pattern.
//  - Far haze: GL_EXP2-shaped, 1 - exp(-(x / distance)^2) of the length past the start distance, times its amount: nothing
//    nearby, only felt several hundred blocks out.
//  - Weather: rain scales the mist density and the haze amount linearly with the rain level.
//  - The two parts compose as transmittances: m = 1 - (1 - mist)(1 - haze) <= 1 - (1 - opacity)(1 - haze amount).
// Result: the fraction of the pixel replaced by the fog colour (callers: L = L (1 - m) + fog m; transmittance *= 1 - m).
#ifndef VULKROW_HEIGHT_FOG
#define VULKROW_HEIGHT_FOG

struct HeightFogParams {
    float base;          // layer base altitude (world y): full density below, exponential falloff above
    float thickness;     // scale height of the falloff above the base (blocks)
    float density;       // extinction per block below the base
    float start;         // start distance (blocks): no fog closer than this
    float patchiness;    // 0 = uniform layer, 1 = full lumps (base +- 0.35 thickness) and patches (density x 0.65 .. 1.35)
    float opacity;       // upper limit of the mist part 0..1 (0 = off)
    float hazeAmount;    // far-haze limit 0..1 (dry)
    float hazeDistance;  // far-haze distance (blocks)
    float weather;       // rain level 0..1 (thunder counts as rain)
    float time;          // seconds of the callers' clock, which wraps every HF_TIME_PERIOD
};

const float HF_TIME_PERIOD = 3600.0;        // the callers' clock: (game time % 72000 ticks) / 20
const float HF_DRIFT_RATE = 0.0017453292;  // 2 pi / HF_TIME_PERIOD: one drift circle per clock period
const float HF_LUMP_CELL = 0.013888889;    // 1 / 72 blocks: lattice of the base-altitude lumps
const float HF_PATCH_CELL = 0.033333335;   // 1 / 30 blocks: lattice of the density patches
const float HF_LUMP_DRIFT = 40.0;          // drift circle radius of the lumps (blocks): 0.07 blocks per second
const float HF_PATCH_DRIFT = 28.0;         // drift circle radius of the patches (blocks): 0.05 blocks per second
const float HF_LUMP_SWING = 0.35;          // base offset at full patchiness, in thicknesses
const float HF_PATCH_SWING = 0.35;         // density swing at full patchiness
const float HF_RAIN_DENSITY = 0.83;        // mist density x (1 + this x rain)
const float HF_RAIN_HAZE = 2.45;           // haze amount x (1 + this x rain)
const uint HF_SEED_LUMP = 0x6d2b79f5u, HF_SEED_PATCH = 0x1b873593u;

uint hfMix(uint x) {
    // two-round xor-shift-multiply integer mixer (lowbias32, Chris Wellons' hash-prospector, public domain)
    x ^= x >> 16;
    x *= 0x7feb352du;
    x ^= x >> 15;
    x *= 0x846ca68bu;
    x ^= x >> 16;
    return x;
}

/** value in [0, 1) for an integer lattice point and a seed */
float hfLattice(ivec2 c, uint seed) {
    uint h = hfMix(uint(c.y) ^ hfMix(uint(c.x) ^ seed));
    return float(h >> 8u) * (1.0 / 16777216.0);
}

/** smooth value noise in [0, 1): lattice values blended bilinearly with a smoothstep fade */
float hfNoise(vec2 x, uint seed) {
    vec2 i = floor(x);
    vec2 f = x - i;
    vec2 u = f * f * (3.0 - 2.0 * f);
    ivec2 c = ivec2(i);
    float a = hfLattice(c, seed), b = hfLattice(c + ivec2(1, 0), seed);
    float d = hfLattice(c + ivec2(0, 1), seed), e = hfLattice(c + ivec2(1, 1), seed);
    float lo = a + (b - a) * u.x, hi = d + (e - d) * u.x;
    return lo + (hi - lo) * u.y;
}

/** integral over height of the layer's relative density (1 below base, exp((base - y) / H) above), up to a constant */
float hfColumn(float y, float base, float H) {
    return y < base ? y - base - H : -H * exp((base - y) / H);
}

/** mean relative density along a straight ray between heights y0 and y1 */
float hfMeanDensity(float y0, float y1, float base, float H) {
    float dy = y1 - y0;
    if (abs(dy) > 0.05) return (hfColumn(y1, base, H) - hfColumn(y0, base, H)) / dy;
    float ym = 0.5 * (y0 + y1);
    return ym < base ? 1.0 : exp((base - ym) / H);
}

/** Fog amount 0..1 along the view ray from eyePos to worldPos (world space); dist = view distance eye -> point. */
float heightFogAmount(HeightFogParams hp, vec3 worldPos, vec3 eyePos, float dist) {
    float start = max(hp.start, 0.0);
    if (!(hp.opacity > 0.0) || !(dist > start)) return 0.0;
    float run = dist - start;
    float H = max(hp.thickness, 0.05);
    float q = clamp(hp.patchiness, 0.0, 1.0);
    float w = clamp(hp.weather, 0.0, 1.0);
    // world-anchored lumps and patches at the seen point, drifting around a circle
    float ph = hp.time * HF_DRIFT_RATE;
    float cs = cos(ph), sn = sin(ph);
    vec2 pa = (worldPos.xz + HF_LUMP_DRIFT * vec2(cs, sn)) * HF_LUMP_CELL;
    vec2 r = worldPos.xz + HF_PATCH_DRIFT * vec2(-sn, cs);
    vec2 pb = vec2(0.8 * r.x - 0.6 * r.y, 0.6 * r.x + 0.8 * r.y) * HF_PATCH_CELL; // turned 37 degrees: no shared lattice axes
    float lump = 2.0 * hfNoise(pa, HF_SEED_LUMP) - 1.0;
    float spot = 2.0 * hfNoise(pb, HF_SEED_PATCH) - 1.0;
    float base = hp.base + q * HF_LUMP_SWING * H * lump;
    float k = max(hp.density, 0.0) * (1.0 + HF_RAIN_DENSITY * w) * (1.0 + q * HF_PATCH_SWING * spot);
    float depth = k * hfMeanDensity(eyePos.y, worldPos.y, base, H) * run;
    float mist = min(hp.opacity, 1.0) * (1.0 - exp(-depth));
    float x = run / max(hp.hazeDistance, 1.0);
    float haze = clamp(hp.hazeAmount * (1.0 + HF_RAIN_HAZE * w), 0.0, 1.0) * (1.0 - exp(-x * x));
    return mist + haze - mist * haze;
}

#endif
