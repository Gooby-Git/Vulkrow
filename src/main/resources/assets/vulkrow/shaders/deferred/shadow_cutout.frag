#version 450
// alpha-tested shadow casters (cutout terrain, entities): the texture's level-0 alpha against the cutout (vanilla:
// 0.5 cutout terrain, 0.1 cutout mipped and entities). Opaque casters use a pipeline without a fragment shader.
layout(set = 0, binding = 0) uniform sampler2D tex;

layout(push_constant) uniform P {
    mat4 mvp;
    vec4 offset;
    vec4 shape; // (vertex stage only)
} pc;

layout(location = 0) in vec2 texCoord;

void main() {
    if (textureLod(tex, texCoord, 0.0).a < pc.offset.w)
        discard;
}
