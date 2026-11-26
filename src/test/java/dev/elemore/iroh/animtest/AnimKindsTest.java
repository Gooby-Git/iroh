package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimDecider;
import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimPlan;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.AnimSettings;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.kinds.KindPlan;
import dev.elemore.iroh.anim.kinds.RedstoneTint;
import dev.elemore.iroh.anim.kinds.StateKinds;
import dev.elemore.iroh.anim.render.AnimBatch;
import dev.elemore.iroh.anim.render.AnimOverlay;
import dev.elemore.iroh.anim.render.AnimParts;
import dev.elemore.iroh.anim.render.AnimQuads;
import net.vulkanmod.config.Config;
import net.vulkanmod.render.vertex.VertexBuilder;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

/**
 * FWA-4: the state-animated kinds (cauldron, composter, dripleaf, redstone dust, chiseled bookshelf, campfire, end portal
 * frame eye, repeater; vault and jukebox have nothing to move). Headless: ./gradlew animKindsTest ; last line
 * "# animkinds PASS n/n". The vanilla-model comparison (every plan against the model JSON of the 1.21.1 client jar, plus
 * the pixel scenes) is animReplayTest; this test is the decider and the plan / pose per kind on synthetic quads.
 */
public class AnimKindsTest {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    static final AnimSettings DEF = AnimSettings.defaults();

    static AnimState st(String id, AnimKind k, String... kv) {
        return AnimState.of(id, k, kv);
    }

    static List<AnimPlan> d(AnimState a, AnimState b) {
        return AnimDecider.decide(a, b, DEF, 4);
    }

    static AnimSettings with(java.util.function.Consumer<Config> c) {
        Config cfg = new Config();
        c.accept(cfg);
        return AnimSettings.of(cfg);
    }

    static boolean one(List<AnimPlan> p, AnimKind k) {
        return p.size() == 1 && p.get(0).type() == AnimPlan.Type.ONE_SHOT && p.get(0).kind() == k;
    }

    // ------------------------------------------------------------------------------------------------ decider

