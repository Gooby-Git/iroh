// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
#version 460
// Depth prefill (DESIGN.md section 9): the real terrain's depth, pushed back by `slack` blocks, written into Vista's own
// depth before any LOD draws, so the GPU drops LOD fragments hidden behind real terrain before they are shaded.
// The slack lets a LOD that is fading out over the real section it hands over to (on the same surface) still pass;
// the exact test stays in the fragment shaders.
in vec2 uv;
uniform sampler2D realDepth;  // the game's (or the pack's) depth, standard [0, 1]
uniform vec2 realNearFar;
uniform int reversed;         // 1: Vista's own reversed depth (lodNear / distance); 0: standard with lodNearFar
uniform float lodNear;
uniform vec2 lodNearFar;
uniform float slack;

void main() {
    ivec2 p = ivec2(uv * vec2(textureSize(realDepth, 0)));
    float d = texelFetch(realDepth, p, 0).r;
    if (d >= 1.0) discard;
    float n = realNearFar.x, f = realNearFar.y;
    float z = 2.0 * n * f / (f + n - (d * 2.0 - 1.0) * (f - n)) + slack;
    if (reversed != 0) {
        gl_FragDepth = lodNear / z;
        return;
    }
    float ln = lodNearFar.x, lf = lodNearFar.y;
    float ndc = (lf + ln) / (lf - ln) - 2.0 * lf * ln / ((lf - ln) * z);
    gl_FragDepth = clamp(ndc * 0.5 + 0.5, 0.0, 1.0);
}
