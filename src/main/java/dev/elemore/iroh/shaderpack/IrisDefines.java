// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/
//   shaderpack/IrisDefines.java, parsing/BiomeCategories.java, mixin/MixinBiomes.java.
// Modified by Iroh contributors (IRIS-1): the BIOME_/CAT_/PPT_ defines as a Minecraft-free table (vanilla biome ids in
// the 1.21.1 Biomes.register order, as Iris' mixin numbers them).
package dev.elemore.iroh.shaderpack;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** IRIS-1: Iris' biome / category / precipitation defines and ids (no Minecraft classes: the front end runs offline). */
public final class IrisDefines {
    private IrisDefines() {}

    /**
     * Vanilla biomes in {@code Biomes.register} order: Iris numbers biomes by that order (MixinBiomes) and defines
     * {@code BIOME_<PATH>} = the number; biomes not registered there (modded) read 0, like Iris' map default.
     */
    public static final List<String> VANILLA_BIOMES = List.of("the_void", "plains", "sunflower_plains", "snowy_plains", "ice_spikes",
            "desert", "swamp", "mangrove_swamp", "forest", "flower_forest", "birch_forest", "dark_forest", "old_growth_birch_forest",
            "old_growth_pine_taiga", "old_growth_spruce_taiga", "taiga", "snowy_taiga", "savanna", "savanna_plateau", "windswept_hills",
            "windswept_gravelly_hills", "windswept_forest", "windswept_savanna", "jungle", "sparse_jungle", "bamboo_jungle", "badlands",
            "eroded_badlands", "wooded_badlands", "meadow", "cherry_grove", "grove", "snowy_slopes", "frozen_peaks", "jagged_peaks",
            "stony_peaks", "river", "frozen_river", "beach", "snowy_beach", "stony_shore", "warm_ocean", "lukewarm_ocean",
            "deep_lukewarm_ocean", "ocean", "deep_ocean", "cold_ocean", "deep_cold_ocean", "frozen_ocean", "deep_frozen_ocean",
            "mushroom_fields", "dripstone_caves", "lush_caves", "deep_dark", "nether_wastes", "warped_forest", "crimson_forest",
            "soul_sand_valley", "basalt_deltas", "the_end", "end_highlands", "end_midlands", "small_end_islands", "end_barrens");

    /** Iris' BiomeCategories, ordinal = CAT_ value */
    public static final List<String> CATEGORIES = List.of("NONE", "TAIGA", "EXTREME_HILLS", "JUNGLE", "MESA", "PLAINS", "SAVANNA",
            "ICY", "THE_END", "BEACH", "FOREST", "OCEAN", "DESERT", "RIVER", "SWAMP", "MUSHROOM", "NETHER", "MOUNTAIN", "UNDERGROUND");

    private static final Map<String, Integer> BIOME_IDS = new HashMap<>();

    static {
        for (int i = 0; i < VANILLA_BIOMES.size(); i++)
            BIOME_IDS.put(VANILLA_BIOMES.get(i), i);
    }

    /** IrisDefines: BIOME_*, CAT_*, PPT_* (preprocessor macros of every program and of shaders.properties) */
    public static Map<String, String> defines() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < VANILLA_BIOMES.size(); i++)
            m.put("BIOME_" + VANILLA_BIOMES.get(i).toUpperCase(Locale.ROOT), String.valueOf(i));
        for (int i = 0; i < CATEGORIES.size(); i++)
            m.put("CAT_" + CATEGORIES.get(i), String.valueOf(i));
        m.put("PPT_NONE", "0");
        m.put("PPT_RAIN", "1");
        m.put("PPT_SNOW", "2");
        return m;
    }

    public static int biomeId(String vanillaPath) {
        return BIOME_IDS.getOrDefault(vanillaPath, 0);
    }
}
