#version 450

layout(early_fragment_tests) in;

#include "light.glsl"
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in float vertexDistance;

layout(location = 0) out vec4 fragColor;
#ifdef IROH_GBUFFER_TRANSLUCENT
// NR-1 No-RT translucent front surface (include/gbuffer.glsl, R16G16B16A16_UINT at attachment 1): normal, material id, medium.
// fragColor is computed exactly as in the forward shader. Sampler3 = material id per atlas cell, Sampler4 = the material
// table (RGBA32UI, 256 records per row; dev.elemore.iroh.material.MaterialRecord words).
#include "gbuffer.glsl"
layout(location = 6) in vec3 gbPos;
layout(location = 1) out uvec4 gbOut;
layout(binding = 4) uniform usampler2D Sampler3;
layout(binding = 5) uniform usampler2D Sampler4;
const uint F_WATER = 1u << 3, F_GLASS = 1u << 4, F_ICE = 1u << 8; // MaterialRecord flags
#endif

void main() {
#ifdef IROH_GBUFFER_TRANSLUCENT
    vec3 gbN = normalize(cross(dFdx(gbPos), dFdy(gbPos)));
    if (dot(gbN, gbPos) > 0.0)
        gbN = -gbN;
#endif
    vec4 color = texture(Sampler0, texCoord0) * vertexColor;
    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
#ifdef IROH_GBUFFER_TRANSLUCENT
    {
        uint mat = texelFetch(Sampler3, ivec2(texCoord0 * vec2(textureSize(Sampler3, 0))), 0).r;
        uint rf = texelFetch(Sampler4, ivec2(mat & 255u, mat >> 8), 0).z & 0xFFFFu;
        uint medium = (rf & F_WATER) != 0u ? GB_MEDIUM_WATER : (rf & F_ICE) != 0u ? GB_MEDIUM_ICE : (rf & F_GLASS) != 0u ? GB_MEDIUM_GLASS : GB_MEDIUM_OTHER;
        bool axis = gbSnapAxis(gbN);
        gbOut = gbPackTranslucent(gbN, mat, medium, GB_VALID | (axis ? GB_AXIS : 0u));
    }
#endif
}
