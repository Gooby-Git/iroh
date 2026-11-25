#version 330 compatibility
uniform sampler2D depthtex0;
uniform sampler2D dhDepthTex1;
uniform float viewWidth, viewHeight;
in vec4 col;
in vec3 playerPos;
flat in int mat;
/* RENDERTARGETS: 0 */
layout(location = 0) out vec4 c0;
void main() {
    vec2 uv = gl_FragCoord.xy / vec2(viewWidth, viewHeight);
    if (texture(depthtex0, uv).r < 1.0) discard; // real terrain in front: the LOD water stays behind it
    float lodOpaque = texture(dhDepthTex1, uv).r; // the opaque LODs' depth (a copy: the LOD depth is attached)
    c0 = vec4(mix(col.rgb, vec3(0.1, 0.3, 0.6), 0.5), mat == DH_BLOCK_WATER && lodOpaque < 1.0 ? 0.7 : 0.4);
}
