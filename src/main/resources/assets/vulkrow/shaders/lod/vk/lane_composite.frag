// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.
#version 450
// PRIVATE mode: the ONE merge of the LOD's private reversed depth into the world depth (standard, or reversed on a
// -Dvulkrow.rw.depth=reversed launch). No depth copy and no prefill: the world depth is the depth attachment (test LESS standard,
// GREATER reversed), the fragment writes the LOD surface's depth in the world's convention, so near terrain wins by the
// hardware test and later passes see the LOD in world.depth.
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 color;
layout(set = 0, binding = 0) uniform sampler2D lodColor;
layout(set = 0, binding = 1) uniform sampler2D lodDepth;
layout(push_constant) uniform PC {
    float lodNear;
    float worldNear;
    int worldReversed; // 1 = the world depth is reversed (near / z, test GREATER), 0 = standard (1 - near / z, LESS)
    int alphaOne;      // LODWATER diagnosis (vulkrow.lod.laneDiag alpha1): write colour alpha 1 as the lane did before LODWATER
    float legacyFar;   // the legacy composite's GL far (LodRenderer.V_FAR = LodDepthContract.LEGACY_GL_FAR, 1e30)
} pc;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    float d = texelFetch(lodDepth, p, 0).r;
    if (d <= 0.0) discard; // no LOD here
    vec4 c = texelFetch(lodColor, p, 0);
    float z = pc.lodNear / d;
    // LODWATER: colour alpha 0, as the legacy composite leaves it (composite.fsh fragColor.a 0 under Blend.UNDER = ONE, SRC_ALPHA):
    // the main colour's alpha is a channel later passes may read (marks animated sprites with alpha byte 1); a LOD
    // pixel carries 0, the oracle's value. lodLaneReplay's No-RT consumer check pins alpha and view distance to the oracle.
    color = vec4(c.rgb, pc.alphaOne != 0 ? 1.0 : 0.0);
    if (pc.worldReversed != 0) {
        gl_FragDepth = pc.worldNear / z; // the legacy composite's reversed write, same operation
        return;
    }
    // the standard depth by the legacy composite's (composite.fsh) own operations, not 1 - near / z: equal in
    // real arithmetic, but the two roundings differ by 1 ulp on ~10 % of far LOD pixels (1-10 blocks at 1000-4000), and the
    // No-RT tier reads this depth (shadow_apply's dFdx/dFdy normals, LOD shadow trace): isolated shadow flips at the far
    // horizon (vulkrowrw-lod-vt No-RT pose, max 38). lodLaneReplay HOSTED pins it bit for bit.
    float f = pc.legacyFar, n = pc.worldNear;
    float zn = (f + n) / (f - n) - (2.0 * f * n) / ((f - n) * z);
    gl_FragDepth = min(zn * 0.5 + 0.5, 0.99999994);
}
