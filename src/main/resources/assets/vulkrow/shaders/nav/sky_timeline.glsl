// SPDX-License-Identifier: LGPL-3.0-only
// the sky Outside of Time (citadels:outside_of_time). The Navidson lib/navidson/timeline.glsl with
// lib/navidson/cataclysm.glsl inlined (licensed to Vulkrow by its author under LGPL-3.0-only; NOTICE), ported as is
// apart from: the shipped option defaults as #defines (Navidson.txt sets none of them), the base pack's helpers
// (pow2, min1, max0, tau, pi) written out, and its 128-texel noise texture (Noise3D, NvTimelineNoise) replaced by Vulkrow's
// own hashed value noise at the same feature size. frameTimeCounter is the segment's real-time clock.
// Generated from those two Navidson files; re-generate after editing them.
#define NV_TIMELINE_BRIGHTNESS 1.00
#define NV_TIMELINE_SPEED 1.00
#define NV_TIMELINE_BRANCHES 3
#define NV_TIMELINE_BRANCH_HEIGHT 1.00
#define NV_TIMELINE_TILT 4
#define NV_TIMELINE_CURTAINS 1.00
#define NV_TIMELINE_STARS 1.00
#define NV_TIMELINE_NEBULA 1.00
#define NV_TIMELINE_GIANT_NEBULAE 1.00
#define NV_TIMELINE_GALAXIES 1.00
#define NV_TIMELINE_STAR_BLINK 1.00
#define NV_TIMELINE_STAR_BLINK_SPEED 1.00
#define NV_TIMELINE_VOID_BRIGHTNESS 1.00
#define NV_TIMELINE_LIGHT 1.00
#define NV_TIMELINE_WORLDS 1.00
#define NV_TIMELINE_WORLDS_SPEED 1.00
#define NV_TIMELINE_FRACTURE 1.00
const float tau = 6.28318530718, pi = 3.14159265359;
float pow2(float x) { return x * x; }
vec2 pow2(vec2 x) { return x * x; }
vec3 pow2(vec3 x) { return x * x; }
float min1(float x) { return min(x, 1.0); }
float max0(float x) { return max(x, 0.0); }
vec3 max0(vec3 x) { return max(x, vec3(0.0)); }
float frameTimeCounter;

#include "sky_hash.glsl" // Vulkrow's own hash (lowbias32 mixer)
float tlHash(vec3 p) {
    return vkrSkyHash13(p);
}

// Vulkrow's value noise: lattice step 1/128 of the argument (the feature size of the base pack's 128-texel noise texture)
float Noise3D(vec3 p) {
    p *= 128.0;
    vec3 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(tlHash(i), tlHash(i + vec3(1, 0, 0)), f.x), mix(tlHash(i + vec3(0, 1, 0)), tlHash(i + vec3(1, 1, 0)), f.x), f.y),
               mix(mix(tlHash(i + vec3(0, 0, 1)), tlHash(i + vec3(1, 0, 1)), f.x), mix(tlHash(i + vec3(0, 1, 1)), tlHash(i + vec3(1, 1, 1)), f.x), f.y), f.z);
}

float tlNoise2(vec2 p) {
    return Noise3D(vec3(p, 0.37));
}

// Navidson: the sky Outside of Time
// Worlds are colliding and the sky itself is breaking (cataclysm.glsl): that is what the shrine looks out on.
// A river of light circles the horizon: a braided trunk of white-blue strands, with branches that peel away from
// it, climb or fall, fork once more, and die back while new ones start somewhere else. Behind it the void is
// deep blue with faint vertical curtains.
// Everything is a function of the view direction in world space and the time, so it holds still as you turn.

    float NvTimelineNoise(vec2 p) {
        return tlNoise2(p);
    }

    float NvTimelineHash(float n) {
        return vkrSkyHash12(vec2(n, 0.0)); // the project's own hash (sky_hash.glsl), [0, 1)
    }

    // The void itself, with no timeline in it. Also what fog fades to and what reflective surfaces pick up
    vec3 NvTimelineVoid(float dirY) {
        vec3 voidColor = mix(vec3(0.006, 0.013, 0.038), vec3(0.001, 0.002, 0.009), smoothstep(0.0, 0.9, abs(dirY)));
        return voidColor * NV_TIMELINE_VOID_BRIGHTNESS;
    }

    // Light of one filament at distance d from its centre line: a hot core inside a wide soft halo
    vec2 NvTimelineFilament(float d, float width) {
        float core = d / width;
        float halo = d / (width * 7.0);
        return vec2(exp(-core * core), 1.0 / (1.0 + halo * halo));
    }

    // Elevation of the trunk's centre line at azimuth phi. Whole multiples of phi only, so the ring closes
    float NvTimelineTrunk(float phi, float time) {
        return radians(float(NV_TIMELINE_TILT)) * sin(phi + 0.6)
             + 0.034 * sin(3.0 * phi + time * 0.07)
             + 0.016 * sin(7.0 * phi - time * 0.11);
    }

    // One branch, and the twigs that fork from it. x = core light, y = halo, z = how far along (for colour)
    vec3 NvTimelineBranch(float phi, float elevation, float trunk, float id, float time) {
        const float segments = 7.0;
        float segmentWidth = tau / segments;

        // Each branch lives, grows and dies on its own clock, then comes back as a different branch
        float lifetime = (22.0 + 16.0 * NvTimelineHash(id * 3.1)) / NV_TIMELINE_SPEED;
        float clock = time / lifetime + NvTimelineHash(id * 5.7);
        float seed = id * 17.3 + floor(clock) * 7.1;
        float age = fract(clock);

        float start = (id + 0.1 + 0.8 * NvTimelineHash(seed)) * segmentWidth;
        float along = mod(phi - start + pi, tau) - pi;
        float reach = segmentWidth * (0.55 + 0.75 * NvTimelineHash(seed + 2.0));
        float u = along / reach;
        if (u < 0.0 || u > 1.0) return vec3(0.0);

        float tip = smoothstep(0.0, 0.4, age) * 1.05;           // the branch grows out from the trunk
        float fade = 1.0 - smoothstep(0.72, 1.0, age);            // and then lets go all along its length
        if (u > tip || fade < 0.002) return vec3(0.0);

        float side = NvTimelineHash(seed + 1.0) > 0.5 ? 1.0 : -1.0;
        float rise = (0.16 + 0.38 * NvTimelineHash(seed + 3.0)) * NV_TIMELINE_BRANCH_HEIGHT;

        // It leaves the trunk almost along it, then climbs. Two layers of wander make it crooked, the way lightning is
        // (noisetex is 128 texels of value noise: 0.02 of it is two or three bends, 0.09 a dozen kinks)
        float wander = (NvTimelineNoise(vec2(u * 0.02 + seed * 0.13, seed * 0.071)) - 0.5) * 0.45 * u
                     + (NvTimelineNoise(vec2(u * 0.09 + seed * 0.29, time * 0.0006 + seed * 0.11)) - 0.5) * 0.14 * u;
        float height = rise * (pow(u, 1.7) + wander);
        float slope = rise * 1.7 * pow(u, 0.7) / reach;
        float d = (elevation - trunk - side * height) / sqrt(1.0 + slope * slope);

        float taper = 1.0 - u;
        // Nothing begins or ends on a hard line: it rises out of the trunk and thins to nothing at the tip
        float strength = (0.3 + 0.7 * taper) * fade * smoothstep(tip, tip - 0.1, u) * smoothstep(0.0, 0.05, u) * smoothstep(1.0, 0.8, u);
        vec2 light = NvTimelineFilament(d, 0.0035 + 0.0065 * taper) * strength;

        // Twigs: finer, shorter, and they fork the other way as often as not
        for (int j = 0; j < 2; j++) {
            float twigSeed = seed + 11.0 + float(j) * 4.3;
            float twigStart = 0.22 + 0.3 * float(j) + 0.2 * NvTimelineHash(twigSeed);
            float v = (u - twigStart) / (0.30 + 0.25 * NvTimelineHash(twigSeed + 1.0));
            if (v < 0.0 || v > 1.0) continue;

            float twigSide = NvTimelineHash(twigSeed + 2.0) > 0.35 ? side : -side;
            float twigWander = (NvTimelineNoise(vec2(v * 0.05 + twigSeed * 0.17, twigSeed * 0.053)) - 0.5) * 0.6 * v;
            float twigHeight = rise * (0.25 + 0.4 * NvTimelineHash(twigSeed + 3.0)) * (pow(v, 1.4) + twigWander);
            float twigD = (elevation - trunk - side * height - twigSide * twigHeight) / sqrt(1.0 + slope * slope);

            light += NvTimelineFilament(twigD, 0.002 + 0.003 * (1.0 - v)) * strength * (1.0 - v) * smoothstep(0.0, 0.08, v) * 0.7;
        }

        return vec3(light, u);
    }

    vec3 NvTimelineHash3(vec3 p) {
        return vkrSkyHash33(p);
    }


