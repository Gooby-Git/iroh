#version 450
// NR-1 E_GRADE (BEFORE_HUD: world, hand and screen effects done, after the upscaler): the owner's NvElementGrade
// (post.comp grade(): identity outside the elemental regions) on the display picture, read from a copy of it.
#include "common.glsl"
layout(set = 0, binding = 1) uniform sampler2D src;
layout(location = 0) out vec4 fragColor;

void main() {
    vec4 c = texelFetch(src, ivec2(gl_FragCoord.xy), 0);
    vec3 o = grade(c.rgb, g[0], g[1].z, g[1].w * pc.camPos.w);
    fragColor = vec4(o, c.a);
}
