// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Vulkan port (Iroh api 4, VkShaderSource): the loaded-chunk mask and the section fade as storage buffers, since api 4 v1
// binds 2D colour/depth textures only. Same contents as the GL textures (LoadedChunks), same lookups.
// Mask: 256 x 256 uvec2 by chunk (x & 255, z & 255), bit = section y - the lowest section (two words of 32).
layout(std430, binding = 30) readonly buffer VkLoaded { uvec2 vkLoaded[]; };
// Fade: 256 x 256 x 64 16-bit times (x & 255, z & 255, section y), two per uint, low half first.
layout(std430, binding = 31) readonly buffer VkFade { uint vkFade[]; };
uvec4 loadedFetch(ivec2 p, int lod) { return uvec4(vkLoaded[p.y * 256 + p.x], 0u, 0u); }
// LOD-GAPS: after the mask, the LOD column table (LodColumns): 5 x 256 x 256 words, one per (level, column x & 255, z & 255).
uint lodColumnWord(int i) { uvec2 v = vkLoaded[65536 + (i >> 1)]; return (i & 1) == 0 ? v.x : v.y; }
uvec4 fadeFetch(ivec3 p, int lod) {
    uint i = uint((p.z * 256 + p.y) * 256 + p.x);
    return uvec4((vkFade[i >> 1u] >> ((i & 1u) * 16u)) & 0xFFFFu, 0u, 0u, 0u);
}
