#version 450
// section geometry into a shadow cascade, raw pipeline (deferred.ShadowRaster). Reads the
// compressed terrain vertex exactly as basic/terrain/terrain.vsh decodes it (per-area path: block offsets of the section
// inside its chunk area in gl_InstanceIndex, 8 bits per axis x | z << 8 | y << 16; ModelOffset = area origin + POS_OFFSET
// - camera), so positions are camera-relative world like the G-buffer reconstruction.
layout(location = 0) in ivec4 Position;
layout(location = 1) in uvec2 UV0;

layout(push_constant) uniform P {
    mat4 mvp;     // cascade: camera-relative world -> shadow clip (ShadowMath.fit)
    vec4 offset;  // xyz: ModelOffset, w: alpha cutout (0 = none)
    vec4 shape;   // x radial distortion bias of Navidson's map (0 = none: cascades)
} pc;

layout(location = 0) out vec2 texCoord;
#ifdef VULKROW_TRANSLUCENT
layout(location = 2) in vec4 Colour;   // the packed vertex colour (unorm), for the coloured translucent shadow
layout(location = 1) out vec4 vtxColour;
#endif

const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {
#ifdef VULKROW_WORLD
    // world-arena casters, decoded as basic/terrain_world/terrain_world.vsh: the section's offset from the frame
    // origin section in SECTION units, 8 SIGNED bits per axis (TerrainCommandWriter.encode); ModelOffset = origin * 16 +
    // POS_OFFSET - camera
    const vec3 baseOffset = vec3(bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8) * 16);
#else
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
#endif
    vec3 pos = fma(vec3(Position.xyz), POSITION_INV, pc.offset.xyz + baseOffset);
    gl_Position = pc.mvp * vec4(pos, 1.0);
    if (pc.shape.x > 0.0) gl_Position.xy /= length(gl_Position.xy) * pc.shape.x + (1.0 - pc.shape.x); // (ortho: w = 1)
    texCoord = vec2(UV0) * (1.0 / 32768.0);
#ifdef VULKROW_TRANSLUCENT
    vtxColour = Colour;
#endif
}
