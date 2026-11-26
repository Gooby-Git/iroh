package dev.elemore.iroh.anim;

import net.minecraft.world.level.block.Block;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FWA-1: block -> {@link AnimKind}, cached per Block, plus the blacklist (mods and block ids that are never animated).
 * Classification is by class first (a modded door extends DoorBlock), see {@link #classify}; the decision is pure on names so
 * the test needs no game. Pack-specific refinements and a config-file blacklist come with FWA-8.
 */
public final class AnimRegistry {
    private AnimRegistry() {}

    private static final Map<Block, AnimKind> CACHE = new ConcurrentHashMap<>();
    private static volatile Set<String> blackMods = DefaultBlacklist.MODS;
    private static volatile Set<String> blackBlocks = DefaultBlacklist.BLOCKS;

    /** Kind of a block; NONE for anything not animated or blacklisted. */
    public static AnimKind kindOf(Block block, String blockId) {
        return CACHE.computeIfAbsent(block, b -> {
            List<String> names = new java.util.ArrayList<>();
            for (Class<?> c = b.getClass(); c != null && c != Object.class; c = c.getSuperclass()) names.add(c.getSimpleName());
            return classify(blockId, names);
        });
    }

    /** Pure: {@code classNames} is the simple class names from the block's class up to (excluding) Object. */
    public static AnimKind classify(String blockId, List<String> classNames) {
        if (isBlacklisted(blockId)) return AnimKind.NONE;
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
    public static void clearCache() { CACHE.clear(); }
}
