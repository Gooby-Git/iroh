#version 330 compatibility
// Fog by distance over BOTH depths, the way DH-aware packs composite LODs: the vanilla depth first, the LOD depth
// (dhDepthTex0, its own projection) where the vanilla depth is empty.
uniform sampler2D colortex0, colortex2, depthtex0, dhDepthTex0, shadowtex0;
uniform mat4 gbufferProjectionInverse, dhProjectionInverse;
uniform float dhNearPlane, dhFarPlane;
uniform int dhRenderDistance;
uniform vec3 fogColor;
in vec2 uv;
/* RENDERTARGETS: 0 */
layout(location = 0) out vec4 c0;
float viewDistance(mat4 projInv, float z) {
    vec4 v = projInv * vec4(vec3(uv, z) * 2.0 - 1.0, 1.0);
    return length(v.xyz / v.w);
}
void main() {
    vec3 c = texture(colortex0, uv).rgb;
    float z0 = texture(depthtex0, uv).r, zd = texture(dhDepthTex0, uv).r;
    float d = z0 < 1.0 ? viewDistance(gbufferProjectionInverse, z0) : zd < 1.0 ? viewDistance(dhProjectionInverse, zd) : -1.0;
    if (d >= 0.0)
        c = mix(c, fogColor, clamp((d - dhNearPlane) / max(float(dhRenderDistance), 1.0), 0.0, 1.0) * 0.65);
    c += 0.0 * texture(shadowtex0, uv).r + 0.02 * texture(colortex2, uv).g * step(dhFarPlane, 1e9);
    c0 = vec4(c, 1.0);
}
