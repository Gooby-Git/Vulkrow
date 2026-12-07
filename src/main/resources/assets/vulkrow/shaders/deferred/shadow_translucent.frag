#version 450
// translucent terrain (stained glass, glass, water, ice) as a COLOURED shadow caster: rgb = the share of the sun's
// colour the layer lets through (texture x vertex colour with its shade divided out, mixed toward white by 1 - alpha), blended
// by multiplication (ShadowRaster: ZERO / SRC_COLOR); alpha = the fragment's light-space depth, blended with MIN = the nearest
// translucent surface. Tested against the cascade's opaque depth (translucents behind an opaque caster are hidden).
layout(set = 0, binding = 0) uniform sampler2D tex;

layout(push_constant) uniform P {
    mat4 mvp;
    vec4 offset;
    vec4 shape;
} pc;

layout(location = 0) in vec2 texCoord;
layout(location = 1) in vec4 vtxColour;
layout(location = 0) out vec4 outColour;

void main() {
    vec3 vc = vtxColour.rgb / max(max(vtxColour.r, max(vtxColour.g, vtxColour.b)), 1e-3); // hue of the vertex colour, not its face shade
    vec4 t = textureLod(tex, texCoord, 0.0);
    float a = t.a * vtxColour.a;
    if (a < 0.04) discard;
    // a biome-tinted face (saturated vertex hue: water; stained glass, ice,
    // slime are untinted) writes -1: the product turns negative = "a water surface lies above", and nav/shadow_up.comp replaces
    // that colour by Beer-Lambert absorption over the light path below it. The legacy passes push 0 (old output exactly).
    if (pc.shape.y > 0.5 && max(vc.r, max(vc.g, vc.b)) - min(vc.r, min(vc.g, vc.b)) > 0.12) {
        outColour = vec4(-1.0, -1.0, -1.0, gl_FragCoord.z);
        return;
    }
    outColour = vec4(mix(vec3(1.0), t.rgb * vc, a), gl_FragCoord.z);
}
