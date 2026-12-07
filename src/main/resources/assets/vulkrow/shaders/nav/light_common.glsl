// shared parts of the world-light graph passes (light.resolve, gi.trace, gi.filter) on the WIDE binding.
// CPU twin: nav.light.ResolveModel. The parameter block layout is LightChain.Params (std140, 480 B).
#include "nav_wide.glsl"

layout(std140, set = 0, binding = 4) uniform LightBlock {
    mat4 invViewProj;  // ndc (depth 0..1) -> camera-relative world
    mat4 viewProj;     // camera-relative world -> clip
    mat4 prevViewProj; // camera-relative world (this frame's origin) -> last frame's clip
    ivec4 camBlock;    // xyz floor(camera)
    vec4 camFrac;      // xyz camera - floor(camera)
    ivec4 cs;          // xyz the light volume's camera section
    vec4 sunDir;       // xyz unit vector toward the sun (or moon), w 0
    vec4 sunE;         // rgb direct irradiance of the sun / moon (scene-referred H units)
    vec4 skyE;         // rgb sky ambient irradiance at sky light 15, w the open-shade bounce share
    vec4 blockE;       // rgb vanilla's warm block-light colour (max 1), w block-light intensity
    vec4 look;         // x hue saturation, y GI strength, z emissive gain, w AO strength
    vec4 size;         // render w, h; gi w, h
    vec4 giP;          // x ray length (blocks), y bounce albedo of a miss, z temporal alpha, w thickness (blocks)
    vec4 frame;        // x frame index, y 1 = history valid, z the scene depth of the sky (1 standard, 0 reversed), w 1 = tinted mask
    vec4 curve[4];     // block-light energy per level 0..15
    vec4 water0;       // xyz extinction per block (absorption + scattering), w wave strength (0 = flat)
    vec4 water1;       // rgb single-scattering albedo of the water body, w F0
    vec4 water2;       // x seconds on the 600 s torus, y SSR max distance (blocks), z SSR thickness (blocks), w SSR max steps
} L;

const uint GB_VALID = 1u, GB_EMISSIVE = 32u;

// the light volume (addressing as deferred/light_volume.glsl, buffers navWB[0] = words, navWB[1] = tags)
const uint LV_VALID = 0x80000000u, LV_COORDS = 0x3FFFFFFFu;
uint lvTagOf(ivec3 s) { return (uint(s.x) & 2047u) | ((uint(s.y) & 255u) << 11) | ((uint(s.z) & 2047u) << 19); }
uint lvSlot(ivec3 s) { uvec3 q = uvec3(s & ivec3(7)); return (q.y * 8u + q.z) * 8u + q.x; }
int lvLookup(ivec3 b) {
    ivec3 s = b >> 4;
    if (any(lessThan(s, L.cs.xyz - 4)) || any(greaterThanEqual(s, L.cs.xyz + 4))) return -1;
    uint t = navWB[1].w[lvSlot(s)];
    if ((t & LV_VALID) == 0u || (t & LV_COORDS) != lvTagOf(s)) return -1;
    ivec3 l = b & ivec3(15);
    return int(lvSlot(s) * 4096u + uint(l.y * 256 + l.z * 16 + l.x));
}

float curveAt(float le) {
    float c = clamp(le, 0.0, 15.0);
    int i = min(int(c), 14);
    float f = c - float(i);
    return mix(L.curve[i >> 2][i & 3], L.curve[(i + 1) >> 2][(i + 1) & 3], f);
}

float maxc(vec3 c) { return max(c.r, max(c.g, c.b)); }

// the open-sky ambient at a surface: the sky dome (0.6 + 0.4 N.y) plus the far-field ground bounce (the sunlit
// ground beyond the 6-block screen-space GI, albedo GROUND_ALBEDO, seen by the lower hemisphere: 0.5 - 0.5 N.y), both x sky^2
// x ao. CPU twins: nav.light.ResolveModel.ambient, nav.NortModel.entityScale.
// open-shade bounce: the sunlit surroundings above the horizon (walls, slopes, trees beyond the screen-space GI)
// light what stands in open shade: skyE.w x the horizontal sun irradiance from a band near the horizon, so walls see most of
// it: weight (1 - 0.4 max(N.y, 0)) (1 + min(N.y, 0)) (walls 1, tops 0.6, undersides 0), gated by sky visibility
// smoothstep(0.6, 1.0, sky) (sky light 9..15: nothing in caves or deep under cover) x ao. Bound: environment albedo ~0.3 x the
// sunlit share of the upper hemisphere <= 1/3 -> skyE.w <= 0.1.
const float GROUND_ALBEDO = 0.25;
vec3 ambientE(float sky, float ao, vec3 n) {
    return (L.skyE.rgb * (0.6 + 0.4 * n.y) + GROUND_ALBEDO * (L.sunE.rgb * max(L.sunDir.y, 0.0) + L.skyE.rgb) * (0.5 - 0.5 * n.y)) * (sky * sky * ao)
         + L.skyE.w * L.sunE.rgb * max(L.sunDir.y, 0.0) * (1.0 - 0.4 * max(n.y, 0.0)) * (1.0 + min(n.y, 0.0)) * (smoothstep(0.6, 1.0, sky) * ao);
}

