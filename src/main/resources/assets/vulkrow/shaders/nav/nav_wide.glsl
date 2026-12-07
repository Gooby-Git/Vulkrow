// Frame API addition (proposed): the WIDE pass binding (frame.vk.WideBinding), one per-pass set on both
// backends. The pass's push block starts at byte 0 (no heap indices). Literal indices only.
//   binding 0: navW[6]       sampler2D, float / depth images (nearest sampler: use texelFetch)
//   binding 1: navWOut*[2]   write-only storage images (rgba16f / rgba8 aliases: a shader uses the one it writes)
//   binding 2: navWB[4]      readonly storage buffers of uint words
//   binding 3: navWU[4]      usampler2D, uint images (the compact G-buffer words)
//   binding 4: the pass's own std140 uniform block (declared by the includer: layout(std140, set = 0, binding = 4) uniform ...)
layout(set = 0, binding = 0) uniform sampler2D navW[6];
layout(set = 0, binding = 1, rgba16f) uniform writeonly image2D navWOutF16[2];
layout(set = 0, binding = 1, rgba8) uniform writeonly image2D navWOutU8[2];
layout(std430, set = 0, binding = 2) readonly buffer NavWB { uint w[]; } navWB[4];
layout(set = 0, binding = 3) uniform usampler2D navWU[4];