// Navidson: the end of everything, seen from Outside of Time
// Worlds are running into each other. Each collision is played out in the sky from start to finish: two worlds
// close, the smaller one strikes, both break into chunks around a molten heart, and that heart cools into a
// new world before the next pair arrives in its place. One collision, the nearest, hangs caught in the moment
// of breaking and never finishes.
// A world breaks into about twenty chunks, each a block of its crust: the land on top, rock under it narrowing
// to a root, like an island torn loose. They tumble as they fly, glow underneath while they are hot, and wear
// away to nothing. (Until 2026-10-14 they were eight curved slices of the world's surface, with no thickness.)
// The sky they hang in is breaking too: it is cut into shards like struck glass, each shard knocked a little
// out of line with its neighbours, with light coming through the cracks.
// Included from timeline.glsl, after its hashes.

    const int nvWorldChunks = 20;
    const int nvChunkSides = 7;
    const int nvWorldDebris = 18;
    const int nvWorldEvents = 4;

    // Where each collision hangs (y is up). The first is the one caught mid-break, and the sky cracks around it
    vec3 NvWorldsCentre(int i) {
        return i == 0 ? vec3(-0.510, 0.559, -0.653) :
               i == 1 ? vec3( 0.882, 0.394,  0.259) :
               i == 2 ? vec3(-0.301, 0.622,  0.723) :
                        vec3(-0.901, 0.307,  0.307);
    }

    // Where chunk k of a world lay on it before it broke: spread evenly over the side facing the viewer and a
    // little past the rim, then jostled so the pattern does not show
    vec3 NvChunkSite(float seed, int k) {
        float fk = float(k) + 0.5;
        vec3 random = NvTimelineHash3(vec3(seed * 1.13 + float(k) * 3.7, seed * 0.41 + 5.3, float(k) * 1.9 + 0.2));
        float z = 1.0 - fk / float(nvWorldChunks) * 1.25;
        float around = fk * 2.39996 + random.x * 0.5;
        float r = sqrt(max(1.0 - z * z, 0.0));
        return normalize(vec3(r * cos(around), r * sin(around), z) + (random - 0.5) * 0.18);
    }

    // v turned about a unit axis
    vec3 NvTurn(vec3 v, vec3 axis, float angle) {
        float c = cos(angle), s = sin(angle);
        return v * c + cross(axis, v) * s + axis * dot(axis, v) * (1.0 - c);
    }

    // A chunk's own axes: z out of its land, all of it turned about `axis`
    mat3 NvChunkFrame(vec3 up, vec3 axis, float angle) {
        vec3 across = normalize(cross(up, abs(up.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0)));
        vec3 along = cross(up, across);
        return mat3(NvTurn(across, axis, angle), NvTurn(along, axis, angle), NvTurn(up, axis, angle));
    }

    // What a world is made of: its lowlands (or seas), its highlands, and the colour of its air
    void NvWorldPalette(float kind, out vec3 low, out vec3 high, out vec3 air) {
        if (kind < 0.25)      { low = vec3(0.03, 0.14, 0.50); high = vec3(0.14, 0.40, 0.10); air = vec3(0.40, 0.62, 1.00); } // seas and green land
        else if (kind < 0.50) { low = vec3(0.26, 0.07, 0.05); high = vec3(0.72, 0.36, 0.14); air = vec3(1.00, 0.52, 0.30); } // rust and ochre
        else if (kind < 0.75) { low = vec3(0.36, 0.55, 0.78); high = vec3(0.90, 0.95, 1.00); air = vec3(0.60, 0.85, 1.00); } // ice
        else                  { low = vec3(0.22, 0.08, 0.40); high = vec3(0.70, 0.42, 0.26); air = vec3(0.82, 0.50, 1.00); } // violet and sand
    }

    // Colour of the ground at one point on a world, with cloud over it
    vec3 NvWorldGround(vec3 n, float seed, vec3 low, vec3 high) {
        vec3 p = n * 0.05 + vec3(seed * 0.071, seed * 0.113, seed * 0.047);
        float fine = Noise3D(p * 7.3 + 0.57);
        float relief = Noise3D(p) * 0.50 + Noise3D(p * 2.7 + 0.31) * 0.30 + fine * 0.20;
        vec3 ground = mix(low, high, smoothstep(0.47, 0.53, relief)) * (0.65 + 0.7 * fine);
        float cloud = smoothstep(0.50, 0.70, Noise3D(p * 1.9 + 0.63) * 0.65 + Noise3D(p * 5.3 + 0.21) * 0.35);
        return mix(ground, vec3(0.92, 0.94, 1.00), cloud * 0.55);
    }

    // A world still whole. q is the point looked at, measured from the world's centre in units of its radius.
    // crack = how far the glowing cracks have run from where it was struck; they run where it will break into
    // chunks. rgb = light, a = how much of the sky it hides
    vec4 NvWholeWorld(vec2 q, float crack, float seed, vec3 struck, float kind, vec3 lightDir) {
        float r2 = dot(q, q);
        if (r2 >= 1.0) return vec4(0.0);
        vec3 n = vec3(q, sqrt(1.0 - r2));

        float first = -2.0, second = -2.0;
        for (int k = 0; k < nvWorldChunks; k++) {
            float facing = dot(n, NvChunkSite(seed, k));
            if (facing > first) { second = first; first = facing; }
            else if (facing > second) second = facing;
        }
        float edge = first - second;

        vec3 low, high, air;
        NvWorldPalette(kind, low, high, air);
        float lit = max0(dot(n, lightDir));
        vec3 color = NvWorldGround(n, seed, low, high) * (0.07 + 1.05 * lit);
        color += air * pow(1.0 - n.z, 3.0) * (0.16 + 0.75 * lit);

        // Cracks run out from the place it was struck, alight from inside
        float reached = smoothstep(1.0 - crack * 2.3, 1.3 - crack * 2.3, dot(n, struck));
        float seam = exp(-edge / 0.006) * reached;
        float scorch = exp(-edge / 0.035) * reached;
        color = mix(color, vec3(0.04, 0.015, 0.01), scorch * 0.75);
        color += vec3(1.00, 0.30, 0.05) * scorch * 0.8 + vec3(1.00, 0.62, 0.25) * seam * 3.0;

        float cover = smoothstep(1.0, 0.97, r2);
        return vec4(color * cover, cover);
    }

    // The line of sight at q against one chunk: its land on top (face 0), the broken foot of its root (face 1), one
    // corner of the land broken off (face 2) and nvChunkSides sides, uneven, leaning in toward that foot. centre = the middle of its land, size = about half its width.
    // t = how far toward the viewer the surface seen is, local = that point in the chunk's own axes, edge = how near
    // it is to a corner of the shape, thick = how much of the chunk the line passes through
    bool NvChunkHit(vec2 q, vec3 centre, mat3 frame, float size, float seed,
                    out float t, out vec3 normal, out vec3 local, out float edge, out float thick, out int face) {
        vec3 o = vec3(q - centre.xy, -centre.z) * frame;
        vec3 d = vec3(0.0, 0.0, 1.0) * frame;
        float near = -1e4, far = 1e4, far2 = 1e4;
        vec3 seen = vec3(0.0, 0.0, 1.0);
        face = 0;
        for (int j = 0; j < nvChunkSides + 3; j++) {
            vec3 random = NvTimelineHash3(vec3(seed * 1.7 + float(j) * 2.3, float(j) * 0.7 + 1.1, seed * 0.3 + 0.4));
            vec3 n;
            float h;
            if (j == 0) { n = normalize(vec3((random.xy - 0.5) * 0.35, 1.0)); h = 0.0; }   // the land, a little out of level
            else if (j == 1) { n = vec3(0.0, 0.0, -1.0); h = size * (1.0 + 0.5 * random.z); }
            else if (j == 2) {
                float a = random.x * tau;
                n = normalize(vec3(cos(a), sin(a), 0.6 + 0.7 * random.y));
                h = size * (0.35 + 0.4 * random.z) * length(n.xy);
            } else {
                float a = (float(j - 3) + 0.85 * (random.x - 0.5)) * tau / float(nvChunkSides);
                n = normalize(vec3(cos(a), sin(a), -(0.35 + 0.8 * random.y)));
                h = size * (0.55 + 0.7 * random.z) * length(n.xy);
            }
            float nd = dot(n, d), room = h - dot(n, o);
            if (abs(nd) < 1e-5) {
                if (room < 0.0) return false;
                continue;
            }
            float s = room / nd;
            if (nd > 0.0) {
                if (s < far) { far2 = far; far = s; seen = n; face = j; }
                else far2 = min(far2, s);
            } else near = max(near, s);
        }
        if (near >= far) return false;
        t = far;
        normal = frame * seen;
        local = o + d * far;
        thick = far - near;
        edge = min(far2 - far, thick);
        return true;
    }

    // What a chunk looks like where it is seen. home = where that point was on the whole world, for its land.
    // heat = how hot its broken underside still is
    vec4 NvChunkShade(int face, vec3 normal, vec3 local, vec3 home, float size, float edge, float thick, float heat,
                      float seed, vec3 low, vec3 high, vec3 lightDir) {
        float lit = max0(dot(normal, lightDir));
        float below = clamp(-local.z / size, 0.0, 2.0);
        vec3 color;
        if (face == 0) {
            color = NvWorldGround(home, seed, low, high) * (0.07 + 1.05 * lit);
        } else {
            // rock in layers under a skin of soil, coloured a little by the world it came from
            float grain = Noise3D(home * 0.21 + seed * 0.07);
            float strata = fract(below * 4.5 + grain * 0.5);
            vec3 rock = mix(vec3(0.17, 0.13, 0.10), vec3(0.36, 0.32, 0.28), smoothstep(0.2, 0.8, strata));
            rock *= mix(vec3(1.0), high * 1.6 + 0.2, 0.22);
            vec3 soil = mix(vec3(0.20, 0.12, 0.06), low, 0.25);
            color = mix(soil, rock, smoothstep(0.06, 0.16, below)) * (0.05 + 0.95 * lit);
            // the underside still glows where it tore away from the heart
            float glow = face == 1 ? 0.9 + 0.6 * grain : smoothstep(0.35, 1.2, below) * (0.55 + 0.9 * grain);
            color += vec3(1.00, 0.36, 0.07) * glow * heat * 1.6;
        }
        // its edges: dark where it broke, and alight from inside while it is hot
        float rim = exp(-edge / (0.03 * size));
        color = color * (1.0 - 0.45 * rim) + vec3(1.00, 0.55, 0.20) * rim * heat * 1.2;
        float cover = smoothstep(0.0, 0.03 * size, thick);
        return vec4(color * cover, cover);
    }

    // A world gone to chunks. q as for NvWholeWorld. spread = how far they have flown, crumble = how far they have
    // worn away (each at its own pace, shrinking to nothing), heat = how hot their undersides still are
    vec4 NvWorldChunks(vec2 q, float spread, float crumble, float heat, float seed, float kind, vec3 lightDir) {
        if (dot(q, q) > pow2(1.6 + spread * 1.6)) return vec4(0.0);

        float bestT = -1e4, bestSize = 1.0, bestEdge = 1.0, bestThick = 0.0;
        int bestFace = -1;
        vec3 bestNormal = vec3(0.0), bestLocal = vec3(0.0), bestSample = vec3(0.0);
        for (int k = 0; k < nvWorldChunks; k++) {
            vec3 random = NvTimelineHash3(vec3(seed * 0.37 + float(k) * 9.1, float(k) * 4.3 + 0.7, seed * 2.1 + 1.9));
            float wear = clamp(crumble * (1.2 + 0.8 * random.y) - 0.25 * random.z, 0.0, 1.0);
            float size = (0.24 + 0.16 * random.x) * (1.0 - wear);
            if (size < 0.012) continue;

            vec3 site = NvChunkSite(seed, k);
            vec3 flight = normalize(vec3(site.xy + (random.yz - 0.5) * 0.5, 0.25 + 0.3 * site.z));
            vec3 centre = site + flight * spread * (0.6 + 0.8 * random.z);
            if (distance(q, centre.xy) > size * 1.9) continue;

            vec3 axis = normalize(random.zxy * 2.0 - 0.999);
            float spin = spread * (0.8 + 2.2 * random.x) * (random.y < 0.5 ? -1.0 : 1.0);
            float t, edge, thick;
            vec3 normal, local;
            int face;
            if (!NvChunkHit(q, centre, NvChunkFrame(site, axis, spin), size, seed + float(k) * 3.1, t, normal, local, edge, thick, face)) continue;
            if (t > bestT) {
                bestT = t; bestSize = size; bestEdge = edge; bestThick = thick; bestFace = face;
                bestNormal = normal; bestLocal = local;
                bestSample = site + NvChunkFrame(site, axis, 0.0) * local;   // where this bit of land lay
            }
        }
        if (bestFace < 0) return vec4(0.0);

        vec3 low, high, air;
        NvWorldPalette(kind, low, high, air);
        return NvChunkShade(bestFace, bestNormal, bestLocal, bestSample, bestSize, bestEdge, bestThick, heat, seed, low, high, lightDir);
    }

    // The molten heart left when a world breaks, which cools into the world that comes after
    vec4 NvWorldHeart(vec2 q, float radius, float cooled, float seed, float kind, vec3 lightDir, float time) {
        float r2 = dot(q, q) / (radius * radius);
        if (r2 >= 1.0) return vec4(0.0);
        vec3 n = vec3(q / radius, sqrt(1.0 - r2));

        float churn = Noise3D(n * 0.05 + vec3(seed * 0.13, time * 0.0011, seed * 0.29)) * 0.6
                    + Noise3D(n * 0.13 + vec3(seed * 0.31, seed * 0.17, time * 0.0017)) * 0.4;
        vec3 molten = mix(vec3(1.00, 0.30, 0.05), vec3(1.00, 0.88, 0.60), smoothstep(0.40, 0.75, churn) * n.z) * (0.5 + 2.6 * churn * churn);

        vec3 low, high, air;
        NvWorldPalette(kind, low, high, air);
        float lit = max0(dot(n, lightDir));
        vec3 newWorld = NvWorldGround(n, seed + 41.0, low, high) * (0.07 + 1.05 * lit) + air * pow(1.0 - n.z, 3.0) * (0.16 + 0.75 * lit);

        // It cools from the highlands down: the last of the fire is left in the low places, as rivers
        float crust = smoothstep(churn - 0.25, churn + 0.10, cooled * 1.35 - 0.2);
        return vec4(mix(molten, newWorld, crust), 1.0) * smoothstep(1.0, 0.96, r2);
    }

    // One collision. rgb = light, a = how much of the sky behind it is hidden
    vec4 NvWorldsCollision(vec3 direction, int i, float time) {
        vec3 centre = NvWorldsCentre(i);
        float facing = dot(direction, centre);
        if (facing < 0.55) return vec4(0.0);

        float fi = float(i);
        float size = i == 0 ? 0.27 : 0.065 + 0.012 * fi;

        // A flat frame on the sky, turned so each collision comes in along its own line
        vec3 side = normalize(cross(centre, vec3(0.0, 1.0, 0.0)));
        vec3 upward = cross(side, centre);
        vec2 p = vec2(dot(direction, side), dot(direction, upward)) / (facing * size);
        if (dot(p, p) > 64.0) return vec4(0.0);
        float turn = 0.6 + fi * 2.1;
        p = vec2(p.x * cos(turn) + p.y * sin(turn), p.y * cos(turn) - p.x * sin(turn));

        // The nearest one is held in the moment of breaking and only rocks a little either way. The others
        // run their whole course and then begin again as a different pair of worlds
        float phase, seed;
        if (i == 0) {
            phase = 0.47 + 0.07 * sin(time * 0.013 * NV_TIMELINE_WORLDS_SPEED);
            seed = 3.7;
        } else {
            float clock = time * NV_TIMELINE_WORLDS_SPEED / (150.0 + 35.0 * fi) + 0.37 * fi + 0.12;
            phase = fract(clock);
            seed = fi * 13.1 + floor(clock) * 5.3;
        }

        // They come up out of the distance to meet, and what is left at the end goes back into it
        float nearness = mix(0.25, 1.0, smoothstep(0.0, 0.15, phase)) * mix(1.0, 0.2, smoothstep(0.88, 1.0, phase));
        float presence = smoothstep(0.0, 0.05, phase) * (1.0 - smoothstep(0.93, 1.0, phase));
        p /= nearness;
        if (dot(p, p) > 49.0 || presence < 0.002) return vec4(0.0);

        const float impact = 0.30;
        float after = phase - impact;
        float kindA = i == 0 ? 0.1 : NvTimelineHash(seed + 1.0), kindB = fract(kindA + 0.25 + 0.5 * NvTimelineHash(seed + 2.0));
        float kindNew = fract(kindA + 0.5);
        vec3 lightDir = normalize(vec3(-0.45, 0.55, 0.70));

        // The smaller world falls in from the side, faster and faster, and strikes a little off centre
        float radiusB = 0.42 + 0.18 * NvTimelineHash(seed + 3.0);
        float fall = clamp(phase / impact, 0.0, 1.0);
        vec2 centreB = vec2(mix(5.6, 0.74 + radiusB * 0.55, fall * fall), 0.20);
        vec2 wound = vec2(0.86, 0.12);
        vec3 struck = normalize(vec3(wound, 0.45));

        vec4 scene = vec4(0.0);

        // The heart, behind everything, seen once the shards have parted
        float broken = clamp(after / 0.45, 0.0, 1.0);
        if (after > 0.0) {
            float heartRadius = mix(0.56, 0.86, smoothstep(0.55, 0.85, phase));
            float cooled = smoothstep(0.60, 0.90, phase);
            scene = NvWorldHeart(p, heartRadius, cooled, seed, kindNew, lightDir, time);
            // and the fire around it, which lights the shards from behind
            float blaze = (1.0 - cooled) * smoothstep(0.0, 0.08, after);
            scene.rgb += vec3(1.00, 0.45, 0.14) * blaze * 0.55 / (1.0 + pow2(length(p) / 0.75)) * (1.0 - scene.a);
        }

        // The struck world
        float crackA = smoothstep(0.20, 0.38, phase);
        vec4 worldA = after > 0.0
            ? NvWorldChunks(p, 1.05 * pow(broken, 0.7), smoothstep(0.58, 0.88, phase), exp(-after * 3.5), seed, kindA, lightDir)
            : NvWholeWorld(p, crackA, seed, struck, kindA, lightDir);
        scene = scene * (1.0 - worldA.a) + worldA;

        // The world that struck it. It breaks faster and is gone sooner
        float brokenB = clamp(after / 0.30, 0.0, 1.0);
        float crumbleB = smoothstep(0.36, 0.62, phase);
        if (crumbleB < 0.999) {
            vec2 qB = (p - centreB) / radiusB - vec2(0.6, 0.0) * pow(brokenB, 0.5); // its wreck is thrown back the way it came
            vec3 lightB = vec3(-lightDir.x, lightDir.yz);
            vec4 worldB = after > 0.0
                ? NvWorldChunks(vec2(-qB.x, qB.y), 2.1 * pow(brokenB, 0.5), crumbleB, exp(-after * 5.0), seed + 23.0, kindB, lightB)
                : NvWholeWorld(vec2(-qB.x, qB.y), smoothstep(0.24, 0.33, phase), seed + 23.0, struck, kindB, lightB);
            scene = scene * (1.0 - worldB.a) + worldB;
        }

        vec2 fromWound = p - wound;
        float woundDistance = length(fromWound);

        if (after > 0.0) {
            // Wreckage thrown out from the wound: small chunks of land, white-hot at first, then dark and lit only by the sun
            float thrown = pow(clamp(after / 0.55, 0.0, 1.0), 0.6);
            float lingering = 1.0 - smoothstep(0.62, 0.90, phase);
            vec3 lowA, highA, airA;
            NvWorldPalette(kindA, lowA, highA, airA);
            for (int k = 0; k < nvWorldDebris; k++) {
                vec3 random = NvTimelineHash3(vec3(seed * 0.91 + float(k) * 5.3, float(k) * 2.9 + 1.3, seed * 1.7 + 4.1));
                float angle = random.x * tau;
                vec2 rock = wound + vec2(cos(angle) * 0.75 - 0.35, sin(angle)) * (0.6 + 5.2 * random.y * random.y) * thrown;
                float rockSize = (0.03 + 0.07 * random.z * random.z) * lingering;
                if (rockSize < 0.004 || distance(p, rock) > rockSize * 1.9) continue;
                vec3 up = normalize(vec3(cos(angle), sin(angle), 0.6));
                mat3 frame = NvChunkFrame(up, normalize(random.yzx * 2.0 - 0.999), after * (4.0 + 9.0 * random.x));
                float t, edge, thick;
                vec3 normal, local;
                int face;
                if (!NvChunkHit(p, vec3(rock, 1.2), frame, rockSize, seed + float(k) * 7.3, t, normal, local, edge, thick, face)) continue;
                float heat = exp(-after * (5.0 + 22.0 * random.z));
                vec4 chunk = NvChunkShade(face, normal, local, up + local / rockSize * 0.1, rockSize, edge, thick, heat, seed, lowA, highA, lightDir);
                chunk.rgb += vec3(1.00, 0.50, 0.14) * heat * 2.0 * chunk.a;
                scene = scene * (1.0 - chunk.a) + chunk;
            }

            // Dust and fire blown out of the wound, thinning as it spreads
            float plumeNoise = Noise3D(vec3(p * 0.011, seed * 0.07 + time * 0.0005) + 0.4) * 0.6 + Noise3D(vec3(p * 0.031, seed * 0.19) + 0.7) * 0.4;
            float plumeReach = 0.5 + 4.5 * thrown;
            float plume = exp(-woundDistance / (plumeReach * 0.5)) * smoothstep(0.30, 0.75, plumeNoise) * lingering / (0.6 + plumeReach * 0.5);
            scene.rgb += mix(vec3(1.00, 0.48, 0.16), vec3(0.62, 0.34, 0.52), smoothstep(0.0, 0.25, after)) * plume * 1.4;

            // The shock: a ring standing across the line of the blow, running out and fading
            float ringRadius = 9.0 * pow(after, 0.6);
            float ringDistance = length(vec2(fromWound.x / 0.42, fromWound.y)) - ringRadius;
            float ring = exp(-pow2(ringDistance / (0.04 + 0.025 * ringRadius))) * exp(-after * 11.0);
            scene.rgb += vec3(0.62, 0.80, 1.00) * ring * 1.6;
        }

        // The flash of the blow itself, and the glow where the two worlds grind together just before it
        float flash = after > 0.0 ? exp(-after * 55.0) : exp(after * 300.0) * 0.5;
        scene.rgb += vec3(1.00, 0.90, 0.74) * flash * 7.0 / (1.0 + pow2(woundDistance / 0.33));

        // (nothing of it reaches the edge of the patch of sky it is worked out in)
        scene.rgb *= smoothstep(49.0, 25.0, dot(p, p));
        return scene * presence * vec4(vec3(NV_TIMELINE_WORLDS), 1.0);
    }

    // Far worlds dying: all over the sky, a point flares white and a ring runs out from it and fades. Each is a
    // collision too far off to see as more than that, and there is always one going off somewhere
    vec3 NvDistantDeaths(vec3 direction, float time) {
        const float scale = 11.0;
        vec3 p = direction * scale;
        vec3 cell = floor(p);
        vec3 random = NvTimelineHash3(cell + 977.0);
        vec3 random2 = NvTimelineHash3(cell + 1543.3);
        if (random2.x > 0.26) return vec3(0.0);

        vec3 place = cell + 0.36 + 0.28 * random;
        float placeLength = length(place);
        if (abs(placeLength - scale) > 0.25) return vec3(0.0);
        float d = length(p - place * (scale / placeLength));
        if (d > 0.36) return vec3(0.0);

        // It is over quickly, and then that place is dark for a long while before the next
        float age = fract(time * NV_TIMELINE_WORLDS_SPEED / (30.0 + 50.0 * random2.y) + random2.z * 7.0) * 4.0;
        if (age > 1.0) return vec3(0.0);
        float flash = exp(-age * 9.0);
        float ringDistance = (d - 0.30 * sqrt(age)) / (0.006 + 0.012 * age);
        float ring = exp(-ringDistance * ringDistance) * pow(1.0 - age, 3.0) * smoothstep(0.0, 0.05, age);
        float ember = exp(-pow2(d / 0.03)) * pow2(1.0 - age);

        return (vec3(1.00, 0.93, 0.80) * flash * 0.006 / (d * d + 0.0006)
              + mix(vec3(1.00, 0.60, 0.25), vec3(0.70, 0.40, 1.00), age) * ring * 0.45
              + vec3(1.00, 0.45, 0.15) * ember * 1.2) * smoothstep(0.36, 0.24, d) * NV_TIMELINE_WORLDS;
    }

    // Every collision in the sky. rgb = light, a = how much of the sky behind is hidden
    vec4 NvWorldsCollide(vec3 direction, float time) {
        vec4 worlds = vec4(0.0);
        if (NV_TIMELINE_WORLDS > 0.001) {
            for (int i = 0; i < nvWorldEvents; i++) {
                vec4 collision = NvWorldsCollision(direction, i, time);
                worlds = worlds * (1.0 - collision.a) + collision;
            }
        }
        return worlds;
    }

    // A galaxy broken like a dropped plate. g is the point looked at, in the galaxy's own plane. It comes back as
    // the point of the whole galaxy that has ended up there; rim = nearness to the broken edge of its shard.
    // False in the gaps between shards
    bool NvGalaxyShards(inout vec2 g, float seed, float spread, out float rim) {
        const int count = 7;
        vec2 middles[count];
        for (int k = 0; k < count; k++) {
            vec3 random = NvTimelineHash3(vec3(seed * 2.3 + float(k) * 4.1, float(k) * 6.7 + 0.5, seed * 0.9 + 3.3));
            middles[k] = (random.xy * 2.0 - 1.0) * (k == 0 ? 0.25 : 1.25); // one shard keeps the heart
        }
        for (int k = 0; k < count; k++) {
            vec2 gk = g - middles[k] * spread * (0.6 + 0.9 * NvTimelineHash(seed + float(k) * 2.9));
            // (the breaks are ragged, not ruled)
            vec2 ragged = gk + (vec2(Noise3D(vec3(gk * 0.03, seed * 0.31)), Noise3D(vec3(gk * 0.03, seed * 0.31 + 0.5))) - 0.5) * 0.16;
            float first = 99.0, second = 99.0;
            int nearest = 0;
            for (int j = 0; j < count; j++) {
                float d = distance(ragged, middles[j]);
                if (d < first) { second = first; first = d; nearest = j; }
                else if (d < second) second = d;
            }
            if (nearest != k) continue;
            g = gk;
            rim = second - first;
            return true;
        }
        rim = 0.0;
        return false;
    }

    // How broken the sky is in this direction, 0 to 1 and beyond. Whole regions of it are untouched
    float NvSkyFractureAmount(vec3 direction, vec3 galaxyA, vec3 galaxyB, float time) {
        float regions = Noise3D(direction * 0.013 + vec3(0.71, 0.23, 0.49) + time * 0.00002);
        float amount = smoothstep(0.50, 0.66, regions) * 0.8;
        // It is worst around the breaking world and through the two great galaxies
        amount = max(amount, smoothstep(0.78, 0.96, dot(direction, NvWorldsCentre(0))));
        amount = max(amount, smoothstep(0.80, 0.96, max(dot(direction, galaxyA), dot(direction, galaxyB))) * 0.7);
        return amount * NV_TIMELINE_FRACTURE;
    }

    // The sky as struck glass. xyz = where to look for what lies behind this shard, which has slipped out of
    // line with its neighbours. w = light coming through the cracks. shade = this shard's own brightness
    vec4 NvSkyFracture(vec3 direction, float amount, float time, out float shade) {
        shade = 1.0;
        if (amount < 0.004) return vec4(direction, 0.0);

        // Shards are the cells nearest to points scattered through space, cut where they meet the sky.
        // The sky is bent a little first, so no crack runs quite straight
        vec3 bend = vec3(Noise3D(direction * 0.043 + 0.17), Noise3D(direction * 0.043 + 0.59), Noise3D(direction * 0.043 + 0.83)) - 0.5;
        vec3 p = direction * 3.6 + bend * 0.9;
        vec3 cell = floor(p);
        vec3 toFirst = vec3(9.0), shard = vec3(0.0), firstCell = vec3(0.0);
        float first = 99.0;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    vec3 neighbour = vec3(x, y, z);
                    vec3 random = NvTimelineHash3(cell + neighbour + 311.0);
                    vec3 toPoint = neighbour + random - (p - cell);
                    float d = dot(toPoint, toPoint);
                    if (d < first) { first = d; toFirst = toPoint; shard = random; firstCell = neighbour; }
                }
            }
        }
        // and then how far it is to the nearest wall of that shard
        float edge = 9.0;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    vec3 neighbour = vec3(x, y, z);
                    if (neighbour == firstCell) continue;
                    vec3 toPoint = neighbour + NvTimelineHash3(cell + neighbour + 311.0) - (p - cell);
                    edge = min(edge, dot(0.5 * (toFirst + toPoint), normalize(toPoint - toFirst)));
                }
            }
        }

        // Each shard has turned a few degrees about an axis of its own, and goes on shifting
        vec3 axis = normalize(shard * 2.0 - 1.0);
        float slip = (0.025 + 0.050 * shard.z) * amount * (0.75 + 0.25 * sin(time * 0.04 + shard.x * tau));
        vec3 behind = normalize(direction + cross(axis, direction) * slip);
        shade = 1.0 + (shard.y - 0.5) * 0.55 * min1(amount);

        // Every crack is a hairline. Light breaks through only along some stretches of it, and those come and go
        float lit = smoothstep(0.50, 0.78, Noise3D(direction * 0.052 + vec3(0.29, 0.61, time * 0.0007)));
        float hairline = exp(-pow2(edge / 0.005)) * 0.55;
        float breach = exp(-pow2(edge / (0.006 + 0.008 * lit))) * 2.6 + 0.16 / (1.0 + pow2(edge / 0.05));
        float light = (hairline + breach * lit) * min(amount, 1.5);
        return vec4(behind, light);
    }



    // One shell of stars over the whole sphere, above and below. The sphere is cut into cubes, a cube holds at most
    // one star, and a star that would land outside its own cube is dropped so that none is ever cut in half
    vec3 NvTimelineStars(vec3 direction, float scale, float chance) {
        vec3 p = direction * scale;
        vec3 cell = floor(p);
        vec3 random = NvTimelineHash3(cell + 2048.0);
        vec3 random2 = NvTimelineHash3(cell + 2359.7);
        if (random2.x > chance) return vec3(0.0);

        vec3 starPos = cell + 0.3 + 0.4 * random;
        float starPosLength = length(starPos);
        if (abs(starPosLength - scale) > 0.2) return vec3(0.0);
        starPos *= scale / starPosLength;

        float magnitude = random2.y * random2.y * random2.y;
        float star = 1.0 - min1(length(p - starPos) / (0.065 + 0.035 * magnitude));
        star *= star;
        // Every star blinks on its own beat, some slowly and some fast, and never quite goes out
        float blink = 0.5 + 0.5 * sin(frameTimeCounter * (0.8 + 5.0 * random.x) * NV_TIMELINE_STAR_BLINK_SPEED + random.y * tau);
        star *= mix(1.0, 0.2 + 1.6 * blink * blink, NV_TIMELINE_STAR_BLINK);

        vec3 starColor = random.z < 0.45 ? vec3(0.65, 0.80, 1.00) :
                         random.z < 0.75 ? vec3(1.00, 0.97, 0.94) :
                         random.z < 0.90 ? vec3(0.95, 0.70, 1.00) :
                                           vec3(1.00, 0.80, 0.60);
        return starColor * star * (0.25 + 2.0 * magnitude);
    }

    // Clouds of colour hanging in the void in every direction. Two layers at different sizes: broad banks of blue
    // and violet, and smaller, brighter knots of magenta, teal and ember inside and between them.
    // The pack's noise is read in 3D, so there is no seam and no pole
    vec3 NvTimelineNebula(vec3 direction, float time) {
        vec3 drift = time * vec3(0.00004, 0.00002, 0.00003);

        vec3 p = direction * 0.024 + vec3(0.31, 0.57, 0.13) + drift;
        float shape = Noise3D(p) * 0.55 + Noise3D(p * 2.3 + 0.41) * 0.30 + Noise3D(p * 5.1 + 0.77) * 0.15;
        float banks = smoothstep(0.36, 0.74, shape);

        vec3 q = direction * 0.055 + vec3(0.83, 0.21, 0.46) - drift * 1.7;
        float detail = Noise3D(q) * 0.6 + Noise3D(q * 2.6 + 0.29) * 0.4;
        float knots = smoothstep(0.50, 0.82, detail) * (0.35 + 0.65 * banks);

        float hue = Noise3D(direction * 0.017 + 0.63);
        float ember = smoothstep(0.60, 0.80, Noise3D(direction * 0.021 + 0.19));

        // Violet and royal purple lead, with indigo in the gaps and a little teal for contrast
        vec3 bankColor = mix(vec3(0.20, 0.14, 0.85), vec3(0.62, 0.12, 0.82), smoothstep(0.30, 0.60, hue));
        bankColor = mix(bankColor, vec3(0.10, 0.45, 0.70), smoothstep(0.74, 0.92, hue));

        vec3 knotColor = mix(vec3(1.00, 0.30, 0.78), vec3(0.62, 0.40, 1.00), smoothstep(0.40, 0.60, hue));
        knotColor = mix(knotColor, vec3(1.00, 0.62, 0.28), ember * 0.6);

        // The giants: a few nebulae so large that one fills a quarter of the sky, with bright folded edges
        // where the cloud is thickest and a rose-gold light caught inside them
        vec3 g = direction * 0.0095 + vec3(0.17, 0.71, 0.44) + drift * 0.5;
        float giantShape = Noise3D(g) * 0.6 + Noise3D(g * 2.1 + 0.33) * 0.27 + Noise3D(g * 4.7 + 0.61) * 0.13;
        float giant = smoothstep(0.47, 0.74, giantShape); // high enough that dark sky is left between them
        float folds = smoothstep(0.50, 0.85, Noise3D(g * 6.3 + 0.27) * 0.6 + detail * 0.4) * giant;
        float giantHue = Noise3D(direction * 0.006 + 0.81);
        vec3 giantColor = mix(vec3(0.42, 0.10, 0.90), vec3(0.95, 0.20, 0.72), smoothstep(0.35, 0.65, giantHue));
        vec3 foldColor = mix(vec3(1.00, 0.55, 0.85), vec3(1.00, 0.78, 0.50), smoothstep(0.55, 0.80, giantHue));

        return bankColor * banks * (0.4 + 0.6 * banks) * 0.16 + knotColor * knots * 0.22
             + (giantColor * giant * (0.3 + 0.7 * giant) * 0.30 + foldColor * folds * 0.34) * NV_TIMELINE_GIANT_NEBULAE;
    }

    // A band of light right round the sky, like the one over the Overworld at night: a glow with a warm core,
    // dark lanes down its middle, and stars crowding into it. rgb = glow, a = how deep in the band
    vec4 NvTimelineGalaxyBand(vec3 direction) {
        // Its plane stands steeply across the ring, so it arches overhead and passes underfoot
        const vec3 axis = vec3(0.819, 0.287, 0.497);
        const vec3 coreDirection = vec3(-0.330, -0.087, 0.940);
        float across = dot(direction, axis);
        float core = pow2(max0(dot(direction, coreDirection)));
        float width = 0.17 * (0.7 + 0.7 * core);
        float band = exp(-pow2(across / width));
        if (band < 0.004) return vec4(0.0);

        float structure = Noise3D(direction * 0.047 + 0.37) * 0.5 + Noise3D(direction * 0.11 + 0.71) * 0.3 + Noise3D(direction * 0.26 + 0.13) * 0.2;
        float lanes = smoothstep(0.42, 0.70, Noise3D(direction * vec3(0.10, 0.19, 0.10) + 0.53)) * exp(-pow2(across / (width * 0.5))) * 0.8;
        float glow = band * (0.12 + 3.4 * structure * structure * structure) * (0.5 + 1.2 * core) * (1.0 - 0.85 * lanes);

        vec3 bandColor = mix(vec3(0.62, 0.42, 1.00), vec3(1.00, 0.62, 0.86), core * 0.75); // violet arms, a rose core
        return vec4(bandColor * glow * 0.20, band * (1.0 - 0.7 * lanes));
    }

    // Where a far galaxy sits: spread over the sphere, kept off the ring so the timeline does not drown them
    vec3 NvTimelineGalaxyCentre(float fi, out vec3 random) {
        random = NvTimelineHash3(vec3(fi * 7.31 + 1.7, fi * 3.17 + 9.1, fi * 5.93 + 4.3));
        // The second of the two great ones is put where it can be seen, well above the ring
        if (fi == 1.0) return vec3(0.346, 0.574, 0.743);
        float y = (random.x * 2.0 - 1.0) * 0.9;
        y += sign(y) * 0.12 * (1.0 - abs(y));
        float angle = random.y * tau;
        return vec3(sqrt(max(1.0 - y * y, 0.0)) * cos(angle), y, sqrt(max(1.0 - y * y, 0.0)) * sin(angle));
    }

    // Far galaxies: a handful of small spirals and smudges at fixed places around the sphere, each turning slowly
    vec3 NvTimelineGalaxies(vec3 direction, float time) {
        vec3 galaxies = vec3(0.0);
        for (int i = 0; i < 9; i++) {
            float fi = float(i);
            vec3 random;
            vec3 centre = NvTimelineGalaxyCentre(fi, random);

            float facing = dot(direction, centre);
            if (facing < (i < 2 ? 0.70 : 0.95)) continue;

            // a flat frame on the sky at the galaxy, tipped and squashed so each one is seen at its own angle
            vec3 side = normalize(cross(centre, vec3(0.31, 0.83, 0.46)));
            vec3 upward = cross(side, centre);
            vec2 local = vec2(dot(direction, side), dot(direction, upward));
            float spin = random.z * tau;
            local = vec2(local.x * cos(spin) + local.y * sin(spin), local.y * cos(spin) - local.x * sin(spin));
            local.y /= 0.35 + 0.65 * NvTimelineHash(fi * 11.7);

            // Two of them are close enough to be landmarks; the rest are far off
            float size = i < 2 ? 0.19 + 0.03 * fi : 0.04 + 0.06 * NvTimelineHash(fi * 2.9);
            local /= size;
            if (dot(local, local) > 4.5 * 4.5) continue;

            // The two great ones are breaking up: each is in shards that drift apart, their broken edges alight
            if (i < 2) {
                float spread = (0.26 + 0.08 * sin(time * 0.011 * NV_TIMELINE_WORLDS_SPEED + fi * 2.0)) * NV_TIMELINE_FRACTURE;
                float rim;
                if (!NvGalaxyShards(local, fi + 1.0, spread, rim)) continue;
                float r = length(local);
                float around = atan(local.y, local.x);

                // Close enough to make out: two bright arms knotted with young stars, dust between them, a gold heart
                float arm = pow(0.5 + 0.5 * cos(2.0 * around - 6.0 * log(r + 0.1) + time * 0.02 * NV_TIMELINE_SPEED), 2.5);
                float knots = Noise3D(vec3(local * 0.045, fi * 0.37) + 0.21);
                float disc = exp(-r * 1.3) * (0.10 + 1.9 * arm * (0.45 + 1.1 * knots)) * smoothstep(2.3, 1.1, r);
                float heart = exp(-r * r * 9.0) * 3.5 + exp(-r * 4.0) * 1.3;
                vec3 armColor = mix(vec3(0.50, 0.66, 1.00), vec3(1.00, 0.50, 0.80), smoothstep(0.55, 0.80, knots));
                vec3 great = armColor * disc * 2.6 + vec3(1.00, 0.88, 0.66) * heart;
                // the breaks themselves, brightest where they cut through the thick of it
                great += vec3(0.90, 0.92, 1.00) * exp(-rim / 0.04) * (0.05 * smoothstep(2.2, 1.0, r) + disc * 3.0 + heart) * NV_TIMELINE_FRACTURE;
                galaxies += great;
                continue;
            }
            float r = length(local);

            float arms = 0.55 + 0.45 * cos(2.0 * atan(local.y, local.x) - 5.0 * log(r + 0.08) + time * 0.02 * NV_TIMELINE_SPEED);
            float disc = exp(-r * 1.6) * mix(1.0, arms, smoothstep(0.15, 0.6, r));
            float bulge = exp(-r * r * 14.0);

            // Purple through magenta in the arms, and a pale lilac heart
            vec3 discColor = mix(vec3(0.50, 0.22, 1.00), vec3(1.00, 0.28, 0.80), NvTimelineHash(fi * 4.1));
            discColor = mix(discColor, vec3(0.75, 0.60, 1.00), smoothstep(1.0, 0.0, r) * 0.5);
            galaxies += (discColor * disc * 0.75 + vec3(0.96, 0.84, 1.00) * bulge * 0.9) * (0.6 + 0.4 * random.z);
        }
        return galaxies;
    }

    vec3 NvTimelineSky(vec3 direction) {
        float time = frameTimeCounter;
        float phi = atan(direction.z, direction.x) + time * 0.004 * NV_TIMELINE_SPEED; // the whole ring turns, slowly
        float elevation = asin(clamp(direction.y, -1.0, 1.0));

        vec3 sky = NvTimelineVoid(direction.y);

        // Curtains: tall faint streaks hanging in the void, brighter toward the ring
        float around = phi / tau;
        float curtain = pow(NvTimelineNoise(vec2(around * 1.0, 0.37 + time * 0.0004)), 2.0)
                      * NvTimelineNoise(vec2(around * 3.0, elevation * 0.02 + time * 0.0005));
        vec3 curtainColor = mix(vec3(0.05, 0.35, 0.55), vec3(0.45, 0.12, 0.60), NvTimelineNoise(vec2(around * 1.0 + 0.5, 0.71)));
        // (gone well before the poles, where they would otherwise meet in a point)
        sky += curtainColor * curtain * exp(-abs(elevation) * 2.2) * smoothstep(1.1, 0.45, abs(elevation)) * 0.14 * NV_TIMELINE_CURTAINS;

        // The sky is breaking. Everything far away is seen through its shards, each a little out of line with
        // the next, so a galaxy that lies across a crack is cut and its pieces no longer meet
        vec3 randomA, randomB;
        vec3 galaxyA = NvTimelineGalaxyCentre(0.0, randomA), galaxyB = NvTimelineGalaxyCentre(1.0, randomB);
        float shardShade;
        float fractureAmount = NvSkyFractureAmount(direction, galaxyA, galaxyB, time);
        vec4 fracture = NvSkyFracture(direction, fractureAmount, time, shardShade);
        vec3 behind = fracture.xyz;

        // Stars and nebulae fill the whole sphere, overhead and underfoot alike
        vec3 deepSky = NvTimelineNebula(behind, time) * NV_TIMELINE_NEBULA;

        vec4 galaxyBand = NvTimelineGalaxyBand(behind);
        deepSky += (galaxyBand.rgb + NvTimelineGalaxies(behind, time) * 0.5) * NV_TIMELINE_GALAXIES;

        // Four shells of stars, from a few bright ones to a fine dust. More of every kind inside the galaxy band
        float crowd = 1.0 + 1.2 * galaxyBand.a * NV_TIMELINE_GALAXIES;
        deepSky += (NvTimelineStars(behind, 42.0, 0.55 * crowd) * 2.0
                  + NvTimelineStars(behind.zxy, 70.0, 0.60 * crowd) * 1.3
                  + NvTimelineStars(behind.yzx, 105.0, 0.60 * crowd)
                  + NvTimelineStars(behind.xzy, 150.0, 0.55 * crowd) * 0.75) * 1.3 * NV_TIMELINE_STARS;
        deepSky += NvDistantDeaths(behind, time);
        sky += deepSky * shardShade;

        // Light through the cracks: white at the break, violet to rose around it
        float crackHue = Noise3D(direction * 0.021 + 0.37);
        sky += mix(vec3(0.62, 0.66, 1.00), vec3(1.00, 0.56, 0.86), smoothstep(0.35, 0.65, crackHue)) * fracture.w;

        // Worlds colliding, nearer than any of that
        vec4 worlds = NvWorldsCollide(direction, time);
        sky = sky * (1.0 - worlds.a) + worlds.rgb;

        float trunk = NvTimelineTrunk(phi, time);
        float d = elevation - trunk;
        if (abs(d) > 1.0) return sky * 0.85;

        // The trunk: four strands that weave over and under each other, in one broad glow
        float core = 0.0;
        for (int k = 0; k < 4; k++) {
            float fk = float(k);
            float strand = 0.011 * (fk - 1.5)
                         + 0.016 * sin(phi * (5.0 + 2.0 * fk) + time * (0.21 + 0.07 * fk) * NV_TIMELINE_SPEED + fk * 1.7);
            float x = (d - strand) / 0.0055;
            core += exp(-x * x);
        }
        // Light runs along it in pulses
        float pulse = 0.65 + 0.7 * NvTimelineNoise(vec2(around * 1.0 - time * 0.003 * NV_TIMELINE_SPEED, 0.19));
        float wide = d / 0.045;
        float veil = d / 0.16;
        float halo = exp(-wide * wide) * 0.55 + 0.10 / (1.0 + veil * veil);

        // Branches from this stretch of the ring and from the one before it, which can reach this far
        float segment = floor(phi / (tau / 7.0));
        vec3 branches = vec3(0.0);
        #if NV_TIMELINE_BRANCHES > 0
            for (int i = 0; i < 2; i++) {
                for (int layer = 0; layer < NV_TIMELINE_BRANCHES; layer++) {
                    float id = mod(segment - float(i), 7.0) + 7.0 * float(layer);
                    vec3 branch = NvTimelineBranch(phi, elevation, trunk, id, time);
                    branches.xy += branch.xy;
                    branches.z = max(branches.z, branch.z * step(0.02, branch.x + branch.y));
                }
            }
        #endif

        // White-blue at the heart, cyan around it, and a fringe that drifts between blue and magenta along the ring
        float hue = NvTimelineNoise(vec2(around * 1.0 + time * 0.0004, 0.53));
        vec3 fringe = mix(vec3(0.16, 0.50, 1.00), vec3(0.95, 0.28, 0.85), smoothstep(0.35, 0.75, hue));
        vec3 branchFringe = mix(fringe, vec3(1.0, 0.35, 0.80), branches.z * 0.6);

        vec3 timeline = vec3(0.80, 0.93, 1.00) * core * pulse * 3.5
                      + mix(vec3(0.20, 0.62, 1.00), fringe, 0.45) * halo * pulse * 1.3
                      + vec3(0.85, 0.95, 1.00) * branches.x * 4.5
                      + branchFringe * branches.y * 0.42;

        // The whole sky sits 15% under where it began
        return (sky + timeline * NV_TIMELINE_BRIGHTNESS) * 0.85;
    }


