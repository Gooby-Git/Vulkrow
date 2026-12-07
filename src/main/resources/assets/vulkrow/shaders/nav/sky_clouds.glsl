// layer clouds, polished (own code; look studied from Navidson clouds: soft billowy
// cumulus, bright silver rims toward the sun, dark-ish bases, warm undersides at sunset, far clouds melting into the sky;
// nothing copied, no Complementary or Shadertoy code). Methods (published): single-scattering clouds in a horizontal slab
// (Schneider 2015 / Hillaire 2016 family) with the coverage remap and edge erosion of Schneider 2015, Beer-Lambert extinction
// plus the "powder" darkening of thin parts seen away from the sun (Schneider 2015), a two-lobe Henyey-Greenstein phase and
// the octave approximation of multiple scattering (Wrenninge et al. 2013: each octave scales extinction, phase anisotropy and
// energy by 1/2), domain warping of the base field (Quilez 2002 idea; own constants).
// A thin layer: the shape is read where the ray crosses the slab's middle (a full march through a 2D field only smears it
// into radial streaks), the optical depth grows with the slant path through the slab, and two reads
// toward the light along the layer give the light's optical depth (self-shadow: the side away from the sun is darker).
const float SKY_CLOUD_BASE = 192.0, SKY_CLOUD_THICK = 40.0, SKY_CLOUD_SIGMA = 0.04;

#include "sky_hash.glsl" // Vulkrow's own hash (lowbias32 mixer)
float cloudHash(vec2 p) {
    return vkrSkyHash12(p);
}

float cloudNoise(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(cloudHash(i), cloudHash(i + vec2(1, 0)), f.x), mix(cloudHash(i + vec2(0, 1)), cloudHash(i + vec2(1, 1)), f.x), f.y);
}

float cloudFbm(vec2 p) {
    float v = 0.5 * cloudNoise(p);
    v += 0.25 * cloudNoise(p * 2.03 + 17.1);
    v += 0.125 * cloudNoise(p * 4.11 + 41.7);
    return v / 0.875;
}

float cloudRemap(float v, float lo, float hi) {
    return clamp((v - lo) / max(hi - lo, 1e-4), 0.0, 1.0);
}

// coverage-shaped density 0..1 of the layer at world xz (relative to the field origin), cover 0..1: a warped base field
// (billows, not round blobs), remapped by the coverage (dense cores, soft rims), its rims eroded by a finer field
// (cauliflower edges); {@code detail} false = the base only (the light reads: shadows need no rim detail)
float cloudShape(vec2 xz, float cover, bool detail) {
    vec2 q = xz * (1.0 / 24.0);
    vec2 warp = vec2(cloudNoise(q * 0.45 + 3.1), cloudNoise(q * 0.45 + 7.7)) - 0.5;
    float d = cloudRemap(cloudFbm(q + warp * 0.9), 0.95 - cover, 1.27 - cover);
    if (!detail || d <= 0.0) return d;
    float fine = 0.6 * cloudNoise(q * 4.7 + 11.3) + 0.4 * cloudNoise(q * 9.3 - 5.1);
    return cloudRemap(d, 0.45 * fine * (1.0 - d), 1.0);
}

// two-lobe phase, 1 = isotropic: a strong forward lobe (silver lining) and a weak back lobe (the side facing the sun glows);
// capped at 3 so a cloud over the sun disc stays a rim, not a flare
float cloudPhase(float mu, float g) {
    return min(mix(skyHg(mu, 0.75 * g), skyHg(mu, -0.3 * g), 0.25) * 12.566371, 3.0);
}

// rgb in-scattered light (premultiplied), a transmittance, along d from camera height camY; origin xz = camera xz + drift;
// ambient = the sky's zenith radiance, skyCol = the sky behind the cloud (far clouds take its colour)
vec4 skyClouds(vec3 d, float camY, vec2 origin, vec3 sun, float rain, vec3 ambient, vec3 skyCol) {
    float mid = SKY_CLOUD_BASE + 0.5 * SKY_CLOUD_THICK;
    if (d.y < 0.01 || camY > mid) return vec4(0.0, 0.0, 0.0, 1.0);
    float t = (mid - camY) / d.y;
    float far = 6000.0;
    if (t > far) return vec4(0.0, 0.0, 0.0, 1.0);
    vec2 xz = origin + d.xz * t;
    float cover = mix(0.40, 0.80, rain); // fair weather: scattered cumulus (nv2sky Iris shots)
    float den = cloudShape(xz, cover, true);
    if (den <= 0.0) return vec4(0.0, 0.0, 0.0, 1.0);
    bool day = sun.y > -0.05;
    vec3 lightDir = day ? sun : -sun;
    vec3 lightCol = day ? mix(vec3(1.0, 0.50, 0.30), vec3(1.0, 0.97, 0.92), smoothstep(0.0, 0.35, sun.y)) * 1.6 : vec3(0.020, 0.024, 0.034);
    float path = min(SKY_CLOUD_THICK / d.y, 10.0 * SKY_CLOUD_THICK);
    float od = den * path * SKY_CLOUD_SIGMA;
    float trans = exp(-od);
    // light's optical depth: half the slab above this point along the light, the shape read 8 and 22 blocks toward it
    vec2 tw = normalize(lightDir.xz + vec2(1e-4));
    float slab = 0.5 * SKY_CLOUD_THICK / max(lightDir.y, 0.12);
    float odL = (0.4 * den + 0.35 * cloudShape(xz + tw * 8.0, cover, false) + 0.25 * cloudShape(xz + tw * 22.0, cover, false)) * slab * SKY_CLOUD_SIGMA * 1.6;
    float mu = dot(d, lightDir);
    vec3 s = vec3(0.0);
    float a = 1.0, b = 1.0, c = 1.0;
    for (int i = 0; i < 3; i++) { // multiple-scattering octaves
        s += a * cloudPhase(mu, c) * exp(-odL * b) * lightCol;
        a *= 0.5;
        b *= 0.5;
        c *= 0.5;
    }
    float powder = mix(1.0, 1.0 - exp(-2.0 * od), 0.35 * (1.0 - mu)); // thin parts seen away from the sun lose some light
    // skylight on the body: the thick bases a viewer below sees are darker; storms darken everything
    vec3 amb = ambient * mix(0.55, 1.05, exp(-0.6 * od));
    float storm = 1.0 - 0.6 * rain;
    vec3 lit = (s * (0.55 * powder) + amb * 0.9) * storm;
    // distance: the colour melts into the sky behind it, then the layer thins out toward the horizon
    lit = mix(lit, skyCol, 0.6 * smoothstep(0.05 * far, 0.6 * far, t));
    float fade = 1.0 - smoothstep(0.3 * far, far, t);
    float alpha = (1.0 - trans) * fade;
    return vec4(lit * alpha, 1.0 - alpha);
}
