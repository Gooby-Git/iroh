#version 330 compatibility
in vec4 col;
in vec2 lm;
/* RENDERTARGETS: 0,2 */
layout(location = 0) out vec4 c0;
layout(location = 1) out vec4 c2;
void main() {
    c0 = vec4(col.rgb * (0.35 + 0.65 * lm.y), 1.0);
    c2 = vec4(1.0, 0.0, 0.0, 1.0); // red: vanilla terrain
}
