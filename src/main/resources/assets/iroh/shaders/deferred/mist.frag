#version 450
// NR-1 E_FOG (WORLD_END, before the hand): the owner's NvMountainFog (world-anchored mist banks + distance haze,
// rt_look.glsl mountainFog) over everything drawn (terrain, LODs, entities, water), alpha-blended in the mist colour.
// Vanilla's own fog is untouched (forward, per vertex), so with this pass off the picture is Off's.
#include "common.glsl"
layout(set = 0, binding = 1) uniform sampler2D sceneDepth; // DEPTH32F copy of the main depth (any main depth format)
layout(location = 0) out vec4 fragColor;

void main() {
    float z = texelFetch(sceneDepth, ivec2(gl_FragCoord.xy), 0).r;
    if (z >= 1.0)
        discard;
    vec4 p = pc.invViewProj * vec4(ndcOf(gl_FragCoord.xy), z, 1.0);
    vec3 rel = p.xyz / p.w;
    float m = mountainFog(pc.camPos.xyz, pc.camPos.xyz + rel, length(rel)) * pc.fogColor.a;
    if (m <= 0.0005)
        discard;
    fragColor = vec4(lookDisplay(fr.fogColor.rgb), clamp(m, 0.0, 1.0));
}
