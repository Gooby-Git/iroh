package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.pose.AnimPose;
import dev.elemore.iroh.anim.pose.AnimTrack;
import dev.elemore.iroh.anim.pose.Curves;
import dev.elemore.iroh.anim.pose.Facing;
import dev.elemore.iroh.anim.pose.ModelSplit;
import dev.elemore.iroh.anim.pose.Mount;
import dev.elemore.iroh.anim.pose.Poses;

/** FWA-2: pose maths, curves and timeline of the one-shot kinds, headless. ./gradlew animPoseTest ; last line "# animpose PASS n/n". */
public class AnimPoseTest {
    static int pass, total;
    static final double E = 1e-5, T = 3.0 / 16;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    /** AABB {minx,miny,minz,maxx,maxy,maxz} of the pose applied to the box corners. */
    static double[] moved(AnimPose p, double[] b) {
        double[] r = {9, 9, 9, -9, -9, -9}, o = new double[3];
        for (int i = 0; i < 8; i++) {
            p.apply((i & 1) == 0 ? b[0] : b[3], (i & 2) == 0 ? b[1] : b[4], (i & 4) == 0 ? b[2] : b[5], o);
            for (int a = 0; a < 3; a++) { r[a] = Math.min(r[a], o[a]); r[a + 3] = Math.max(r[a + 3], o[a]); }
        }
        return r;
    }

    static boolean same(double[] a, double[] b) {
        for (int i = 0; i < 6; i++) if (Math.abs(a[i] - b[i]) > E) return false;
        return true;
    }

    static String s(double[] a) { return java.util.Arrays.toString(a); }

    /** A slab of thickness T against the wall on side d (unit horizontal), full extent otherwise. */
    static double[] wall(Facing d) {
        double[] b = {0, 0, 0, 1, 1, 1};
        if (d.dx > 0) b[0] = 1 - T; else if (d.dx < 0) b[3] = T;
        if (d.dz > 0) b[2] = 1 - T; else if (d.dz < 0) b[5] = T;
        return b;
    }

    static boolean monotone(AnimEasing e) {
        double prev = -1;
        for (int i = 0; i <= 1000; i++) { double v = Curves.ease(i / 1000.0, e); if (v < prev - 1e-12) return false; prev = v; }
        return true;
    }

