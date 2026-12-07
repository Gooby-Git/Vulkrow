// THE G-buffer layout. Java twin: dev.elemore.vulkrow.deferred.GBufferLayout (pack/unpack, unit-tested
// against this file by deferredReplay). Written by the terrain G-buffer variants (VULKROW_GBUFFER, VULKROW_GBUFFER_TRANSLUCENT),
// read by assets/vulkrow/shaders/deferred/*. Change both files together.
//
// Opaque texel, R32G32B32A32_UINT (16 B/px):
//   x: shading normal oct 16+16 (snorm-style, 0 exact)
//   y: albedo sRGB rgb8 (texture * vertex colour: biome tint, vanilla face shade and AO, i.e. what the forward path
//      multiplies by the lightmap light) | perceptual roughness unorm8 << 24 (GGX alpha = r^2; 1 = unset/rough)
//   z: geometric normal oct 8+8 | block light unorm8 << 16 | sky light unorm8 << 24 (interpolated vertex levels / 15)
//   w: material id u16 (dev.elemore.vulkrow.material.MaterialIds) | G-buffer flags u8 << 16 | LabPBR f0/metal byte << 24
// Translucent front surface, R16G16B16A16_UINT (8 B/px), written by translucent terrain (front-most wins: drawn back to
// front with depth write; the depth itself is the main depth after the translucent layer). (R32G32_UINT was the first
// choice: lavapipe 26.x stores garbage into it for about half the fragments, deferredReplay; RGBA16UI is equally mandatory.)
//   x, y: normal oct 16 + 16
//   z: material id u16
//   w: medium u8 | flags u8 << 8
// Emission lives in the material record / _s plane (decoded where it is used); motion vectors are the velocity image.

#ifndef VULKROW_GBUFFER_GLSL
#define VULKROW_GBUFFER_GLSL

const uint GB_VALID = 1u, GB_SPRITE = 2u, GB_ENTITY = 4u, GB_LOD = 8u, GB_AXIS = 16u, GB_EMISSIVE = 32u;
const uint GB_MEDIUM_NONE = 0u, GB_MEDIUM_WATER = 1u, GB_MEDIUM_GLASS = 2u, GB_MEDIUM_ICE = 3u, GB_MEDIUM_OTHER = 4u;

uint gbU8(float v) { return uint(clamp(v, 0.0, 1.0) * 255.0 + 0.5); }

// snorm-style octahedral code: q in [-1, 1] -> round(q * h) + h (+1 for 16 bits), so 0 and +-1 are exact
vec2 gbOct(vec3 n) {
    n /= abs(n.x) + abs(n.y) + abs(n.z);
    vec2 o = n.xy;
    if (n.z < 0.0)
        o = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return clamp(o, -1.0, 1.0);
}

vec3 gbUnoct(vec2 o) {
    vec3 n = vec3(o, 1.0 - abs(o.x) - abs(o.y));
    if (n.z < 0.0)
        n.xy = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return normalize(n);
}

uint gbOct16(vec3 n) {
    vec2 o = gbOct(n);
    return uint(int(round(o.x * 32767.0)) + 32768) | uint(int(round(o.y * 32767.0)) + 32768) << 16;
}

vec3 gbUnoct16(uint v) {
    return gbUnoct(clamp((vec2(float(v & 0xFFFFu), float(v >> 16)) - 32768.0) / 32767.0, -1.0, 1.0));
}

uint gbOct8(vec3 n) {
    vec2 o = gbOct(n);
    return uint(int(round(o.x * 127.0)) + 128) | uint(int(round(o.y * 127.0)) + 128) << 8;
}

vec3 gbUnoct8(uint v) {
    return gbUnoct(clamp((vec2(float(v & 0xFFu), float((v >> 8) & 0xFFu)) - 128.0) / 127.0, -1.0, 1.0));
}

// Analytic tangent frame of an axis-aligned (cube) face, right-handed (cross(t, b) = n): t along the face texture's +u
// (vanilla block face UVs: east -z, west +z, south +x, north -x, up/down +x), b = cross(n, t) = texture "up" (-v on the
// side faces). Only meaningful when GB_AXIS is set; normal maps and RT hits (face id from the normal) use it.
mat3 gbCubeTbn(vec3 n) {
    vec3 a = abs(n);
    vec3 t = a.x > 0.5 ? vec3(0.0, 0.0, -sign(n.x)) : (a.y > 0.5 ? vec3(1.0, 0.0, 0.0) : vec3(sign(n.z), 0.0, 0.0));
    return mat3(t, cross(n, t), n);
}

// n snapped to the nearest axis when it is within ~0.6 degrees of one; returns whether it snapped
bool gbSnapAxis(inout vec3 n) {
    vec3 a = abs(n);
    float m = max(a.x, max(a.y, a.z));
    if (m < 0.99995)
        return false;
    n = a.x == m ? vec3(sign(n.x), 0.0, 0.0) : (a.y == m ? vec3(0.0, sign(n.y), 0.0) : vec3(0.0, 0.0, sign(n.z)));
    return true;
}

uvec4 gbPackOpaque(vec3 nShade, vec3 nGeo, vec3 albedoSrgb, float roughness, float blockLight, float skyLight,
                   uint materialId, uint flags, uint f0Byte) {
    return uvec4(gbOct16(nShade),
                 gbU8(albedoSrgb.r) | gbU8(albedoSrgb.g) << 8 | gbU8(albedoSrgb.b) << 16 | gbU8(roughness) << 24,
                 gbOct8(nGeo) | gbU8(blockLight) << 16 | gbU8(skyLight) << 24,
                 (materialId & 0xFFFFu) | (flags & 0xFFu) << 16 | (f0Byte & 0xFFu) << 24);
}