    static void decider() {
        Object[][] table = {
                {AnimKind.CAULDRON, "minecraft:water_cauldron", new String[]{"level", "1"}, new String[]{"level", "3"}},
                {AnimKind.COMPOSTER, "minecraft:composter", new String[]{"level", "2"}, new String[]{"level", "3"}},
                {AnimKind.DRIPLEAF, "minecraft:big_dripleaf", new String[]{"tilt", "none"}, new String[]{"tilt", "full"}},
                {AnimKind.REDSTONE_DUST, "minecraft:redstone_wire", new String[]{"power", "0"}, new String[]{"power", "7"}},
                {AnimKind.BOOKSHELF, "minecraft:chiseled_bookshelf", new String[]{"slot_2_occupied", "false"}, new String[]{"slot_2_occupied", "true"}},
                {AnimKind.CAMPFIRE, "minecraft:campfire", new String[]{"lit", "false"}, new String[]{"lit", "true"}},
                {AnimKind.VAULT, "minecraft:vault", new String[]{"vault_state", "inactive"}, new String[]{"vault_state", "active"}},
                {AnimKind.REPEATER, "minecraft:repeater", new String[]{"delay", "1"}, new String[]{"delay", "3"}},
        };
        for (Object[] r : table) {
            AnimKind k = (AnimKind) r[0];
            String id = (String) r[1];
            String[] a = (String[]) r[2], b = (String[]) r[3];
            AnimState from = st(id, k, a), to = st(id, k, b);
            List<AnimPlan> p = d(from, to);
            check(one(p, k) && p.get(0).from() == from && p.get(0).to() == to && p.get(0).durationTicks() == k.baseTicks, k + ": " + a[0] + " " + a[1] + " -> " + b[1] + " gives one ONE_SHOT of " + k.baseTicks + " ticks");
            check(d(from, from).isEmpty(), k + ": no state change, no plan");
            check(d(from, st(id, k, a[0], a[1], "other", "x")).isEmpty() || k == AnimKind.CAULDRON, k + ": an unrelated property change gives no plan");
            check(d(from, st("modded:other", k, b)).isEmpty() || k == AnimKind.CAULDRON, k + ": another block never animates (placing / replacing)");
            check(d(AnimState.AIR, to).isEmpty() && d(to, AnimState.AIR).isEmpty(), k + ": placing and breaking never animate");
            AnimSettings off = with(c -> {
                switch (k) {
                    case CAULDRON -> c.animCauldron = false;
                    case COMPOSTER -> c.animComposter = false;
                    case DRIPLEAF -> c.animDripleaf = false;
                    case REDSTONE_DUST -> c.animRedstoneDust = false;
                    case BOOKSHELF -> c.animBookshelf = false;
                    case CAMPFIRE -> c.animCampfire = false;
                    case VAULT -> c.animVault = false;
                    default -> c.animRepeaters = false;
                }
            });
            check(AnimDecider.decide(from, to, off, 4).isEmpty() && !AnimDecider.decide(from, to, DEF, 4).isEmpty(), k + ": its own toggle switches it off");
            AnimSettings fast = with(c -> c.animSpeed = 200);
            check(AnimDecider.decide(from, to, fast, 4).get(0).durationTicks() == k.baseTicks / 2.0, k + ": speed 200 % halves the length");
            check(AnimDecider.decide(from, to, DEF, 33.0 * 33.0).isEmpty() && !AnimDecider.decide(from, to, DEF, 31.0 * 31.0).isEmpty(), k + ": the one-shot radius (32) is the cut");
        }
        // the cauldron fills and empties by turning into another block
        AnimState empty = st("minecraft:cauldron", AnimKind.CAULDRON), water3 = st("minecraft:water_cauldron", AnimKind.CAULDRON, "level", "3");
        check(one(d(empty, water3), AnimKind.CAULDRON) && one(d(water3, empty), AnimKind.CAULDRON), "cauldron: empty <-> water_cauldron animates (the content exists in one model only)");
        check(d(st("minecraft:lava_cauldron", AnimKind.CAULDRON), water3).isEmpty(), "cauldron: lava -> level 3 water is the same fill height, two contents: no plan");
        check(one(d(empty, st("minecraft:lava_cauldron", AnimKind.CAULDRON)), AnimKind.CAULDRON), "cauldron: empty -> lava animates");
        check(d(st("minecraft:composter", AnimKind.COMPOSTER, "level", "7"), st("minecraft:composter", AnimKind.COMPOSTER, "level", "8")).size() == 1
                && StateKinds.plan(AnimKind.COMPOSTER, st("minecraft:composter", AnimKind.COMPOSTER, "level", "7"), st("minecraft:composter", AnimKind.COMPOSTER, "level", "8")) == null,
                "composter 7 -> 8: the decider plans it, the overlay refuses it (same geometry)");
        // vault and jukebox: nothing to move
        check(StateKinds.plan(AnimKind.VAULT, st("minecraft:vault", AnimKind.VAULT, "vault_state", "inactive"), st("minecraft:vault", AnimKind.VAULT, "vault_state", "active")) == null
                && !StateKinds.handles(AnimKind.VAULT) && !StateKinds.handles(AnimKind.JUKEBOX) && !AnimParts.drawable(AnimKind.VAULT) && !AnimParts.drawable(AnimKind.JUKEBOX),
                "vault and jukebox: no geometry change in the vanilla models, so no plan and not drawable");
        for (AnimKind k : new AnimKind[]{AnimKind.CAULDRON, AnimKind.COMPOSTER, AnimKind.DRIPLEAF, AnimKind.REDSTONE_DUST, AnimKind.BOOKSHELF, AnimKind.CAMPFIRE, AnimKind.END_FRAME, AnimKind.REPEATER})
            check(AnimParts.drawable(k) && StateKinds.handles(k), k + " is drawn by the overlay");

        // end portal frame: permanent kind, the eye is also a one-shot
        AnimState noEye = st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "false", "facing", "north"), eye = st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "true", "facing", "north");
        List<AnimPlan> perm = d(noEye, eye);
        AnimPlan os = perm.size() == 1 ? StateKinds.oneShotOf(perm.get(0), DEF, 4) : null;
        check(perm.get(0).type() == AnimPlan.Type.PERMANENT_START && os != null && os.type() == AnimPlan.Type.ONE_SHOT && os.durationTicks() == StateKinds.END_FRAME_TICKS, "end frame: eye inserted -> PERMANENT_START and a one-shot of 8 ticks");
        List<AnimPlan> stop = d(eye, noEye);
        check(stop.size() == 1 && stop.get(0).type() == AnimPlan.Type.PERMANENT_STOP && StateKinds.oneShotOf(stop.get(0), DEF, 4) != null, "end frame: eye removed -> PERMANENT_STOP and a one-shot");
        check(StateKinds.oneShotOf(perm.get(0), with(c -> c.animEndFrame = false), 4) == null && StateKinds.oneShotOf(perm.get(0), with(c -> c.animEnabled = false), 4) == null
                && StateKinds.oneShotOf(perm.get(0), DEF, 33.0 * 33.0) == null && StateKinds.oneShotOf(perm.get(0), DEF, 31.0 * 31.0) != null,
                "end frame one-shot: its toggle, the master switch and the 32-block radius apply");
        AnimPlan broken = d(eye, AnimState.AIR).get(0);
        check(StateKinds.oneShotOf(broken, DEF, 4) == null && StateKinds.oneShotOf(StateKinds.oneShotOf(perm.get(0), DEF, 4), DEF, 4) == null, "end frame: breaking the frame and a plan that already is a one-shot give no second one-shot");
        check(StateKinds.oneShotOf(d(st("minecraft:jukebox", AnimKind.JUKEBOX, "has_record", "false"), st("minecraft:jukebox", AnimKind.JUKEBOX, "has_record", "true")).get(0), DEF, 4) == null, "jukebox disc: no one-shot (the block model has no disc)");
    }

    // ------------------------------------------------------------------------------------------------ plans

    static final double E = 1e-9;

    static boolean near(double a, double b) {
        return Math.abs(a - b) < E;
    }

    static void plans() {
        AnimState c0 = st("minecraft:cauldron", AnimKind.CAULDRON), c1 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 1), c2 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 2),
                c3 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 3), lava = st("minecraft:lava_cauldron", AnimKind.CAULDRON);
        check(near(StateKinds.cauldronF(c0), 0) && near(StateKinds.cauldronF(c1), 5.0 / 11) && near(StateKinds.cauldronF(c2), 8.0 / 11) && near(StateKinds.cauldronF(c3), 1) && near(StateKinds.cauldronF(lava), 1),
                "cauldron f = (content top - 4/16) / 11/16: empty 0, level 1 5/11 (y = 9/16), 2 8/11 (12/16), 3 and lava 1 (15/16)");
        KindPlan up = StateKinds.plan(AnimKind.CAULDRON, c1, c3), down = StateKinds.plan(AnimKind.CAULDRON, c3, c0), fill = StateKinds.plan(AnimKind.CAULDRON, c0, c3);
        check(up.count == 2 && !up.usesOld && near(up.fRef[1], 1) && near(up.t1[4], 11.0 / 16) && up.hideLow[1], "cauldron 1 -> 3: content from the new model, rises 11/16 per unit f, hidden at 0");
        check(down.usesOld && near(down.fRef[1], 1) && fill.usesOld == false && near(fill.fRef[1], 1), "cauldron 3 -> empty: content from the OLD model (gone in the new one); empty -> 3 from the new one");
        check(StateKinds.plan(AnimKind.CAULDRON, c3, c3) == null && StateKinds.plan(AnimKind.CAULDRON, c3, lava) == null && StateKinds.plan(AnimKind.CAULDRON, lava, c1) == null, "cauldron: same fill and two contents give no plan");

        AnimState m0 = lvl("minecraft:composter", AnimKind.COMPOSTER, 0), m4 = lvl("minecraft:composter", AnimKind.COMPOSTER, 4), m7 = lvl("minecraft:composter", AnimKind.COMPOSTER, 7), m8 = lvl("minecraft:composter", AnimKind.COMPOSTER, 8);
        check(near(StateKinds.composterF(m0), 0) && near(StateKinds.composterF(m4), 4.0 / 7) && near(StateKinds.composterF(m7), 1) && near(StateKinds.composterF(m8), 1), "composter f = level / 7 (content top 1 + 2 * level, /16), level 8 = level 7 geometry");
        KindPlan cm = StateKinds.plan(AnimKind.COMPOSTER, m0, m7);
        check(cm != null && near(cm.t1[4], 14.0 / 16) && !cm.usesOld && StateKinds.plan(AnimKind.COMPOSTER, m7, m0).usesOld && StateKinds.plan(AnimKind.COMPOSTER, m8, m7) == null, "composter: rises 14/16 per unit f; emptying takes the content from the old model; 8 <-> 7 refused");

        AnimState tn = tilt("none"), tu = tilt("unstable"), tp = tilt("partial"), tf = tilt("full");
        check(near(StateKinds.tiltF(tn), 0) && near(StateKinds.tiltF(tu), 0) && near(StateKinds.tiltF(tp), 0.5) && near(StateKinds.tiltF(tf), 1) && StateKinds.plan(AnimKind.DRIPLEAF, tn, tu) == null, "dripleaf f: none = unstable = 0, partial 0.5, full 1 (-22.5 / -45 degrees); none <-> unstable refused");
        KindPlan dp = StateKinds.plan(AnimKind.DRIPLEAF, tn, tf);
        check(dp.count == 2 && near(dp.deg1[1], -45) && near(dp.axis[3], 1) && near(dp.pivot[3], 0.5) && near(dp.pivot[4], 15.0 / 16) && near(dp.pivot[5], 1.0), "dripleaf (north): leaf turns -45 about x through (8, 15, 16)/16");
        AnimState te = tilt("full", "east"), te0 = tilt("none", "east");
        KindPlan de = StateKinds.plan(AnimKind.DRIPLEAF, te0, te);
        check(near(de.axis[3], 0) && near(Math.abs(de.axis[5]), 1) && near(de.pivot[3], 0.0) && near(de.pivot[5], 0.5), "dripleaf east (y = 90): the hinge is the west side, the axis along z");

        AnimState p0 = dust(0), p15 = dust(15), p7 = dust(7);
        KindPlan dpl = StateKinds.plan(AnimKind.REDSTONE_DUST, p0, p15);
        check(dpl.type[0] == KindPlan.TINT && near(dpl.fOld, 0) && near(dpl.fNew, 1) && near(StateKinds.plan(AnimKind.REDSTONE_DUST, p15, p7).fNew, 7.0 / 15) && StateKinds.plan(AnimKind.REDSTONE_DUST, p7, p7) == null, "dust: one TINT part, f = power / 15");
        double[] rgb = new double[3];
        RedstoneTint.rgb(0, rgb);
        boolean tint0 = near(rgb[0], 0.3F) && near(rgb[1], 0) && near(rgb[2], 0);
        RedstoneTint.rgb(15, rgb);
        boolean tint15 = near(rgb[0], 1.0F) && Math.abs(rgb[1] - 0.2) < 1e-6 && near(rgb[2], 0);
        RedstoneTint.rgb(7.5, rgb);
        double f = 0.5;
        boolean mid = Math.abs(rgb[0] - (f * 0.6 + 0.4)) < 1e-6 && Math.abs(rgb[1] - Math.max(0, f * f * 0.7 - 0.5)) < 1e-6;
        boolean mono = true;
        double[] a = new double[3], b = new double[3];
        for (int p = 0; p < 15; p++) {
            RedstoneTint.rgb(p, a);
            RedstoneTint.rgb(p + 1, b);
            mono &= b[0] > a[0] && b[1] >= a[1] && b[2] >= a[2] && a[0] >= 0.3;
        }
        check(tint0 && tint15 && mid && mono, "dust tint = vanilla RedStoneWireBlock.COLORS (0: 0.3/0/0, 15: 1/0.2/0, fractional powers on the same curve, red never 0, monotone)");

        AnimState b0 = shelf("north", 0), b1 = shelf("north", 0b000100), bl = shelf("north", 0b010100);
        KindPlan gain = StateKinds.plan(AnimKind.BOOKSHELF, b0, b1), lose = StateKinds.plan(AnimKind.BOOKSHELF, b1, b0);
        check(gain.count == 3 && !gain.absolute && gain.usesOld && lose.count == 3 && lose.usesOld && near(gain.fOld, 0) && near(gain.fNew, 1), "bookshelf: relative f 0 -> 1, per changed slot a book part and an empty-quad part, both models used");
        check(near(gain.t1[3], 0) && near(gain.t1[5], 2.0 / 16) && near(lose.t1[5], -2.0 / 16) && near(gain.fRef[1], 1) && near(lose.fRef[1], 0), "bookshelf (north, front = -z): a gained book is drawn at f - 1 times +2/16 z (stands out to -z while f < 1), a lost one at f times -2/16");
        check(StateKinds.plan(AnimKind.BOOKSHELF, b0, b0) == null && StateKinds.plan(AnimKind.BOOKSHELF, b0, shelf("north", 0b001111)) == null && StateKinds.plan(AnimKind.BOOKSHELF, b0, bl).count == 5, "bookshelf: no change refused, four changes refused, two changes = static + 2 x 2 parts");

        AnimState fire0 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "false", "facing", "north"), fire1 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "true", "facing", "north");
        KindPlan on = StateKinds.plan(AnimKind.CAMPFIRE, fire0, fire1), offp = StateKinds.plan(AnimKind.CAMPFIRE, fire1, fire0);
        check(on.type[1] == KindPlan.SCALE && offp.usesOld && near(on.plane[4], 1.0 / 16) && near(on.up[4], 1), "campfire: the flames scale about y = 1/16 (lighting takes them from the new model, putting out from the old one)");
        // the lit model swaps the texture of some log faces: the base is the OLD model's until f = 1/2 and the NEW one's from 1/2 on, never both, never neither
        boolean swap = true;
        for (KindPlan cp : new KindPlan[]{on, offp})
            for (double fv : new double[]{0, 0.1, 0.4, 0.49, 0.5, 0.51, 0.9, 1}) {
                boolean nv = vis(cp, 0, fv), ov = vis(cp, 2, fv);
                boolean newPhase = cp == on ? fv >= 0.5 : fv <= 0.5;
                swap &= nv == newPhase && ov == !newPhase;
            }
        check(swap && on.usesOld && offp.usesOld, "campfire: the log base swaps old -> new model at f = 1/2 (lit_log faces), exactly one of the two is drawn at every f, both ends right");
        KindPlan ey = StateKinds.plan(AnimKind.END_FRAME, noEye(), eye());
        check(ey.type[1] == KindPlan.SCALE && near(ey.plane[4], 13.0 / 16) && StateKinds.plan(AnimKind.END_FRAME, eye(), noEye()).usesOld, "end portal frame: the eye scales about y = 13/16");

        AnimState r1 = rep("south", 1), r4 = rep("south", 4), r2 = rep("south", 2);
        KindPlan rp = StateKinds.plan(AnimKind.REPEATER, r1, r4);
        check(near(StateKinds.repeaterF(r1), 0) && near(StateKinds.repeaterF(r4), 1) && near(StateKinds.repeaterF(r2), 1.0 / 3) && near(rp.t1[5], 6.0 / 16) && near(rp.t1[3], 0), "repeater (south): f = (delay - 1) / 3, the torch travels 6/16 along +z over the full range");
        check(near(StateKinds.plan(AnimKind.REPEATER, r1, rep("west", 4)).t1[3], -6.0 / 16) && near(StateKinds.plan(AnimKind.REPEATER, rep("north", 1), rep("north", 4)).t1[5], -6.0 / 16), "repeater: west and north slide towards -x / -z");
    }

    static AnimState lvl(String id, AnimKind k, int l) {
        return st(id, k, "level", "" + l);
    }

    static AnimState tilt(String t) {
        return tilt(t, "north");
    }

    static AnimState tilt(String t, String facing) {
        return st("minecraft:big_dripleaf", AnimKind.DRIPLEAF, "facing", facing, "tilt", t);
    }

    static AnimState dust(int p) {
        return st("minecraft:redstone_wire", AnimKind.REDSTONE_DUST, "power", "" + p);
    }

    static AnimState shelf(String facing, int mask) {
        String[] kv = new String[14];
        kv[0] = "facing";
        kv[1] = facing;
        for (int i = 0; i < 6; i++) {
            kv[2 + i * 2] = "slot_" + i + "_occupied";
            kv[3 + i * 2] = Boolean.toString((mask >> i & 1) != 0);
        }
        return st("minecraft:chiseled_bookshelf", AnimKind.BOOKSHELF, kv);
    }

    static AnimState noEye() {
        return st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "false", "facing", "north");
    }

    static AnimState eye() {
        return st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "true", "facing", "north");
    }

    static AnimState rep(String facing, int delay) {
        return st("minecraft:repeater", AnimKind.REPEATER, "facing", facing, "delay", "" + delay, "locked", "false", "powered", "false");
    }

    // ------------------------------------------------------------------------------------------------ classification on synthetic quads

    /** a quad of corners (12 floats) */
    static float[] flat(double x0, double y, double z0, double x1, double z1) {
        return new float[]{(float) x0, (float) y, (float) z0, (float) x0, (float) y, (float) z1, (float) x1, (float) y, (float) z1, (float) x1, (float) y, (float) z0};
    }

    static float[] wall(double x0, double y0, double x1, double y1, double z) {
        return new float[]{(float) x1, (float) y1, (float) z, (float) x1, (float) y0, (float) z, (float) x0, (float) y0, (float) z, (float) x0, (float) y1, (float) z};
    }

    static void classify() {
        double s = 1.0 / 16;
        AnimState c1 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 1), c3 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 3), c0 = st("minecraft:cauldron", AnimKind.CAULDRON);
        KindPlan g = StateKinds.plan(AnimKind.CAULDRON, c1, c3);
        float[] content = flat(2 * s, 15 * s, 2 * s, 14 * s, 14 * s), floor = flat(2 * s, 4 * s, 2 * s, 14 * s, 14 * s), rim = flat(2 * s, 1, 0, 14 * s, 2 * s), wallTop = flat(0, 1, 0, 2 * s, 1);
        check(g.classifier.part(content, true) == 1 && g.classifier.part(content, false) == -1 && g.classifier.part(floor, true) == 0 && g.classifier.part(rim, true) == 0 && g.classifier.part(wallTop, true) == 0 && g.classifier.part(floor, false) == -1,
                "cauldron classifier: the [2,14]^2 up quad above y = 4 is the content (new model), the inner floor / rim / walls are static, old-model statics are dropped");
        KindPlan e = StateKinds.plan(AnimKind.CAULDRON, c3, c0);
        check(e.classifier.part(content, false) == 1 && e.classifier.part(content, true) == -1 && e.classifier.part(floor, true) == 0, "cauldron emptying: the content comes from the OLD model");
        KindPlan cmp = StateKinds.plan(AnimKind.COMPOSTER, lvl("minecraft:composter", AnimKind.COMPOSTER, 1), lvl("minecraft:composter", AnimKind.COMPOSTER, 5));
        check(cmp.classifier.part(flat(2 * s, 3 * s, 2 * s, 14 * s, 14 * s), true) == 1 && cmp.classifier.part(flat(0, 2 * s, 0, 1, 1), true) == 0 && cmp.classifier.part(flat(2 * s, 1, 0, 14 * s, 2 * s), true) == 0, "composter classifier: content quad vs floor (y = 2/16) and rim");

        KindPlan dpn = StateKinds.plan(AnimKind.DRIPLEAF, tilt("none"), tilt("full"));
        float[] stem = wall(5 * s, 0, 11 * s, 15 * s, 12 * s), leafTop = flat(0, 15 * s, 0, 1, 1), tip = wall(0, 11 * s, 1, 15 * s, 0);
        float[] tiltedTop = {0, (float) (3.7 * s), 0, 0, 15 * (float) s, 1, 1, 15 * (float) s, 1, 1, (float) (3.7 * s), 0};
        check(dpn.classifier.part(stem, true) == 0 && dpn.classifier.part(leafTop, true) == 1 && dpn.classifier.part(tip, true) == 1 && dpn.classifier.part(tiltedTop, true) == 1 && dpn.classifier.part(leafTop, false) == -1, "dripleaf classifier: the full-height stem stays, every leaf quad (tilted ones too) turns");

        KindPlan cf = StateKinds.plan(AnimKind.CAMPFIRE, st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "false", "facing", "north"), st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "true", "facing", "north"));
        check(cf.classifier.part(wall(0, s, 1, 17 * s, 0.5), true) == 1 && cf.classifier.part(wall(0, 3 * s, 1, 7 * s, 11 * s), true) == 0 && cf.classifier.part(wall(0, s, 1, 17 * s, 0.5), false) == -1, "campfire classifier: quads reaching above 0.9 are flames, logs stay");
        KindPlan ep = StateKinds.plan(AnimKind.END_FRAME, noEye(), eye());
        check(ep.classifier.part(flat(4 * s, 1, 4 * s, 12 * s, 12 * s), true) == 1 && ep.classifier.part(wall(4 * s, 13 * s, 12 * s, 1, 4 * s), true) == 1 && ep.classifier.part(flat(0, 13 * s, 0, 1, 1), true) == 0 && ep.classifier.part(wall(0, 0, 1, 13 * s, 0), true) == 0, "end frame classifier: the eye box above 13/16 vs the frame top and sides");

        // bookshelf facing east: the front (z = 0 north) turns to +x; slot 1 (top mid) is x 5..10 in the north frame
        KindPlan bs = StateKinds.plan(AnimKind.BOOKSHELF, shelf("east", 0), shelf("east", 0b10));
        float[] slot1 = bsQuad(5, 8, 10, 16, 90);
        float[] slot0 = bsQuad(10, 8, 16, 16, 90);
        int book = bs.classifier.part(slot1, true), empty = bs.classifier.part(slot1, false);
        check(book > 0 && empty > 0 && book != empty && bs.classifier.part(slot0, true) == 0 && bs.classifier.part(slot0, false) == -1 && bs.classifier.part(wall(0, 0, 1, 1, 0.5), true) == 0,
                "bookshelf classifier (east): the changed slot's quad is the book in the model where it is occupied and the empty quad in the other, other slots and the frame are static from the new model only");

        KindPlan rpl = StateKinds.plan(AnimKind.REPEATER, rep("south", 1), rep("south", 3));
        // south = y 0: the fixed torch is at z 2..4, the moving one at z 6..8 (delay 1) or 10..12 (delay 3), x 7..9
        float[] fixedTorch = torch(2, 4), movingTorch = torch(10, 12), base = flat(0, 2 * s, 0, 1, 1);
        float[] northRep = {7f / 16, 7f / 16, 1 - 10f / 16, 7f / 16, 2f / 16, 1 - 10f / 16, 9f / 16, 2f / 16, 1 - 10f / 16, 9f / 16, 7f / 16, 1 - 10f / 16};
        KindPlan rn = StateKinds.plan(AnimKind.REPEATER, rep("north", 1), rep("north", 3));
        float[] nFixed = torch(14, 12), nMoving = torch(6, 4);
        check(rpl.classifier.part(movingTorch, true) == 1 && rpl.classifier.part(fixedTorch, true) == 0 && rpl.classifier.part(base, true) == 0 && rn.classifier.part(nMoving, true) == 1 && rn.classifier.part(nFixed, true) == 0 && rn.classifier.part(northRep, true) == 1,
                "repeater classifier: the torch band (x 7..9) beyond 4/16 from the back end moves, the fixed torch and the base stay (south and north)");
    }

    /** a front quad of the chiseled bookshelf in the north frame x0..x1, y0..y1 (/16), turned by the blockstate y rotation */
    static float[] bsQuad(double x0, double y0, double x1, double y1, int yDeg) {
        float[] q = wall(x0 / 16, y0 / 16, x1 / 16, y1 / 16, 0);
        double th = Math.toRadians(-yDeg), c = Math.cos(th), s = Math.sin(th);
        for (int i = 0; i < 4; i++) {
            double x = q[i * 3] - 0.5, z = q[i * 3 + 2] - 0.5;
            q[i * 3] = (float) (x * c + z * s + 0.5);
            q[i * 3 + 2] = (float) (-x * s + z * c + 0.5);
        }
        return q;
    }

    /** a quad of a repeater torch: x 7..9, y 2..7, the facing-axis coordinate (z, /16) from a to b, as a side face at coordinate a */
    static float[] torch(double a, double b) {
        return new float[]{7f / 16, 7f / 16, (float) (a / 16), 7f / 16, 2f / 16, (float) (a / 16), 9f / 16, 2f / 16, (float) (b / 16), 9f / 16, 7f / 16, (float) (b / 16)};
    }

    // ------------------------------------------------------------------------------------------------ overlay behaviour

    static final int X = 5, Y = 70, Z = -7;

    static AnimQuads quadsOf(float[][] quads, int[] colors) {
        AnimQuads q = new AnimQuads(quads.length);
        for (int n = 0; n < quads.length; n++) {
            int k = q.add();
            System.arraycopy(quads[n], 0, q.pos, k * 12, 12);
            for (int v = 0; v < 4; v++) {
                q.color[k * 4 + v] = colors[n];
                q.light[k * 4 + v] = 0x00F000F0;
                q.uv[(k * 4 + v) * 2] = 0.1f;
                q.uv[(k * 4 + v) * 2 + 1] = 0.1f;
            }
            q.cull[k] = -1;
            q.layer[k] = 1;
            q.shaded[k] = false;
            q.tinted[k] = true;
            q.computeFaceNormal(k);
        }
        q.baseX = X & 15;
        q.baseY = Y & 15;
        q.baseZ = Z & 15;
        return q;
    }

    static float[] ys(AnimBatch b) {
        float[] r = new float[b.vertices];
        for (int v = 0; v < b.vertices; v++) r[v] = MemoryUtil.memGetShort(b.address() + v * 16L + 2) / 2048f + 4f - (Y & 15);
        return r;
    }

    static int colorOf(AnimBatch b, int vertex) {
        return MemoryUtil.memGetInt(b.address() + vertex * 16L + 12);
    }

    static AnimOverlay overlay() {
        return new AnimOverlay(new VertexBuilder.CompressedVertexBuilder(), 16, false, (x, y, z) -> {});
    }

    static void land(AnimOverlay o) {
        o.onSectionBuilt(X & ~15, Y & ~15, Z & ~15, AnimSectionMask.bitsFor(X & ~15, Y & ~15, Z & ~15));
    }

    static void overlays() {
        double s = 1.0 / 16;
        AnimSectionMask.clear();
        // cauldron 1 -> 3 through assemble: frame (floor) + content; the content quad of the new model (y = 15/16) sits at 9/16 at the start
        AnimState c1 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 1), c3 = lvl("minecraft:water_cauldron", AnimKind.CAULDRON, 3), c0 = st("minecraft:cauldron", AnimKind.CAULDRON);
        float[] floor = flat(2 * s, 4 * s, 2 * s, 14 * s, 14 * s);
        AnimQuads nq = quadsOf(new float[][]{floor, flat(2 * s, 15 * s, 2 * s, 14 * s, 14 * s)}, new int[]{-1, -1});
        AnimParts p = new AnimParts();
        check(p.set(AnimKind.CAULDRON, c1, c3) && !p.usesOld() && p.isState() && p.absolute, "AnimParts takes a cauldron plan");
        AnimQuads q = p.assemble(nq, null);
        AnimOverlay o = overlay();
        o.start(X, Y, Z, q, p, 10, AnimEasing.LINEAR, 0);
        o.frame(0);
        float[] y0 = ys(o.batches[1]);
        check(o.batches[1].vertices == 8 && near4(y0, 4 * s, 9 * s), "cauldron hold frame: the content sits at the OLD level (9/16): " + java.util.Arrays.toString(y0));
        land(o);
        o.frame(1);
        o.frame(1 + 10 * (1 - 5.0 / 11) / 2); // half way along the track from 5/11 to 1
        float[] ym = ys(o.batches[1]);
        double mid = (5.0 / 11 + 1) / 2;
        check(near4(ym, 4 * s, (4 + 11 * mid) * s), "cauldron mid-way: content at " + (4 + 11 * mid) + "/16");
        o.frame(1 + 10);
        float[] ye = ys(o.batches[1]);
        check(near4(ye, 4 * s, 15 * s) && o.stateOf(X, Y, Z) == 2, "cauldron at the end: content at 15/16, the overlay rests (ENDING)");
        o.free();

        // empty -> level 3: the content is hidden at f = 0 (it would z-fight the floor), shows from the first moving frame
        AnimSectionMask.clear();
        AnimParts pe = new AnimParts();
        pe.set(AnimKind.CAULDRON, c0, c3);
        AnimOverlay o2 = overlay();
        o2.start(X, Y, Z, pe.assemble(quadsOf(new float[][]{floor, flat(2 * s, 15 * s, 2 * s, 14 * s, 14 * s)}, new int[]{-1, -1}), null), pe, 10, AnimEasing.LINEAR, 0);
        o2.frame(0);
        check(o2.batches[1].vertices == 4, "empty -> 3, hold frame: the content quad is not written (" + o2.batches[1].vertices + " vertices)");
        land(o2);
        o2.frame(1);
        o2.frame(3);
        check(o2.batches[1].vertices == 8, "empty -> 3, running: the content quad is written");
        o2.free();

        // level 3 -> empty: old model supplies the content, hidden at the end, so the last frame is the static empty cauldron
        AnimSectionMask.clear();
        AnimParts pd = new AnimParts();
        pd.set(AnimKind.CAULDRON, c3, c0);
        AnimQuads emptyModel = quadsOf(new float[][]{floor}, new int[]{-1}), fullModel = quadsOf(new float[][]{floor, flat(2 * s, 15 * s, 2 * s, 14 * s, 14 * s)}, new int[]{-1, -1});
        AnimQuads dq = pd.assemble(emptyModel, fullModel);
        AnimOverlay o3 = overlay();
        o3.start(X, Y, Z, dq, pd, 10, AnimEasing.LINEAR, 0);
        o3.frame(0);
        boolean holdFull = o3.batches[1].vertices == 8 && near4(ys(o3.batches[1]), 4 * s, 15 * s);
        land(o3);
        o3.frame(1);
        o3.frame(20);
        check(holdFull && o3.batches[1].vertices == 4 && dq.count == 2 && pd.assemble(emptyModel, null) == null, "3 -> empty: the old content is drawn at the start, gone at the end; missing old capture = no animation");
        o3.free();

        // dust 0 -> 15: tinted quads follow the tint curve, other quads and the end frame keep the mesher's bytes
        AnimSectionMask.clear();
        AnimState p0 = dust(0), p15 = dust(15);
        double[] rgb = new double[3];
        RedstoneTint.rgb(15, rgb);
        int shade = 200;
        int newCol = 0xFF000000 | clampB(shade * rgb[2]) << 16 | clampB(shade * rgb[1]) << 8 | clampB(shade * rgb[0]);
        AnimQuads dust = quadsOf(new float[][]{flat(0, s, 0, 1, 1), flat(0, s, 0, 1, 1)}, new int[]{newCol, 0xFFFFFFFF});
        dust.tinted[1] = false; // the overlay element: no tintindex
        AnimParts pdz = new AnimParts();
        pdz.set(AnimKind.REDSTONE_DUST, p0, p15);
        AnimOverlay o4 = overlay();
        o4.start(X, Y, Z, pdz.assemble(dust, null), pdz, 10, AnimEasing.LINEAR, 0);
        o4.frame(0);
        RedstoneTint.rgb(0, rgb);
        int hold = colorOf(o4.batches[1], 0), plain = colorOf(o4.batches[1], 4);
        double sh = shade / 255.0;
        boolean holdOk = Math.abs(chan(hold, 0) - 255 * sh * rgb[0]) <= 3;
        holdOk &= Math.abs(chan(hold, 1) - 255 * sh * rgb[1]) <= 3 && Math.abs(chan(hold, 2) - 255 * sh * rgb[2]) <= 3 && (hold >>> 24) == 0xFF;
        check(holdOk && plain == 0xFFFFFFFF, "dust hold frame: tinted quad = shade x tint(0) (" + Integer.toHexString(hold) + "), the untinted overlay element keeps its colour");
        land(o4);
        o4.frame(1);
        o4.frame(2);
        int midCol = colorOf(o4.batches[1], 0);
        o4.frame(12);
        int endCol = colorOf(o4.batches[1], 0);
        check(midCol != hold && midCol != newCol && endCol == newCol, "dust: mid-way colour differs from both ends, the last frame is the mesher's colour (bytes " + Integer.toHexString(endCol) + " = " + Integer.toHexString(newCol) + ")");
        o4.free();

        // campfire: flames hidden at the start (unlit -> lit), scaled in y about 1/16, full at the end
        AnimSectionMask.clear();
        AnimState fire0 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "false", "facing", "north"), fire1 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "true", "facing", "north");
        float[] log = wall(0, 3 * s, 1, 7 * s, 0.2), flame = wall(0.05, 1 * s, 0.95, 17 * s, 0.5);
        AnimParts pf = new AnimParts();
        pf.set(AnimKind.CAMPFIRE, fire0, fire1);
        AnimOverlay o5 = overlay();
        o5.start(X, Y, Z, pf.assemble(quadsOf(new float[][]{log, flame}, new int[]{-1, -1}), quadsOf(new float[][]{log}, new int[]{-1})), pf, 10, AnimEasing.LINEAR, 0);
        o5.frame(0);
        check(o5.batches[1].vertices == 4, "campfire unlit -> lit, hold frame: logs only (no flames, as the unlit model)");
        land(o5);
        o5.frame(1);
        o5.frame(6);
        float[] yf = ys(o5.batches[1]);
        float top = -9;
        for (int v = 4; v < 8; v++) top = Math.max(top, yf[v]);
        check(o5.batches[1].vertices == 8 && Math.abs(top - (1 + 16 * 0.5) * s) < 3e-3, "campfire half way: the flames reach 1/16 + 8/16 = " + top * 16 + "/16");
        o5.free();

        // bookshelf: a book that is not on the shelf yet is not written, the empty quad is; at the end the other way round
        AnimSectionMask.clear();
        AnimState b0 = shelf("north", 0), b1 = shelf("north", 0b10);
        float[] slotQuad = bsQuad(5, 8, 10, 16, 0), frame = flat(0, 1, 0, 1, 1);
        AnimParts pb = new AnimParts();
        pb.set(AnimKind.BOOKSHELF, b0, b1);
        AnimQuads shelfNew = quadsOf(new float[][]{frame, slotQuad}, new int[]{-1, -1}), shelfOld = quadsOf(new float[][]{frame, slotQuad}, new int[]{-1, -1});
        AnimQuads asm = pb.assemble(shelfNew, shelfOld);
        AnimOverlay o6 = overlay();
        o6.start(X, Y, Z, asm, pb, 10, AnimEasing.LINEAR, 0);
        o6.frame(0);
        check(asm.count == 3 && o6.batches[1].vertices == 8, "bookshelf gain, hold frame: frame + the empty slot quad of the old model, no book (" + o6.batches[1].vertices + " vertices)");
        land(o6);
        o6.frame(1);
        o6.frame(6);
        check(o6.batches[1].vertices == 12, "bookshelf half way: frame, empty quad and the sliding book");
        o6.frame(30);
        check(o6.batches[1].vertices == 8 && o6.stateOf(X, Y, Z) == 2, "bookshelf at the end: frame + the book only (the empty quad is hidden), as the new static mesh");
        o6.free();
        AnimSectionMask.clear();
    }

    static boolean near4(float[] ys, double lo, double hi) {
        for (int v = 0; v < ys.length; v += 4) {
            float a = Math.min(Math.min(ys[v], ys[v + 1]), Math.min(ys[v + 2], ys[v + 3])), b = Math.max(Math.max(ys[v], ys[v + 1]), Math.max(ys[v + 2], ys[v + 3]));
            if (Math.abs(a - lo) > 2.5e-3 && Math.abs(a - hi) > 2.5e-3 || Math.abs(b - lo) > 2.5e-3 && Math.abs(b - hi) > 2.5e-3) return false;
        }
        return true;
    }

    static int clampB(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v)));
    }

    static int chan(int rgba, int i) {
        return rgba >>> (8 * i) & 0xFF;
    }

    // ------------------------------------------------------------------------------------------------ allocation

    static void allocation() {
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        double s = 1.0 / 16;
        AnimSectionMask.clear();
        AnimOverlay o = overlay();
        // one animation of each part type running mid-track for the whole measurement (400 ticks long, frames 100..300): scale + hide (campfire), tint (dust), rigid + hide high (book), rotate (dripleaf)
        AnimState fire0 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "false", "facing", "north"), fire1 = st("minecraft:campfire", AnimKind.CAMPFIRE, "lit", "true", "facing", "north");
        AnimParts pf = new AnimParts();
        pf.set(AnimKind.CAMPFIRE, fire0, fire1);
        o.start(X, Y, Z, pf.assemble(quadsOf(new float[][]{wall(0, 3 * s, 1, 7 * s, 0.2), wall(0.05, s, 0.95, 17 * s, 0.5)}, new int[]{-1, -1}),
                quadsOf(new float[][]{wall(0, 3 * s, 1, 7 * s, 0.2)}, new int[]{-1})), pf, 400, AnimEasing.LINEAR, 0);
        AnimParts pd = new AnimParts();
        pd.set(AnimKind.REDSTONE_DUST, dust(0), dust(15));
        o.start(X + 1, Y, Z, pd.assemble(quadsOf(new float[][]{flat(0, s, 0, 1, 1)}, new int[]{0xFF8080FF}), null), pd, 400, AnimEasing.LINEAR, 0);
        AnimParts pb = new AnimParts();
        pb.set(AnimKind.BOOKSHELF, shelf("north", 0), shelf("north", 0b10));
        o.start(X + 2, Y, Z, pb.assemble(quadsOf(new float[][]{flat(0, 1, 0, 1, 1), bsQuad(5, 8, 10, 16, 0)}, new int[]{-1, -1}), quadsOf(new float[][]{flat(0, 1, 0, 1, 1), bsQuad(5, 8, 10, 16, 0)}, new int[]{-1, -1})), pb, 400, AnimEasing.LINEAR, 0);
        AnimParts pl = new AnimParts();
        pl.set(AnimKind.DRIPLEAF, tilt("none"), tilt("full"));
        o.start(X + 3, Y, Z, pl.assemble(quadsOf(new float[][]{flat(0, 15 * s, 0, 1, 1), wall(5 * s, 0, 11 * s, 15 * s, 12 * s)}, new int[]{-1, -1}), null), pl, 400, AnimEasing.LINEAR, 0);
        o.onSectionBuilt(0, 64, -16, AnimSectionMask.bitsFor(0, 64, -16));
        for (int i = 0; i < 5000; i++) o.frame(1 + i * 0.01);
        long a0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) o.frame(100 + i * 0.01);
        long a1 = mx.getThreadAllocatedBytes(tid);
        check(o.live() && o.batches[1].vertices > 0, "four state animations (flames, dust tint, book, leaf) run at once");
        check(a1 - a0 < 16 * 1024, "steady state with scale / tint / hide / rotate parts: " + (a1 - a0) + " B over 20000 frames (< 16 KB = 0 B/frame within the MXBean noise)");
        o.free();
        AnimSectionMask.clear();
    }

    public static void main(String[] args) {
        decider();
        plans();
        classify();
        overlays();
        allocation();
        System.out.println("# animkinds " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        if (pass != total) System.exit(1);
    }

    /** part j of the plan is drawn at f (KindPlan visibility rule) */
    private static boolean vis(KindPlan p, int j, double f) {
        double g = p.ga[j] + p.gb[j] * f;
        return !(p.hideLow[j] && g <= 1e-3 || p.hideHigh[j] && g >= 1 - 1e-3);
    }
}
