package dev.elemore.iroh.material;

import dev.elemore.iroh.rt.RtMaterialRules;

import java.util.HashMap;
import java.util.Map;

/**
 * NR-4: the vanilla material heuristic table for packs without PBR sidecars. Keys are sprite ids ({@code
 * "minecraft:block/iron_block"}); the block path is the sprite path minus the {@code block/} folder and a face suffix.
 * Builds on {@link RtMaterialRules} (emitters by light level, smooth rules: one source of truth with the RT look) and adds
 * what the per-sprite table needs: named conductors, SSS for leaves, grass and ice, and blackbody-calibrated emission tints.
 * <p>
 * Emission: the light level sets the power as in RtMaterialRules; the tint of the warm emitters is the blackbody colour of
 * the temperature in {@link #KELVIN} (HDR radiance = tint x RtMaterialRules.radiance, applied by the shaders). Cool or
 * magical emitters keep their RtMaterialRules colour (a blackbody cannot be cyan or violet).
 */
public final class VanillaHeuristics {
    private VanillaHeuristics() {}

    private static final String[] FACE_SUFFIXES = {"_top", "_side", "_front", "_bottom", "_end", "_on", "_off", "_lit", "_inner", "_outer", "_back", "_stage0", "_stage1", "_stage2", "_stage3"};

    /** Emitters whose sprite is mostly unlit material around a small bright part: emission follows texel luminance. */
    private static final java.util.Set<String> MASKED = java.util.Set.of("torch", "wall_torch", "soul_torch", "soul_wall_torch", "redstone_torch", "redstone_wall_torch",
            "lantern", "soul_lantern", "campfire", "soul_campfire", "fire", "soul_fire", "candle", "end_rod", "sea_pickle", "furnace", "blast_furnace", "smoker",
            "enchanting_table", "ender_chest", "glow_lichen", "cave_vines", "cave_vines_plant", "redstone_ore", "deepslate_redstone_ore", "crying_obsidian", "magma_block");

    /** Colour temperature of the warm emitters, kelvin (candle flame ~1850 K; lava ~1500 K; incandescent lamp ~2700 K). */
    static final Map<String, Integer> KELVIN = new HashMap<>();

    static {
        k(1900, "torch", "wall_torch", "candle", "white_candle", "orange_candle", "candle_cake", "jack_o_lantern");
        k(2000, "lantern", "campfire", "fire");
        k(1700, "furnace", "blast_furnace", "smoker");
        k(1500, "lava", "magma_block");
        k(2300, "shroomlight");
        k(2700, "redstone_lamp");
        k(3000, "ochre_froglight");
        k(3300, "glowstone");
        k(7500, "sea_lantern");
    }

    private static void k(int kelvin, String... ids) {
        for (String id : ids) KELVIN.put(id, kelvin);
    }

    /** Sprite id to the block path used for the rules ("minecraft:block/oak_leaves" -> "oak_leaves"; "mod:block/x_top" -> "x"). */
    public static String blockPath(String spriteId) {
        int c = spriteId.indexOf(':');
        String p = c >= 0 ? spriteId.substring(c + 1) : spriteId;
        int slash = p.lastIndexOf('/');
        if (slash >= 0) p = p.substring(slash + 1);
        if (p.equals("water_still") || p.equals("water_flow") || p.equals("water_overlay")) return "water";
        if (p.equals("lava_still") || p.equals("lava_flow")) return "lava";
        boolean again = true;
        while (again) {
            again = false;
            for (String s : FACE_SUFFIXES) {
                if (p.endsWith(s) && p.length() > s.length()) { p = p.substring(0, p.length() - s.length()); again = true; }
            }
        }
        return p;
    }

    public static boolean maskedEmitter(String spriteId) {
        return MASKED.contains(blockPath(spriteId));
    }

    private static String namespace(String spriteId) {
        int c = spriteId.indexOf(':');
        return c >= 0 ? spriteId.substring(0, c) : "minecraft";
    }

