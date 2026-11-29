// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
#version 460
#include "common.glsl"
#include "frame.glsl"
#include "coverage.glsl"
#include "tempest.glsl"
#include "texture.glsl"

in vec3 vColor;
flat in vec3 vTint;
flat in uint vBlock;
in vec3 vRel;
flat in uint vLight;
flat in uint vLevel;
flat in uint vDir;
flat in uint vFlags;

uniform sampler2D lightmap;
uniform float fogStart;
uniform float fogEnd;
uniform vec4 fogColor;
uniform int fogShape; // 0 sphere, 1 cylinder (vanilla FogShape order)
uniform float alpha;
uniform float vtime;
uniform float motion;
uniform float brightness;
uniform float saturation;
uniform int nightLights;
uniform int ditherFrame; // VL-13: 0 = screen-stable dither; while the temporal upscaler jitters, the frame index (& 63)

#ifndef DEPTH_ONLY
out vec4 fragColor;
#endif

#ifdef EARLY_Z
// Sections away from level boundaries and real chunks never discard, so the GPU can depth-test before shading.
layout(early_fragment_tests) in;
#endif

const float SHADE[6] = float[](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);

vec3 faceNormal() {
    vec3 n = vec3(0.0);
    n[vDir >> 1u] = (vDir & 1u) == 1u ? 1.0 : -1.0;
    return n;
}

// Interleaved gradient noise: screen-stable, so the crossfade dither doesn't crawl with the camera. VL-13: under a
// temporal upscaler the pattern steps every frame (Jimenez's 5.588238 px offset per frame), so FSR's history averages the
// level and hand-over crossfades instead of reconstructing a frozen render-resolution noise pattern. ditherFrame 0 adds
// exactly 0.0: the same dither, bit for bit, as without an upscaler.
float ign(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }

void main() {
    bool fading = false;
#ifndef EARLY_Z
    // Real terrain is drawn here: step aside, dissolving while it fades in. Tested a hair inside the face so it is the
    // face's own block.
    float n = ign(gl_FragCoord.xy + 5.588238 * float(ditherFrame & 63));
    vec3 inside = vRel - faceNormal() * 0.01;
    // LOD-GAPS: any level may stand in for a missing level 0 at the hand-over, so every level steps aside for real terrain
    float cover = vLevel == 0u || lodFallback != 0 ? realCoverage(inside) : 0.0;
    if (cover >= 1.0 || n < cover) discard;
    fading = cover > 0.0;
    float d = length(vRel.xz);
    int l = int(vLevel);
    // One level per fragment (coverage.glsl lodChoose): the windows' level (crossfading over `band`; landmarks keep level
    // 2), or, where that level's column is incomplete, the nearest level whose column is complete (LOD-GAPS).
    ivec2 w = camBlock.xz + ivec2(floor(camFrac.xz + inside.xz));
    if (lodChoose(d, n, pinCount > 0 && inPin(vRel.xz), w) != l) discard;
#endif
#ifdef DEPTH_ONLY
    // R-VL9c: PACK mode draws this list only for the Hi-Z depth (the pack shades it again); same discards, no colour
    return;
#endif

    float sky = float(vLight & 15u), block = float((vLight >> 4u) & 15u);
    if ((vFlags & 16u) != 0u && nightLights != 0) block = 15.0;
    vec3 light = texture(lightmap, (vec2(block, sky) + 0.5) / 16.0).rgb;
    vec3 world = vec3(camBlock & 4095) + camFrac + vRel; // whole-block offset dropped: fract and gradients don't care
    vec3 albedo = faceAlbedo(vBlock, vDir, world, vTint, (vFlags & 32u) != 0u, vLevel);
    if (tempestLive()) {
        // Tempest: snow settles on what faces up, rain darkens, sand and ash dust; storm cloud dims the light
        vec4 w = tempestGroundAt(vRel, tempestShift());
        float up = vDir == 3u ? 1.0 : 0.0;
        float snow = smoothstep(0.05, 0.6, w.g) * (0.25 + 0.75 * up);
        albedo = mix(albedo, vec3(0.88, 0.91, 0.96), snow * 0.85);
        albedo *= 1.0 - 0.35 * smoothstep(0.05, 0.7, w.b) * (1.0 - snow);
        albedo = mix(albedo, vec3(0.86, 0.66, 0.42), smoothstep(0.1, 0.9, w.r) * 0.35 * (0.4 + 0.6 * up));
        albedo = mix(albedo, vec3(0.20, 0.18, 0.17), smoothstep(0.1, 0.9, w.a) * 0.45 * (0.4 + 0.6 * up));
        light *= 1.0 - 0.45 * tempestGloom();
    }
    vec3 col = albedo * light * SHADE[vDir];
    if ((vFlags & 3u) == 3u && vDir == 3u) {
        // moving water: two drifting ripple sets brighten and darken the surface a little, fading with distance
        vec2 wp = vec2(camBlock.xz) + camFrac.xz + vRel.xz;
        float r = sin(wp.x * 0.9 + vtime * 1.4) * sin(wp.y * 0.7 - vtime * 1.1) + 0.6 * sin((wp.x + wp.y) * 0.45 + vtime * 0.8);
        col *= 1.0 + 0.06 * motion * r * (1.0 - smoothstep(200.0, 900.0, length(vRel.xz)));
    }
    if (tempestLive()) col += albedo * tempestFlashLight(vRel); // lightning lights the land under a flash

    float grey = dot(col, vec3(0.299, 0.587, 0.114));
    col = max(mix(vec3(grey), col, saturation), 0.0) * brightness;

    float fd = fogShape == 1 ? max(length(vRel.xz), abs(vRel.y)) : length(vRel);
    if (fd > fogStart) {
        float fv = fd < fogEnd ? smoothstep(fogStart, fogEnd, fd) : 1.0;
        col = mix(col, fogColor.rgb, fv * fogColor.a);
    }
    // alpha 0.5 marks a fading pixel: the composite lets it sit on the real surface it is fading into
#ifndef DEPTH_ONLY
    fragColor = vec4(col, fading && alpha > 0.99 ? 0.5 : alpha);
#endif
}
