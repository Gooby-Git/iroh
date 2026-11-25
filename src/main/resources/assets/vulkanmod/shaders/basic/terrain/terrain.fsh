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
#ifdef IROH_VOXEL_SPRITES
layout(location = 3) flat in uint spriteFlag;
#endif

#ifdef IROH_GBUFFER
// NR-1: No-RT G-buffer variant (one R32G32B32A32_UINT texel; layout in dev.elemore.iroh.deferred.GBufferLayout, decoded by
// assets iroh/deferred/compose.frag). x = albedo (texture * vertex colour) unorm10 x3 | valid bit 30 | sprite bit 31,
// y = octahedral normal unorm12 x2 | alpha unorm8 << 24, z = vertex lightmap sample unorm10 x3, w = sky8 | block8 << 8 |
// roughness8 << 16 | metal8 << 24 (0 = unset until the material cards).
layout(location = 3) flat in uint gbSprite;
layout(location = 4) in vec4 gbLight;
layout(location = 5) in vec2 gbLevels;
layout(location = 6) in vec3 gbPos;
layout(location = 0) out uvec4 gbOut;

uint gbUnorm(float v, float scale) { return uint(round(clamp(v, 0.0, 1.0) * scale)); }

uint gbRgb10(vec3 c) { return gbUnorm(c.r, 1023.0) | gbUnorm(c.g, 1023.0) << 10 | gbUnorm(c.b, 1023.0) << 20; }

uint gbOct12(vec3 n) {
    n /= abs(n.x) + abs(n.y) + abs(n.z);
    vec2 o = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    o = o * 0.5 + 0.5;
    return gbUnorm(o.x, 4095.0) | gbUnorm(o.y, 4095.0) << 12;
}
#else
layout(location = 0) out vec4 fragColor;
#endif

void main() {
#ifdef IROH_GBUFFER
    // before any discard: derivatives need the whole quad (face normal of the flat terrain quad, turned to the camera)
    vec3 gbN = normalize(cross(dFdx(gbPos), dFdy(gbPos)));
    if (dot(gbN, gbPos) > 0.0)
        gbN = -gbN;
#endif
    vec4 color = texture(Sampler0, texCoord0);
    // leaves, grass and fences share this pass with stone (uniqueOpaqueLayer): a texel that is not fully opaque is an alpha edge,
    // sampled again at the unbiased LOD so the negative upscaler bias does not make foliage edges shimmer
    if (MipClamp != 0.0 && color.a < 0.999)
        color = texture(Sampler0, texCoord0, MipClamp);
    color *= vertexColor;
    if (color.a < AlphaCutout) {
        discard;
    }
#ifdef IROH_GBUFFER
    gbOut = uvec4(gbRgb10(color.rgb) | 1u << 30 | (gbSprite & 1u) << 31,
                  gbOct12(gbN) | gbUnorm(color.a, 255.0) << 24,
                  gbRgb10(gbLight.rgb),
                  gbUnorm(gbLevels.y, 255.0) | gbUnorm(gbLevels.x, 255.0) << 8);
#else
    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
#endif
#ifdef IROH_VOXEL_SPRITES
    // FSR-Q7b (Voxel-Aware reactive mask, voxel-only pipeline variant): alpha byte 1 marks an animated-sprite fragment for the
    // opaque copy the velocity pass reads (F_SPRITE); a natural alpha byte of 1 moves to 2. RGB is untouched; the world colour's
    // alpha is not read by FSR (rgb only, output alpha 1) nor by the opaque-pass blend modes. Twin: VoxelMask.terrainAlpha.
    fragColor.a = spriteFlag != 0u ? 1.0 / 255.0 : (abs(fragColor.a * 255.0 - 1.0) <= 0.501 ? 2.0 / 255.0 : fragColor.a); // a tie at 0.5 / 1.5 may round to 1
#endif
}