    /** -1 = albedo-as-F0 metal, else the LabPBR metal index (0..7). */
    static int namedMetal(String p) {
        if (p.startsWith("iron") || p.equals("chain") || p.contains("anvil") || p.equals("cauldron") || p.equals("hopper")) return 0;
        if (p.startsWith("gold") || p.equals("bell")) return 1;
        if (p.contains("copper")) return 4;
        return -1;
    }

    /**
     * The heuristic record of a sprite. {@code lightLevel} is the emission of the block the sprite belongs to (0 when not
     * known: then only the listed emitters glow). Returns {@link MaterialRecord#DEFAULT} (plus HEURISTIC) for plain blocks.
     */
    public static MaterialRecord forSprite(String spriteId, int lightLevel, boolean blackbody) {
        String p = blockPath(spriteId);
        String id = namespace(spriteId) + ":" + p;
        RtMaterialRules.Surface s = RtMaterialRules.surface(id);
        RtMaterialRules.Emission em = RtMaterialRules.emission(id, lightLevel);
        int flags = MaterialRecord.F_HEURISTIC | MaterialRecord.F_HAS_SPEC;
        int smooth = Math.round((1f - s.roughness()) * 255f), f0 = Math.round(s.f0() * 255f), metal = 0, ior = 150;
        int sss = 0;
        if (s.metal()) {
            int m = namedMetal(p);
            metal = m >= 0 ? m + 1 : MaterialRecord.METAL_ALBEDO; flags |= MaterialRecord.F_METAL;
        }
        if (s.water()) { flags |= MaterialRecord.F_WATER; ior = 133; }
        if (s.glass()) { flags |= MaterialRecord.F_GLASS; ior = 152; }
        if (p.equals("ice") || p.equals("packed_ice") || p.equals("blue_ice") || p.equals("frosted_ice")) { flags |= MaterialRecord.F_ICE | MaterialRecord.F_FOLIAGE; sss = 128; ior = 131; }
        else if (p.endsWith("leaves") || p.equals("azalea_leaves") || p.equals("flowering_azalea_leaves")) { flags |= MaterialRecord.F_FOLIAGE; sss = 153; }
        else if (p.contains("grass") || p.equals("fern") || p.equals("large_fern") || p.equals("vine") || p.equals("lily_pad") || p.equals("sugar_cane") || p.equals("sweet_berry_bush")) { flags |= MaterialRecord.F_FOLIAGE; sss = 102; }
        int emission = 0, er = 0, eg = 0, eb = 0;
        if (em != null && em.level() > 0) {
            flags |= MaterialRecord.F_EMISSIVE | MaterialRecord.F_EMISSION_TINT;
            emission = Math.round(em.level() / 15f * 255f);
            float[] rgb = {em.r(), em.g(), em.b()};
            Integer kel = blackbody ? KELVIN.get(p) : null;
            if (kel != null) Blackbody.rgb(kel, rgb);
            er = Math.round(rgb[0] * 255f); eg = Math.round(rgb[1] * 255f); eb = Math.round(rgb[2] * 255f);
        }
        int frac = emission == 0 ? 0 : (MASKED.contains(p) ? 40 : 255);
        return new MaterialRecord(smooth, f0, metal, emission, sss, 0, 255, 0, flags, frac, 0, ior, er, eg, eb);
    }

    /** The LabPBR {@code _s} texel standing in for a missing sidecar at one albedo texel. */
    public static int specTexel(MaterialRecord m, boolean masked, int albedoArgb) {
        int green = m.metal() == 0 ? Math.min(m.f0(), 229) : (m.metal() == MaterialRecord.METAL_ALBEDO ? 255 : LabPbr.METAL_FIRST + m.metal() - 1);
        int blue = m.sss() > 0 ? LabPbr.sssByte(m.sss() / 255f) : 0;
        int emission = 255;
        if (m.emission() > 0) {
            float e = m.emission() / 255f;
            if (masked) {
                float lum = GeneratedNormals.lum(albedoArgb);
                float mask = Float.isNaN(lum) ? 0f : LabPbr.clamp01((lum - 0.45f) / 0.3f);
                e *= mask;
            }
            emission = LabPbr.emissionByte(e);
        }
        return LabPbr.encodeSpec(m.smoothness(), green, blue, emission);
    }
}
