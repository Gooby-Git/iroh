// SPDX-License-Identifier: GPL-3.0-only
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

// LOD-GAPS: which level draws a column. LodColumns writes per level and column (x & 255, z & 255) a word: the state in
// bits 0-1 (0 none, 1 partial, 2 complete: every drawable section of the column has a mesh) and the column's x >> 8 and
// z >> 8 (15 bits each) as a tag, so a column sharing an entry with another reads as none. CPU twin: LevelChoice.
uint lodColumnTag(ivec2 c) { return (uint((c.x >> 8) & 0x7FFF) << 2) | (uint((c.y >> 8) & 0x7FFF) << 17); }

// c: column coordinates at that level (a level-L column is 32 << L blocks wide)
int lodColumnState(int level, ivec2 c) {
    uint w = lodColumnWord(level * 65536 + (c.y & 255) * 256 + (c.x & 255));
    return (w & ~3u) == lodColumnTag(c) ? int(w & 3u) : 0;
}

// The level the windows give distance d with dither n (inside landmark squares at most level 2): before LOD-GAPS this
// was the whole fragment test (level l kept the fragment where this is l).
int lodIdeal(float d, float n, bool pin) {
    int ideal = 0;
    for (int i = 0; i + 1 < levelCount; i++)
        if (n < clamp((d - (levelEnd[i] - band * 0.5)) / band, 0.0, 1.0)) ideal = i + 1;
    return pin && ideal > 2 ? 2 : ideal;
}

// w: world block column. The ideal level when its column is complete; else the nearest complete level (finer first on a
// tie), else the nearest partial one, else the ideal level. One level per fragment: nothing is drawn twice.
int lodChoose(float d, float n, bool pin, ivec2 w) {
    int ideal = lodIdeal(d, n, pin);
    if (lodFallback == 0) return ideal;
    int s0 = lodColumnState(ideal, w >> (5 + ideal));
    if (s0 == 2) return ideal;
    int part = s0 == 1 ? ideal : -1;
    for (int s = 1; s < 5; s++)
        for (int k = 0; k < 2; k++) {
            int m = k == 0 ? ideal - s : ideal + s;
            if (m < 0 || m > 4) continue; // a level past levelCount may still hold old terrain (after a settings change)
            int sm = lodColumnState(m, w >> (5 + m));
            if (sm == 2) return m;
            if (sm == 1 && part < 0) part = m;
        }
    return part >= 0 ? part : ideal;
}

// Every column of level m over the footprint of section column (sx, sz) of `level` is complete (more than two levels
// finer: not checked, false).
bool lodFootprintComplete(int m, int level, int sx, int sz) {
    if (m >= level) return lodColumnState(m, ivec2(sx, sz) >> (m - level)) == 2;
    int k = level - m;
    if (k > 2) return false;
    int n = 1 << k;
    for (int i = 0; i < n; i++)
        for (int j = 0; j < n; j++)
            if (lodColumnState(m, ivec2((sx << k) + i, (sz << k) + j)) != 2) return false;
    return true;
}
