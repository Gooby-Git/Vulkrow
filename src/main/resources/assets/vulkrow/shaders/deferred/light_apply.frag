#version 450
#include "depth/depth_convention.glsl" // world depth reads converted to standard (VULKROW_DEPTH_REVERSED)
// (No-RT coloured block light), AFTER_ENTITIES after the shadow apply, as a DELTA on the forward picture (design):
// on opaque terrain texels (G-buffer valid, depth unchanged since the terrain phase, not emissive) the block-light share of
// the vanilla lightmap, B = L(b, s) - L(0, s), is recoloured by the light volume's hue at the surface:
//   B' = max(B) x I x tint,  tint = mix(B / max(B), hue / max(hue), saturation), renormalised to max 1 (the
//   saturation extrapolates away from VANILLA's warm block colour, not from grey, and the brightest channel is kept: a warm
//   torch stays amber instead of going red, a cool light reads clearly cool against the warm vanilla base)
//   src = (1 - fog) x albedo x (B' - B)
// night: the sky share of the lightmap above vanilla's floor, L0 - L(0, 0), is scaled by blk.night.yzw at full night
// (blk.night.x 0..1 from the sun height): the dark, slightly desaturated moonlit ambient of the reference.
// The scene colour is UNORM (outputs clamp at 0), so the signed delta takes two draws (pc.mode.x): 0 ADD (positive part),
// 1 SUBTRACT (dst - src: the negative part). Hue: the volume (nav.light.LightModel words) half a block along the normal,
// the position snapped to Navidson's pixel cells (PIXELATED_BLOCKLIGHT), level-weighted trilinear over the 8 voxel centres;
// no light in reach = no change. Mode 2: debug view of the hue x level.
// mode 3 = screen-space ambient occlusion as a MULTIPLY factor on the same texels (emissive ones included): four
// samples in the normal's hemisphere (radius blk.heldHue.w blocks (default 1), rotation from a hash of the pixel cell, PIXELATED_AO: in-plane snap),
// each projected into the terrain depth copy and counted when the terrain there is nearer than the sample and within range
// (the Crytek / Alchemy SSAO family, own formulation); ao = 1 - k x occluded / 4, faded by the fog. Fixed loops only.
// the held light (both hands, vanilla's linear falloff from the player's eyes) raises the block level and mixes its hue
// in by level, on terrain texels and (modes 4 / 5) on entities: there as a per-channel factor (MULTIPLY below 1, BOOST
// dst x (1 + src) above), from the volume's level at the point and the sky light of the texel behind.
// the terrain colour is computed from the G-buffer albedo with Vulkrow's own model
// (nav.light.LitModel): N = enc(tone(lin(albedo) x (E_sky + E_amb + E_blk))), delivered by the same
// signed ADD / SUBTRACT delta (N - albedo x L) so the shadow apply's subtraction survives; entities take enc(E) / L.
#include "vk/gbuffer.glsl"

