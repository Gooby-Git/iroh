package dev.elemore.iroh.anim.kinds;

import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimPlan;
import dev.elemore.iroh.anim.AnimSettings;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.pose.Facing;
import dev.elemore.iroh.anim.pose.Poses;

import java.util.ArrayList;
import java.util.List;

/**
 * FWA-4: the state-animated kinds on the FWA-3 overlay: cauldron and composter level, big dripleaf tilt, redstone dust
 * colour, chiseled bookshelf, campfire, end portal frame eye and the repeater torch. Pure functions of two {@link AnimState}s
 * (no Minecraft types); the renderer only captures the quads and feeds them through {@link KindPlan#classifier}.
 *
 * <p>Geometry facts, all from vanilla 1.21.1's own model JSON (animReplayTest bakes them from the client jar and checks
 * every plan here against them, both directions):
 * <ul>
 * <li>water / powder snow cauldron: the content is ONE up quad, [2,14]^2 at y = 9 / 12 / 15 (level 1 / 2 / 3), the frame is the
 *     same in every level; the empty cauldron has no content; lava is the level-3 geometry. f = (y - 4/16) / (11/16).</li>
 * <li>composter: the content is one up quad [2,14]^2 at y = 1 + 2 * level (level 1..7; 8 = "ready", the same height, another
 *     texture). f = level / 7.</li>
 * <li>big dripleaf: the leaf (top plane, tip, sides) turns about x through (8,15,16) by -22.5 (partial) / -45 (full) in the
 *     north frame, then the blockstate's y rotation; none and unstable are the same model. The stem never moves.</li>
 * <li>redstone dust: the geometry does not depend on power, only the tint (tintindex 0 on the line quads, not on the overlay).</li>
 * <li>chiseled bookshelf: an occupied and an empty slot are both ONE flat quad of the same rectangle at the front face, only the
 *     texture differs; the book slides out of the shelf (2/16) while the empty quad shows under it.</li>
 * <li>campfire: lit adds two crossed fire quads (y 1/16 .. 17/16) to the same logs; end portal frame: the eye is the
 *     [4,12]x[13,16]x[4,12] box on the frame; repeater: one torch slides 2/16 per delay step along the facing axis.</li>
 * <li>vault (all four states are the same cuboid, textures only) and jukebox (the block model has no disc): nothing to move.</li>
 * </ul>
 */
public final class StateKinds {
    private StateKinds() {}

    private static final double E = 1e-3;
    /** duration of the end portal frame eye (its kind has no length of its own: it is a permanent kind) */
    public static final int END_FRAME_TICKS = 8;

    /** kinds {@link #plan} can ever return a plan for */
    public static boolean handles(AnimKind k) {
        return switch (k) {
            case CAULDRON, COMPOSTER, DRIPLEAF, REDSTONE_DUST, BOOKSHELF, CAMPFIRE, END_FRAME, REPEATER -> true;
            default -> false;
        };
    }

    /** the plan for old -> new, or null when there is nothing to move (same geometry, unsupported combination) */
    public static KindPlan plan(AnimKind k, AnimState o, AnimState n) {
        try {
            return switch (k) {
                case CAULDRON -> cauldron(o, n);
                case COMPOSTER -> composter(o, n);
                case DRIPLEAF -> dripleaf(o, n);
                case REDSTONE_DUST -> dust(o, n);
                case BOOKSHELF -> bookshelf(o, n);
                case CAMPFIRE -> toggle(o, n, "lit", 1.0 / 16, 0.9, false);
                case END_FRAME -> toggle(o, n, "eye", 13.0 / 16, 13.0 / 16 + E, true);
                case REPEATER -> repeater(o, n);
                default -> null;
            };
        } catch (RuntimeException e) {
            return null; // a property the plan needs is missing or malformed
        }
    }

