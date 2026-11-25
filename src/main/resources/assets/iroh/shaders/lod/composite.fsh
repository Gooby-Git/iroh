// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
#version 460
// Puts the LOD frame under the real one: a LOD pixel shows where the game drew sky, or where its terrain is farther.
// Writes the LOD's depth in the game's own depth range, so clouds and particles later sort against it.
in vec2 uv;
uniform sampler2D lodColor;
uniform sampler2D lodDepth;  // reversed-Z, depth = lodNear / distance, 0 = nothing
uniform sampler2D mainDepth;
uniform float lodNear;
uniform float vNear;
uniform float vFar;
uniform vec3 fogColorLit;  // the game's fog colour: curtains take the light of the hour
uniform int showDiff;
uniform mat4 invViewProj;  // camera-relative, the game's projection
uniform vec3 viewForward;
#include "tempest.glsl"
uniform sampler2D diffMask;
out vec4 fragColor;

// Far curtains (DESIGN.md section 11): rain, snow, sand and ash hanging under Tempest's cells, marched through its ground
// map along the view ray beyond 128 blocks. Anchored in the world: every sample is a world position.
vec4 curtains(float viewDist) {
    vec2 ndc = gl_FragCoord.xy / vec2(textureSize(lodColor, 0)) * 2.0 - 1.0;
    vec4 far4 = invViewProj * vec4(ndc, 1.0, 1.0);
    vec3 dir = normalize(far4.xyz / far4.w);
    float reach = min(viewDist / max(dot(dir, viewForward), 0.05), 4096.0);
    float top = tempestCloudBase() - 10.0;
    float camY = float(tempestCamBlock.y) + tempestCamFrac.y;
    if (dir.y > 0.0001) reach = min(reach, max(top - camY, 0.0) / dir.y);
    if (reach < 128.0) return vec4(0.0, 0.0, 0.0, 1.0);
    vec2 shift = tempestShift();
    float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    float T = 1.0, prev = 128.0;
    vec3 scattered = vec3(0.0);
    const int STEPS = 14;
    for (int i = 0; i < STEPS; i++) {
        float f = (float(i) + dither) / float(STEPS);
        float t = mix(128.0, reach, f * f);
        float dt = t - prev;
        prev = t;
        vec3 p = dir * t;
        float y = camY + p.y;
        vec4 w = tempestGroundAt(p, shift);
        if (w.r + w.g + w.b + w.a < 0.004) continue;
        float under = 1.0 - smoothstep(top - 160.0, top, y);
        float dust = w.r * w.r * (1.0 - smoothstep(180.0, 300.0, y)) * 0.004;
        float snow = w.g * under * 0.0012;
        float rain = w.b * under * 0.0009;
        float ash = w.a * under * 0.0012;
        float d = dust + snow + rain + ash;
        if (d < 0.0000001) continue;
        vec3 c = (vec3(0.86, 0.66, 0.42) * dust + vec3(0.82, 0.86, 0.92) * snow + vec3(0.36, 0.40, 0.47) * rain + vec3(0.25, 0.19, 0.16) * ash) / d;
        float a = 1.0 - exp(-d * dt);
        scattered += T * a * c * fogColorLit;
        T *= 1.0 - a;
        if (T < 0.02) break;
    }
    return vec4(scattered, T);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (showDiff != 0) {
        float m = texelFetch(diffMask, p, 0).r;
        if (m > 0.0) {
            fragColor = m > 0.9 ? vec4(1, 0, 0, 1) : m > 0.4 ? vec4(1, 1, 0, 1) : vec4(0, 0, 1, 1);
            gl_FragDepth = 0.0;
            return;
        }
    }
    float ld = texelFetch(lodDepth, p, 0).r;
    float md = texelFetch(mainDepth, p, 0).r;
    float mainDist = 1e30;
    if (md < 1.0) {
        float z = md * 2.0 - 1.0;
        mainDist = 2.0 * vNear * vFar / (vFar + vNear - z * (vFar - vNear));
    }
    // A LOD pixel fading out over a newly drawn real section (alpha 0.5) sits on that same surface: within a block wins.
    float slack = abs(texelFetch(lodColor, p, 0).a - 0.5) < 0.1 ? 1.0 : 0.0; // 0 (cleared) is "nothing drawn"
    bool lod = ld > 0.0 && mainDist + slack >= lodNear / ld;
    float dist = lod ? lodNear / ld : min(mainDist, 4096.0);
    vec4 c = tempestLive() ? curtains(dist) : vec4(0.0, 0.0, 0.0, 1.0);
    if (!lod) {
        if (c.a > 0.999) discard;
        // over the game's own frame: blended as colour + frame * transmittance (blend ONE, SRC_ALPHA)
        fragColor = vec4(c.rgb, c.a);
        gl_FragDepth = md;
        return;
    }
    fragColor = vec4(texelFetch(lodColor, p, 0).rgb * c.a + c.rgb, 0.0);
    float zn = (vFar + vNear) / (vFar - vNear) - (2.0 * vFar * vNear) / ((vFar - vNear) * dist);
    gl_FragDepth = min(zn * 0.5 + 0.5, 0.99999994);
}
