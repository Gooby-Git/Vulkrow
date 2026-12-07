// SPDX-License-Identifier: LGPL-3.0-only
// Vulkrow's own hash for the sky shaders (aurora, clouds, stars, Outside of Time). Maps a float lattice point or
// seed to uniform values in [0, 1). The input floats' bit patterns are folded lane by lane through the two-round integer mixer
// lowbias32 (Chris Wellons, https://github.com/skeeto/hash-prospector, public domain / The Unlicense; NOTICE), so equal inputs
// give equal outputs on every GPU and neighbouring lattice points are unrelated. -0.0 is folded to +0.0 first, so a lattice
// corner shared by two cells hashes the same from both sides. Outputs use the top 24 bits (exact in a float).
// CPU twin and statistics: NavSkyReplay "sky hash" checks.
#ifndef VULKROW_SKY_HASH
#define VULKROW_SKY_HASH

uint vkrLowbias32(uint x) {
    x ^= x >> 16;
    x *= 0x7feb352du;
    x ^= x >> 15;
    x *= 0x846ca68bu;
    x ^= x >> 16;
    return x;
}

uint vkrFloatKey(float v) {
    uint b = floatBitsToUint(v);
    return b == 0x80000000u ? 0u : b;
}

uint vkrSkyKey(vec2 p) {
    return vkrLowbias32(vkrFloatKey(p.y) ^ vkrLowbias32(vkrFloatKey(p.x) ^ 0x2545f491u));
}

uint vkrSkyKey(vec3 p) {
    return vkrLowbias32(vkrFloatKey(p.z) ^ vkrLowbias32(vkrFloatKey(p.y) ^ vkrLowbias32(vkrFloatKey(p.x) ^ 0x2545f491u)));
}

float vkrUnit(uint h) {
    return float(h >> 8u) * (1.0 / 16777216.0);
}

/** One value in [0, 1) per 2D point. */
float vkrSkyHash12(vec2 p) {
    return vkrUnit(vkrSkyKey(p));
}

/** One value in [0, 1) per 3D point. */
float vkrSkyHash13(vec3 p) {
    return vkrUnit(vkrSkyKey(p));
}

/** Three independent values in [0, 1) per 3D point (the key, then two more mixer rounds). */
vec3 vkrSkyHash33(vec3 p) {
    uint a = vkrSkyKey(p);
    uint b = vkrLowbias32(a ^ 0x9e3779b9u);
    uint c = vkrLowbias32(b ^ 0x9e3779b9u);
    return vec3(vkrUnit(a), vkrUnit(b), vkrUnit(c));
}

#endif
