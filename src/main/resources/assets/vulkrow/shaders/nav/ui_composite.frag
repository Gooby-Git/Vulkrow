#version 450
// the UI composite (main graph pass "ui.composite"): ui.color (the GUI, premultiplied alpha over transparent
// black, display size) drawn over scene.color in place. The blend does the math (ONE, ONE_MINUS_SRC_ALPHA): out = ui + world * (1 - ui.a).
#include "nav_bind.glsl"
layout(push_constant) uniform P {
    uvec4 idx;    // sampled 0: ui.color
} pc;
layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = texelFetch(NAV_TEX(0), ivec2(gl_FragCoord.xy), 0);
}
