// the frame block and helpers shared by water_apply.frag and wet_apply.frag. Java twins:
// dev.elemore.vulkrow.nav.water.WaterModel / WetModel; the block is written by WaterApply.writeBlock. The includer includes
// vk/gbuffer.glsl and nav/sky_common.glsl first.

layout(std430, set = 0, binding = 0) readonly buffer Block {
    ivec4 camBlock;  // x, z: the camera's block (only mod 64 is used); w: 1 = camera under water
    vec4 camFrac;    // x, z: camera - floor(camera); w: seconds wrapped to the 600 s time torus
    vec4 sun;        // xyz the sun direction (Iris' tilted path), w rain 0..1
    vec4 fog;        // vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour alpha
    vec4 fogColor;   // rgb vanilla fog colour; w 1 = the overworld sky reflects, 0 = fog colour only
    vec4 look;       // x surface opacity a0, y extinction sigma per block, z wave bump, w glint
    vec4 tint;       // rgb body tint, w reflection strength
    vec4 band;       // x sky horizon band, y its strength (SkyChain fogBand / fogStrength)
    vec4 look2;      // x foam depth (blocks), y foam strength, z caustic strength
    vec4 absorb;     // rgb under-water extinction per block
    vec4 wet;        // x rain amount for wetness (smoothed, biome), y darkening, z puddle reflection, w puddle coverage
} blk;

const float VANILLA_ALPHA = 180.0 / 255.0, F0 = 0.02, TORUS = 64.0, TIME_TORUS = 600.0, CELLS = 16.0;
const vec3 GLINT = vec3(1.0, 0.92, 0.78);

float fogFactor(float dist) {
    if (dist <= blk.fog.x) return 0.0;
    return (dist < blk.fog.y ? smoothstep(blk.fog.x, blk.fog.y, dist) : 1.0) * blk.fog.w;
}

float fogDist(vec3 p) {
    return blk.fog.z < 0.5 ? length(p) : max(length(p.xz), abs(p.y));
}

// world xz on the 64-block torus (the camera's block wraps mod 64 without a seam for every pattern here)
vec2 torusXZ(vec3 p) {
    return vec2(float(blk.camBlock.x & 63), float(blk.camBlock.z & 63)) + blk.camFrac.xz + p.xz;
}

uint hashCell(uvec2 c) {
    uint h = c.x * 0x27d4eb2du ^ c.y * 0x165667b1u;
    h ^= h >> 15;
    h *= 0x2c1b3c6du;
    h ^= h >> 12;
    return h;
}

float fresnelOf(float c) {
    float m = 1.0 - clamp(c, 0.0, 1.0);
    float m2 = m * m;
    return F0 + (1.0 - F0) * m2 * m2 * m;
}

// the sky along r (r.y >= 0) + the sun glint, to display as sky.compose (1/2.2, fog-colour horizon band)
vec3 reflection(vec3 r) {
    if (blk.fogColor.w < 0.5) return blk.fogColor.rgb;
    vec3 c = skyRadiance(r, blk.sun.xyz, blk.sun.w);
    float mu = max(0.0, dot(r, blk.sun.xyz));
    float day = smoothstep(-0.10, 0.30, blk.sun.y);
    float g = blk.look.w * day * (1.0 - blk.sun.w) * pow(mu, 600.0);
    float h = 1.0 - smoothstep(-0.02, max(blk.band.x, 1e-3), r.y);
    vec3 o = pow(max(c + g * GLINT, vec3(0.0)), vec3(1.0 / 2.2));
    return mix(o, blk.fogColor.rgb, h * blk.band.y);
}
