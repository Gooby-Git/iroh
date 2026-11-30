#version 450
// NR-2 (No-RT cascaded shadows): section geometry into a shadow cascade, raw pipeline (deferred.ShadowRaster). Reads the
// compressed terrain vertex exactly as basic/terrain/terrain.vsh decodes it (per-area path: block offsets of the section
// inside its chunk area in gl_InstanceIndex, 8 bits per axis x | z << 8 | y << 16; ModelOffset = area origin + POS_OFFSET
// - camera), so positions are camera-relative world like the G-buffer reconstruction.
layout(location = 0) in ivec4 Position;
layout(location = 1) in uvec2 UV0;

layout(push_constant) uniform P {
    mat4 mvp;     // cascade: camera-relative world -> shadow clip (ShadowMath.fit)
    vec4 offset;  // xyz: ModelOffset, w: alpha cutout (0 = none)
} pc;

layout(location = 0) out vec2 texCoord;

const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
    vec3 pos = fma(vec3(Position.xyz), POSITION_INV, pc.offset.xyz + baseOffset);
    gl_Position = pc.mvp * vec4(pos, 1.0);
    texCoord = vec2(UV0) * (1.0 / 32768.0);
}