// hue weights (energy at the effective level, LightModel.HUE_WEIGHT; light adds as energy where pools meet)
const uint LV_HUE_W[38] = uint[](1u, 85u, 170u, 310u, 450u, 885u, 1320u, 2400u, 3480u, 5615u, 7750u, 11150u, 14550u, 20255u,
    25960u, 36830u, 47700u, 63850u, 80000u, 90000u, 100000u, 107500u, 115000u, 121500u, 128000u, 133000u, 138000u, 141500u,
    145000u, 147500u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u, 150000u);
uint lvHueWeight(uint level16, uint code) { return LV_HUE_W[clamp(int(level16 >> 4) * 2 + int(code) - 8, 0, 37)]; }

// the volume at a camera-relative point, as the volume sampler without pixel cells: smooth trilinear level over the uploaded
// voxels (normalised by their weights: no fade toward unuploaded slots), hue and boost weighted by energy.
// rgb hue (max 1), a level 0..1; boost = the emitters' sub-level boost in levels (LitModel.boostLevels)
vec4 volumeAt(vec3 rel, out float boost) {
    boost = 0.0;
    vec3 f = L.camFrac.xyz + rel;
    ivec3 base = L.camBlock.xyz + ivec3(floor(f));
    vec3 t = fract(f) - 0.5;
    ivec3 o = ivec3(lessThan(t, vec3(0.0)));
    ivec3 b0 = base - o;
    vec3 w1 = t + vec3(o);
    vec3 hue = vec3(0.0);
    float lsum = 0.0, wsum = 0.0, hsum = 0.0, bsum = 0.0;
    for (int i = 0; i < 8; i++) {
        ivec3 c = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        int n = lvLookup(b0 + c);
        if (n < 0) continue;
        uint p = navWB[0].w[n];
        vec3 w3 = mix(vec3(1.0) - w1, w1, vec3(c));
        float w = w3.x * w3.y * w3.z;
        lsum += w * float(p & 240u) / 240.0;
        wsum += w;
        float we = (p & 240u) == 0u ? 0.0 : w * float(lvHueWeight(p & 240u, p & 15u));
        hsum += we;
        hue += we * vec3(float((p >> 8) & 255u), float((p >> 16) & 255u), float(p >> 24)) / 255.0;
        bsum += we * float(p & 15u);
    }
    if (lsum <= 1e-5 || hsum <= 0.0) return vec4(0.0);
    boost = (bsum / hsum - 8.0) * 0.5;
    hue /= hsum;
    return vec4(hue / max(maxc(hue), 1e-4), lsum / max(wsum, 1e-5));
}

// light colour of a block-light level `b` (vanilla lightmap) with the volume's light `v` at the surface
vec3 blockTint(float b, vec4 v) {
    vec3 t = L.blockE.rgb;
    if (v.a > 0.0) {
        float w = v.a / max(max(b, v.a), 1e-5);
        t = mix(t, mix(t, v.rgb, L.look.x), w);
    }
    return t / max(maxc(t), 1e-4);
}

vec3 unoct12(uint v) {
    vec2 o = clamp((vec2(float(v & 4095u), float((v >> 12) & 4095u)) - 2048.0) / 2047.0, -1.0, 1.0);
    vec3 n = vec3(o, 1.0 - abs(o.x) - abs(o.y));
    if (n.z < 0.0) n.xy = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return normalize(n);
}

vec3 lin3(vec3 s) { return pow(max(s, vec3(0.0)), vec3(2.2)); }

// camera-relative world position of pixel centre p (render res) at depth d
vec3 worldAt(vec2 p, float d) {
    vec2 ndc = (p + 0.5) / L.size.xy * 2.0 - 1.0;
    vec4 w = L.invViewProj * vec4(ndc, d, 1.0);
    return w.xyz / w.w;
}