    public static void main(String[] args) {
        // ---- curves ----
        for (AnimEasing e : AnimEasing.values()) {
            check(Math.abs(Curves.ease(0, e)) < 1e-12 && Math.abs(Curves.ease(1, e) - 1) < 1e-12, e + " runs 0 -> 1");
            boolean in = true;
            for (int i = 0; i <= 1000; i++) { double v = Curves.ease(i / 1000.0, e); if (v < -1e-12 || v > 1 + 1e-12) in = false; }
            check(in, e + " stays inside [0,1]");
        }
        check(monotone(AnimEasing.DEFAULT) && monotone(AnimEasing.LINEAR), "DEFAULT and LINEAR are monotone");
        check(Curves.ease(0.5, AnimEasing.DEFAULT) > 0.9, "DEFAULT eases out (fast start)");
        check(!monotone(AnimEasing.BOUNCE), "BOUNCE really bounces");

        // ---- door: closed slab on the back, open slab on the hinge wall; all 4 facings x 2 hinges ----
        for (Facing f : Facing.values()) for (boolean right : new boolean[]{true, false}) {
            Facing h = right ? f.clockwise() : f.counterClockwise();
            double[] closed = wall(f.opposite());
            String tag = "door " + f + (right ? " right" : " left");
            check(same(moved(Poses.door(f, right, 0), closed), closed), tag + ": f=0 is the closed slab");
            double[] open = moved(Poses.door(f, right, 1), closed);
            check(same(open, wall(h)), tag + ": f=1 is the slab on the hinge wall " + h + " (got " + s(open) + ")");
            double[] mid = moved(Poses.door(f, right, 0.5), closed);
            check(mid[1] == 0 && mid[4] == 1, tag + ": swing keeps the height");
        }
        check(Poses.door(Facing.NORTH, true, 1).degrees() == -90 && Poses.door(Facing.NORTH, false, 1).degrees() == 90, "door hinge sides turn opposite ways");
        check(Poses.door(Facing.NORTH, true, 0.5).degrees() == -45, "door angle is linear in f");

        // ---- trapdoor: bottom/top slab opens to the wall opposite its facing ----
        for (Facing f : Facing.values()) for (boolean top : new boolean[]{false, true}) {
            double[] closed = {0, top ? 1 - T : 0, 0, 1, top ? 1 : T, 1};
            String tag = "trapdoor " + f + (top ? " top" : " bottom");
            check(same(moved(Poses.trapdoor(f, top, 0), closed), closed), tag + ": f=0 is closed");
            double[] open = moved(Poses.trapdoor(f, top, 1), closed);
            check(same(open, wall(f.opposite())), tag + ": f=1 is the slab on the back wall (got " + s(open) + ")");
        }

        // ---- fence gate: leaf tip lands one leaf length (7/16 from the post) towards the facing; posts stay ----
        for (Facing f : Facing.values()) for (boolean left : new boolean[]{true, false}) {
            double u = left ? 1.0 / 16 : 15.0 / 16, tipU = left ? 8.0 / 16 : 8.0 / 16;
            double[] tip = f.axisZ() ? new double[]{tipU, 0.5, 0.5} : new double[]{0.5, 0.5, tipU};
            double[] o = new double[3];
            Poses.gateLeaf(f, left, 1).apply(tip[0], tip[1], tip[2], o);
            double len = Math.abs(tipU - u);
            double ex = (f.axisZ() ? u : 0.5) + f.dx * len, ez = (f.axisZ() ? 0.5 : u) + f.dz * len;
            check(Math.abs(o[0] - ex) < E && Math.abs(o[1] - 0.5) < E && Math.abs(o[2] - ez) < E, "gate " + f + (left ? " left" : " right") + ": leaf tip ends " + len + " towards the facing");
            double[] id = new double[3];
            Poses.gateLeaf(f, left, 0).apply(tip[0], tip[1], tip[2], id);
            check(Math.abs(id[0] - tip[0]) < E && Math.abs(id[2] - tip[2]) < E, "gate " + f + (left ? " left" : " right") + ": f=0 is closed");
        }

        // ---- lever: the handle tip goes from the -45 tilt to the +45 tilt (about the base pivot) ----
        for (Mount m : Mount.values()) for (Facing f : Facing.values()) {
            // wall levers swing in the vertical plane with tangent DOWN (the floor model's facing tangent carried through x = 90; RQ-FWA3-a)
            double[] u = m.up(f), t = m == Mount.WALL ? new double[]{0, -1, 0} : new double[]{f.dx, 0, f.dz};
            double[] base = {0.5 - u[0] * (0.5 - 1.0 / 16), 0.5 - u[1] * (0.5 - 1.0 / 16), 0.5 - u[2] * (0.5 - 1.0 / 16)};
            double L = 10.0 / 16, c = Math.sqrt(0.5);
            double[] off = new double[3], on = new double[3];
            for (int i = 0; i < 3; i++) { off[i] = base[i] + L * (u[i] * c - t[i] * c); on[i] = base[i] + L * (u[i] * c + t[i] * c); }
            double[] o = new double[3];
            Poses.lever(m, f, 1).apply(off[0], off[1], off[2], o);
            boolean ok = Math.abs(o[0] - on[0]) < E && Math.abs(o[1] - on[1]) < E && Math.abs(o[2] - on[2]) < E;
            check(ok, "lever " + m + " " + f + ": handle tip -45 -> +45");
        }

        // ---- button: a scale of the thickness 2/16 -> 1.02/16 about the surface plane (RQ-FWA3-a), not a translation ----
        for (Mount m : Mount.values()) for (Facing f : Facing.values()) {
            Poses.Scale sc = Poses.button(m, f);
            double[] u = m.up(f), o = new double[3];
            double[] surf = {0.5 - 0.5 * u[0], 0.5 - 0.5 * u[1], 0.5 - 0.5 * u[2]};
            double[] tip = new double[3];
            for (int i2 = 0; i2 < 3; i2++) tip[i2] = surf[i2] + u[i2] * 2.0 / 16; // the released button's outer face
            sc.apply(tip[0], tip[1], tip[2], 0, 1, o);
            boolean ok = true;
            for (int i2 = 0; i2 < 3; i2++) ok &= Math.abs(o[i2] - (surf[i2] + u[i2] * 1.02 / 16)) < E;
            sc.apply(surf[0], surf[1], surf[2], 0, 1, o);
            for (int i2 = 0; i2 < 3; i2++) ok &= Math.abs(o[i2] - surf[i2]) < E;
            sc.apply(tip[0], tip[1], tip[2], 0, 0, o);
            for (int i2 = 0; i2 < 3; i2++) ok &= Math.abs(o[i2] - tip[i2]) < E;
            sc.apply(tip[0], tip[1], tip[2], 1, 0, o); // from the pressed model back: the pressed face (1.02/16) goes out to 2/16
            double[] pressedFace = new double[3];
            for (int i2 = 0; i2 < 3; i2++) pressedFace[i2] = surf[i2] + u[i2] * 1.02 / 16;
            sc.apply(pressedFace[0], pressedFace[1], pressedFace[2], 1, 0, o);
            for (int i2 = 0; i2 < 3; i2++) ok &= Math.abs(o[i2] - tip[i2]) < E;
            check(ok, "button " + m + " " + f + ": scale about the surface, released 2/16 <-> pressed 1.02/16 (surface fixed)");
        }

        // ---- repeater torch: 2/16 per delay step along the facing axis, delay 1 = drawn default ----
        double[] o = new double[3];
        Poses.repeaterTorch(Facing.SOUTH, 4).apply(0.5, 0.5, 0.5, o);
        check(Math.abs(o[2] - (0.5 + 6.0 / 16)) < E && o[0] == 0.5, "repeater delay 4 facing south: +6/16 on z");
        Poses.repeaterTorch(Facing.WEST, 3).apply(0.5, 0.5, 0.5, o);
        check(Math.abs(o[0] - (0.5 - 4.0 / 16)) < E, "repeater delay 3 facing west: -4/16 on x");
        Poses.repeaterTorch(Facing.NORTH, 1).apply(0.5, 0.5, 0.5, o);
        check(o[0] == 0.5 && o[2] == 0.5, "repeater delay 1 is the default position");

        // ---- end pose == static pose, monotone, for every kind via the track ----
        for (AnimEasing e : new AnimEasing[]{AnimEasing.DEFAULT, AnimEasing.LINEAR}) {
            AnimTrack tr = AnimTrack.start(0, 1, 100, 10, e);
            double prev = -1;
            boolean mono = true;
            for (int i = 0; i <= 200; i++) { double v = tr.value(100 + i * 0.05); if (v < prev - 1e-12) mono = false; prev = v; }
            check(mono && Math.abs(tr.value(110) - 1) < E && Math.abs(tr.value(100)) < E && tr.finished(110), e + " track 0 -> 1: monotone, ends at 1 exactly");
        }

        // ---- reverse continuity: flip a door back mid-swing ----
        AnimTrack open = AnimTrack.start(0, 1, 0, 10, AnimEasing.DEFAULT);
        for (double now : new double[]{0.5, 2, 5, 9.9}) {
            AnimTrack back = open.retarget(now, 0, 10);
            check(Math.abs(back.value(now) - open.value(now)) < 1e-9, "retarget at tick " + now + ": no jump (" + open.value(now) + ")");
            double prev = back.value(now);
            boolean down = true;
            for (int i = 1; i <= 100; i++) { double v = back.value(now + i * back.durationTicks() / 100); if (v > prev + 1e-12) down = false; prev = v; }
            check(down && Math.abs(back.value(now + back.durationTicks())) < E, "retarget at tick " + now + ": falls monotonically to 0");
            check(back.durationTicks() <= 10 * open.value(now) + 1e-9, "retarget at tick " + now + ": duration scales with the distance left");
        }
        AnimTrack redo = open.retarget(3, 0, 10).retarget(4, 1, 10);
        check(Math.abs(redo.value(4) - open.retarget(3, 0, 10).value(4)) < 1e-9 && Math.abs(redo.value(4 + redo.durationTicks()) - 1) < E, "double flip stays continuous and lands on 1");

        // ---- model split ----
        float[] post = quad(0f, 5f / 16, 0.4f, 2f / 16, 1f, 0.6f, 0);   // x 0..2/16 : post
        float[] postFace = quad(2f / 16, 5f / 16, 0.4f, 2f / 16, 1f, 0.6f, 0); // flat face on the boundary
        float[] left = quad(3f / 16, 6f / 16, 0.45f, 7f / 16, 9f / 16, 0.55f, 0);
        float[] right = quad(9f / 16, 6f / 16, 0.45f, 13f / 16, 9f / 16, 0.55f, 0);
        check(ModelSplit.gate(Facing.SOUTH, post) == ModelSplit.GatePart.POST && ModelSplit.gate(Facing.SOUTH, postFace) == ModelSplit.GatePart.POST, "gate split: post and its boundary face stay");
        check(ModelSplit.gate(Facing.SOUTH, left) == ModelSplit.GatePart.LEFT && ModelSplit.gate(Facing.SOUTH, right) == ModelSplit.GatePart.RIGHT, "gate split: leaf quads go left / right");
        float[] zleft = quad(0.45f, 6f / 16, 3f / 16, 0.55f, 9f / 16, 7f / 16, 0);
        check(ModelSplit.gate(Facing.EAST, zleft) == ModelSplit.GatePart.LEFT, "gate split reads z as the width axis for east / west");
        // the 8/16 tie (RQ-FWA3-a): the two leaf tips are flat faces on the middle line; the winding normal picks the leaf they close
        float[] tipLeft = {0.5f, 0.6f, 0.55f, 0.5f, 0.4f, 0.55f, 0.5f, 0.4f, 0.45f, 0.5f, 0.6f, 0.45f}; // winding normal +x (towards the right leaf)
        float[] tipRight = {0.5f, 0.6f, 0.45f, 0.5f, 0.4f, 0.45f, 0.5f, 0.4f, 0.55f, 0.5f, 0.6f, 0.55f}; // winding normal -x
        check(ModelSplit.gate(Facing.SOUTH, tipLeft) == ModelSplit.GatePart.LEFT && ModelSplit.gate(Facing.SOUTH, tipRight) == ModelSplit.GatePart.RIGHT, "gate split: the tip faces on the 8/16 line go to the leaf they close");
        float[] base = quad(5f / 16, 0, 4f / 16, 11f / 16, 3f / 16, 12f / 16, 0);
        float[] handle = quad(7f / 16, 1f / 16, 7f / 16, 9f / 16, 11f / 16, 9f / 16, 0);
        check(ModelSplit.lever(Mount.FLOOR, Facing.NORTH, base) == ModelSplit.LeverPart.BASE && ModelSplit.lever(Mount.FLOOR, Facing.NORTH, handle) == ModelSplit.LeverPart.HANDLE, "lever split: base vs handle on the floor");
        float[] cBase = quad(5f / 16, 13f / 16, 4f / 16, 11f / 16, 1f, 12f / 16, 0);
        float[] cHandle = quad(7f / 16, 5f / 16, 7f / 16, 9f / 16, 15f / 16, 9f / 16, 0);
        check(ModelSplit.lever(Mount.CEILING, Facing.NORTH, cBase) == ModelSplit.LeverPart.BASE && ModelSplit.lever(Mount.CEILING, Facing.NORTH, cHandle) == ModelSplit.LeverPart.HANDLE, "lever split follows the mount (ceiling)");

        System.out.println("# animpose " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        if (pass != total) System.exit(1);
    }

    /** Box corners as a 12-float quad (all four corners of the box's min/max extents are enough for the splitter). */
    static float[] quad(float x0, float y0, float z0, float x1, float y1, float z1, int unused) {
        return new float[]{x0, y0, z0, x1, y0, z0, x1, y1, z1, x0, y1, z1};
    }
}
