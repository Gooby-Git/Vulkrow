// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Originally Vista, by the same author.
// Vulkan port (Vulkrow api 4, VkShaderSource): the depth pyramid as a float buffer, level after level (api 4 v1 has no
// storage images or mip views). hizDim[L] = (width, height, first texel of level L); same reduction as the GL mips.
layout(std430, binding = 32) readonly buffer VkHiz { float vkHiz[]; };
uniform ivec4 hizDim[16];
ivec2 hizSize(int level) { return hizDim[level].xy; }
vec4 hizFetch(ivec2 p, int level) { return vec4(vkHiz[hizDim[level].z + p.y * hizDim[level].x + p.x]); }
