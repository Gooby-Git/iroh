#version 460

// Iroh FWA-6: the permanent animation layer (swinging chains and lanterns). One static model per block state at
// binding 0 (the compressed terrain vertex, block-local: model coordinates of a block at the origin), one uvec4 per
// instance at binding 1 (dev.elemore.iroh.anim.inst.InstRecord). The pendulum is applied here; the CPU writes an
// instance list only when a section is rebuilt. At angle 0 the position is computed exactly as terrain.vsh computes
// the static mesh (the block offset is added in integer units), so an un-swung block is the static block bit for bit.

#include "light.glsl"
#include "fog.glsl"

layout (binding = 0) uniform UniformBufferObject {
    mat4 MVP;
    int FogShape;
};

layout (push_constant) uniform pushConstant {
    vec4 ModelOffsetT; // xyz = section origin + POS_OFFSET - camera (as terrain.vsh's ModelOffset), w = time in seconds (wraps at 2048)
    vec4 Swing;        // x = amplitude scale (intensity x weather), y = radius (blocks), z = 1 / fade width, w = unused
};

layout (binding = 3) uniform sampler2D Sampler2;

layout (location = 0) out vec4 vertexColor;
layout (location = 1) out vec2 texCoord0;
layout (location = 2) out float vertexDistance;
#ifdef IROH_VOXEL_SPRITES
layout (location = 3) flat out uint spriteFlag;
#endif

layout (location = 0) in ivec4 Position;
layout (location = 1) in uvec2 UV0;
layout (location = 2) in uint PackedColor;
layout (location = 3) in uvec4 Inst;

const float UV_INV = 1.0 / 32768.0;
const vec3 POSITION_INV = vec3(1.0 / 2048.0);
const float POSITION_OFFSET = 4.0;
const float TAU = 6.28318530718;
const float TIME_WRAP = 2048.0;
const float AMP_MAX = 0.25; // InstRecord.AMP_MAX

void main() {
    const uvec3 local = uvec3(Inst.x & 15u, (Inst.x >> 8) & 15u, (Inst.x >> 4) & 15u);
    const vec3 pivot = vec3(0.5, float(int(Inst.y) >> 16) / 16.0, 0.5); // block-local
    const float phase = float(Inst.z & 0xFFFFu) / 65536.0 * TAU;
    const float amp = float(Inst.z >> 16) / 65535.0 * AMP_MAX * Swing.x;
    const float t = ModelOffsetT.w;

    // fade the swing out towards the radius, so the hand-over to the static mesh at the edge does not pop
    const vec3 rel = ModelOffsetT.xyz - POSITION_OFFSET + vec3(local) + pivot;
    const float fade = clamp((Swing.y - length(rel)) * Swing.z, 0.0, 1.0);
    const float a = amp * fade * sin(float(Inst.w & 0xFFFFu) * (TAU / TIME_WRAP) * t + phase);
    const float b = amp * fade * 0.6 * sin(float(Inst.w >> 16) * (TAU / TIME_WRAP) * t + 2.0 * phase);

    vec3 disp = vec3(0.0);
    if (a != 0.0 || b != 0.0) {
        const vec3 v = fma(vec3(Position.xyz), POSITION_INV, vec3(POSITION_OFFSET)) - pivot;
        const float ca = cos(a), sa = sin(a), cb = cos(b), sb = sin(b);
        const vec3 r1 = vec3(v.x, v.y * ca - v.z * sa, v.y * sa + v.z * ca); // about x
        const vec3 r2 = vec3(r1.x * cb - r1.y * sb, r1.x * sb + r1.y * cb, r1.z); // about z
        disp = r2 - v;
    }

    // terrain.vsh: fma(Position, 1/2048, ModelOffset + baseOffset), with the block offset folded into the integer position
    const vec4 pos = vec4(fma(vec3(Position.xyz + ivec3(local) * 2048), POSITION_INV, ModelOffsetT.xyz) + disp, 1.0);
    gl_Position = MVP * pos;

    vertexDistance = fog_distance(pos.xyz, FogShape);
    const vec4 Color = unpackUnorm4x8(PackedColor);
    const uint light = (Inst.y & 0xFFFEu) | (uint(Position.a) & 1u);
    vertexColor = Color * sample_lightmap2(Sampler2, light);

    texCoord0 = UV0 * UV_INV;
#ifdef IROH_VOXEL_SPRITES
    spriteFlag = uint(Position.a) & 1u;
#endif
}
