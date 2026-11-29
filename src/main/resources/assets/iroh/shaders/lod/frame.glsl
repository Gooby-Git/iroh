// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Per-frame uniforms shared by cull and draw. Levels: level L draws from levelStart[L] to levelEnd[L] blocks
// (horizontal distance), with a crossfade of `band` blocks centred on each boundary.
uniform ivec3 camBlock;
uniform vec3 camFrac;
uniform int minY;
uniform float levelStart[5];
uniform float levelEnd[5];
uniform int levelCount;
uniform float band;
uniform int lodFallback; // LOD-GAPS: 1 = a level whose column is incomplete hands it to another (coverage.glsl lodChoose)

uint sectionSpan(uint level) { return 32u << level; }

// Section's min corner relative to the camera, in blocks.
vec3 sectionRelMin(uint slot) {
    int x = int(secWord(slot, 0u)), y = int(secWord(slot, 1u)), z = int(secWord(slot, 2u));
    int span = int(sectionSpan(secWord(slot, 3u)));
    ivec3 o = ivec3(x * span, minY + y * span, z * span) - camBlock;
    return vec3(o) - camFrac;
}

// Landmark squares (DESIGN.md section 14), camera-relative {minX, minZ, maxX, maxZ}: level 2 reaches all the way out
// inside them and level 3 steps aside, so landmarks never go coarser than level 2. Empty unless level 3 exists.
uniform vec4 pinRects[16];
uniform int pinCount;

bool inPin(vec2 relXZ) {
    for (int i = 0; i < pinCount; i++)
        if (all(greaterThanEqual(relXZ, pinRects[i].xy)) && all(lessThan(relXZ, pinRects[i].zw))) return true;
    return false;
}

bool boxTouchesPin(vec2 lo, vec2 hi) {
    for (int i = 0; i < pinCount; i++)
        if (all(lessThan(lo, pinRects[i].zw)) && all(greaterThan(hi, pinRects[i].xy))) return true;
    return false;
}
