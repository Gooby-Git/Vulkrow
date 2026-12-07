#version 450
// SPDX-License-Identifier: LGPL-3.0-only
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT storm fog + lightning flash), WORLD_END (after weather, before the
// hand) over the main colour, from copies of the colour and depth made right before. Drawn only while a storm or a flash
// is on (the frame block's amounts are computed on the CPU, Java twin dev.elemore.vulkrow.nav.water.StormModel).
// The storm fog is Navidson NvStormFog (lib/navidson/weather.glsl, owner-written, licensed to Vulkrow by its owner;
// NOTICE): exponential storm fog by distance, the blizzard's own fog solid at its distance, sky pixels at the pack's
// skyAmount, and light brighter than the fog glowing through it. Modified for Vulkrow: per-frame terms precomputed on the CPU
// (StormModel), display-space colours. The flash is Vulkrow's own (vanilla's sky flash amount).
#include "vk/gbuffer.glsl"

layout(std430, set = 0, binding = 0) readonly buffer Storm {
    vec4 s0;   // x storm amount (NvStormAmount), y density per block, z blizzard (blizzardHere x snowy), w snowy
    vec4 fogC; // rgb display fog colour (NvStormFogColor), w flash 0..1
    vec4 bz;   // x blizzard solid distance, y steepness, z 1 / (1 - exp(-steepness)), w 1 = storm fog on
} st;
layout(set = 0, binding = 1) uniform sampler2D color;   // main colour copy (now)
layout(set = 0, binding = 2) uniform sampler2D depth;   // main depth copy (now)
layout(set = 0, binding = 3) uniform usampler2D gbuf;   // compact w0: flags
layout(set = 0, binding = 4) uniform usampler2D gbuf1;  // compact w1: sky light

layout(push_constant) uniform P {
    mat4 invViewProj;
    vec4 size;
} pc;

layout(location = 0) out vec4 fragColor;

const float LIGHT_REACH = 4.0, LIGHT_GLOW = 1.50, BLIZZARD_DISTANCE = 128.0, SKY_DIST = 100000.0, FLASH_TERRAIN = 1.5;
const vec3 FLASH_SKY = vec3(0.8, 0.8, 1.0);

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    vec4 c = texelFetch(color, px, 0);
    float z = vulkrowStdDepth(texelFetch(depth, px, 0).r);
    vec2 ndc = gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0;
    vec4 a = pc.invViewProj * vec4(ndc, z >= 1.0 ? 0.0 : z, 1.0);
    vec4 b = pc.invViewProj * vec4(ndc, 1.0, 1.0);
    bool sky = z >= 1.0;
    vec3 v = normalize(b.xyz / b.w - (sky ? a.xyz / a.w : vec3(0.0)));
    float l = sky ? SKY_DIST : length(a.xyz / a.w);
    float skyAmount = sky ? mix(1.0, 0.82 + 0.12 * st.s0.w, max(v.y, 0.0)) : 0.0;
    vec3 o = c.rgb;
    if (st.bz.w > 0.5) {
        float storm = st.s0.x, density = st.s0.y, blizzard = st.s0.z;
        float fog = 1.0 - exp(-density * l);
        fog = mix(fog, 1.0, skyAmount) * mix(0.97, 0.995, st.s0.w);
        float bx = min(l / st.bz.x, 1.0);
        float bfog = (1.0 - exp(-st.bz.y * bx)) * st.bz.z;
        fog = mix(fog, max(bfog, skyAmount), blizzard) * min(storm, 1.0);
        float through = mix(exp(-density * l / LIGHT_REACH), exp(-1.6 * l / BLIZZARD_DISTANCE), blizzard) - (1.0 - fog);
        float gk = max(through, 0.0) * LIGHT_GLOW * (1.0 + blizzard) * min(storm, 1.0) * (1.0 - skyAmount);
        vec3 glow = max(o - st.fogC.rgb * mix(1.5, 1.0, blizzard) - 0.03, vec3(0.0)) * gk;
        o = clamp(mix(o, st.fogC.rgb, fog) + glow, 0.0, 1.0);
    }
    float flash = st.fogC.w;
    if (flash > 0.0) {
        if (sky) o = min(mix(o, FLASH_SKY, flash), vec3(1.0));
        else {
            uint w0 = texelFetch(gbuf, px, 0).r;
            float lit = (gbcFlags(w0) & GB_VALID) != 0u ? smoothstep(0.5, 1.0, gbcSkyLight(texelFetch(gbuf1, px, 0).r)) : 0.0;
            o = min(o * (1.0 + FLASH_TERRAIN * flash * lit), vec3(1.0));
        }
    }
    fragColor = vec4(o, c.a);
}
