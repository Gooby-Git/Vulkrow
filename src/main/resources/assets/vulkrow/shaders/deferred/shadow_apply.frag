#version 450
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT cascaded sun shadows), AFTER_ENTITIES on the main colour, as a DELTA on the forward picture (design):
// nothing is resolved, so Off identity holds and whatever mods drew stays. Two draws of this shader (pc.mode.x):
//  0 SUBTRACT (blend dst - src): pixels whose front surface is the opaque terrain G-buffer texel (depth unchanged since the
//    terrain phase): src = (1 - fog) * albedo * k (1 - vis) * (L(b, s) - L(b, 0)), exactly the light the shadow removes from
//    the forward albedo x lightmap (deferredReplay's closure);
//  1 MULTIPLY (blend dst * src): entities / block entities drawn over the terrain (depth moved nearer), Distant Terrain and
//    anything else without a texel: src = 1 - (1 - fog) k (1 - vis) (L - L0) / L at the texel's light levels when there is
//    one under the entity, else open sky (block 0, sky 15);
//  2 debug view (-Dvulkrow.deferred.view=shadow): visibility, tinted per cascade.
// L = the vanilla lightmap (bilinear at the interpolated levels, as the forward vertex colour), k = the sun or moon share.
// Cascades: ShadowMath.fit (camera-relative, standard depth, no reverse-Z); bias: normal offset + receiver bias +
// the raster slope bias of ShadowRaster; PCF = rotated Poisson taps of 2x2 gathers, bilinear-weighted; PCSS on HIGH.
// with sh.nav.x set, Navidson's one distorted map instead (navVisibility, the default).
// reads the G-buffer through gbuffer_read.glsl: the wide texel, or (VULKROW_GB_COMPACT) the compact words at
// bindings 1, 9, 10 (ShadowPass picks the variant with the layout the terrain wrote).
#include "vk/gbuffer.glsl"

layout(std430, set = 0, binding = 0) readonly buffer Shadow {
    mat4 casc[4];
    vec4 info[4];   // x texel (world), y receiver bias (depth), z depth range (world), w unused
    vec4 light;     // xyz toward the light, w strength k
    vec4 splits;    // far end of cascades 0..3 along the view axis
    vec4 viewFwd;   // xyz unit view direction (camera-relative), w unused
    vec4 fog;       // vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour alpha
    vec4 lodFog;    // x 1 = trace LOD shadows past the maps (Distant Terrain draws), y max trace length (blocks), zw unused
    vec4 params;    // x PCF taps, y PCSS (0/1), z cascade size (texels), w kernel radius (texels)
    vec4 nofs;      // normal offset: base, per tan, tan max (shadow texels), w unused
    vec4 nav;       // x 1 = Navidson's one map (casc[0]), y pixel cells per block (0 = no snap), z distortion bias (0 = none)
    vec4 camFrac;   // xyz camera position mod 1 block (the pixel snap grid is world-aligned), w unused
    mat4 viewProj;  // camera-relative world -> clip of the game camera (contact shadows)
    vec4 contact;   // x strength (0 = off), y ray length (blocks), z thickness (blocks), w max distance of the effect (blocks)
} sh;

layout(set = 0, binding = 1) uniform usampler2D gbuf;     // wide texel, or compact w0
layout(set = 0, binding = 2) uniform sampler2D depth0;   // main depth after the opaque terrain (BEFORE_ENTITIES copy)
layout(set = 0, binding = 3) uniform sampler2D depth1;   // main depth now (AFTER_ENTITIES copy)
layout(set = 0, binding = 4) uniform sampler2D lightmap;
layout(set = 0, binding = 5) uniform sampler2D sm0;
layout(set = 0, binding = 6) uniform sampler2D sm1;
layout(set = 0, binding = 7) uniform sampler2D sm2;
layout(set = 0, binding = 8) uniform sampler2D sm3;
#ifdef VULKROW_GB_COMPACT
layout(set = 0, binding = 9) uniform usampler2D gbuf1;    // compact w1 (albedo, sky light)
layout(set = 0, binding = 10) uniform usampler2D gbuf2;   // compact w2 (material, block light)
#endif
// coloured translucent shadows of cascades 0 and 1 (ShadowRaster translucent pass): rgb = transmission, a = the
// nearest translucent surface's light-space depth (1 = none); after the G-buffer words, so bindings 9, 10 (wide) / 11, 12 (compact)
#ifdef VULKROW_GB_COMPACT
layout(set = 0, binding = 11) uniform sampler2D tint0;
layout(set = 0, binding = 12) uniform sampler2D tint1;
#else
layout(set = 0, binding = 9) uniform sampler2D tint0;
layout(set = 0, binding = 10) uniform sampler2D tint1;
#endif
#include "gbuffer_read.glsl"

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (game projection: clip y up, depth 0..1)
    vec4 size;        // width, height, 1/width, 1/height
    vec4 mode;        // x pass (0 subtract, 1 multiply, 2 view)
} pc;

