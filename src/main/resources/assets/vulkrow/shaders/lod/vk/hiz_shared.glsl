// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors.
// the frame's ONE shared Hi-Z pyramid (dev.elemore.vulkrow.lod.frame.SharedHiZ): a float buffer, level after level,
// level 0 = half the render size, each texel the FARTHEST view distance of its pixels (convention-free: the base pass
// converted depth to distance). cull.comp's virtual level v holds 2^v pixels per texel: v >= 1 is shared level v - 1 with
// the same texel index, v = 0 reads shared level 0 at p >> 1 (that texel covers pixel p and its neighbour: still
// conservative). hizDim[k] = (width, height, first texel) of shared level k; hizLevels = shared levels + 1.
layout(std430, binding = 32) readonly buffer VkHiz { float vkHiz[]; };
uniform ivec4 hizDim[16];
ivec2 hizSize(int v) { return v == 0 ? ivec2(screen) : hizDim[v - 1].xy; }
vec4 hizFetch(ivec2 p, int v) {
    int k = max(v - 1, 0);
    ivec2 q = v == 0 ? min(p >> 1, hizDim[0].xy - 1) : p;
    return vec4(vkHiz[hizDim[k].z + q.y * hizDim[k].x + q.x]);
}
