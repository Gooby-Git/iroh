package dev.elemore.iroh.anim;

import java.util.Map;

/**
 * FWA-1: the part of a block state the decider reads: block id, kind and properties by name as strings (Minecraft's own
 * property names, "true"/"false" for booleans). A plain value so the decider table is testable without the game.
 * An air / non-animated state has {@code kind == NONE}.
 */
public record AnimState(String blockId, AnimKind kind, Map<String, String> props) {
    public static final AnimState AIR = new AnimState("minecraft:air", AnimKind.NONE, Map.of());

    public AnimState {
        props = Map.copyOf(props);
    }

    public static AnimState of(String blockId, AnimKind kind, String... kv) {
        java.util.HashMap<String, String> m = new java.util.HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new AnimState(blockId, kind, m);
    }

    public boolean bool(String name) { return "true".equals(props.get(name)); }

    public String get(String name) { return props.get(name); }

    /** Permanent kinds: does this state animate (a lantern only while hanging, a chain only upright, ...)? */
    public boolean active() {
        return switch (kind) {
            case BELL -> true;
            case JUKEBOX, LECTERN, END_FRAME, LANTERN -> bool(kind.trigger);
            case CHAIN -> "y".equals(props.get("axis"));
            default -> false;
        };
    }
}