layout(location = 0) out vec4 fragColor;

const vec2 POISSON[12] = vec2[](
    vec2(-0.326, -0.406), vec2(-0.840, -0.074), vec2(-0.696, 0.457), vec2(-0.203, 0.621),
    vec2(0.962, -0.195), vec2(0.473, -0.480), vec2(0.519, 0.767), vec2(0.185, -0.893),
    vec2(0.507, 0.064), vec2(0.896, 0.412), vec2(-0.322, -0.933), vec2(-0.792, -0.598));

vec4 gather(int c, vec2 uv) {
    if (c == 0) return textureGather(sm0, uv);
    if (c == 1) return textureGather(sm1, uv);
    if (c == 2) return textureGather(sm2, uv);
    return textureGather(sm3, uv);
}

// bilinear-weighted 2x2 comparison around uv: 1 = lit
float tap(int c, vec2 uv, float z) {
    vec4 lit = step(vec4(z), gather(c, uv));
    vec2 f = fract(uv * sh.params.z - 0.5);
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}

float pcf(int c, vec2 uv, float z, float radiusTexels, mat2 rot) {
    int n = clamp(int(sh.params.x), 1, 12); // bounded by POISSON
    float s = 0.0;
    for (int i = 0; i < n; i++)
        s += tap(c, uv + rot * POISSON[i] * (radiusTexels / sh.params.z), z);
    return s / float(n);
}

// PCSS: mean blocker depth in a search disc, penumbra from the receiver-blocker distance (sun disc ~0.02 rad)
float pcss(int c, vec2 uv, float z, mat2 rot) {
    float search = clamp(0.6 / sh.info[c].x, 1.5, 12.0);
    float sum = 0.0, cnt = 0.0;
    for (int i = 0; i < 8; i++) {
        vec4 d = gather(c, uv + rot * POISSON[i] * (search / sh.params.z));
        vec4 b = step(d, vec4(z) - 1e-6); // d < z: blocker
        sum += dot(d, b);
        cnt += b.x + b.y + b.z + b.w;
    }
    if (cnt < 0.5) return 1.0;
    float blocker = sum / cnt;
    float penumbraWorld = max(0.0, z - blocker) * sh.info[c].z * 0.02;
    return pcf(c, uv, z, clamp(penumbraWorld / sh.info[c].x, 1.0, 8.0), rot);
}

float normalOffset(float texel, float nDotL) {
    float c = clamp(abs(nDotL), 1e-3, 1.0);
    float t = min(sh.nofs.z, sqrt(1.0 - c * c) / c);
    return texel * (sh.nofs.x + sh.nofs.y * t);
}

