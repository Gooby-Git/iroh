package dev.elemore.iroh.anim;

import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FWA-1: block -> {@link AnimKind}, cached per Block, plus the blacklist (mods and block ids that are never animated).
 * Classification is by class first (a modded door extends DoorBlock), see {@link #classify}; the decision is pure on names so
 * the test needs no game. FWA-8: modded blocks are classified by their vanilla ancestor first (an {@code instanceof}-style walk, so
 * it survives remapping), by registry name second (only with the state properties the animation reads), after the blacklist.
 */
public final class AnimRegistry {
    private AnimRegistry() {}

    private static final Map<Block, AnimKind> CACHE = new ConcurrentHashMap<>();
    private static volatile Set<String> blackMods = DefaultBlacklist.MODS;
    private static volatile Set<String> blackBlocks = DefaultBlacklist.BLOCKS;

    /** Vanilla classes the kinds are keyed on; class literals, so the names survive remapping (getSimpleName would not). */
    private static final Map<Class<?>, String> VANILLA = Map.ofEntries(
            Map.entry(DoorBlock.class, "DoorBlock"), Map.entry(TrapDoorBlock.class, "TrapDoorBlock"),
            Map.entry(FenceGateBlock.class, "FenceGateBlock"), Map.entry(LeverBlock.class, "LeverBlock"),
            Map.entry(ButtonBlock.class, "ButtonBlock"), Map.entry(RepeaterBlock.class, "RepeaterBlock"),
            Map.entry(LayeredCauldronBlock.class, "LayeredCauldronBlock"), Map.entry(CauldronBlock.class, "CauldronBlock"),
            Map.entry(LavaCauldronBlock.class, "LavaCauldronBlock"), Map.entry(ComposterBlock.class, "ComposterBlock"),
            Map.entry(BigDripleafBlock.class, "BigDripleafBlock"), Map.entry(RedStoneWireBlock.class, "RedStoneWireBlock"),
            Map.entry(ChiseledBookShelfBlock.class, "ChiseledBookShelfBlock"), Map.entry(CampfireBlock.class, "CampfireBlock"),
            Map.entry(VaultBlock.class, "VaultBlock"), Map.entry(ChestBlock.class, "ChestBlock"),
            Map.entry(EnderChestBlock.class, "EnderChestBlock"), Map.entry(ShulkerBoxBlock.class, "ShulkerBoxBlock"),
            Map.entry(JukeboxBlock.class, "JukeboxBlock"), Map.entry(LecternBlock.class, "LecternBlock"),
            Map.entry(BellBlock.class, "BellBlock"), Map.entry(EndPortalFrameBlock.class, "EndPortalFrameBlock"),
            Map.entry(ChainBlock.class, "ChainBlock"), Map.entry(LanternBlock.class, "LanternBlock"));

    /** Kind of a block; NONE for anything not animated or blacklisted. */
    public static AnimKind kindOf(Block block, String blockId) {
        return CACHE.computeIfAbsent(block, b -> {
            List<String> names = new java.util.ArrayList<>();
            for (Class<?> c = b.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                String n = VANILLA.get(c);
                if (n != null) names.add(n);
            }
            Set<String> props = new java.util.HashSet<>();
            for (Property<?> p : b.defaultBlockState().getProperties()) props.add(p.getName());
            AnimKind k = classify(blockId, names, props);
            return k == AnimKind.LANTERN && AnimCompat.lanternYields() ? AnimKind.NONE : k;
        });
    }

    /**
     * FWA-8: {@code vanillaChain} is the vanilla block classes the block derives from (simple names, most derived first),
     * {@code props} the names of its state properties. Blacklist, then class, then registry name.
     */
    public static AnimKind classify(String blockId, List<String> vanillaChain, Set<String> props) {
        if (isBlacklisted(blockId)) return AnimKind.NONE;
        AnimKind k = byClass(vanillaChain);
        return k != AnimKind.NONE ? k : byName(blockId, props);
    }

    private static AnimKind byName(String blockId, Set<String> p) {
        String n = blockId.substring(blockId.indexOf(':') + 1);
        if (n.endsWith("_door") && p.containsAll(List.of("open", "half", "hinge", "facing"))) return AnimKind.DOOR;
        if (n.endsWith("trapdoor") && p.containsAll(List.of("open", "half", "facing"))) return AnimKind.TRAPDOOR;
        if (n.endsWith("_gate") && p.containsAll(List.of("open", "in_wall"))) return AnimKind.FENCE_GATE;
        if (n.endsWith("lantern") && p.contains("hanging")) return AnimKind.LANTERN;
        if ((n.equals("chain") || n.endsWith("_chain")) && p.contains("axis")) return AnimKind.CHAIN;
        return AnimKind.NONE;
    }

    /** Pure: {@code classNames} is the simple class names from the block's class up to (excluding) Object. */
    public static AnimKind classify(String blockId, List<String> classNames) {
        if (isBlacklisted(blockId)) return AnimKind.NONE;
        return byClass(classNames);
    }

    private static AnimKind byClass(List<String> classNames) {
        for (String n : classNames) {
            AnimKind k = switch (n) {
                case "DoorBlock" -> AnimKind.DOOR;
                case "TrapDoorBlock" -> AnimKind.TRAPDOOR;
                case "FenceGateBlock" -> AnimKind.FENCE_GATE;
                case "LeverBlock" -> AnimKind.LEVER;
                case "ButtonBlock" -> AnimKind.BUTTON;
                case "RepeaterBlock" -> AnimKind.REPEATER;
                case "LayeredCauldronBlock", "CauldronBlock", "LavaCauldronBlock" -> AnimKind.CAULDRON;
                case "ComposterBlock" -> AnimKind.COMPOSTER;
                case "BigDripleafBlock" -> AnimKind.DRIPLEAF;
                case "RedStoneWireBlock" -> AnimKind.REDSTONE_DUST;
                case "ChiseledBookShelfBlock" -> AnimKind.BOOKSHELF;
                case "CampfireBlock" -> AnimKind.CAMPFIRE;
                case "VaultBlock" -> AnimKind.VAULT;
                case "ChestBlock", "EnderChestBlock" -> AnimKind.CHEST;
                case "ShulkerBoxBlock" -> AnimKind.SHULKER;
                case "JukeboxBlock" -> AnimKind.JUKEBOX;
                case "LecternBlock" -> AnimKind.LECTERN;
                case "BellBlock" -> AnimKind.BELL;
                case "EndPortalFrameBlock" -> AnimKind.END_FRAME;
                case "ChainBlock" -> AnimKind.CHAIN;
                default -> n.endsWith("LanternBlock") ? AnimKind.LANTERN : AnimKind.NONE;
            };
            if (k != AnimKind.NONE) return k;
        }
        return AnimKind.NONE;
    }

    public static boolean isBlacklisted(String blockId) {
        if (blackBlocks.contains(blockId)) return true;
        int c = blockId.indexOf(':');
        return c > 0 && blackMods.contains(blockId.substring(0, c));
    }

    /** Replace the blacklist (config reload, FWA-8) and drop the per-block cache. */
    public static void setBlacklist(Set<String> mods, Set<String> blocks) {
        blackMods = Set.copyOf(mods);
        blackBlocks = Set.copyOf(blocks);
        CACHE.clear();
    }

    public static void resetBlacklist() { setBlacklist(DefaultBlacklist.MODS, DefaultBlacklist.BLOCKS); }

    /** Resource reload: block classes may change with the mod set. */
    public static void clearCache() { CACHE.clear(); AnimCompat.reset(); }
}