layout(std430, set = 0, binding = 0) readonly buffer Block {
    ivec4 camBlock;  // xyz floor(camera)
    vec4 camFrac;    // xyz camera - floor(camera)
    ivec4 cs;        // xyz the volume's camera section (LightVoxels)
    vec4 fog;        // vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour alpha
    vec4 look;       // x saturation, y intensity, z pixel cells per block (0 = smooth), w AO strength k
    mat4 viewProj;   // camera-relative world -> clip (the depth copies' projection)
    vec4 held;       // xyz the held light's camera-relative position (the player's eyes), w level 0..15 (0 = none)
    vec4 heldHue;    // rgb 0..1 (max 1); w: AO sample radius (blocks)
    vec4 night;      // x night factor 0..1 (0 = day / no sky), yzw multiplier on the sky share at full night
    vec4 gain[4];    // block-light gain per level 0..15 (measured table, LightApply.gain), linear between levels
    vec4 lit;        // x 1 = albedo model (0 = relit), y tone knee, z day adaptation k, w ambient multiplier
    vec4 litSat;     // x satA, y satB (hue exponent), z intensity, w the held light's boost (levels)
    vec4 curve[4];   // energy per block level 0..15 (LitModel.curve), linear between levels
    vec4 litMoon;    // rgb moonlight energy at sky 15 / full night (LitModel.moonE), w scotopic desaturation
    vec4 litX;       // x hue exponent cap (satMax), y emissive gain (<= 1: emissive texels untouched), z GI strength k (0 = off), w GI radius (blocks)
    vec4 litY;       // x 1 = bent-normal AO (the AO scales the sky terms inside the lit model; no MULTIPLY draw), y 1 = view diag constant, zw unused
} blk;
layout(std430, set = 0, binding = 1) readonly buffer Light { uint l[]; } vol;
layout(std430, set = 0, binding = 2) readonly buffer Tags { uint t[]; } tags;
layout(set = 0, binding = 3) uniform usampler2D gbuf;     // wide texel, or compact w0
layout(set = 0, binding = 4) uniform sampler2D depth0;   // main depth after the opaque terrain
layout(set = 0, binding = 5) uniform sampler2D depth1;   // main depth now (AFTER_ENTITIES)
layout(set = 0, binding = 6) uniform sampler2D lightmap;
#ifdef VULKROW_GB_COMPACT
layout(set = 0, binding = 7) uniform usampler2D gbuf1;
layout(set = 0, binding = 8) uniform usampler2D gbuf2;
#endif
#include "gbuffer_read.glsl"
#include "light_volume.glsl"

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (depth 0..1)
    vec4 size;        // width, height, 1/width, 1/height
    vec4 mode;        // x pass (0 add, 1 subtract, 2 view, 3 AO multiply: terrain texels; 4 multiply, 5 boost: the rest)
} pc;

layout(location = 0) out vec4 fragColor;

float fogFactor(float dist, vec2 se, float alpha) {
    if (dist <= se.x) return 0.0;
    return (dist < se.y ? smoothstep(se.x, se.y, dist) : 1.0) * alpha;
}

vec3 lm(vec2 levels) { // vanilla's terrain lookup at interpolated levels (as shadow_apply.frag)
    return textureLod(lightmap, clamp(levels * (15.0 * 16.0 / 256.0), vec2(0.5 / 16.0), vec2(15.5 / 16.0)), 0.0).rgb; // explicit LOD: called in divergent flow (GI taps)
}

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

/** level-weighted trilinear hue (rgb 0..1, max 1) and the mean level (0..1) at a camera-relative position; the pixel-cell
 *  snap applies in the plane of the surface (axes where |n| < 0.5), never along its normal */
vec4 volumeAt(vec3 rel, vec3 n, out float boost) {
    boost = 0.0;
    // world position as an integer block + fraction (no large floats)
    vec3 f = blk.camFrac.xyz + rel;
    ivec3 base = blk.camBlock.xyz + ivec3(floor(f));
    vec3 fr = fract(f);
    if (blk.look.z > 0.0) fr = mix(fr, (floor(fr * blk.look.z) + 0.5) / blk.look.z, step(abs(n), vec3(0.5))); // PIXELATED_BLOCKLIGHT
    vec3 t = fr - 0.5; // offset from the voxel centre of `base`
    ivec3 o = ivec3(lessThan(t, vec3(0.0)));
    ivec3 b0 = base - o;
    vec3 w1 = t + vec3(o); // weight of the upper corner, 0..1
    vec3 hue = vec3(0.0);
    float wsum = 0.0, lsum = 0.0, hsum = 0.0;
    for (int i = 0; i < 8; i++) {
        ivec3 c = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        int n = lvLookup(b0 + c, blk.cs.xyz, false);
        if (n < 0) continue;
        uint p = vol.l[n];
        float lev = float(p & 240u) / 240.0; // bits 0..3 = boost code
        vec3 w3 = mix(vec3(1.0) - w1, w1, vec3(c));
        float w = w3.x * w3.y * w3.z;
        float we = (p & 240u) == 0u ? 0.0 : w * float(lvHueWeight(p & 240u, p & 15u)); // dark voxels: no hue (still in the level mean) //: hue weighted by the light's energy, as the flood
        lsum += w * lev;
        hsum += we;
        hue += we * vec3(float((p >> 8) & 255u), float((p >> 16) & 255u), float(p >> 24)) / 255.0;
        boost += we * float(p & 15u);
        wsum += w;
    }
    if (lsum <= 1e-5) { boost = 0.0; return vec4(0.0); }
    boost = (boost / max(hsum, 1e-10) - 8.0) * 0.5; // in levels (LitModel.boostLevels)
    return vec4(hue / max(hsum, 1e-10), lsum / max(wsum, 1e-5));
}