vec3 gbAlbedo(uvec4 g) { return vec3(g.y & 0xFFu, (g.y >> 8) & 0xFFu, (g.y >> 16) & 0xFFu) * (1.0 / 255.0); }
float gbRoughness(uvec4 g) { return float(g.y >> 24) * (1.0 / 255.0); }
vec3 gbShadingNormal(uvec4 g) { return gbUnoct16(g.x); }
vec3 gbGeoNormal(uvec4 g) { return gbUnoct8(g.z & 0xFFFFu); }
vec2 gbLight(uvec4 g) { return vec2((g.z >> 16) & 0xFFu, g.z >> 24) * (1.0 / 255.0); }
uint gbMaterial(uvec4 g) { return g.w & 0xFFFFu; }
uint gbFlags(uvec4 g) { return (g.w >> 16) & 0xFFu; }
uint gbF0(uvec4 g) { return g.w >> 24; }

uvec4 gbPackTranslucent(vec3 n, uint materialId, uint medium, uint flags) {
    uint o = gbOct16(n);
    return uvec4(o & 0xFFFFu, o >> 16, materialId & 0xFFFFu, (medium & 0xFFu) | (flags & 0xFFu) << 8);
}

// ---------------------------------------------------------------------------------------------------------------------
// COMPACT layout (16 B/px; the No-RT default under the nav render graph, -Dvulkrow.nav.post=on; the layout above
// stays as the LabPBR permutation, -Dvulkrow.nav.gbuffer=wide). Java twin, bit for bit: dev.elemore.vulkrow.nav.gbuffer.
// GBufferCompact (deferredReplay checks GPU codes against it). Opaque = three R32_UINT attachments (locations 1, 2, 3;
// RG32UI is broken on lavapipe, see above):
//   w0: shading normal oct 12 + 12 (snorm-style, axes exact) | flags u8 << 24   (PBR off: shading normal = geometric)
//   w1: albedo sRGB r8 | g8 << 8 | b8 << 16 | sky light u8 << 24
//   w2: material id u16 | block light u8 << 16 | LabPBR byte u8 << 24 (0 with PBR off)
// Translucent front surface = one R32_UINT (location 1): normal oct 8 + 8 | material id u16 << 16. 0 = no surface (every
// written code is non-zero: each oct axis is 1..2^bits-1); the medium comes from the material record's flags.
// Rounding is half up (Java Math.round) and `precise` keeps the compiler from fusing or reordering, so GPU codes equal
// the Java codes.

vec2 gbcOct(vec3 n) {
    precise float s = abs(n.x) + abs(n.y) + abs(n.z);
    precise vec3 q = n / s;
    precise vec2 o = q.xy;
    if (q.z < 0.0)
        o = (1.0 - abs(q.yx)) * vec2(q.x >= 0.0 ? 1.0 : -1.0, q.y >= 0.0 ? 1.0 : -1.0);
    return clamp(o, -1.0, 1.0);
}

// bits per axis (8 or 12): round(q * h) + h + 1 with h = 2^(bits-1) - 1, so 0 and +-1 are exact
uint gbcOctN(vec3 n, uint bits) {
    precise vec2 o = gbcOct(n);
    float h = float((1u << (bits - 1u)) - 1u);
    precise vec2 r = floor(o * h + 0.5);
    uint hb = (1u << (bits - 1u));
    return uint(int(r.x) + int(hb)) | uint(int(r.y) + int(hb)) << bits;
}

vec3 gbcUnoctN(uint v, uint bits) {
    uint m = (1u << bits) - 1u;
    float h = float((1u << (bits - 1u)) - 1u);
    vec2 o = clamp((vec2(float(v & m), float((v >> bits) & m)) - (h + 1.0)) / h, -1.0, 1.0);
    return gbUnoct(o);
}

uvec3 gbcPackOpaque(vec3 n, vec3 albedoSrgb, float blockLight, float skyLight, uint materialId, uint flags, uint pbrByte) {
    return uvec3(gbcOctN(n, 12u) | (flags & 0xFFu) << 24,
                 gbU8(albedoSrgb.r) | gbU8(albedoSrgb.g) << 8 | gbU8(albedoSrgb.b) << 16 | gbU8(skyLight) << 24,
                 (materialId & 0xFFFFu) | gbU8(blockLight) << 16 | (pbrByte & 0xFFu) << 24);
}

uint gbcPackTranslucent(vec3 n, uint materialId) {
    return gbcOctN(n, 8u) | (materialId & 0xFFFFu) << 16;
}

uint gbcFlags(uint w0) { return w0 >> 24; }
vec3 gbcNormal(uint w0) { return gbcUnoctN(w0 & 0xFFFFFFu, 12u); }
vec3 gbcAlbedo(uint w1) { return vec3(w1 & 0xFFu, (w1 >> 8) & 0xFFu, (w1 >> 16) & 0xFFu) * (1.0 / 255.0); }
float gbcSkyLight(uint w1) { return float(w1 >> 24) * (1.0 / 255.0); }
uint gbcMaterial(uint w2) { return w2 & 0xFFFFu; }
float gbcBlockLight(uint w2) { return float((w2 >> 16) & 0xFFu) * (1.0 / 255.0); }
uint gbcPbrByte(uint w2) { return w2 >> 24; }
vec3 gbcTranslucentNormal(uint t) { return gbcUnoctN(t & 0xFFFFu, 8u); }
uint gbcTranslucentMaterial(uint t) { return t >> 16; }

#endif
