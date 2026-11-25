#version 330 compatibility
uniform sampler2D colortex0, depthtex0;
uniform mat4 gbufferProjectionInverse;
uniform float far;
uniform vec3 fogColor;
in vec2 uv;
/* RENDERTARGETS: 0 */
layout(location = 0) out vec4 c0;
void main() {
    vec3 c = texture(colortex0, uv).rgb;
    float z = texture(depthtex0, uv).r;
    if (z < 1.0) {
        vec4 v = gbufferProjectionInverse * vec4(vec3(uv, z) * 2.0 - 1.0, 1.0);
        c = mix(c, fogColor, clamp(length(v.xyz / v.w) / far, 0.0, 1.0) * 0.6);
    }
    c0 = vec4(c, 1.0);
}
