// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Originally Vista, by the same author.
// Fragment half of the LOD textures (gradients are fragment-only); facetex.glsl holds the tables.
#include "facetex.glsl"
uniform sampler2D atlas;
uniform float mipBias; // log2(render / display) under the temporal upscaler (a display pixel's footprint), else 0

// Block-space coordinates on a face, v pointing down the texture like Minecraft's own faces.
vec2 faceUV(uint dir, vec3 w) {
    if (dir == 3u) return vec2(w.x, w.z);
    if (dir == 2u) return vec2(w.x, -w.z);
    if (dir == 0u) return vec2(w.z, -w.y);
    if (dir == 1u) return vec2(-w.z, -w.y);
    if (dir == 4u) return vec2(-w.x, -w.y);
    return vec2(w.x, -w.y);
}

// The mip level comes from the footprint, and the sample is clamped half a texel (at that level) inside the sprite:
// the atlas packs sprites edge to edge, so plain mipmapping far away bled the neighbouring sprites into every block
// edge. Once a whole block is under about a pixel, the sprite's last mip (its average) takes over, without shimmer.
// an animated sprite (water, lava, magma, prismarine, sea lantern...; `still` = FaceTex second entry .w bit 1)
// changes in the live atlas every animation frame, its mips included, so the far fade target above and the coarse mips
// pulsed at the horizon. Such a face fades to `stillColour` (Materials: the average over all its animation frames, fixed
// per atlas load) instead, from 8 pixels per block (the animated near look) to 2 (still): no switch line, no far pulse.
vec4 spriteSample(uint origin, vec2 size, vec2 uv, bool still, vec3 stillColour) {
    vec2 o = vec2(float(origin & 0xFFFFu), float(origin >> 16u)) / 65535.0;
    vec2 ts = vec2(textureSize(atlas, 0));
    vec2 gx = dFdx(uv) * size * ts, gy = dFdy(uv) * size * ts;
    float rho2 = max(dot(gx, gx), dot(gy, gy)); // texels per pixel, squared
    // footprint of a DISPLAY pixel under the upscaler (bias < 0: finer mip, later fade to the average), the mip the
    // native-resolution image would choose; bias 0 skips it, so without an upscaler the result is unchanged bit for bit
    if (mipBias != 0.0) rho2 *= exp2(2.0 * mipBias);
    float blocksPerPixel = sqrt(rho2) / max(size.x * ts.x, 1.0);
    float stillFade = still ? smoothstep(0.125, 0.5, blocksPerPixel) : 0.0;
    if (stillFade >= 1.0) return vec4(stillColour, 1.0); // explicit-LOD fetches below: no derivatives after this branch
    float maxLod = float(textureQueryLevels(atlas) - 1);
    float lod = clamp(0.5 * log2(max(rho2, 1e-8)) - 0.25, 0.0, maxLod);
    vec2 h = 0.5 * exp2(lod) / ts;
    vec4 c = textureLod(atlas, clamp(o + fract(uv) * size, o + h, o + size - h), lod);
    if (still) return stillFade > 0.0 ? mix(c, vec4(stillColour, 1.0), stillFade) : c;
    float fade = smoothstep(0.5, 1.0, blocksPerPixel);
    if (fade > 0.0) c = mix(c, textureLod(atlas, o + size * 0.5, maxLod), fade);
    return c;
}

// A coarse cell (2-16 blocks tall) with a cap side (grass, snowy grass, podzol, ...): the side texture only on the
// cell's top block, the block's underside (dirt) below it. Materials flags these faces (FaceTex second entry .w bit 0).
uint capDir(uint block, uint dir, vec3 world, uint level) {
    if (level == 0u || dir == 2u || dir == 3u) return dir;
    if ((faceTex[(block * 6u + dir) * 2u + 1u].w & 1u) == 0u) return dir;
    float cs = float(1u << level);
    return cs - mod(world.y, cs) > 1.0 ? 2u : dir;
}

// world: position with any whole-block offset (kept small for precision); tint: the biome or fixed tint colour.
vec3 faceAlbedo(uint block, uint dir, vec3 world, vec3 tint, bool leaves, uint level) {
    vec2 uv = faceUV(dir, world); // the face's own orientation, whichever texture it shows
    dir = capDir(block, dir, world, level);
    uint i = (block * 6u + dir) * 2u;
    uvec4 a = faceTex[i];
    vec3 avg = unpackUnorm4x8(faceTex[i + 1u].y).rgb;
    if (a.y == 0u) return avg;
    vec2 size = vec2(float(a.y & 0x7FFFu), float((a.y >> 15u) & 0x7FFFu)) / 65535.0;
    vec4 t = spriteSample(a.x, size, uv, (faceTex[i + 1u].w & 2u) != 0u, avg);
    vec3 col = t.a < 0.999 ? mix(avg, t.rgb, t.a) : t.rgb; // see-through texels (leaves, glass): their average colour
    if ((a.y & 0x40000000u) != 0u) col *= tint;
    if ((a.y & 0x80000000u) != 0u) {
        vec2 os = vec2(float(a.w & 0xFFFFu), float(a.w >> 16u)) / 65535.0;
        vec4 o = spriteSample(a.z, os, uv, false, vec3(0.0));
        col = mix(col, o.rgb * tint, o.a);
    }
    return col;
}