// visibility of camera-relative pos with normal n; -1 in cascade when outside every cascade
// Navidson's shadow (the shipped default): one map around the camera (Iris' shadow camera), the radial distortion
// xy / (|xy| b + 1 - b) Navidson draws it with, and PIXELATED_SHADOWS: the lookup point of an axis face snapped to the
// centre of its texel cell (8 cells per block at PIXEL_SCALE 2) on the world grid, so shadow edges follow the block texels.
float navVisibility(vec3 pos, vec3 n, bool closedFace, out int cascade) {
    cascade = 0;
    float nDotL = dot(n, sh.light.xyz);
    float faceVis = closedFace ? smoothstep(-0.08, 0.02, nDotL) : 1.0;
    if (faceVis <= 0.0) return 0.0;
    vec3 p = pos;
    if (sh.nav.y > 0.0 && closedFace) {
        vec3 w = p + sh.camFrac.xyz;
        vec3 snapped = (floor(w * sh.nav.y) + 0.5) / sh.nav.y;
        p = mix(snapped, w, step(vec3(0.5), abs(n))) - sh.camFrac.xyz; // the coordinate along the face normal stays
    }
    float b = sh.nav.z;
    vec4 c0 = sh.casc[0] * vec4(p, 1.0);
    float df = length(c0.xy) * b + (1.0 - b);
    float texel = sh.info[0].x * df * df / max(1.0 - b, 1e-3); // local world size of one texel under the distortion
    vec4 lc = sh.casc[0] * vec4(p + n * normalOffset(texel, nDotL), 1.0);
    float r = length(lc.xy);
    if (r >= 1.0 || lc.z <= 0.0 || lc.z >= 1.0) {
        cascade = -1;
        return 1.0;
    }
    vec2 uv = lc.xy / (r * b + (1.0 - b)) * 0.5 + 0.5;
    float a = 6.28318530718 * fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    mat2 rot = mat2(cos(a), sin(a), -sin(a), cos(a));
    float z = lc.z - sh.info[0].y * texel / sh.info[0].x;
    float v = pcf(0, uv, z, sh.params.w, rot);
    return mix(v, 1.0, smoothstep(0.9, 1.0, r)) * faceVis; // fade out at the edge of the map
}

vec3 gTint = vec3(1.0); // transmission of the translucent layers between the receiver and the sun (set by cascadeVis)

// translucent transmission at a receiver (map uv, light depth z): 1 unless a translucent surface lies nearer the light
vec3 tintAt(int c, vec2 uv, float z) {
    vec4 t = c == 0 ? texelFetch(tint0, ivec2(uv * vec2(textureSize(tint0, 0))), 0) : texelFetch(tint1, ivec2(uv * vec2(textureSize(tint1, 0))), 0);
    if (t.a >= 1.0 || z <= t.a + 1.5e-3) return vec3(1.0); // 1.5e-3 = about a third of a block: the half-float depth step
    return t.rgb;
}

// one cascade's visibility of pos (normal offset, receiver bias, PCF or PCSS); inside = false when the lookup leaves the cascade's box
float cascadeVis(int c, vec3 pos, vec3 n, float nDotL, mat2 rot, out bool inside) {
    vec3 q = pos + n * normalOffset(sh.info[c].x, nDotL);
    vec4 lc = sh.casc[c] * vec4(q, 1.0);
    float margin = (sh.params.w + 2.0) / sh.params.z * 2.0;
    inside = !(any(greaterThan(abs(lc.xy), vec2(1.0 - margin))) || lc.z > 1.0);
    if (!inside) return 1.0;
    vec2 uv = lc.xy * 0.5 + 0.5;
    float z = lc.z - sh.info[c].y;
    if (c < 2 && sh.info[c].w > 0.5) gTint = tintAt(c, uv, z);
    return sh.params.y > 0.5 ? pcss(c, uv, z, rot) : pcf(c, uv, z, sh.params.w, rot);
}

// the far BLEND_BAND of cascade c mixes into cascade c + 1 (texel size jumps about 1.6x per cascade: no seam)
const float BLEND_BAND = 0.88;

float visibility(vec3 pos, vec3 n, bool closedFace, out int cascade) {
    gTint = vec3(1.0);
    if (sh.nav.x > 0.5) return navVisibility(pos, n, closedFace, cascade);
    float viewZ = dot(pos, sh.viewFwd.xyz);
    cascade = viewZ < sh.splits.x ? 0 : viewZ < sh.splits.y ? 1 : viewZ < sh.splits.z ? 2 : 3;
    if (viewZ > sh.splits.w) {
        cascade = -1;
        return 1.0;
    }
    float nDotL = dot(n, sh.light.xyz);
    // an axis face turned away from the light: its own block occludes it; faded over ~6 degrees of sun so walls do not
    // flip at noon (the map alone is unreliable at grazing angles)
    float faceVis = closedFace ? smoothstep(-0.08, 0.02, nDotL) : 1.0;
    if (faceVis <= 0.0) return 0.0;
    float a = 6.28318530718 * fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    mat2 rot = mat2(cos(a), sin(a), -sin(a), cos(a));
    for (int c = cascade; c < 4; c++) {
        bool inside;
        float v = cascadeVis(c, pos, n, nDotL, rot, inside);
        if (!inside) continue; // past this cascade's box: next
        cascade = c;
        if (c < 3) {
            float far = sh.splits[c];
            float t = smoothstep(BLEND_BAND * far, far, viewZ);
            if (t > 0.0) {
                bool inside2;
                float v2 = cascadeVis(c + 1, pos, n, nDotL, rot, inside2);
                if (inside2) v = mix(v, v2, t);
            }
        }
        // fade out at the far end (with fewer cascades the last drawn one's split is the far end)
        if (c == 3 || sh.splits[c] >= sh.splits.w) v = mix(v, 1.0, smoothstep(0.85 * sh.splits.w, sh.splits.w, viewZ));
        return v * faceVis;
    }
    cascade = -1;
    return 1.0;
}


