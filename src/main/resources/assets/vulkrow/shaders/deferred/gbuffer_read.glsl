// the deferred readers' G-buffer fetches (shadow_apply.frag, gbview.frag), for either layout of vk/gbuffer.glsl:
// the wide texel (RGBA32UI, the LabPBR permutation) or, with VULKROW_GB_COMPACT, the three R32_UINT words of the compact
// layout. The includer declares, before including this file: usampler2D gbuf (wide texel, or compact w0) and, compact
// only, gbuf1 (w1) and gbuf2 (w2). Each accessor reads only the words it needs (identical fetches are merged by the
// compiler), so a reader that discards on the flags never touches w1 / w2 for those pixels.
// Without LabPBR (the compact case) the shading normal IS the geometric one: both accessors return it.

#ifdef VULKROW_GB_COMPACT
uint gbFlagsAt(ivec2 px) { return gbcFlags(texelFetch(gbuf, px, 0).r); }
vec3 gbGeoNormalAt(ivec2 px) { return gbcNormal(texelFetch(gbuf, px, 0).r); }
vec3 gbShadingNormalAt(ivec2 px) { return gbcNormal(texelFetch(gbuf, px, 0).r); }
vec3 gbAlbedoAt(ivec2 px) { return gbcAlbedo(texelFetch(gbuf1, px, 0).r); }
vec2 gbLightAt(ivec2 px) { return vec2(gbcBlockLight(texelFetch(gbuf2, px, 0).r), gbcSkyLight(texelFetch(gbuf1, px, 0).r)); }
uint gbMaterialAt(ivec2 px) { return gbcMaterial(texelFetch(gbuf2, px, 0).r); }
#else
uint gbFlagsAt(ivec2 px) { return gbFlags(texelFetch(gbuf, px, 0)); }
vec3 gbGeoNormalAt(ivec2 px) { return gbGeoNormal(texelFetch(gbuf, px, 0)); }
vec3 gbShadingNormalAt(ivec2 px) { return gbShadingNormal(texelFetch(gbuf, px, 0)); }
vec3 gbAlbedoAt(ivec2 px) { return gbAlbedo(texelFetch(gbuf, px, 0)); }
vec2 gbLightAt(ivec2 px) { return gbLight(texelFetch(gbuf, px, 0)); }
uint gbMaterialAt(ivec2 px) { return gbMaterial(texelFetch(gbuf, px, 0)); }
#endif
