// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
#version 460
// Vertex pulling: no vertex buffers. gl_BaseInstance is the section slot, gl_VertexID >> 2 the quad within it.
#include "common.glsl"
#include "frame.glsl"
#include "facetex.glsl"

uniform mat4 viewProj;
uniform float vtime; // seconds, wrapped at 3600
uniform float motion; // 0 = settings turned motion off

out vec3 vColor;
flat out vec3 vTint;
flat out uint vBlock;
out vec3 vRel;
flat out uint vLight;
flat out uint vLevel;
flat out uint vDir;
flat out uint vFlags;

const ivec2 ORDER_A[4] = ivec2[](ivec2(0, 0), ivec2(1, 0), ivec2(1, 1), ivec2(0, 1));
const ivec2 ORDER_B[4] = ivec2[](ivec2(0, 0), ivec2(0, 1), ivec2(1, 1), ivec2(1, 0));

void main() {
    uint slot = uint(gl_BaseInstance);
    uint q = uint(gl_VertexID) >> 2u;
    uint corner = uint(gl_VertexID) & 3u;
    uint page = pageTable[slot * PAGES_PER_SECTION + (q >> PAGE_SHIFT)];
    uvec2 d = quads[page * PAGE_QUADS + (q & (PAGE_QUADS - 1u))];

    uint u = d.x & 31u, v = (d.x >> 5u) & 31u, s = (d.x >> 10u) & 31u;
    uint w = ((d.x >> 15u) & 31u) + 1u, h = ((d.x >> 20u) & 31u) + 1u;
    uint dir = (d.x >> 25u) & 7u;
    uint axis = dir >> 1u;
    bool pos = (dir & 1u) == 1u;
    ivec2 c = ((axis == 2u) == pos) ? ORDER_A[corner] : ORDER_B[corner];

    float plane = float(s + (pos ? 1u : 0u));
    float uu = float(u) + float(c.x) * float(w);
    float vv = float(v) + float(c.y) * float(h);
    vec3 local = axis == 0u ? vec3(plane, vv, uu) : axis == 1u ? vec3(uu, plane, vv) : vec3(uu, vv, plane);

    uint level = secWord(slot, 3u);
    vec3 rel = sectionRelMin(slot) + local * float(1u << level);

    uint block = d.y & 0xFFFFu;
    uvec4 mat = materials[block];
    uint faceColour = dir == 3u ? mat.x : dir == 2u ? mat.z : mat.y;
    vec3 col = unpackUnorm4x8(faceColour).rgb;
    uint tint = (mat.w >> 2u) & 3u;
    vTint = faceTint(block, dir, tint, biomes[d.y >> 24u]);
    vBlock = block;
    if (tint != 0u && (dir == 3u || (mat.w & 64u) != 0u)) col *= vTint;

    // Leaves sway: the offset is a function of world position only, so corners shared by neighbouring quads move
    // together and no cracks open. Fades out by 512 blocks, where it would be under a pixel anyway.
    if ((mat.w & 32u) != 0u) {
        vec3 world = vec3(camBlock) + camFrac + rel;
        float fade = 1.0 - smoothstep(128.0, 512.0, length(rel.xz));
        float ph = dot(world.xz, vec2(0.37, 0.23)) + world.y * 0.5;
        rel.xz += vec2(sin(vtime * 1.7 + ph), cos(vtime * 1.3 + ph * 1.1)) * 0.12 * fade * motion;
    }

    vColor = col;
    vRel = rel;
    vLight = (d.y >> 16u) & 0xFFu;
    vLevel = level;
    vDir = dir;
    vFlags = mat.w;
    gl_Position = viewProj * vec4(rel, 1.0);
}
