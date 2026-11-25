// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Tempest's weather for Vista's own shaders (no shader pack; under one, Navidson does this in lib/vista/tempest.glsl).
// Tempest publishes 256 x 256 maps at 32 blocks a texel that repeat every 8192 blocks (read at world position / 8192)
// and a 32 x 1 strip of facts. See com.tempest.client.WeatherTextures.
uniform int tempestOn;
uniform sampler2D tempestGround; // R dust, G snow, B rain, A ash
uniform sampler2D tempestData;
uniform ivec3 tempestCamBlock;
uniform vec3 tempestCamFrac;

float tByte2(vec4 t) { return t.r * 65280.0 + t.g * 255.0; }

// Tempest is installed and its maps are live: texel 15 carries the bytes "TEMP".
bool tempestLive() {
    return tempestOn != 0 && distance(texelFetch(tempestData, ivec2(15, 0), 0), vec4(84.0, 69.0, 77.0, 80.0) / 255.0) < 0.01;
}

// Texel 18: how far the wind has carried things since the maps were drawn (signed 16 bit, 1/64 block): slide back by it.
vec2 tempestShift() {
    vec4 t = texelFetch(tempestData, ivec2(18, 0), 0);
    return vec2((t.r * 65280.0 + t.g * 255.0 - 32768.0), (t.b * 65280.0 + t.a * 255.0 - 32768.0)) / 64.0;
}

vec2 tempestWorldXZ(vec3 rel) {
    return vec2(tempestCamBlock.xz) + tempestCamFrac.xz + rel.xz;
}

vec4 tempestGroundAt(vec3 rel, vec2 shift) {
    return texture(tempestGround, fract((tempestWorldXZ(rel) - shift) / 8192.0));
}

// A flash's position relative to the camera, wrapped to the nearest copy of the 8192-block map.
vec2 tempestRelative(int texel) {
    vec4 t = texelFetch(tempestData, ivec2(texel, 0), 0);
    vec2 p = vec2(tByte2(t), t.b * 65280.0 + t.a * 255.0) / 8.0;
    vec2 cam = mod(vec2(tempestCamBlock.xz) + tempestCamFrac.xz, 8192.0);
    vec2 d = p - cam;
    return d - 8192.0 * floor(d / 8192.0 + 0.5);
}

vec3 tempestFlashLight(vec3 rel) {
    int n = int(texelFetch(tempestData, ivec2(0, 0), 0).b * 255.0 + 0.5);
    vec3 light = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        if (i >= n) break;
        vec4 info = texelFetch(tempestData, ivec2(6 + i * 2, 0), 0);
        float radius = max(info.g * 255.0 * 8.0, 32.0);
        float f = max(1.0 - length(rel.xz - tempestRelative(5 + i * 2)) / radius, 0.0);
        light += mix(vec3(0.82, 0.88, 1.0), vec3(1.0, 0.42, 0.16), info.b) * f * f * info.r;
    }
    return light * 2.0;
}

float tempestGloom() {
    return texelFetch(tempestData, ivec2(22, 0), 0).r;
}

// Fair-weather cloud base (texel 19 G, as (y - 64) / 3).
float tempestCloudBase() {
    return texelFetch(tempestData, ivec2(19, 0), 0).g * 255.0 * 3.0 + 64.0;
}
