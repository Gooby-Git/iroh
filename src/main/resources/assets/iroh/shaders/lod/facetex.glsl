// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-6).
// Real block textures on LOD faces (DESIGN.md rev 4). Each face samples its block's sprite from the block atlas,
// tiled once per block from world coordinates, so a merged quad or a coarse 2/4/8-block cell still shows the texture
// at block scale; the atlas mipmaps (picked from the screen-space gradients) turn it into its average far away.
// FaceTex layout: com.vista.client.Materials.faces (two uvec4 per block face).
layout(std430, binding = 10) readonly buffer FaceTex { uvec4 faceTex[]; };
// The tint a face's tinted textures take, as the block's own colour provider gives it (client TintProbe): the biome's
// colour for the block's tint kind times the face's multiplier, or the face's fixed colour.
vec3 faceTint(uint block, uint dir, uint tintKind, uvec4 biome) {
    uvec4 e = faceTex[(block * 6u + dir) * 2u + 1u];
    vec3 own = unpackUnorm4x8(e.x).rgb;
    if (tintKind != 0u && (e.z & 1u) != 0u) return unpackUnorm4x8(tintKind == 1u ? biome.x : tintKind == 2u ? biome.y : biome.z).rgb * own;
    return own;
}
