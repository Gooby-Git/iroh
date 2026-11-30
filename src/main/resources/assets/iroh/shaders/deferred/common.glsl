// NR-1 (No-RT tier): shared by the look passes (sky, mist, grade, G-buffer view). api 4 draw pipelines: storage buffer 0 =
// the look block (RtFrameData layout written by RtLookModel.apply + post.comp's three grade vectors), textures from
// binding 1, one 128-byte push block. The look maths is the RT look's own code (rt_look.glsl, post.comp functions).
#include "rt/rt_frame.glsl"
layout(std430, set = 0, binding = 0) readonly buffer Look { Frame fr; vec4 g[3]; };
const float PI = 3.14159265358979;
#include "rt/rt_look.glsl"
#include "rt/post.comp#functions"

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (game projection: clip y up, depth 0..1, no reverse-Z)
    vec4 camPos;      // world xyz, strength of the pass's effect
    vec4 fogColor;    // vanilla fog colour rgb (the sky's horizon blends into it), a = horizon band width
    vec4 size;        // width, height, 1/width, 1/height
    vec4 mode;        // x: G-buffer view channel, y: dimension has a look sky, zw unused
} pc;

// GL row order targets (knowledge/vulkanmod.md RQ-16): row 0 is the bottom, so ndc = pixel / size * 2 - 1 on both axes
vec2 ndcOf(vec2 frag) { return frag * pc.size.zw * 2.0 - 1.0; }

vec3 viewDir(vec2 ndc) {
    vec4 p = pc.invViewProj * vec4(ndc, 0.5, 1.0); // any depth: the matrices are camera-relative (infinite far plane: not 1)
    return normalize(p.xyz / p.w);
}

// scene-linear look radiance -> display sRGB with post.comp's exposure, tone curve and saturation (the RT chain's order)
vec3 lookDisplay(vec3 hdr) {
    vec3 c = curve(max(hdr, vec3(0.0)) * g[1].x);
    float l = luma(c);
    c = max(mix(vec3(l), c, g[1].y), vec3(0.0));
    return clamp(srgb(clamp(c, 0.0, 1.0)), 0.0, 1.0);
}
