// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Vista: buffer layouts shared by every pass (DESIGN.md sections 7-9). Java side: com.vista.client.gpu.Layout.
// Cells and quads use the exact bit layouts of com.vista.data.Cell and com.vista.mesh.Quad.

#define SECTION_WORDS 24
#define PAGE_QUADS 1024u
#define PAGE_SHIFT 10u
#define PAGES_PER_SECTION 128u
#define SCRATCH_QUADS 16384u

// Section table entry, 24 uints:
//  0-2 section x, y, z (y counts sections up from the dimension's min height)   3 level
//  4 voxel address of the packed section (chunk << 29 | word)   5 flags   6-11 neighbour slots (-X +X -Y +Y -Z +Z), 0xFFFFFFFF = none
//  12-19 first quad of each group (6 opaque face directions, 7 = translucent, 8th = total)   20 pages owned   21-23 spare
#define F_RESIDENT 1u
#define F_MESHED 2u
#define F_FAILED 4u
#define F_PINNED 8u
#define NO_SLOT 0xFFFFFFFFu

// VL-6: the voxel heap is up to 8 chunk buffers (ResidencyHeap: elastic, a chunk is freed when it empties). A voxel address
// is chunk << 29 | word in that chunk; a packed section never crosses a chunk, so base + k stays in one chunk.
layout(std430, binding = 0) readonly buffer Voxels { uint voxels[]; };
layout(std430, binding = 33) readonly buffer Voxels1 { uint voxels1[]; };
layout(std430, binding = 34) readonly buffer Voxels2 { uint voxels2[]; };
layout(std430, binding = 35) readonly buffer Voxels3 { uint voxels3[]; };
layout(std430, binding = 36) readonly buffer Voxels4 { uint voxels4[]; };
layout(std430, binding = 37) readonly buffer Voxels5 { uint voxels5[]; };
layout(std430, binding = 38) readonly buffer Voxels6 { uint voxels6[]; };
layout(std430, binding = 39) readonly buffer Voxels7 { uint voxels7[]; };
uint vox(uint a) {
    uint i = a & 0x1FFFFFFFu;
    switch (a >> 29u) {
        case 0u: return voxels[i];
        case 1u: return voxels1[i];
        case 2u: return voxels2[i];
        case 3u: return voxels3[i];
        case 4u: return voxels4[i];
        case 5u: return voxels5[i];
        case 6u: return voxels6[i];
        default: return voxels7[i];
    }
}
layout(std430, binding = 1) buffer Sections { uint sections[]; };
layout(std430, binding = 2) buffer PageTable { uint pageTable[]; };
layout(std430, binding = 3) buffer Quads { uvec2 quads[]; };
// Materials by block id: x top colour, y side colour, z bottom colour (RGBA8), w flags:
//  bits 0-1 mesh class (0 none, 1 opaque cube, 2 see-through solid, 3 translucent fluid), 2-3 tint (0 none, 1 grass,
//  2 foliage, 3 water), 4 emissive, 5 leaves, 6 tint the sides too (else the top only, like grass blocks),
//  7 lava, 16-31 canonical id: the lowest block id that looks exactly the same (all 28 leaf states share one), merged as one
layout(std430, binding = 8) readonly buffer Materials { uvec4 materials[]; };
// Biome colours by biome id: x grass, y foliage, z water (RGB8)
layout(std430, binding = 9) readonly buffer Biomes { uvec4 biomes[]; };

uint secWord(uint slot, uint i) { return sections[slot * SECTION_WORDS + i]; }

// Packed section (com.vista.data.PackedSection): word 0 = version | bits << 8, word 1 = palette size, palette, indices.
uint cellAt(uint slot, uint x, uint y, uint z) {
    uint base = secWord(slot, 4u);
    uint head = vox(base);
    uint bits = (head >> 8u) & 0xFFu;
    if (bits == 0u) return vox(base + 2u);
    uint n = vox(base + 1u);
    uint idx = (y << 10u) | (z << 5u) | x;
    uint bit = idx * bits;
    uint word = vox(base + 2u + n + (bit >> 5u));
    uint p = (word >> (bit & 31u)) & ((1u << bits) - 1u);
    return vox(base + 2u + p);
}

uint meshClass(uint block) { return materials[block].w & 3u; }
uint canonical(uint block) { return materials[block].w >> 16u; }
bool tinted(uint block) { return (materials[block].w & 12u) != 0u; }
