#version 450

#include "light.glsl"
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    float AlphaCutout;
    float MipClamp;   // FSR-Q67: -(world texture LOD bias) in the alpha-tested pass (0.5), else 0; cancels the sampler bias for foliage edges
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in float vertexDistance;
#if defined(IROH_VOXEL_SPRITES) || defined(IROH_GBUFFER)
layout(location = 3) flat in uint spriteFlag;
#endif

layout(location = 0) out vec4 fragColor;
#ifdef IROH_GBUFFER
// NR-1 No-RT G-buffer variant: fragColor above is computed EXACTLY as in the forward shader (Off identical), the G-buffer
// texel (include/gbuffer.glsl) goes to attachment 1. Materials (dev.elemore.iroh.material, uploaded by deferred.MaterialGpu):
// Sampler3 = material id per atlas cell (R16_UINT), Sampler5 = LabPBR _s plane, Sampler6 = LabPBR _n plane (atlas layout,
// mipmapped like the atlas). 1x1 neutral stand-ins until the first atlas stitch.
#include "gbuffer.glsl"
layout(location = 4) in vec4 gbTint;
layout(location = 5) in vec2 gbLevels;
layout(location = 6) in vec3 gbPos;
layout(location = 1) out uvec4 gbOut;
layout(binding = 4) uniform usampler2D Sampler3;
layout(binding = 5) uniform sampler2D Sampler5;
layout(binding = 6) uniform sampler2D Sampler6;
#endif

void main() {
#ifdef IROH_GBUFFER
    // before any discard: implicit derivatives need the whole quad. Geometric normal of the flat terrain quad, turned to the
    // camera (exact for flat quads; the 16-byte vertex has no normal)
    vec3 gbN = normalize(cross(dFdx(gbPos), dFdy(gbPos)));
    if (dot(gbN, gbPos) > 0.0)
        gbN = -gbN;
    vec4 gbSpec = texture(Sampler5, texCoord0);
    vec4 gbNrm = texture(Sampler6, texCoord0);
#endif
    vec4 color = texture(Sampler0, texCoord0);
    // leaves, grass and fences share this pass with stone (uniqueOpaqueLayer): a texel that is not fully opaque is an alpha edge,
    // sampled again at the unbiased LOD so the negative upscaler bias does not make foliage edges shimmer
    if (MipClamp != 0.0 && color.a < 0.999)
        color = texture(Sampler0, texCoord0, MipClamp);
#ifdef IROH_GBUFFER
    const vec4 gbTex = color;
#endif
    color *= vertexColor;
    if (color.a < AlphaCutout) {
        discard;
    }
    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
#ifdef IROH_GBUFFER
    {
        vec3 albedo = clamp(gbTex.rgb * gbTint.rgb, 0.0, 1.0); // what the forward path multiplies by the lightmap light
        bool axis = gbSnapAxis(gbN);
        vec3 ns = gbN;
        if (axis) { // LabPBR 1.3 _n: rg = tangent-space xy (OpenGL, +g = texture up), z reconstructed; byte 128 = 0 exactly
            vec2 xy = clamp((round(gbNrm.rg * 255.0) - 128.0) / 127.0, -1.0, 1.0);
            ns = normalize(gbCubeTbn(gbN) * vec3(xy, sqrt(max(0.0, 1.0 - dot(xy, xy)))));
        }
        uint mat = texelFetch(Sampler3, ivec2(texCoord0 * vec2(textureSize(Sampler3, 0))), 0).r;
        uint flags = GB_VALID | (spriteFlag != 0u ? GB_SPRITE : 0u) | (axis ? GB_AXIS : 0u) | (gbSpec.a < 254.5 / 255.0 ? GB_EMISSIVE : 0u);
        gbOut = gbPackOpaque(ns, gbN, albedo, 1.0 - gbSpec.r, gbLevels.x, gbLevels.y, mat, flags, gbU8(gbSpec.g));
    }
#endif
#ifdef IROH_VOXEL_SPRITES
    // FSR-Q7b (Voxel-Aware reactive mask, voxel-only pipeline variant): alpha byte 1 marks an animated-sprite fragment for the
    // opaque copy the velocity pass reads (F_SPRITE); a natural alpha byte of 1 moves to 2. RGB is untouched; the world colour's
    // alpha is not read by FSR (rgb only, output alpha 1) nor by the opaque-pass blend modes. Twin: VoxelMask.terrainAlpha.
    fragColor.a = spriteFlag != 0u ? 1.0 / 255.0 : (abs(fragColor.a * 255.0 - 1.0) <= 0.501 ? 2.0 / 255.0 : fragColor.a); // a tie at 0.5 / 1.5 may round to 1
#endif
}
