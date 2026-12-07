// resource binding of the No-RT graph shaders, one source for both backends of nav.vk.ResourceHeap.
//  NAV_BINDLESS: one global set for the whole graph (descriptor indexing, update-after-bind, partially bound): sampled
//    images at binding 0, storage images at binding 1, the pass's heap indices in the first 16 bytes of the push block
//    (pc.idx: sampled 0..1, storage 2..3; dynamically uniform, so no nonuniformEXT is needed).
//  classic: one small set per pass (binding 0: 2 sampled, binding 1: 2 storage), literal indices; core Vulkan 1.0 only.
// Storage images are declared twice on binding 1 (rgba16f / rgba8): a shader statically uses only the one it writes.
// Every shader that includes this declares `layout(push_constant) uniform P { uvec4 idx; ... } pc;` before using the macros.
#ifdef NAV_BINDLESS
layout(set = 0, binding = 0) uniform sampler2D navTex[];
layout(set = 0, binding = 1, rgba16f) uniform writeonly image2D navImgF16[];
layout(set = 0, binding = 1, rgba8) uniform writeonly image2D navImgU8[];
#define NAV_TEX(i) navTex[pc.idx[i]]
#define NAV_OUT_F16(i) navImgF16[pc.idx[2 + (i)]]
#define NAV_OUT_U8(i) navImgU8[pc.idx[2 + (i)]]
#else
layout(set = 0, binding = 0) uniform sampler2D navTex[2];
layout(set = 0, binding = 1, rgba16f) uniform writeonly image2D navImgF16[2];
layout(set = 0, binding = 1, rgba8) uniform writeonly image2D navImgU8[2];
#define NAV_TEX(i) navTex[i]
#define NAV_OUT_F16(i) navImgF16[i]
#define NAV_OUT_U8(i) navImgU8[i]
#endif
