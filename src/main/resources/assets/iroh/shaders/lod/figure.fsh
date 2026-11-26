// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-8).
#version 460
#include "tempest.glsl"

in vec3 vColor;
in vec3 vRel;
in float vShade;

uniform sampler2D lightmap;
uniform float fogStart;
uniform float fogEnd;
uniform vec4 fogColor;
uniform int fogShape;

#ifndef DEPTH_ONLY
out vec4 fragColor;
#endif

void main() {
#ifdef DEPTH_ONLY
    return; // R-VL9c: depth only (PACK mode)
#endif
    // lit as open ground: full sky, no block light (players far away are almost always outdoors when you can see them)
    vec3 light = texture(lightmap, vec2(0.5, 15.5) / 16.0).rgb;
    if (tempestLive()) light *= 1.0 - 0.45 * tempestGloom();
    vec3 col = vColor * light * vShade;
    float fd = fogShape == 1 ? max(length(vRel.xz), abs(vRel.y)) : length(vRel);
    if (fd > fogStart) col = mix(col, fogColor.rgb, (fd < fogEnd ? smoothstep(fogStart, fogEnd, fd) : 1.0) * fogColor.a);
#ifndef DEPTH_ONLY
    fragColor = vec4(col, 1.0);
#endif
}
