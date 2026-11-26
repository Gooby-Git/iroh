package dev.elemore.iroh.anim;

import dev.elemore.iroh.anim.kinds.StateKinds;

import java.util.List;
import java.util.Map;

/**
 * FWA-1: the pure decision "this block went from state A to state B: what should animate?". No Minecraft types, no state.
 * Rules (FWA-PLAN section 3): a one-shot animation needs the SAME block (placing, breaking or replacing never animates, so
 * an already-open door that appears is just there) and a change of the kind's trigger property; redstone-driven changes
 * (the door's {@code powered} flips together with {@code open}) are skipped when "animate redstone" is off; the block must be
 * within the one-shot radius of the camera. A permanent kind starts when the block becomes active and stops when it stops
 * being active or goes away; a stop is always emitted (clean-up never depends on settings).
 */
public final class AnimDecider {
    private AnimDecider() {}

    public static List<AnimPlan> decide(AnimState oldS, AnimState newS, AnimSettings s, double distSqToCamera) {
        if (oldS.kind().permanent() || newS.kind().permanent()) return permanent(oldS, newS, s, distSqToCamera);
        if (!s.enabled()) return List.of();
        AnimKind k = newS.kind();
        // a cauldron fills and empties by turning into another block (cauldron <-> water_cauldron): FWA-4 lets that animate
        if (!k.oneShot() || oldS.kind() != k || !oldS.blockId().equals(newS.blockId()) && k != AnimKind.CAULDRON) return List.of();
        if (!k.enabledIn(s)) return List.of();
        if (distSqToCamera > sq(s.distance())) return List.of();
        if (k == AnimKind.CAULDRON) {
            if (StateKinds.plan(k, oldS, newS) == null) return List.of(); // same fill, or two different contents
        } else if (!triggerChanged(k, oldS.props(), newS.props())) return List.of();
        if (!s.redstone() && (k == AnimKind.DOOR || k == AnimKind.TRAPDOOR || k == AnimKind.FENCE_GATE)
                && !java.util.Objects.equals(oldS.get("powered"), newS.get("powered"))) return List.of();
        double ticks = k.baseTicks * 100.0 / Math.max(1, s.speedPct());
        return List.of(new AnimPlan(AnimPlan.Type.ONE_SHOT, k, oldS, newS, ticks));
    }

    private static List<AnimPlan> permanent(AnimState o, AnimState n, AnimSettings s, double distSq) {
        boolean sameBlock = o.kind() == n.kind() && o.blockId().equals(n.blockId());
        boolean oldActive = o.kind().permanent() && o.active();
        boolean newActive = n.kind().permanent() && n.active();
        java.util.ArrayList<AnimPlan> out = new java.util.ArrayList<>(2);
        if (oldActive && !(sameBlock && newActive)) out.add(new AnimPlan(AnimPlan.Type.PERMANENT_STOP, o.kind(), o, n, 0));
        if (newActive && !(sameBlock && oldActive) && s.enabled() && n.kind().enabledIn(s) && distSq <= sq(s.permanentDistance()))
            out.add(new AnimPlan(AnimPlan.Type.PERMANENT_START, n.kind(), o, n, 0));
        return out;
    }

    private static boolean triggerChanged(AnimKind k, Map<String, String> a, Map<String, String> b) {
        if (k == AnimKind.BOOKSHELF) {
            for (Map.Entry<String, String> e : b.entrySet())
                if (e.getKey().startsWith(k.trigger) && !e.getValue().equals(a.get(e.getKey()))) return true;
            return false;
        }
        String x = a.get(k.trigger), y = b.get(k.trigger);
        return x != null && y != null && !x.equals(y);
    }

    private static double sq(double v) { return v * v; }
}