uint hashCell(ivec3 c) { // own integer hash of a cell
    uint h = uint(c.x) * 73856093u ^ uint(c.y) * 19349663u ^ uint(c.z) * 83492791u;
    h ^= h >> 13;
    h *= 0x5bd1e995u;
    h ^= h >> 15;
    return h;
}

/** ambient visibility (1 = open) of the terrain point `pos` (camera-relative) with axis-ish normal n */
float ambient(vec3 pos, vec3 n) {
    vec3 inPlane = step(abs(n), vec3(0.5));
    vec3 w = blk.camFrac.xyz + pos; // relative to camBlock
    float cells = max(blk.look.z, 1.0);
    vec3 snapped = (floor(w * cells) + 0.5) / cells;
    if (blk.look.z > 0.0) w = mix(w, snapped, inPlane); // PIXELATED_AO
    vec3 p = w - blk.camFrac.xyz;
    ivec3 cell = ivec3(floor(snapped * cells)) + blk.camBlock.xyz * int(cells);
    vec3 t = normalize(abs(n.y) < 0.99 ? cross(n, vec3(0.0, 1.0, 0.0)) : cross(n, vec3(1.0, 0.0, 0.0)));
    vec3 b = cross(n, t);
    float rot = float(hashCell(cell) & 0xFFFFu) / 65536.0 * 6.2831853;
    float occ = 0.0, R = blk.heldHue.w > 0.0 ? blk.heldHue.w : 0.75;
    for (int k = 0; k < 4; k++) {
        float a = rot + float(k) * 1.5707963;
        float r = R * (0.35 + 0.65 * float(k + 1) * 0.25);
        vec3 s = p + n * (0.12 + 0.1 * float(k)) + (cos(a) * t + sin(a) * b) * r;
        vec4 c = blk.viewProj * vec4(s, 1.0);
        if (c.w <= 1e-4) continue;
        vec3 ndc = c.xyz / c.w;
        vec2 uv = ndc.xy * 0.5 + 0.5;
        if (any(lessThan(uv, vec2(0.0))) || any(greaterThanEqual(uv, vec2(1.0)))) continue;
        ivec2 q = ivec2(uv * pc.size.xy);
        float d = vulkrowStdDepth(texelFetch(depth0, q, 0).r);
        if (d >= ndc.z) continue; // the terrain there is behind the sample: open
        vec4 hq = pc.invViewProj * vec4((vec2(q) + 0.5) * pc.size.zw * 2.0 - 1.0, d, 1.0);
        float dist = length(hq.xyz / hq.w - s);
        occ += 1.0 - smoothstep(R, 2.0 * R, dist); // range check: a far occluder in front does not count
    }
    return 1.0 - blk.look.w * occ * 0.25;
}

/** held light level (0..1, vanilla's linear block falloff) at a camera-relative point */
float heldAt(vec3 p) {
    return blk.held.w <= 0.0 ? 0.0 : max(0.0, blk.held.w - length(p - blk.held.xyz)) / 15.0;
}