// contact shadows: a short screen-space ray from the surface toward the light through the depth after the entities
// (terrain + entities + LODs): blocks the sun behind small detail the maps cannot resolve (grass, plates, frames, torches,
// the hand's tools). Hit = the ray point is behind the visible surface of its pixel by less than the thickness.
const int CONTACT_STEPS = 12;
float contactShadow(vec3 pos, vec3 n, float nDotL, float jitter) {
    float strength = sh.contact.x;
    float dist = length(pos);
    if (strength <= 0.0 || dist > sh.contact.w || nDotL <= 0.0) return 1.0;
    float len = sh.contact.y * (1.0 + dist * 0.02); // a little longer with distance: the pixel covers more world
    vec3 L = sh.light.xyz;
    vec3 start = pos + n * (0.02 + 0.004 * dist);
    float eps = 0.015 + 0.006 * dist;
    float occ = 0.0;
    for (int i = 0; i < CONTACT_STEPS; i++) {
        float t = (float(i) + 0.5 + jitter) / float(CONTACT_STEPS);
        vec3 p = start + L * (len * t * t); // denser near the surface
        vec4 c = sh.viewProj * vec4(p, 1.0);
        if (c.w <= 0.0) break;
        vec3 ndc = c.xyz / c.w;
        if (any(greaterThan(abs(ndc.xy), vec2(1.0)))) break;
        ivec2 q = min(ivec2((ndc.xy * 0.5 + 0.5) * pc.size.xy), ivec2(pc.size.xy) - 1);
        float d = vulkrowStdDepth(texelFetch(depth1, q, 0).r);
        if (d >= 1.0) continue;
        vec4 hp = pc.invViewProj * vec4(ndc.xy, d, 1.0);
        float sceneZ = dot(hp.xyz / hp.w, sh.viewFwd.xyz), rayZ = dot(p, sh.viewFwd.xyz);
        float behind = rayZ - sceneZ;
        if (behind > eps && behind < sh.contact.z + eps) occ = max(occ, 1.0 - t); // closer occluders shade more
    }
    return 1.0 - strength * occ * smoothstep(sh.contact.w, sh.contact.w * 0.6, dist);
}

// Distant Terrain past every shadow map (own): a screen-space march toward the light through the post-entity depth with
// steps that grow with distance (a LOD texel covers many blocks), so far ridges shade the valleys behind them and the shadow
// edge at the end of the last map does not show as a lit band. Occluder = scene depth in front of the ray point by more than
// eps and less than a thickness that grows with distance. Bounded loop.
const int LOD_STEPS = 16;
float lodShadow(vec3 pos, vec3 n, float jitter) {
    float dist = length(pos);
    float len = min(max(0.3 * dist, 24.0), sh.lodFog.y);
    vec3 L = sh.light.xyz;
    vec3 start = pos + n * (0.5 + 0.003 * dist);
    float eps = 0.5 + 0.004 * dist, thick = 6.0 + 0.08 * dist;
    float occ = 0.0;
    for (int i = 0; i < LOD_STEPS; i++) {
        float t = (float(i) + 0.5 + jitter) / float(LOD_STEPS);
        vec3 p = start + L * (len * t * sqrt(t));
        vec4 c = sh.viewProj * vec4(p, 1.0);
        if (c.w <= 0.0) break;
        vec3 ndc = c.xyz / c.w;
        if (any(greaterThan(abs(ndc.xy), vec2(1.0)))) break;
        ivec2 q = min(ivec2((ndc.xy * 0.5 + 0.5) * pc.size.xy), ivec2(pc.size.xy) - 1);
        float d = vulkrowStdDepth(texelFetch(depth1, q, 0).r);
        if (d >= 1.0) continue;
        vec4 hp = pc.invViewProj * vec4(ndc.xy, d, 1.0);
        float behind = dot(p, sh.viewFwd.xyz) - dot(hp.xyz / hp.w, sh.viewFwd.xyz);
        if (behind > eps && behind < thick) {
            occ = 1.0;
            break;
        }
    }
    return 1.0 - occ;
}

