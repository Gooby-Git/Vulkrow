// (No-RT sky, own code; Java twin nav.sky.SkyModel, kept equal line for line for the offline harness).
// Methods: full-sphere octahedral directions (Cigolle et al., JCGT 2014), an analytic zenith/horizon gradient with a twilight
// band (the Preetham 1999 family, own colours matched to the Iris + Navidson reference shots), Henyey-Greenstein 1941 glare.
// No Complementary code or constants.
// World directions: +Y up (Minecraft). Sun path: vanilla's celestial rotation Ry(-90) Rz(SUN_PATH) Rx(timeOfDay * 360) of the
// zenith, so the sun's local axes are X -> SKY_U (constant) and Z -> cross(SKY_U, sun).

// ------------------------------------------------------------------------------------------------ octahedral map
vec2 octEncode(vec3 d) {
    d /= abs(d.x) + abs(d.y) + abs(d.z);
    vec2 p = d.xz;
    if (d.y < 0.0) p = (1.0 - abs(p.yx)) * vec2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    return p * 0.5 + 0.5;
}

vec3 octDecode(vec2 uv) {
    vec2 p = uv * 2.0 - 1.0;
    float y = 1.0 - abs(p.x) - abs(p.y);
    if (y < 0.0) p = (1.0 - abs(p.yx)) * vec2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    return normalize(vec3(p.x, y, p.y));
}

// a texel outside the map is its edge mirrored about the edge's midpoint (the fold of the lower hemisphere)
ivec2 octWrap(ivec2 t, int n) {
    if (t.x < 0) t = ivec2(-1 - t.x, n - 1 - t.y);
    else if (t.x >= n) t = ivec2(2 * n - 1 - t.x, n - 1 - t.y);
    if (t.y < 0) t = ivec2(n - 1 - t.x, -1 - t.y);
    else if (t.y >= n) t = ivec2(n - 1 - t.x, 2 * n - 1 - t.y);
    return t;
}

// ------------------------------------------------------------------------------------------------ gradient + glare
// linear colours (display sRGB of the reference shots raised to 2.2, then rounded by hand: own values; tuned 2026-12-01
// against the nv2sky Iris + Navidson shots at 16..70 degrees elevation, noon / sunset / night)
const vec3 SKY_DAY_Z = vec3(0.030, 0.115, 0.370), SKY_DAY_H = vec3(0.460, 0.600, 0.720);
const vec3 SKY_NIGHT_Z = vec3(0.0003, 0.0004, 0.0007), SKY_NIGHT_H = vec3(0.0080, 0.0100, 0.0170);
const vec3 SKY_DUSK_Z = vec3(0.016, 0.014, 0.034), SKY_DUSK_H = vec3(0.150, 0.085, 0.135), SKY_DUSK_SUN = vec3(0.400, 0.160, 0.200);
const vec3 SKY_GLARE_SUN = vec3(1.0, 0.94, 0.82), SKY_GLARE_MOON = vec3(0.55, 0.65, 0.85);
const vec3 SKY_LUMA = vec3(0.2126, 0.7152, 0.0722);

float skyHg(float mu, float g) {
    float k = 1.0 + g * g - 2.0 * g * mu;
    return (1.0 - g * g) / (12.566371 * k * sqrt(k));
}

// sky radiance (linear) seen along d; sun = the sun's direction (below the horizon at night), rain 0..1
vec3 skyRadiance(vec3 d, vec3 sun, float rain) {
    float up = d.y, sh = sun.y;
    float day = smoothstep(-0.10, 0.30, sh);
    float q = sh / 0.16;
    float dusk = exp(-q * q);
    vec3 zen = mix(mix(SKY_NIGHT_Z, SKY_DAY_Z, day), SKY_DUSK_Z, dusk * 0.8);
    vec3 hor = mix(mix(SKY_NIGHT_H, SKY_DAY_H, day), SKY_DUSK_H, dusk);
    float h = 1.0 - clamp(up, 0.0, 1.0);
    float t = pow(h, mix(mix(2.0, 1.0, day), 3.0, dusk)); // day: wide blend, night and dusk: tight to the horizon
    vec3 c = mix(zen, hor, t);
    float mu = dot(d, sun);
    float side = 0.5 + 0.5 * mu;
    float h2 = h * h;
    c = mix(c, SKY_DUSK_SUN, dusk * side * side * side * h2 * h);
    float l = dot(c, SKY_LUMA);
    c = mix(c, vec3(l * 0.7), rain * 0.75);
    c *= exp(min(up, 0.0) * 5.0);
    float clear = 1.0 - 0.8 * rain;
    c += SKY_GLARE_SUN * (0.20 * day * clear * skyHg(mu, 0.82));
    c += SKY_GLARE_MOON * (0.010 * (1.0 - day) * clear * skyHg(-mu, 0.88));
    return c;
}