float maxc(vec3 c) { return max(c.r, max(c.g, c.b)); }

/** the measured gain at block level b (0..1) */
float gainAt(float b) {
    float x = clamp(b, 0.0, 1.0) * 15.0;
    int i = min(int(x), 14);
    float g0 = blk.gain[i >> 2][i & 3], g1 = blk.gain[(i + 1) >> 2][(i + 1) & 3];
    return mix(g0, g1, x - float(i));
}

/** the block share Bt recoloured by hue (saturation relative to Bt's own colour, max channel kept) */
vec3 relitBlock(vec3 Bt, vec3 hue) {
    float vb = maxc(Bt);
    if (vb <= 0.0) return vec3(0.0);
    vec3 t = max(mix(Bt / vb, hue / max(maxc(hue), 1e-4), blk.look.x), vec3(0.0));
    return vb * blk.look.y * t / max(maxc(t), 1e-4);
}

/** vanilla's sky share L0 (= lm(0, s)) with the night ambient: the part above lm(0, 0) scaled by night.yzw */
vec3 ambientOf(vec3 L0) {
    if (blk.night.x <= 0.0) return L0;
    vec3 floor0 = lm(vec2(0.0));
    return floor0 + max(L0 - floor0, vec3(0.0)) * mix(vec3(1.0), blk.night.yzw, blk.night.x);
}

/** the block share at block level b, sky s: vanilla's L(b, s) - L(0, s), which shrinks under a bright sky (the
 *  lightmap saturates); at night, where ambientOf darkens the sky share, it moves to the sky-free share L(b, 0) - L(0, 0) so a
 *  torch keeps its full strength on moonlit ground (the reference's outdoor torch pools) */
vec3 blockShare(float b, float s, vec3 L0) {
    vec3 B = max(lm(vec2(b, s)) - L0, vec3(0.0));
    if (blk.night.x <= 0.0) return B;
    return mix(B, max(lm(vec2(b, 0.0)) - lm(vec2(0.0)), vec3(0.0)), blk.night.x);
}

/** the recoloured lightmap value: block level bNew (0..1) with the given hue, sky level s; L0 = lm(0, s) */
vec3 relit(float bNew, float s, vec3 hue, vec3 L0) {
    return ambientOf(L0) + relitBlock(blockShare(bNew, s, L0), hue) * gainAt(bNew);
}

// ---------------------------------------------------------------- terrain lit from the albedo (twin: LitModel)
vec3 lin3(vec3 d) { return pow(max(d, vec3(0.0)), vec3(2.2)); }
vec3 enc3(vec3 l) { return pow(max(l, vec3(0.0)), vec3(1.0 / 2.2)); }

/** identity below the knee k, exponential shoulder above (slope 1 at k, bounded by 1) */
vec3 tone3(vec3 x) {
    float k = blk.lit.y;
    vec3 s = k + (1.0 - k) * (1.0 - exp(-max(x - k, vec3(0.0)) / (1.0 - k)));
    return mix(x, s, vec3(greaterThan(x, vec3(k))));
}

float curveAt(float le) {
    float x = clamp(le, 0.0, 15.0);
    int i = min(int(x), 14);
    float c0 = blk.curve[i >> 2][i & 3], c1 = blk.curve[(i + 1) >> 2][(i + 1) & 3];
    return mix(c0, c1, x - float(i));
}

