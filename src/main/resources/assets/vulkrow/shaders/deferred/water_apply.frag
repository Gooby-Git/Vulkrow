#version 450
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT water surface), AFTER_TRANSLUCENT over the main colour. Water stays
// drawn sorted forward by vanilla's translucent layer (D11); this pass re-shades the FRONT water surface of each pixel:
//   W  = (C_t - C_o (1 - a)) / a      vanilla's lit + fogged water texel (a = 180/255 on every vanilla water texel)
//   S  = W x tint                      body colour (Navidson WATERCOLOR_MODE 2 / WATERCOLOR_B 120 as a tuning target)
//   a' = 1 - (1 - a0) exp(-sigma t)    Beer-Lambert opacity over the thickness t along the view ray (no floor = 1)
//   N  = sum-of-sines wave normal (up faces; 64-block and 600 s tori, 1/16-block cells), else the geometric normal
//   F  = Schlick (F0 0.02) x (0.5 + 0.5 max(n.y, 0))
//   R  = the sky (nav/sky_common.glsl skyRadiance) along reflect(V, N) + a sun glint, to display as the sky segment
//        (1/2.2, fog-colour horizon band), then vanilla's fog at the surface distance (Nether / End: the fog colour)
//   out = mix(mix(C_o, S, a'), R, F)
// Own formulation (no Complementary code); Java twin dev.elemore.vulkrow.nav.water.WaterModel (same order of operations).
// caustics on the floor behind the water (C_o' = C_o (1 + k c day (1 - rain) exp(-0.15 depth)), c = own animated
// line network), foam on up-facing water over a floor closer than a per-cell threshold; camera under water: Snell's window
// on the surface seen from below (total internal reflection beyond cos 0.6585 = the deep water colour), caustics on the
// submerged geometry, and per-channel absorption of every pixel toward vanilla's water fog colour (red first).
// Above water, pixels that are not water (no front translucent surface, or its material is not in the water set) are
// discarded: the picture there stays byte-identical. Fixed loops only (5 waves).
#include "vk/gbuffer.glsl"
#include "nav/sky_common.glsl"

#include "water_common.glsl"

layout(std430, set = 0, binding = 1) readonly buffer Water { uint w[]; } waterSet; // bit per material id (65536 bits)
layout(set = 0, binding = 2) uniform usampler2D trans;     // compact translucent word (normal oct8 | material << 16)
layout(set = 0, binding = 3) uniform sampler2D depthFloor; // main depth after the entities (what is behind the water)
layout(set = 0, binding = 4) uniform sampler2D depthSurf;  // main depth after the translucent layer
layout(set = 0, binding = 5) uniform sampler2D colorOpaque; // C_o: main colour after the entities
layout(set = 0, binding = 6) uniform sampler2D colorTrans;  // C_t: main colour after the translucent layer

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (depth 0..1)
    vec4 size;        // width, height, 1/width, 1/height
} pc;

layout(location = 0) out vec4 fragColor;

const ivec2 K[5] = ivec2[5](ivec2(3, 1), ivec2(-2, 5), ivec2(7, -4), ivec2(-11, -6), ivec2(17, 9));
const float AMP[5] = float[5](0.30, 0.22, 0.12, 0.07, 0.04);
const float CYCLES[5] = float[5](70.0, 95.0, 150.0, 230.0, 330.0);
const vec3 FOAM = vec3(0.90, 0.95, 1.0);
const float COS_CRITICAL = 0.6585;
const int CAUSTIC_CYCLES[4] = int[4](40, 55, 33, 47);

vec3 waveNormal(vec3 p) {
    vec2 q = vec2(float(blk.camBlock.x & 63), float(blk.camBlock.z & 63)) + blk.camFrac.xz + p.xz;
    q = floor(q * CELLS) / CELLS + 0.5 / CELLS;
    float t = blk.camFrac.w;
    vec2 g = vec2(0.0);
    for (int i = 0; i < 5; i++) {
        vec2 k = vec2(K[i]);
        float ph = 6.2831855 * (dot(k, q) / TORUS + CYCLES[i] * t / TIME_TORUS);
        g += k * (AMP[i] * cos(ph) / length(k));
    }
    return normalize(vec3(-blk.look.z * g.x, 1.0, -blk.look.z * g.y));
}

float line(float u) {
    float a = 1.0 - abs(sin(u));
    float a2 = a * a, a4 = a2 * a2;
    return a4 * a4;
}

// own animated caustic line network (two layers of warped sine lines, periods 4 and 8 blocks), 0..1
float caustic(vec3 p) {
    vec2 q = floor(torusXZ(p) * CELLS) / CELLS + 0.5 / CELLS;
    float t = 6.2831855 * blk.camFrac.w / TIME_TORUS;
    float qx = 6.2831855 * q.x / 4.0, qz = 6.2831855 * q.y / 4.0;
    float u = qx + 1.5 * sin(qz + float(CAUSTIC_CYCLES[0]) * t), v = qz + 1.5 * sin(qx - float(CAUSTIC_CYCLES[1]) * t);
    float c1 = 0.5 * (line(u) + line(v));
    float rx = 6.2831855 * (q.x + q.y) / 8.0, rz = 6.2831855 * (q.x - q.y) / 8.0;
    float u2 = rx + 1.5 * sin(rz - float(CAUSTIC_CYCLES[2]) * t), v2 = rz + 1.5 * sin(rx + float(CAUSTIC_CYCLES[3]) * t);
    float c2 = 0.5 * (line(u2) + line(v2));
    return 0.5 * (c1 + c2);
}

