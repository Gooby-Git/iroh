// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's TintProbe (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * Finds how a block is tinted by asking its own colour provider, the way the game does, in a one-block stand-in level
 * (DESIGN.md section 7). The provider reads biome colours through {@link #getBlockTint}, so the resolver it asks for says
 * which biome colour it follows (grass, foliage, water); a provider that asks for none gives a fixed colour (birch and
 * spruce leaves, most modded blocks), and one that changes the biome colour gives a multiplier on it. Any block, vanilla or
 * modded, comes out right without lists of names.
 */
final class TintProbe implements BlockAndTintGetter {
    static final int FIXED = 0;

    /**
     * @param kind 0 fixed, else Materials.TINT_*; @param colour fixed colour, or the multiplier on the biome colour (ARGB);
     * @param plains the colour the provider gave in plains (the whole tint for a face that can't follow the block's kind)
     */
    record Result(int kind, int colour, int plains) {}

    private static final BlockPos AT = new BlockPos(0, 64, 0);
    private final BlockState state;
    private final Biome biome;
    private ColorResolver asked;
    private int resolved;

    private TintProbe(BlockState state, Biome biome) {
        this.state = state;
        this.biome = biome;
    }

    /** Null only when the provider fails outside a real level (then names decide). */
    static Result probe(BlockState state, int tintIndex) {
        var colors = Minecraft.getInstance().getBlockColors();
        Biome plains = plains();
        if (plains == null) return null;
        TintProbe level = new TintProbe(state, plains);
        int c;
        try {
            c = colors.getColor(state, level, AT, tintIndex);
        } catch (RuntimeException e) {
            return null;
        }
        // No provider (the game then draws the quad untinted: Regions Unexplored's red maple, Alex's Caves' leaves...)
        if (c == -1 && level.asked == null) return new Result(FIXED, 0xFFFFFFFF, 0xFFFFFFFF);
        c |= 0xFF000000;
        if (level.asked == null) return new Result(FIXED, c, c);
        int kind = level.asked == BiomeColors.GRASS_COLOR_RESOLVER ? Materials.TINT_GRASS
                : level.asked == BiomeColors.FOLIAGE_COLOR_RESOLVER ? Materials.TINT_FOLIAGE
                : level.asked == BiomeColors.WATER_COLOR_RESOLVER ? Materials.TINT_WATER : FIXED;
        if (kind == FIXED) return new Result(FIXED, c, c); // a mod's own resolver: its plains colour
        int r = level.resolved | 0xFF000000;
        if ((r & 0xFFFFFF) == (c & 0xFFFFFF)) return new Result(kind, 0xFFFFFFFF, c);
        return new Result(kind, 0xFF000000 | ratio(c, r, 16) << 16 | ratio(c, r, 8) << 8 | ratio(c, r, 0), c);
    }

    private static int ratio(int c, int r, int shift) {
        int a = c >> shift & 255, b = r >> shift & 255;
        return b == 0 ? 255 : Math.min(255, a * 255 / b);
    }

    private static Biome plains() {
        var level = Minecraft.getInstance().level;
        if (level == null) return null;
        return level.registryAccess().registryOrThrow(Registries.BIOME)
                .get(ResourceKey.create(Registries.BIOME, ResourceLocation.withDefaultNamespace("plains")));
    }

    @Override
    public int getBlockTint(BlockPos pos, ColorResolver resolver) {
        if (asked == null) asked = resolver;
        int c = resolver.getColor(biome, pos.getX(), pos.getZ());
        if (resolver == asked) resolved = c;
        return c;
    }

    @Override public float getShade(Direction direction, boolean shade) { return 1f; }
    @Override public LevelLightEngine getLightEngine() { return Minecraft.getInstance().level.getLightEngine(); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public BlockState getBlockState(BlockPos pos) { return pos.equals(AT) ? state : Blocks.AIR.defaultBlockState(); }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public int getHeight() { return 384; }
    @Override public int getMinBuildHeight() { return -64; }
}
