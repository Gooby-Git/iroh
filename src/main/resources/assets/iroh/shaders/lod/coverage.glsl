// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Where the game itself draws real terrain, so LODs step aside (DESIGN.md section 6). Per real 16^3 section: the LOD
// gives way where Sodium has a built mesh for that section (bit set by its own build events, the same frame), inside
// the render distance (Sodium's test: box padded by one block, nearer than the render distance horizontally (circle)
// and vertically (|dy|)). A section that is loaded but not yet built, or just dropped, keeps its LOD: no frame shows neither.
uniform usampler2D loadedChunks; // 256 x 256 RG32UI by chunk coordinate & 255: bit = section y - the lowest section
uniform int loadedRadius;        // chunks around the camera the mask covers
uniform ivec2 camChunk;
uniform float realRadius;        // Sodium's render distance in blocks
uniform usampler3D sectionFade;  // 256 x 256 x 64 R16UI: ms (& 0xFFFF) a real section appeared while it fades in, else 0
uniform uint fadeNow;            // the same clock now
uniform float fadeMs;            // fade length

// How far a real section that is drawn has taken over: 1 done, below 1 still fading in over its LOD.
float sectionTakeover(int cx, int sy, int cz) {
    uint t = texelFetch(sectionFade, ivec3(cx & 255, cz & 255, sy), 0).r;
    if (t == 0u) return 1.0;
    return clamp(float((fadeNow - t) & 0xFFFFu) / max(fadeMs, 1.0), 0.0, 1.0);
}

// sy: section index counted from the dimension's lowest section.
bool sectionDrawn(int cx, int sy, int cz) {
    if (abs(cx - camChunk.x) > loadedRadius || abs(cz - camChunk.y) > loadedRadius || sy < 0 || sy > 63) return false;
    uvec2 m = texelFetch(loadedChunks, ivec2(cx & 255, cz & 255), 0).rg;
    uint word = sy < 32 ? m.x : m.y;
    return ((word >> uint(sy & 31)) & 1u) != 0u;
}

// rel: a point relative to the camera, in blocks. 0 where the LOD shows, 1 where the real section has taken over, and
// in between while a newly built real section fades in (the LOD dissolves away on top of it).
float realCoverage(vec3 rel) {
    vec3 world = rel + vec3(camBlock) + camFrac;
    ivec3 sec = ivec3(floor(world / 16.0));
    vec3 lo = vec3(sec * 16 - 1) - vec3(camBlock) - camFrac;
    vec3 hi = lo + 18.0;
    vec3 near3 = max(max(lo, -hi), vec3(0.0));
    if (dot(near3.xz, near3.xz) >= realRadius * realRadius || near3.y >= realRadius) return 0.0;
    int sy = sec.y - (minY >> 4);
    if (!sectionDrawn(sec.x, sy, sec.z)) return 0.0;
    return sectionTakeover(sec.x, sy, sec.z);
}