float lumaL(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

/** the model's terms (linear, twin LitModel.terms): day sky, moon, floor, block. Ls = display lm(0, s), L00 = lm(0, 0),
 *  L15 = lm(0, 15), hueD = the light's display colour (any scale), level 0..15 (vanilla's), boost in levels */
void litTerms(vec3 Ls, vec3 L00, vec3 L15, vec3 hueD, float level, float boost, out vec3 day, out vec3 moon, out vec3 amb, out vec3 blkE) {
    day = max(lin3(Ls) - lin3(L00), vec3(0.0));
    vec3 full = max(lin3(L15) - lin3(L00), vec3(0.0));
    amb = blk.lit.w * lin3(L00);
    float rel = min(1.0, lumaL(day) / max(lumaL(full), 1e-6));
    float n = clamp(blk.night.x, 0.0, 1.0);
    moon = blk.litMoon.rgb * rel;
    float sMax = maxc((1.0 - n) * day + n * moon);
    float le = level <= 0.0 ? 0.0 : clamp(level + boost * min(level, 1.0), 0.0, 15.0);
    float cb = blk.litSat.z * curveAt(le) / (1.0 + blk.lit.z * sMax);
    float sx = clamp(blk.litSat.x + blk.litSat.y * le, 0.0, blk.litX.x); // may pass the level-8 hue near the source
    blkE = cb * pow(max(lin3(hueD / max(maxc(hueD), 1e-4)), vec3(1e-6)), vec3(sx));
}

/** vanilla's own block colour (normalised), for block light the volume does not cover */
vec3 vanillaBlockHue() {
    vec3 b = max(lm(vec2(1.0, 0.0)) - lm(vec2(0.0)), vec3(0.0));
    return maxc(b) > 1e-4 ? b / maxc(b) : vec3(1.0, 0.85, 0.55);
}

/** one-bounce indirect light (linear energy; multiplies the receiver's albedo) at the terrain point pos (camera-
 *  relative) with normal n: four taps (perf: 6 cost ~0.1 ms at 720p on the 9070 XT) in the normal's hemisphere (rotated per quarter-block cell, as the AO), each projected
 *  into the terrain depth copy; the visible terrain texel there is a small emitter of radiance a_n x E_n (its own albedo and
 *  sky / block levels through the same model, block light in this point's hue; emissive texels a_n x the emissive gain),
 *  weighted by the receiver cosine (x 2: a uniform surround of radiance L gathers about L), counted only when the emitter
 *  faces the point, with a soft distance falloff. Screen space: what is off screen or hidden does not bounce. Fixed
 *  loop; the sum is divided by the tap count, never by a weight sum (one bright tap must not stand for the whole hemisphere). */
vec3 giGather(vec3 pos, vec3 n, vec3 hueD, float boost, float night, vec3 L00, vec3 L15) {
    vec3 t = normalize(abs(n.y) < 0.99 ? cross(n, vec3(0.0, 1.0, 0.0)) : cross(n, vec3(1.0, 0.0, 0.0)));
    vec3 b = cross(n, t);
    ivec3 cell = ivec3(floor((blk.camFrac.xyz + pos) * 4.0)) + blk.camBlock.xyz * 4;
    float rot = float(hashCell(cell) & 0xFFFFu) / 65536.0 * 6.2831853;
    float R = max(blk.litX.w, 0.25);
    // far away the whole gather fits in a couple of pixels (only the point's own plane, cos ~0): no taps
    vec4 cf0 = blk.viewProj * vec4(pos + t * R, 1.0), cf1 = blk.viewProj * vec4(pos, 1.0);
    bool far = cf0.w <= 1e-4 || cf1.w <= 1e-4 || length((cf0.xy / cf0.w - cf1.xy / cf1.w) * 0.5 * pc.size.xy) < 2.0;
    vec3 linL00 = lin3(L00), amb = blk.lit.w * linL00;
    float lumFull = max(lumaL(max(lin3(L15) - linL00, vec3(0.0))), 1e-6);
    vec3 hueL = max(lin3(hueD / max(maxc(hueD), 1e-4)), vec3(1e-6));
    vec3 sum = vec3(0.0);
    for (int k = 0; k < 4; k++) {
        if (far) break;
        float a = rot + float(k) * 2.3999632; // golden angle
        float r = R * (0.25 + 0.75 * float(k + 1) / 4.0);
        float up = 0.35 + 0.5 * float(k & 1); // half the taps low (contacts), half higher (walls facing the point)
        vec3 s = pos + n * (0.05 + up * r) + (cos(a) * t + sin(a) * b) * r;
        vec4 c = blk.viewProj * vec4(s, 1.0);
        if (c.w <= 1e-4) continue;
        vec2 uv = c.xy / c.w * 0.5 + 0.5;
        if (any(lessThan(uv, vec2(0.0))) || any(greaterThanEqual(uv, vec2(1.0)))) continue;
        ivec2 q = ivec2(uv * pc.size.xy);
        float d = vulkrowStdDepth(texelFetch(depth0, q, 0).r);
        if (d >= 1.0) continue;
        uint fq = gbFlagsAt(q);
        if ((fq & GB_VALID) == 0u) continue;
        vec4 hq = pc.invViewProj * vec4((vec2(q) + 0.5) * pc.size.zw * 2.0 - 1.0, d, 1.0);
        vec3 dv = hq.xyz / hq.w - pos;
        float dist = length(dv);
        if (dist < 0.05 || dist > 2.0 * R) continue;
        vec3 dir = dv / dist;
        float cr = dot(n, dir), ce = -dot(gbGeoNormalAt(q), dir);
        if (cr <= 0.0 || ce <= 0.0) continue;
        vec2 lq = gbLightAt(q);
        // litTerms with the per-point invariants hoisted (review: ~4x fewer pow per tap); same maths
        vec3 day = max(lin3(lm(vec2(0.0, lq.y))) - linL00, vec3(0.0));
        vec3 moon = blk.litMoon.rgb * min(1.0, lumaL(day) / lumFull);
        float le = lq.x <= 0.0 ? 0.0 : clamp(lq.x * 15.0 + boost * min(lq.x * 15.0, 1.0), 0.0, 15.0);
        float cb = blk.litSat.z * curveAt(le) / (1.0 + blk.lit.z * maxc((1.0 - night) * day + night * moon));
        vec3 blkE = cb * pow(hueL, vec3(clamp(blk.litSat.x + blk.litSat.y * le, 0.0, blk.litX.x)));
        vec3 an = lin3(gbAlbedoAt(q));
        vec3 rad = (fq & GB_EMISSIVE) != 0u && lq.x * 15.0 >= 6.0 ? an * mix(1.0, max(blk.litX.y, 1.0), smoothstep(6.0, 12.0, lq.x * 15.0))
                : an * ((1.0 - night) * day + night * moon + amb + blkE);
        sum += rad * (2.0 * cr / (1.0 + dist * dist / (R * R))); // 2 cos: a surround of radiance L gathers ~L
    }
    return blk.litX.z * sum * 0.25;
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    int mode = int(pc.mode.x);
    float d1 = vulkrowStdDepth(texelFetch(depth1, px, 0).r);
    vec4 hp = pc.invViewProj * vec4(gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0, d1, 1.0);
    vec3 pos = hp.xyz / hp.w;
    vec3 nd = cross(dFdx(pos), dFdy(pos)); // before any discard (whole quads)
    if (d1 >= 1.0) discard; // sky
    float d0 = vulkrowStdDepth(texelFetch(depth0, px, 0).r);
    uint fl = gbFlagsAt(px);
    bool valid = (fl & GB_VALID) != 0u;
    bool terrain = valid && !(d1 < d0);
    if ((mode <= 3 && !terrain) || (mode >= 4 && terrain)) discard; // 0..3 terrain texels, 4..5 entities and the rest
    vec3 n;
    if (terrain) n = gbGeoNormalAt(px);
    else {
        float l = length(nd);
        n = l > 1e-12 ? nd / l : -normalize(pos);
        if (dot(n, pos) > 0.0) n = -n;
    }
    float dist = blk.fog.z < 0.5 ? length(pos) : max(length(pos.xz), abs(pos.y));
    float f = fogFactor(dist, blk.fog.xy, blk.fog.w);
    if (mode == 3) {
        float ao = mix(1.0, ambient(pos, n), 1.0 - f);
        if (ao >= 1.0) discard;
        fragColor = vec4(vec3(ao), 1.0);
        return;
    }
    float vBoost;
    vec4 v = volumeAt(pos + n * 0.5, n, vBoost);
    if (mode == 2) {
        fragColor = blk.litY.y > 0.5 ? vec4(0.8, 0.4, 0.2, 1.0) : vec4(v.rgb * v.a, 1.0); // litY.y: diag constant (does anything change the view after?)
        return;
    }
    float hl = heldAt(pos + n * 0.5);
    bool coloured = v.a > 0.0 || hl > 0.0;
    if (blk.lit.x > 0.5) { // the terrain colour from the albedo, Vulkrow's own model (LitModel)
        // volume and held light mix by energy (as the flood): hue, boost; the level is the brighter of the two
        float wv = v.a > 0.0 ? curveAt(v.a * 15.0 + vBoost) + 1e-6 : 0.0, wh = hl > 0.0 ? curveAt(hl * 15.0 + blk.litSat.w) + 1e-6 : 0.0;
        vec3 lhue = coloured ? (v.rgb * wv + blk.heldHue.rgb * wh) / (wv + wh) : vanillaBlockHue();
        float lboost = coloured ? (vBoost * wv + blk.litSat.w * wh) / (wv + wh) : 0.0;
        if (terrain) {
            vec3 L00 = lm(vec2(0.0)), L15 = lm(vec2(0.0, 1.0));
            vec2 levels = gbLightAt(px);
            vec3 L = lm(levels), alb = gbAlbedoAt(px);
            if ((fl & GB_EMISSIVE) != 0u) { // emissive texels glow above their albedo through the tone curve
                // the gain fades in with the texel's own block light (an emitter's faces sit at level 12..15): a texel flagged
                // emissive in dark ground (a false flag, a sprite with a few lit pixels) keeps vanilla's colour
                float eg = mix(1.0, blk.litX.y, smoothstep(6.0, 12.0, levels.x * 15.0));
                if (eg <= 1.0) discard;
                vec3 Ne = min(enc3(tone3(lin3(alb) * eg)), vec3(1.0));
                vec3 de = (1.0 - f) * (Ne - alb * L);
                vec3 oe = mode == 0 ? max(de, vec3(0.0)) : max(-de, vec3(0.0));
                if (max(oe.r, max(oe.g, oe.b)) <= 0.0) discard;
                fragColor = vec4(oe, 0.0);
                return;
            }
            bool gi = blk.litX.z > 0.0 && f < 1.0, bent = blk.litY.x > 0.5;
            // no block light anywhere here and no night term: the model IS vanilla's albedo x lm(0, s): picture untouched,
            // unless the GI adds a bounce (ADD draw only: it never removes light) or the bent-normal AO darkens the sky
            bool still = levels.x <= 0.0 && hl <= 0.0 && (blk.night.x <= 0.0 || levels.y <= 0.0);
            if (still && !bent && (!gi || mode == 1)) discard;
            vec3 day, moon, amb, blkE;
            litTerms(lm(vec2(0.0, levels.y)), L00, L15, lhue, max(levels.x, hl) * 15.0, lboost, day, moon, amb, blkE);
            vec3 a = lin3(alb);
            vec3 aSc = mix(a, vec3(lumaL(a)), blk.litMoon.w); // scotopic albedo for the moonlit share
            float nf = clamp(blk.night.x, 0.0, 1.0);
            float sky = bent ? ambient(pos, n) : 1.0; // bent-normal AO on the sky terms only
            vec3 Eind = gi ? giGather(pos, n, lhue, lboost, nf, L00, L15) : vec3(0.0);
            vec3 N = min(enc3(tone3(sky * ((1.0 - nf) * a * day + nf * aSc * moon + a * amb) + a * (blkE + Eind))), vec3(1.0));
            vec3 delta = (1.0 - f) * (N - alb * L);
            vec3 o = mode == 0 ? max(delta, vec3(0.0)) : max(-delta, vec3(0.0));
            if (max(o.r, max(o.g, o.b)) <= 0.0) discard;
            fragColor = vec4(o, 0.0);
            return;
        }
        if (!coloured) discard; // entities without coloured or held light keep vanilla's picture
        float s = valid ? gbLightAt(px).y : 1.0;
        vec3 L = lm(vec2(v.a, s));
        vec3 day, moon, amb, blkE;
        litTerms(lm(vec2(0.0, s)), lm(vec2(0.0)), lm(vec2(0.0, 1.0)), lhue, max(v.a, hl) * 15.0, lboost, day, moon, amb, blkE);
        float n = clamp(blk.night.x, 0.0, 1.0);
        vec3 E = (1.0 - n) * day + n * moon + amb + blkE;
        vec3 ratio = mix(vec3(1.0), enc3(E) / max(L, vec3(1e-3)), 1.0 - f); // no tone: the entity's albedo is unknown
        vec3 o = mode == 4 ? min(ratio, vec3(1.0)) : max(ratio - 1.0, vec3(0.0));
        if (mode == 4 ? min(o.r, min(o.g, o.b)) >= 0.999 : max(o.r, max(o.g, o.b)) <= 0.001) discard;
        fragColor = vec4(o, 1.0);
        return;
    }
    if (!coloured && blk.night.x <= 0.0) discard; // no coloured or held light in reach, no night ambient: vanilla's picture stands
    vec3 hue = coloured ? (v.rgb * v.a + blk.heldHue.rgb * hl) / (v.a + hl) : vec3(1.0);
    if (terrain) {
        if ((fl & GB_EMISSIVE) != 0u) discard;
        vec2 levels = gbLightAt(px);
        if (!coloured && levels.y <= 0.0) discard; // night ambient only, no sky light here
        vec3 L = lm(levels), L0 = lm(vec2(0.0, levels.y));
        // without volume / held light the block share stays vanilla's (beyond the volume, unlit) and only the ambient changes
        vec3 Ln = coloured ? relit(max(levels.x, hl), levels.y, hue, L0) : ambientOf(L0) + blockShare(levels.x, levels.y, L0);
        vec3 delta = (1.0 - f) * gbAlbedoAt(px) * (Ln - L);
        vec3 o = mode == 0 ? max(delta, vec3(0.0)) : max(-delta, vec3(0.0));
        if (max(o.r, max(o.g, o.b)) <= 0.0) discard;
        fragColor = vec4(o, 0.0);
        return;
    }
    // entities, block entities, anything drawn over the terrain after its phase: a factor, from the volume's level at the
    // point (vanilla's block light there) and the sky light of the texel behind it (open sky when there is none)
    float s = valid ? gbLightAt(px).y : 1.0;
    vec3 L0 = lm(vec2(0.0, s));
    // review: the night ambient is a terrain-only change; entities, particles, beams and full-bright draws without coloured or
    // held light keep vanilla's picture (their own lightmap / emissive state is unknown here)
    if (!coloured) discard;
    vec3 L = lm(vec2(v.a, s));
    vec3 ratio = mix(vec3(1.0), relit(max(v.a, hl), s, hue, L0) / max(L, vec3(1e-3)), 1.0 - f);
    vec3 o = mode == 4 ? min(ratio, vec3(1.0)) : max(ratio - 1.0, vec3(0.0));
    if (mode == 4 ? min(o.r, min(o.g, o.b)) >= 0.999 : max(o.r, max(o.g, o.b)) <= 0.001) discard;
    fragColor = vec4(o, 1.0);
}