    /**
     * The end portal frame is a permanent kind (the decider answers PERMANENT_START / STOP for the eye); inserting or removing
     * the eye is also a one-shot. Same checks as the decider's one-shot branch.
     */
    public static AnimPlan oneShotOf(AnimPlan p, AnimSettings s, double distSq) {
        if (p.type() == AnimPlan.Type.ONE_SHOT || p.kind() != AnimKind.END_FRAME) return null;
        AnimState o = p.from(), n = p.to();
        if (o.kind() != AnimKind.END_FRAME || n.kind() != AnimKind.END_FRAME || !o.blockId().equals(n.blockId())) return null;
        if (o.bool("eye") == n.bool("eye") || !s.enabled() || !AnimKind.END_FRAME.enabledIn(s)) return null;
        if (distSq > (double) s.distance() * s.distance()) return null;
        return new AnimPlan(AnimPlan.Type.ONE_SHOT, AnimKind.END_FRAME, o, n, END_FRAME_TICKS * 100.0 / Math.max(1, s.speedPct()));
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** [minX, minY, minZ, maxX, maxY, maxZ] of 4 corners */
    static double[] box(float[] c) {
        double[] r = {9, 9, 9, -9, -9, -9};
        for (int i = 0; i < 4; i++)
            for (int a = 0; a < 3; a++) {
                r[a] = Math.min(r[a], c[i * 3 + a]);
                r[a + 3] = Math.max(r[a + 3], c[i * 3 + a]);
            }
        return r;
    }

    private static boolean near(double a, double b) {
        return Math.abs(a - b) < E;
    }

    /** a flat horizontal quad with x and z spanning [lo, hi] */
    private static boolean horizontalSquare(double[] b, double lo, double hi) {
        return near(b[1], b[4]) && near(b[0], lo) && near(b[3], hi) && near(b[2], lo) && near(b[5], hi);
    }

    private static int level(AnimState s) {
        return Integer.parseInt(s.get("level"));
    }

    /** blockstate y rotation of the facing for models drawn facing north (dripleaf, chiseled bookshelf) */
    private static int yRot(Facing f) {
        return switch (f) {
            case NORTH -> 0;
            case EAST -> 90;
            case SOUTH -> 180;
            case WEST -> 270;
        };
    }

    /** vanilla's blockstate y rotation of a point or vector: JOML rotateY(-y); {@code centred} = about the block centre */
    private static void rotY(int yDeg, boolean centred, double[] v) {
        double th = Math.toRadians(-yDeg), c = Math.cos(th), s = Math.sin(th), o = centred ? 0.5 : 0;
        double x = v[0] - o, z = v[2] - o;
        v[0] = x * c + z * s + o;
        v[2] = -x * s + z * c + o;
    }

    private static Facing facing(AnimState s) {
        return Facing.valueOf(s.get("facing").toUpperCase(java.util.Locale.ROOT));
    }

    private static boolean sameF(double a, double b) {
        return Math.abs(a - b) < 1e-9;
    }

    // ------------------------------------------------------------------------------------------------ cauldron / composter

    public static double cauldronF(AnimState s) {
        if (s.get("level") != null) {
            int l = level(s);
            return l <= 0 ? 0 : Math.min(1, (2 + 3 * l) / 11.0);
        }
        return s.blockId().endsWith("lava_cauldron") ? 1 : 0;
    }

    private static KindPlan cauldron(AnimState o, AnimState n) {
        double fo = cauldronF(o), fn = cauldronF(n);
        if (sameF(fo, fn) || fo > 0 && fn > 0 && !o.blockId().equals(n.blockId())) return null;
        return risingQuad(fo, fn, 11.0 / 16, y -> y > 4.0 / 16 + E && y < 15.0 / 16 + E, 2.0 / 16, 14.0 / 16);
    }

    public static double composterF(AnimState s) {
        int l = level(s);
        return l >= 7 ? 1 : l / 7.0;
    }

    private static KindPlan composter(AnimState o, AnimState n) {
        double fo = composterF(o), fn = composterF(n);
        if (sameF(fo, fn)) return null;
        return risingQuad(fo, fn, 14.0 / 16, y -> y > 2.5 / 16, 2.0 / 16, 14.0 / 16);
    }

    /**
     * The content of a cauldron / composter: one up quad, [lo,hi]^2, that moves {@code range} up as f goes 0 -> 1. The quad
     * comes from the new model when that has content, else from the old one (the content is gone at f = 0).
     */
    private static KindPlan risingQuad(double fo, double fn, double range, java.util.function.DoublePredicate heightOk, double lo, double hi) {
        KindPlan p = new KindPlan(fo, fn);
        boolean fromNew = fn > 0;
        int c = p.translate(fromNew ? fn : fo, 0, range, 0);
        p.visible(c, 0, 1, true, false);
        p.classifier = (q, isNew) -> {
            double[] b = box(q);
            if (horizontalSquare(b, lo, hi) && heightOk.test(b[1])) return isNew == fromNew ? c : -1;
            return isNew ? 0 : -1;
        };
        return p;
    }

    // ------------------------------------------------------------------------------------------------ dripleaf

    public static double tiltF(AnimState s) {
        return switch (s.get("tilt")) {
            case "partial" -> 0.5;
            case "full" -> 1;
            default -> 0; // none, unstable: the same model
        };
    }

    private static KindPlan dripleaf(AnimState o, AnimState n) {
        double fo = tiltF(o), fn = tiltF(n);
        if (sameF(fo, fn)) return null;
        int y = yRot(facing(n));
        double[] pivot = {0.5, 15.0 / 16, 1.0}, axis = {1, 0, 0};
        rotY(y, true, pivot);
        rotY(y, false, axis);
        KindPlan p = new KindPlan(fo, fn);
        int leaf = p.rotate(fn, pivot, axis, -45);
        p.classifier = (q, isNew) -> {
            if (!isNew) return -1;
            double[] b = box(q);
            return b[1] < E && b[4] > 0.93 ? 0 : leaf; // the stem spans the whole height from y = 0, no tilted leaf quad does
        };
        return p;
    }

    // ------------------------------------------------------------------------------------------------ dust

    private static KindPlan dust(AnimState o, AnimState n) {
        int po = Integer.parseInt(o.get("power")), pn = Integer.parseInt(n.get("power"));
        if (po == pn) return null;
        KindPlan p = new KindPlan(RedstoneTint.fOfPower(po), RedstoneTint.fOfPower(pn));
        p.type[0] = KindPlan.TINT;
        p.classifier = (q, isNew) -> isNew ? 0 : -1;
        return p;
    }

    // ------------------------------------------------------------------------------------------------ campfire / end frame

    /**
     * A part that grows out of a base plane: the flames of a lit campfire, the eye of an end portal frame. Scaled along Y about
     * {@code planeY}, size proportional to f, hidden at f = 0; its quads come from the model that has it.
     */
    private static KindPlan toggle(AnimState o, AnimState n, String prop, double planeY, double minTop, boolean eye) {
        double fo = o.bool(prop) ? 1 : 0, fn = n.bool(prop) ? 1 : 0;
        if (sameF(fo, fn)) return null;
        KindPlan p = new KindPlan(fo, fn);
        boolean fromNew = fn > 0;
        int part = p.scale(fromNew ? fn : fo, KindPlan.SIZE_LINEAR, new double[]{0, 1, 0}, new double[]{0, planeY, 0});
        p.visible(part, 0, 1, true, false);
        // The lit campfire swaps the texture of some log faces (lit_log): same geometry, so the NEW model's logs would pop at the
        // start. The base is drawn from the OLD model until f crosses 1/2 and from the NEW one after (no gap at 1/2: the new base
        // is visible at exactly 1/2). The eye of the end portal frame changes no other texture.
        final int oldBase;
        if (!eye) {
            oldBase = p.add(KindPlan.RIGID, fo);
            boolean lighting = fn > fo; // f rises: the new base is the late one
            p.visible(0, lighting ? -0.998 : 1.002, lighting ? 2 : -2, true, false);
            p.visible(oldBase, lighting ? 0 : -1, 2, !lighting, lighting);
        } else {
            oldBase = -1;
        }
        p.classifier = (q, isNew) -> {
            double[] b = box(q);
            if (b[4] > minTop) return isNew == fromNew ? part : -1;
            return isNew ? 0 : oldBase;
        };
        return p;
    }

    // ------------------------------------------------------------------------------------------------ bookshelf

    /** slot rectangles in the north frame as {x0, y0, x1, y1} /16, slot_0 .. slot_5 (top left, top mid, top right, bottom ...) */
    private static final double[][] SLOTS = {
            {10, 8, 16, 16}, {5, 8, 10, 16}, {0, 8, 5, 16}, {10, 0, 16, 8}, {5, 0, 10, 8}, {0, 0, 5, 8}};
    private static final double BOOK_TRAVEL = 2.0 / 16;

    private static int slotOf(float[] q, int yDeg) {
        double[] v = new double[3];
        double x0 = 9, y0 = 9, x1 = -9, y1 = -9, z0 = 9, z1 = -9;
        for (int i = 0; i < 4; i++) {
            v[0] = q[i * 3];
            v[1] = q[i * 3 + 1];
            v[2] = q[i * 3 + 2];
            rotY(-yDeg, true, v); // the inverse of the blockstate rotation: back to the north frame
            x0 = Math.min(x0, v[0]); x1 = Math.max(x1, v[0]);
            y0 = Math.min(y0, q[i * 3 + 1]); y1 = Math.max(y1, q[i * 3 + 1]);
            z0 = Math.min(z0, v[2]); z1 = Math.max(z1, v[2]);
        }
        if (!near(z0, 0) || !near(z1, 0)) return -1;
        for (int s = 0; s < 6; s++) {
            double[] r = SLOTS[s];
            if (near(x0, r[0] / 16) && near(x1, r[2] / 16) && near(y0, r[1] / 16) && near(y1, r[3] / 16)) return s;
        }
        return -1;
    }

    private static KindPlan bookshelf(AnimState o, AnimState n) {
        List<Integer> changed = new ArrayList<>();
        boolean[] occOld = new boolean[6], occNew = new boolean[6];
        for (int s = 0; s < 6; s++) {
            occOld[s] = o.bool("slot_" + s + "_occupied");
            occNew[s] = n.bool("slot_" + s + "_occupied");
            if (occOld[s] != occNew[s]) changed.add(s);
        }
        if (changed.isEmpty() || changed.size() > (KindPlan.MAX - 1) / 2) return null;
        int y = yRot(facing(n));
        Facing fc = facing(n);
        KindPlan p = new KindPlan(0, 1);
        p.absolute = false;
        int[] book = new int[6], empty = new int[6];
        java.util.Arrays.fill(book, -1);
        java.util.Arrays.fill(empty, -1);
        for (int s : changed) {
            boolean gain = occNew[s]; // the book appears: g = f; it leaves: g = 1 - f. The book quad is the g = 1 one.
            double ga = gain ? 0 : 1, gb = gain ? 1 : -1, ref = gain ? 1 : 0;
            double k = -gb * BOOK_TRAVEL; // displacement (f - ref) * t1 = (g - 1) * (-travel): the book stands out by (1 - g) * travel
            book[s] = p.translate(ref, fc.dx * k, 0, fc.dz * k);
            p.visible(book[s], ga, gb, true, false);
            empty[s] = p.add(KindPlan.RIGID, gain ? 0 : 1); // the empty quad: from the model where the slot is empty
            p.visible(empty[s], ga, gb, false, true);
        }
        p.classifier = (q, isNew) -> {
            int s = slotOf(q, y);
            if (s < 0 || book[s] < 0) return isNew ? 0 : -1;
            boolean occupied = isNew ? occNew[s] : occOld[s];
            return occupied ? book[s] : empty[s];
        };
        return p;
    }

    // ------------------------------------------------------------------------------------------------ repeater

    public static double repeaterF(AnimState s) {
        return (Integer.parseInt(s.get("delay")) - 1) / 3.0;
    }

    private static KindPlan repeater(AnimState o, AnimState n) {
        double fo = repeaterF(o), fn = repeaterF(n);
        if (sameF(fo, fn)) return null;
        Facing f = facing(n);
        var t = Poses.repeaterTorch(f, 4); // the full travel, delay 1 -> 4
        KindPlan p = new KindPlan(fo, fn);
        int torch = p.translate(fn, t.tx(), t.ty(), t.tz());
        final boolean alongZ = f.axisZ();
        final int dir = f.dx + f.dz;
        p.classifier = (q, isNew) -> {
            if (!isNew) return -1;
            double lo = 9, hi = -9, sMin = 9, sMax = -9, yMin = 9;
            for (int i = 0; i < 4; i++) {
                double lat = q[i * 3 + (alongZ ? 0 : 2)], c = q[i * 3 + (alongZ ? 2 : 0)], s = dir > 0 ? c : 1 - c;
                lo = Math.min(lo, lat);
                hi = Math.max(hi, lat);
                sMin = Math.min(sMin, s);
                sMax = Math.max(sMax, s);
                yMin = Math.min(yMin, q[i * 3 + 1]);
            }
            boolean torchBand = lo > 6.0 / 16 - E && hi < 10.0 / 16 + E && yMin > 2.0 / 16 - E;
            // the fixed torch reaches at most 5/16 from the back (lit model: its side faces are 1/16 longer), the moving one starts at 5/16
            // and its far edge is at 8/16 or more; lit torches also have 6..10/16 wide north / south faces
            return torchBand && sMax > 5.5 / 16 ? torch : 0;
        };
        return p;
    }
}
