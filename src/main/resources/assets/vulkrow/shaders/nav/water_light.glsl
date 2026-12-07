// water in the world light, shared by ssr.hiz / ssr.trace and light.resolve's WATER specialization.
// Own formulation (no Complementary code; the display-space WaterApply stays the reference oracle). Include
// after light_common.glsl. CPU twin nav.water.WaterLightModel. Bindings used by the includers:
//   navWB[2] the water material set (one bit per material id, 65536 bits), navWU[...] the translucent word
//   (normal oct 8 + 8 | material id << 16; 0 = no translucent surface).

bool isWater(uint t) {
    if (t == 0u) return false;
    uint m = t >> 16;
    return (navWB[2].w[m >> 5] & (1u << (m & 31u))) != 0u;
}

vec3 unoct8(uint v) {
    vec2 o = clamp((vec2(float(v & 255u), float((v >> 8) & 255u)) - 128.0) / 127.0, -1.0, 1.0);
    vec3 n = vec3(o, 1.0 - abs(o.x) - abs(o.y));
    if (n.z < 0.0) n.xy = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return normalize(n);
}

// four sine waves on a 256-block torus (integer wave vectors) and a 600 s time torus (integer cycles): no seams
// (a mat4 of columns, not a vec4[4]: a const array of a type a std140 block also uses inherits its ArrayStride and fails spirv-val)
const mat4 WAVES = mat4(vec4(29.0, 17.0, 0.060, 124.0), vec4(-19.0, 31.0, 0.050, 105.0), vec4(41.0, -9.0, 0.035, 162.0),
                        vec4(-11.0, -47.0, 0.030, 201.0)); // columns: a, b (cycles per 256 blocks), slope amplitude, cycles per 600 s

// shading normal of the water surface at camera-relative p with geometric normal g (waves on up-facing surfaces only)
vec3 waterNormal(vec3 p, vec3 g) {
    if (g.y < 0.9 || L.water0.w <= 0.0) return g;
    vec2 x = vec2(float(L.camBlock.x & 255) + L.camFrac.x + p.x, float(L.camBlock.z & 255) + L.camFrac.z + p.z);
    vec2 s = vec2(0.0);
    for (int i = 0; i < 4; i++) {
        vec4 w = WAVES[i];
        float ph = 6.28318531 * ((w.x * x.x + w.y * x.y) / 256.0 - w.w * L.water2.x / 600.0);
        s += w.z * cos(ph) * normalize(w.xy);
    }
    return normalize(vec3(-s.x * L.water0.w, 1.0, -s.y * L.water0.w));
}

float waterFresnel(float c) {
    float m = 1.0 - clamp(c, 0.0, 1.0), m2 = m * m;
    return L.water1.w + (1.0 - L.water1.w) * m2 * m2 * m;
}

// ---- the sky octahedral map (SkyChain's sky.octaMap, encoding: sky_common.glsl octEncode / octWrap), bilinear and
// seam-correct, converted to the world light's scene-referred units: the sky is display-referred lin, so H = -ln(1 - lin)
vec2 wOctEncode(vec3 d) {
    d /= abs(d.x) + abs(d.y) + abs(d.z);
    vec2 p = d.xz;
    if (d.y < 0.0) p = (1.0 - abs(p.yx)) * vec2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    return p * 0.5 + 0.5;
}

ivec2 wOctWrap(ivec2 t, int n) {
    if (t.x < 0) t = ivec2(-1 - t.x, n - 1 - t.y);
    else if (t.x >= n) t = ivec2(2 * n - 1 - t.x, n - 1 - t.y);
    if (t.y < 0) t = ivec2(n - 1 - t.x, -1 - t.y);
    else if (t.y >= n) t = ivec2(n - 1 - t.x, 2 * n - 1 - t.y);
    return t;
}

vec3 skyH(sampler2D octa, vec3 d) {
    int n = textureSize(octa, 0).x;
    vec2 f = wOctEncode(d) * float(n) - 0.5;
    ivec2 i = ivec2(floor(f));
    vec2 t = f - vec2(i);
    vec3 a = texelFetch(octa, wOctWrap(i, n), 0).rgb, b = texelFetch(octa, wOctWrap(i + ivec2(1, 0), n), 0).rgb;
    vec3 c = texelFetch(octa, wOctWrap(i + ivec2(0, 1), n), 0).rgb, e = texelFetch(octa, wOctWrap(i + ivec2(1, 1), n), 0).rgb;
    vec3 lin = max(mix(mix(a, b, t.x), mix(c, e, t.x), t.y), vec3(0.0));
    return -log(1.0 - min(lin, vec3(1.0 - 1.0 / 512.0)));
}
