#version 450

#include "light.glsl"
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    float AlphaCutout;
    float MipClamp;   // -(world texture LOD bias) in the alpha-tested pass (0.5), else 0; cancels the sampler bias for foliage edges
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in float vertexDistance;
#if defined(VULKROW_VOXEL_SPRITES) || defined(VULKROW_GBUFFER)
layout(location = 3) flat in uint spriteFlag;
#endif

layout(location = 0) out vec4 fragColor;
#ifdef VULKROW_GBUFFER
// No-RT G-buffer variant: fragColor above is computed EXACTLY as in the forward shader (Off identical), the G-buffer
// texel (include/gbuffer.glsl) goes to attachment 1. Materials (dev.elemore.vulkrow.material, uploaded by deferred.MaterialGpu):
// Sampler3 = material id per atlas cell (R16_UINT), Sampler5 = LabPBR _s plane, Sampler6 = LabPBR _n plane (atlas layout,
// mipmapped like the atlas). 1x1 neutral stand-ins until the first atlas stitch.
#include "gbuffer.glsl"
layout(location = 4) in vec4 gbTint;
layout(location = 5) in vec2 gbLevels;
layout(location = 6) in vec3 gbPos;
#ifdef VULKROW_GB_COMPACT
// compact layout (gbuffer.glsl): three R32_UINT words; PBR off, so no _n plane read (shading normal = geometric);
// the _s plane still gives the emissive flag (vanilla heuristics write per-texel emission there)
layout(location = 1) out uint gbOut0;
layout(location = 2) out uint gbOut1;
layout(location = 3) out uint gbOut2;
#else
layout(location = 1) out uvec4 gbOut;
#endif
layout(binding = 4) uniform usampler2D Sampler3;
layout(binding = 5) uniform sampler2D Sampler5;
layout(binding = 6) uniform sampler2D Sampler6;
#endif

void main() {
#ifdef VULKROW_GBUFFER
    // before any discard: implicit derivatives need the whole quad. Geometric normal of the flat terrain quad, turned to the
    // camera (exact for flat quads; the 16-byte vertex has no normal)
    vec3 gbN = normalize(cross(dFdx(gbPos), dFdy(gbPos)));
    if (dot(gbN, gbPos) > 0.0)
        gbN = -gbN;
    vec4 gbSpec = texture(Sampler5, texCoord0);
#ifndef VULKROW_GB_COMPACT
    vec4 gbNrm = texture(Sampler6, texCoord0);
#endif
#endif
    vec4 color = texture(Sampler0, texCoord0);
    // leaves, grass and fences share this pass with stone (uniqueOpaqueLayer): a texel that is not fully opaque is an alpha edge,
    // sampled again at the unbiased LOD so the negative upscaler bias does not make foliage edges shimmer
    if (MipClamp != 0.0 && color.a < 0.999)
        color = texture(Sampler0, texCoord0, MipClamp);
#ifdef VULKROW_GBUFFER
    const vec4 gbTex = color;
#endif
    color *= vertexColor;
    // Fast leaves are meshed with vertex alpha 1/255 (dev.elemore.vulkrow.apiimpl.FastLeaves): opaque, holes show their colour
    // only exactly alpha byte 1, and only in alpha-tested layers (AlphaCutout > 0): alpha 0 quads stay invisible, translucent ones untouched
    if (AlphaCutout > 0.0 && vertexColor.a > 0.5 / 255.0 && vertexColor.a < 1.5 / 255.0)
        color.a = 1.0;
    if (color.a < AlphaCutout) {
        discard;
    }
    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
#ifdef VULKROW_GBUFFER
    {
        vec3 albedo = clamp(gbTex.rgb * gbTint.rgb, 0.0, 1.0); // what the forward path multiplies by the lightmap light
        // the emissive flag from the texel's own base-level _s alpha (LabPBR: 255 = none). The filtered, mipmapped
        // sample bled a neighbouring sprite's emission into grass at distance and at sprite edges (LINEAR between 255 and an
        // emitter's code reads as strong emission), which the lit path then made glow
        ivec2 gbSs = textureSize(Sampler5, 0);
        bool gbEmissive = texelFetch(Sampler5, clamp(ivec2(texCoord0 * vec2(gbSs)), ivec2(0), gbSs - 1), 0).a < 254.5 / 255.0;
        bool axis = gbSnapAxis(gbN);
#ifdef VULKROW_GB_COMPACT
        uint mat = texelFetch(Sampler3, ivec2(texCoord0 * vec2(textureSize(Sampler3, 0))), 0).r;
        uint flags = GB_VALID | (spriteFlag != 0u ? GB_SPRITE : 0u) | (axis ? GB_AXIS : 0u) | (gbEmissive ? GB_EMISSIVE : 0u);
        uvec3 w = gbcPackOpaque(gbN, albedo, gbLevels.x, gbLevels.y, mat, flags, 0u);
        gbOut0 = w.x;
        gbOut1 = w.y;
        gbOut2 = w.z;
#else
        vec3 ns = gbN;
        if (axis) { // LabPBR 1.3 _n: rg = tangent-space xy (OpenGL, +g = texture up), z reconstructed; byte 128 = 0 exactly
            vec2 xy = clamp((round(gbNrm.rg * 255.0) - 128.0) / 127.0, -1.0, 1.0);
            ns = normalize(gbCubeTbn(gbN) * vec3(xy, sqrt(max(0.0, 1.0 - dot(xy, xy)))));
        }
        uint mat = texelFetch(Sampler3, ivec2(texCoord0 * vec2(textureSize(Sampler3, 0))), 0).r;
        uint flags = GB_VALID | (spriteFlag != 0u ? GB_SPRITE : 0u) | (axis ? GB_AXIS : 0u) | (gbEmissive ? GB_EMISSIVE : 0u);
        gbOut = gbPackOpaque(ns, gbN, albedo, 1.0 - gbSpec.r, gbLevels.x, gbLevels.y, mat, flags, gbU8(gbSpec.g));
#endif
    }
#endif
#ifdef VULKROW_VOXEL_SPRITES
    // alpha byte 1 marks an animated-sprite fragment for the
    // opaque copy the velocity pass reads (F_SPRITE); a natural alpha byte of 1 moves to 2. RGB is untouched; the world colour's
    // alpha is not read by FSR (rgb only, output alpha 1) nor by the opaque-pass blend modes. Twin: VoxelMask.terrainAlpha.
    fragColor.a = spriteFlag != 0u ? 1.0 / 255.0 : (abs(fragColor.a * 255.0 - 1.0) <= 0.501 ? 2.0 / 255.0 : fragColor.a); // a tie at 0.5 / 1.5 may round to 1
#endif
}
