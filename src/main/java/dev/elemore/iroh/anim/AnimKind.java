package dev.elemore.iroh.anim;

import java.util.function.Predicate;

/**
 * FWA-1: what an animated block is. One-shot kinds animate once per state change; permanent kinds animate for as long as
 * the block exists (and is "active"); block-entity kinds are driven by the renderer hooks of FWA-5 (no state-change plan).
 * {@link #trigger} is the block-state property whose change starts a one-shot animation (the decider's table, FWA-PLAN
 * section 3). {@link #baseTicks} is the length at 100 % speed.
 */
public enum AnimKind {
    NONE(Mode.NONE, null, 0, s -> false),
    DOOR(Mode.ONE_SHOT, "open", 10, s -> s.doors()),
    TRAPDOOR(Mode.ONE_SHOT, "open", 10, s -> s.trapdoors()),
    FENCE_GATE(Mode.ONE_SHOT, "open", 10, s -> s.fenceGates()),
    LEVER(Mode.ONE_SHOT, "powered", 5, s -> s.levers()),
    BUTTON(Mode.ONE_SHOT, "powered", 3, s -> s.buttons()),
    REPEATER(Mode.ONE_SHOT, "delay", 10, s -> s.repeaters()),
    CAULDRON(Mode.ONE_SHOT, "level", 10, s -> s.cauldron()),
    COMPOSTER(Mode.ONE_SHOT, "level", 10, s -> s.composter()),
    DRIPLEAF(Mode.ONE_SHOT, "tilt", 10, s -> s.dripleaf()),
    REDSTONE_DUST(Mode.ONE_SHOT, "power", 6, s -> s.redstoneDust()),
    BOOKSHELF(Mode.ONE_SHOT, "slot_", 10, s -> s.bookshelf()),
    CAMPFIRE(Mode.ONE_SHOT, "lit", 10, s -> s.campfire()),
    VAULT(Mode.ONE_SHOT, "vault_state", 10, s -> s.vault()),
    CHEST(Mode.BLOCK_ENTITY, null, 0, s -> s.chest()),
    SHULKER(Mode.BLOCK_ENTITY, null, 0, s -> s.shulker()),
    JUKEBOX(Mode.PERMANENT, "has_record", 0, s -> s.jukebox()),
    LECTERN(Mode.PERMANENT, "has_book", 0, s -> s.lectern()),
    BELL(Mode.PERMANENT, null, 0, s -> s.bell()),
    END_FRAME(Mode.PERMANENT, "eye", 0, s -> s.endFrame()),
    LANTERN(Mode.PERMANENT, "hanging", 0, s -> s.lantern()),
    CHAIN(Mode.PERMANENT, "axis", 0, s -> s.chain());

    public enum Mode { NONE, ONE_SHOT, PERMANENT, BLOCK_ENTITY }

    public final Mode mode;
    public final String trigger;
    public final int baseTicks;
    private final Predicate<AnimSettings> enabled;

    AnimKind(Mode mode, String trigger, int baseTicks, Predicate<AnimSettings> enabled) {
        this.mode = mode;
        this.trigger = trigger;
        this.baseTicks = baseTicks;
        this.enabled = enabled;
    }

    public boolean enabledIn(AnimSettings s) { return enabled.test(s); }

    public boolean oneShot() { return mode == Mode.ONE_SHOT; }

    public boolean permanent() { return mode == Mode.PERMANENT; }
}