float fogFactor(float dist, vec2 se, float alpha) {
    if (dist <= se.x) return 0.0;
    return (dist < se.y ? smoothstep(se.x, se.y, dist) : 1.0) * alpha;
}

vec3 lm(vec2 levels) { // vanilla's terrain lookup, at interpolated levels (whole levels are 16 * L of 256)
    return texture(lightmap, clamp(levels * (15.0 * 16.0 / 256.0), vec2(0.5 / 16.0), vec2(15.5 / 16.0))).rgb;
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float d1 = vulkrowStdDepth(texelFetch(depth1, px, 0).r);
    vec4 hp = pc.invViewProj * vec4(gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0, d1, 1.0);
    vec3 pos = hp.xyz / hp.w;
    vec3 nd = cross(dFdx(pos), dFdy(pos)); // before any discard (whole quads)
    int mode = int(pc.mode.x);
    if (d1 >= 1.0) discard; // sky
    float d0 = vulkrowStdDepth(texelFetch(depth0, px, 0).r);
    uint fl = gbFlagsAt(px);
    bool valid = (fl & GB_VALID) != 0u;
    bool covered = d1 < d0; // something nearer than the terrain was drawn after the terrain phase
    bool terrain = valid && !covered;
    if ((mode == 0 && !terrain) || (mode == 1 && terrain)) discard;
    float k = sh.light.w;
    vec3 n;
    if (terrain) n = gbGeoNormalAt(px);
    else {
        float l = length(nd);
        n = l > 1e-12 ? nd / l : -normalize(pos);
        if (dot(n, pos) > 0.0) n = -n;
    }
    int c;
    float vis = visibility(pos, n, terrain && (fl & GB_AXIS) != 0u, c);
    if (mode == 1 && c < 0 && !terrain && sh.lodFog.x > 0.5 && sh.light.xyz.y > 0.02) { // LODs past the maps
        float jl = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        vis *= lodShadow(pos, n, jl);
    }
    if (mode != 2 && sh.nav.x < 0.5 && vis > 0.02) {
        float jit = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        vis *= contactShadow(pos, n, dot(n, sh.light.xyz), jit);
    }
    if (mode == 2) {
        vec3 tint = c == 0 ? vec3(1.0, 0.75, 0.75) : c == 1 ? vec3(0.75, 1.0, 0.75) : c == 2 ? vec3(0.75, 0.75, 1.0) : c == 3 ? vec3(1.0, 1.0, 0.7) : vec3(0.5);
        fragColor = vec4(vec3(0.15 + 0.85 * vis) * tint * gTint, 1.0);
        return;
    }
    vec3 drop = k * (vec3(1.0) - vec3(vis) * gTint); // per channel, coloured through glass
    if (all(lessThanEqual(drop, vec3(0.0)))) discard;
    vec2 levels = valid ? gbLightAt(px) : vec2(0.0, 1.0);
    vec3 L = lm(levels), L0 = lm(vec2(levels.x, 0.0));
    float dist = sh.fog.z < 0.5 ? length(pos) : max(length(pos.xz), abs(pos.y));
    float f = fogFactor(dist, sh.fog.xy, sh.fog.w);
    // Distant Terrain: with LODs on, the game's terrain fog is already moved out to the LOD fog (lod.render.LodFog), so the
    // same factor holds for LOD pixels; lodFog is the LOD shadow trace
    vec3 sky = max(L - L0, vec3(0.0));
    if (mode == 0) fragColor = vec4((1.0 - f) * gbAlbedoAt(px) * drop * sky, 0.0);
    else fragColor = vec4(vec3(1.0) - (1.0 - f) * drop * clamp(sky / max(L, vec3(1e-3)), 0.0, 1.0), 1.0);
}
