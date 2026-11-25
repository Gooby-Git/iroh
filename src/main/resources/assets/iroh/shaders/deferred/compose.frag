#version 450
// NR-1 (No-RT tier, rung 1): lights the terrain G-buffer with vanilla's lightmap light, exactly as the forward terrain
// shader does (texture * vertex colour * vertex lightmap sample, then vanilla linear fog from the same fog.glsl), so with
// every effect off the image equals Off within quantisation (deferredReplay). Effects (flags.x), the Navidson-matched look
// through the RT look code: E_SKY = rt_look.glsl lookSky (+ sun/moon disc) on sky pixels, E_FOG = the owner's mountain
// fog (mountainFog) after vanilla fog, E_GRADE = post.comp's NvElementGrade. Sky and mist colours are scene-linear in the
// look block; lookDisplay() takes them to display sRGB with post.comp's exposure, tone curve and saturation.
// Inputs: the G-buffer (GBufferLayout) and the depth the G-buffer pass wrote; output: the scene colour (alpha as forward).
#include "rt/rt_frame.glsl"
layout(std140, set = 0, binding = 0) uniform FrameU { Frame fr; };
const float PI = 3.14159265358979;
#include "rt/rt_look.glsl"

layout(std140, set = 0, binding = 1) uniform Params {
    mat4 invMVP;    // inverse of the MVP the terrain was drawn with (jittered when FSR jitters): ndc -> camera-relative
    vec4 fogColor;  // vanilla fog colour (FogColor uniform)
    vec4 fogP;      // FogStart, FogEnd, FogShape, unused
    vec4 g[3];      // post.comp's grade/curve parameters: weights; exposure, saturation, grade, strength; contrast, shoulder, hdrMax, midOut
    vec4 size;      // width, height, 1/width, 1/height
    uvec4 flags;    // effects, voxel-sprite frame, unused, unused
};
layout(set = 0, binding = 2) uniform usampler2D gbuf;
layout(set = 0, binding = 3) uniform sampler2D depthTex;
layout(location = 0) out vec4 fragColor;

#include "vk/fog.glsl"
#include "rt/post.comp#functions"

const uint E_SKY = 1u, E_FOG = 2u, E_GRADE = 4u;
const uint VALID = 1u << 30, SPRITE = 1u << 31;

vec3 lookDisplay(vec3 hdr) {
    vec3 c = curve(max(hdr, vec3(0.0)) * g[1].x);
    float l = luma(c);
    c = max(mix(vec3(l), c, g[1].y), vec3(0.0));
    return clamp(srgb(clamp(c, 0.0, 1.0)), 0.0, 1.0);
}

vec3 rgb10(uint v) { return vec3(v & 1023u, (v >> 10) & 1023u, (v >> 20) & 1023u) * (1.0 / 1023.0); }

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    uvec4 gb = texelFetch(gbuf, px, 0);
    float depth = texelFetch(depthTex, px, 0).r;
    vec2 ndc = gl_FragCoord.xy * size.zw * 2.0 - 1.0;
    uint fx = flags.x;
    if ((gb.x & VALID) == 0u) {
        // no terrain here: keep what the sky pass drew, unless the look sky replaces it (open sky only, depth cleared)
        if ((fx & E_SKY) == 0u || depth < 1.0)
            discard;
        vec4 far = invMVP * vec4(ndc, 1.0, 1.0);
        vec3 dir = normalize(far.xyz / far.w);
        vec3 s = lookSky(dir);
        if (dot(dir, fr.sunDir.xyz) > fr.sunDir.w)
            s += fr.sunE.rgb * 20.0;
        vec3 c = lookDisplay(s);
        if ((fx & E_GRADE) != 0u)
            c = grade(c, g[0], g[1].z, g[1].w);
        fragColor = vec4(c, 1.0);
        return;
    }
    vec4 p = invMVP * vec4(ndc, depth, 1.0);
    vec3 rel = p.xyz / p.w;
    vec4 c = vec4(rgb10(gb.x) * rgb10(gb.z), float(gb.y >> 24) * (1.0 / 255.0));
    c = linear_fog(c, fog_distance(rel, int(fogP.z)), fogP.x, fogP.y, fogColor);
    if ((fx & E_FOG) != 0u) {
        float m = mountainFog(fr.camPos.xyz, fr.camPos.xyz + rel, length(rel));
        c.rgb = mix(c.rgb, lookDisplay(fr.fogColor.rgb), m);
    }
    if ((fx & E_GRADE) != 0u)
        c.rgb = grade(c.rgb, g[0], g[1].z, g[1].w);
    if (flags.y != 0u) // FSR-Q7b voxel frame: the same alpha marker the forward voxel variant writes (VoxelMask.terrainAlpha)
        c.a = (gb.x & SPRITE) != 0u ? 1.0 / 255.0 : (abs(c.a * 255.0 - 1.0) <= 0.501 ? 2.0 / 255.0 : c.a);
    fragColor = c;
}
