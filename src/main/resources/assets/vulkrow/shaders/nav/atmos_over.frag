#version 450
// atmos.apply (raster, full screen over the scene colour, NavPipelines.fullscreenOver: premultiplied
// OVER, ONE / ONE_MINUS_SRC_ALPHA). src = (L, 1 - T), so the scene becomes L + scene x T: the same result
// Blend.UNDER draw (deferred/atmos_apply.frag). Texels that change nothing are discarded (no blend traffic), as the oracle.
#include "nav_bind.glsl"
layout(push_constant) uniform P {
    uvec4 idx; // sampled 0: atmos (L, T) render res
} pc;
layout(location = 0) out vec4 fragColor;

void main() {
    vec4 a = texelFetch(NAV_TEX(0), ivec2(gl_FragCoord.xy), 0);
    if (a.a >= 0.9995 && max(a.r, max(a.g, a.b)) < 0.0005) discard;
    fragColor = vec4(max(a.rgb, vec3(0.0)), 1.0 - clamp(a.a, 0.0, 1.0));
}
