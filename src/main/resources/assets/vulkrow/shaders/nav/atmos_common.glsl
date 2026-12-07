// the No-RT atmosphere on the WIDE binding (nav.atmos.AtmosChain; CPU twin nav.atmos.AtmosMarchModel over
// nav.atmos.AtmosModel, the oracle's twin). One std140 block per frame slot. The model is
// (deferred/atmos_apply.frag) term for term: light shafts through the shadow maps (shadow-map-marched single scattering,
// Mitchell 2004 / Wronski 2014; own formulation), coloured light fog from the light volume (own), the
// height fog (rt/height_fog.glsl), Nether / End haze (own), Navidson's
// NvFogWall. New here: the cascades are ShadowChain's (camera-relative sampling matrices, standard depth LESS
// cleared to 1, no Navidson distortion) and an optional aerial perspective: the distance fogs take the composed sky's colour
// in the view direction (sky octa map, the same horizon band as sky.compose, so the horizon stays seamless).
#include "nav_wide.glsl"
#include "rt/height_fog.glsl"

layout(std140, set = 0, binding = 4) uniform AtmosBlock {
    mat4 invViewProj;   // ndc (depth 0..1) -> camera-relative world
    mat4 cascade[4];    // camera-relative world (this frame) -> shadow clip (x, y -1..1, z 0..1)
    vec4 cinfo[4];      // x texel (blocks), y depth range (blocks per unit z), z far split (view distance), w compare bias (z units)
    vec4 camFrac;       // xyz camera - floor(camera), w time (s)
    ivec4 camBlock;     // xyz floor(camera), w dimension (0 overworld, 1 nether, 2 end)
    ivec4 cs;           // xyz light volume camera section, w flags (1 shafts, 2 volume)
    vec4 fogC;          // rgb display fog colour, w height-fog opacity
    vec4 hfog0;         // x base altitude, y thickness, z density, w start distance
    vec4 hfog1;         // x patchiness, y far-haze amount, z far-haze distance, w weather response
    vec4 wall;          // x fog wall distance (0 = off), y softness fraction
    vec4 dimFog;        // x extinction per block, y height H, z opacity cap (0 = off), w layer base y
    vec4 dimC;          // rgb nether / end haze colour
    vec4 shaft;         // x strength, y scattering per block, z range (blocks), w HG g
    vec4 shaftC;        // rgb light colour (display), w extinction per block
    vec4 lfog;          // x strength, y range (blocks), z scattering per block, w level exponent
    vec4 steps;         // x shaft steps, y light fog steps, z dither offset
    vec4 light;         // xyz unit vector toward the light, w cascades (0 = none)
    vec4 viewFwd;       // xyz unit view direction, w the depth of the sky (1 standard, 0 reversed)
    vec4 size;          // render w, h; half w, h
    vec4 skyMix;        // x aerial perspective 0..1, y sky.compose's horizon band, z sky.compose's fog strength
} A;

const int ATMOS_MAX_STEPS = 32;
const int ATMOS_F_SHADOWS = 1, ATMOS_F_VOLUME = 2;

bool atmosSky(float z) {
    return A.viewFwd.w > 0.5 ? z >= 1.0 : z <= 0.0;
}

// camera-relative world position of the centre of render pixel q at depth z
vec3 atmosWorld(ivec2 q, float z) {
    vec2 ndc = (vec2(q) + 0.5) * 2.0 / A.size.xy - 1.0;
    vec4 w = A.invViewProj * vec4(ndc, z, 1.0);
    return w.xyz / w.w;
}

// view distance used by the bilateral upsample (the sky far beyond any surface)
float atmosDist(ivec2 q) {
    float z = texelFetch(navW[0], q, 0).r;
    return atmosSky(z) ? 1e5 : length(atmosWorld(q, z));
}