float cellHash(vec3 p) {
    vec2 q = torusXZ(p);
    return float(hashCell(uvec2(uint(int(floor(q.x * CELLS))) & 1023u, uint(int(floor(q.y * CELLS))) & 1023u)) & 0xFFFFu) / 65535.0;
}

vec3 underWater(ivec2 px, vec2 ndc, bool water, uint t, vec4 ct) {
    float zs = vulkrowStdDepth(texelFetch(depthSurf, px, 0).r);
    vec3 base = ct.rgb;
    if (zs >= 1.0) return blk.fogColor.rgb; // nothing there: all fog
    vec4 hs = pc.invViewProj * vec4(ndc, zs, 1.0);
    vec3 p = hs.xyz / hs.w;
    float dist = length(p);
    if (water) {
        float c = -dot(p, gbcTranslucentNormal(t)) / dist;
        float tir = c >= COS_CRITICAL ? fresnelOf((c - COS_CRITICAL) / (1.0 - COS_CRITICAL)) : 1.0;
        base = mix(ct.rgb, blk.fogColor.rgb * 0.6, tir);
    } else {
        float day = smoothstep(-0.10, 0.30, blk.sun.y);
        float g = blk.look2.z * caustic(p) * day * (1.0 - blk.sun.w);
        base = min(ct.rgb * (1.0 + g), vec3(1.0));
    }
    return mix(blk.fogColor.rgb, base, exp(-blk.absorb.rgb * dist));
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    uint t = texelFetch(trans, px, 0).r;
    uint mat = gbcTranslucentMaterial(t);
    bool water = t != 0u && (waterSet.w[mat >> 5] & (1u << (mat & 31u))) != 0u;
    vec2 ndc = gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0;
    if (blk.camBlock.w != 0) { // camera under water, every pixel
        vec4 ct = texelFetch(colorTrans, px, 0);
        fragColor = vec4(clamp(underWater(px, ndc, water, t, ct), 0.0, 1.0), ct.a);
        return;
    }
    if (!water) discard;
    float zs = vulkrowStdDepth(texelFetch(depthSurf, px, 0).r), zf = vulkrowStdDepth(texelFetch(depthFloor, px, 0).r);
    if (zf < zs) discard; // something opaque in front of the recorded surface: not this pixel's water
    vec4 hs = pc.invViewProj * vec4(ndc, zs, 1.0);
    vec3 ps = hs.xyz / hs.w;
    float dist = length(ps);
    vec3 v = ps / dist;
    vec3 n = gbcTranslucentNormal(t);
    float opacity = 1.0, causticGain = 0.0, foam = 0.0;
    if (zf < 1.0) {
        vec4 hf = pc.invViewProj * vec4(ndc, zf, 1.0);
        vec3 pf = hf.xyz / hf.w;
        opacity = 1.0 - (1.0 - blk.look.x) * exp(-blk.look.y * max(length(pf) - dist, 0.0));
        float depthV = max(ps.y - pf.y, 0.0);
        float day = smoothstep(-0.10, 0.30, blk.sun.y);
        causticGain = blk.look2.z * caustic(pf) * day * (1.0 - blk.sun.w) * exp(-0.15 * depthV);
        if (n.y > 0.9) {
            float th = blk.look2.x * (0.6 + 0.8 * cellHash(ps));
            float q = clamp(1.0 - depthV / th, 0.0, 1.0);
            foam = q * q * blk.look2.y;
        }
    }
    vec3 nn = n.y > 0.9 ? waveNormal(ps) : n;
    float vn = dot(v, nn);
    vec3 r = v - 2.0 * vn * nn;
    r.y = abs(r.y);
    float fr = fresnelOf(-vn) * blk.tint.w * (0.5 + 0.5 * max(n.y, 0.0)) * (1.0 - foam);
    vec3 refl = reflection(r);
    float fog = fogFactor(fogDist(ps));
    vec3 co = texelFetch(colorOpaque, px, 0).rgb;
    vec4 ct = texelFetch(colorTrans, px, 0);
    vec3 w = clamp((ct.rgb - co * (1.0 - VANILLA_ALPHA)) / VANILLA_ALPHA, 0.0, 1.0);
    float lw = clamp(2.5 * dot(w, vec3(0.2126, 0.7152, 0.0722)), 0.05, 1.0);
    vec3 s = min(w * blk.tint.rgb, vec3(1.0));
    vec3 c = min(co * (1.0 + causticGain), vec3(1.0));
    vec3 body = mix(mix(c, s, opacity), FOAM * lw, foam);
    vec3 rf = mix(refl, blk.fogColor.rgb, fog);
    fragColor = vec4(clamp(mix(body, rf, fr), 0.0, 1.0), ct.a);
}
