#version 330 compatibility
uniform float far;
in vec4 col;
in vec2 lm;
in vec3 nrm;
in vec3 playerPos;
flat in int mat;
/* RENDERTARGETS: 0,2 */
layout(location = 0) out vec4 c0;
layout(location = 1) out vec4 c2;
void main() {
    if (length(playerPos.xz) < far * 0.5) discard; // the band near the vanilla edge stays the real terrain's
    float sun = 0.45 + 0.55 * max(dot(nrm, normalize(vec3(-0.45, 0.75, 0.35))), 0.0);
    vec3 c = col.rgb * sun * (0.3 + 0.7 * lm.y);
    if (mat == DH_BLOCK_ILLUMINATED) c = vec3(1.0, 0.8, 0.35);
    if (mat == DH_BLOCK_GRASS) c *= vec3(0.9, 1.05, 0.9);
    c0 = vec4(c, 1.0);
    c2 = vec4(0.0, 1.0, float(mat) / 15.0, 1.0); // green: LOD, blue: material class
}
