package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.pose.AnimPose;
import dev.elemore.iroh.anim.pose.Facing;
import dev.elemore.iroh.anim.pose.Mount;
import dev.elemore.iroh.anim.pose.Poses;
import dev.elemore.iroh.anim.render.AnimBatch;
import dev.elemore.iroh.anim.render.AnimOverlay;
import dev.elemore.iroh.anim.render.AnimParts;
import dev.elemore.iroh.anim.render.AnimQuads;
import net.vulkanmod.render.vertex.VertexBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * FWA-3: the overlay's life cycle and cost, headless (no game, no GPU). ./gradlew animRenderTest ; last line
 * "# animrender PASS n/n".
 * <ul>
 * <li>remesh counter: exactly 2 requests and 2 landings per interaction (start + end), also when the block is toggled
 *     back mid-swing;</li>
 * <li>hand-over invariant on random timelines (interactions at random frames, section builds that capture the mask at a
 *     random time and land 0..4 frames later, a newer build cancelling an older one, both upload orders): in every drawn
 *     frame the block is drawn (overlay or static mesh: no hole), and when both draw they draw the same pose (no visible
 *     double, no pop);</li>
 * <li>steady state: 0 bytes allocated per frame with an animation running and with none (ThreadMXBean, &lt; 16 KB total
 *     over 20 000 frames, lessons.md noise floor);</li>
 * <li>pose linearity (P(f) = f * P(1) for every kind, facing, mount drawn) the overlay relies on.</li>
 * </ul>
 */
public class AnimRenderTest {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    static final int X = 5, Y = 70, Z = -7; // a block in section (0, 64, -16)
    static final int LAYER_CUTOUT_MIPPED = 1;

    /** remesh requests in order (block coordinates) */
    static final List<int[]> remeshes = new ArrayList<>();

    static AnimOverlay overlay() {
        return new AnimOverlay(new VertexBuilder.CompressedVertexBuilder(), 16, false, (x, y, z) -> remeshes.add(new int[]{x, y, z}));
    }

    static AnimState door(boolean open) {
        return AnimState.of("minecraft:oak_door", AnimKind.DOOR, "facing", "east", "hinge", "left", "half", "lower", "open", Boolean.toString(open), "powered", "false");
    }

    /** the 6 faces of an axis-aligned box as quads of the NEW model (cutout_mipped layer, white, part 0) */
    static AnimQuads box(double x0, double y0, double z0, double x1, double y1, double z1) {
        AnimQuads q = new AnimQuads(6);
        double[][] f = {
                {x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1}, {x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0},
                {x1, y1, z0, x1, y0, z0, x0, y0, z0, x0, y1, z0}, {x0, y1, z1, x0, y0, z1, x1, y0, z1, x1, y1, z1},
                {x0, y1, z0, x0, y0, z0, x0, y0, z1, x0, y1, z1}, {x1, y1, z1, x1, y0, z1, x1, y0, z0, x1, y1, z0}};
        for (double[] c : f) {
            int k = q.add();
            for (int i = 0; i < 12; i++) q.pos[k * 12 + i] = (float) c[i];
            for (int v = 0; v < 4; v++) {
                q.color[k * 4 + v] = 0xFFFFFFFF;
                q.light[k * 4 + v] = 0x00F000F0;
                q.uv[(k * 4 + v) * 2] = (v == 1 || v == 2) ? 0.5f : 0f;
                q.uv[(k * 4 + v) * 2 + 1] = v >= 2 ? 1f : 0f;
            }
            q.cull[k] = -1;
            q.layer[k] = LAYER_CUTOUT_MIPPED;
            q.shaded[k] = true;
            q.computeFaceNormal(k);
        }
        q.baseX = X & 15;
        q.baseY = Y & 15;
        q.baseZ = Z & 15;
        return q;
    }

    static final double T = 3.0 / 16;

    /** east-facing left-hinged oak door: closed slab on the west side, open slab on the north side (FWA-2 / vanilla) */
    static AnimQuads doorModel(boolean open) {
        return open ? box(0, 0, 0, 1, 1, T) : box(0, 0, 0, T, 1, 1);
    }

    static AnimParts parts(AnimState from, AnimState to) {
        AnimParts p = new AnimParts();
        if (!p.set(AnimKind.DOOR, from, to)) throw new IllegalStateException("door parts");
        return p;
    }

    /** start an interaction from -> to at now */
    static void interact(AnimOverlay o, boolean toOpen, double now) {
        o.start(X, Y, Z, doorModel(toOpen), parts(door(!toOpen), door(toOpen)), 10, AnimEasing.DEFAULT, now);
    }

    // ------------------------------------------------------------------------------------------------ section build model

    /** what the section mesh shows: -1 = block hidden, else the f of the state it was meshed with */
    static double staticShows;

    /** the one build of the section in flight (a newer request cancels it, RenderSection.cancelTasks) */
    static final class Build {
        int captureIn, landIn;
        boolean captured, hidden;
        double f;
    }

    static Build pending;
    static double lastInteract;
    static final boolean DEBUG = Boolean.getBoolean("anim.debug");

    public static void main(String[] args) throws Exception {
        remeshCounter();
        handOver(1, false);
        handOver(2, true);
        allocation();
        linearity();
        System.out.println("# animrender " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        if (pass != total) System.exit(1);
    }

    static void land(AnimOverlay o) {
        long[] bits = AnimSectionMask.bitsFor(X & ~15, Y & ~15, Z & ~15);
        o.onSectionBuilt(X & ~15, Y & ~15, Z & ~15, bits);
    }

    static void remeshCounter() {
        AnimSectionMask.clear();
        AnimOverlay o = overlay();
        remeshes.clear();
        double now = 100;
        interact(o, true, now);
        check(o.remeshRequests == 1 && remeshes.size() == 1 && AnimSectionMask.contains(X, Y, Z), "start: block hidden, 1 remesh requested");
        check(remeshes.get(0)[0] == X && remeshes.get(0)[1] == Y && remeshes.get(0)[2] == Z, "remesh names the animated block");
        o.frame(now);
        check(o.stateOf(X, Y, Z) == 0, "before the masked mesh lands the overlay holds the old pose (ARMING)");
        land(o);
        o.frame(now + 0.1);
        check(o.stateOf(X, Y, Z) == 1 && o.remeshLanded == 1, "masked build landed: clock runs (RUNNING), landing counted");
        for (int i = 1; i <= 20 && o.stateOf(X, Y, Z) == 1; i++) o.frame(now + 0.1 + i);
        check(o.stateOf(X, Y, Z) == 2 && o.remeshRequests == 2 && !AnimSectionMask.contains(X, Y, Z), "track done: block shown again, remesh 2 (ENDING)");
        land(o);
        o.frame(now + 30);
        check(o.stateOf(X, Y, Z) == 3, "unmasked build landed: drawn one more frame");
        o.frame(now + 31);
        check(o.stateOf(X, Y, Z) == -1 && !o.live() && o.waiting == 0, "then dropped; overlay idle");
        check(o.remeshRequests == 2 && o.remeshLanded == 2, "remesh counter: 2 requests, 2 landings per interaction (" + o.remeshRequests + ", " + o.remeshLanded + ")");

        // toggled back mid-swing: one more interaction, still one hide and one show
        remeshes.clear();
        AnimOverlay r = overlay();
        interact(r, true, now);
        land(r);
        r.frame(now);
        r.frame(now + 3);
        interact(r, false, now + 3.5);
        check(r.remeshRequests == 1 && r.stateOf(X, Y, Z) == 1, "reversed mid-swing: retargeted, no extra remesh");
        for (int i = 4; i <= 40 && r.stateOf(X, Y, Z) == 1; i++) r.frame(now + i);
        land(r);
        r.frame(now + 41);
        r.frame(now + 42);
        check(r.remeshRequests == 2 && r.remeshLanded == 2 && !r.live(), "open + close mid-swing: 2 remeshes in total");

        // a section that is never rebuilt (out of view) does not freeze the animation
        AnimOverlay t = overlay();
        interact(t, true, now);
        t.frame(now);
        t.frame(now + AnimOverlay.ARM_TIMEOUT_TICKS + 0.01);
        check(t.stateOf(X, Y, Z) == 1, "no build within " + AnimOverlay.ARM_TIMEOUT_TICKS + " ticks: runs anyway");
        t.clear();
        AnimSectionMask.clear();
    }

    /**
     * Random timelines. Model of Iroh's mesher: a block change or a remesh request schedules a build of the section that
     * captures the mask and the block's state when its compile starts (0..2 frames later) and lands 0..4 frames after that;
     * a newer request cancels the older build. {@code landFirst}: uploads before frame() (ZERO_FRAMES waits inside
     * setupRenderer) or after it (the default order: setupRenderer, then the section uploads, then the terrain draws).
     */
    static void handOver(long seed, boolean landFirst) {
        Random rnd = new Random(seed);
        int holes = 0, doubles = 0, frames = 0, interactions = 0, unsettled = 0;
        for (int run = 0; run < 300; run++) {
            AnimSectionMask.clear();
            AnimOverlay o = overlay();
            remeshes.clear();
            boolean world = false; // door state in the world
            staticShows = 0;
            pending = null;
            double now = 1000;
            for (int fr = 0; fr < 160; fr++, now += 1 + rnd.nextDouble() * 0.5) {
                boolean changed = false;
                if (fr < 100 && rnd.nextInt(14) == 0) { // the player toggles the door
                    world = !world;
                    interactions++;
                    interact(o, world, now);
                    lastInteract = now;
                    changed = true; // vanilla marks the section dirty for the block change itself
                }
                if (changed || !remeshes.isEmpty()) {
                    remeshes.clear();
                    schedule(rnd);
                }
                Build b = pending;
                if (b != null && !b.captured && b.captureIn-- <= 0) {
                    b.captured = true;
                    b.hidden = AnimSectionMask.contains(X, Y, Z);
                    b.f = world ? 1 : 0;
                }
                boolean landNow = b != null && b.captured && b.landIn-- <= 0;
                if (landFirst && landNow) landPending(o);
                o.frame(now);
                if (!landFirst && landNow) landPending(o);
                // the frame as drawn: the static mesh after this frame's uploads + the overlay written by frame()
                frames++;
                double drawn = o.drawnValue(X, Y, Z);
                if (staticShows < 0 && Double.isNaN(drawn)) holes++;
                if (staticShows >= 0 && !Double.isNaN(drawn) && Math.abs(drawn - staticShows) > 1e-9) {
                    doubles++;
                    if (DEBUG && doubles <= 6) System.out.println("  double: run " + run + " frame " + fr + " state " + o.stateOf(X, Y, Z) + " drawn " + drawn + " static " + staticShows + " world " + world + " since " + (now - lastInteract) + " ticks");
                }
            }
            for (int k = 0; k < 400 && (o.live() || pending != null); k++, now += 1) { // settle: requested builds land
                if (!remeshes.isEmpty()) { remeshes.clear(); schedule(rnd); }
                Build b = pending;
                if (b != null) { b.captured = true; b.hidden = AnimSectionMask.contains(X, Y, Z); b.f = world ? 1 : 0; landPending(o); }
                o.frame(now);
            }
            if (o.live() || AnimSectionMask.contains(X, Y, Z) || staticShows != (world ? 1 : 0))
                unsettled++;
        }
        String order = landFirst ? "uploads before frame()" : "uploads after frame()";
        check(holes == 0, "hand-over (" + order + "): no frame without the block (" + holes + " in " + frames + " frames, " + interactions + " interactions)");
        check(doubles == 0, "hand-over (" + order + "): overlay and static mesh never draw different poses (" + doubles + ")");
        check(unsettled == 0, "hand-over (" + order + "): every run settles: overlay idle, mask empty, mesh shows the final state (" + unsettled + " of 300 not)");
    }

    static void schedule(Random rnd) {
        Build b = new Build();
        b.captureIn = rnd.nextInt(3);
        b.landIn = rnd.nextInt(5);
        pending = b;
    }

    static void landPending(AnimOverlay o) {
        Build b = pending;
        pending = null;
        staticShows = b.hidden ? -1 : b.f;
        long[] bits = null;
        if (b.hidden) {
            bits = new long[64];
            int i = (X & 15) | (Z & 15) << 4 | (Y & 15) << 8;
            bits[i >> 6] |= 1L << (i & 63);
        }
        o.onSectionBuilt(X & ~15, Y & ~15, Z & ~15, bits);
    }

    static void allocation() {
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        AnimSectionMask.clear();
        AnimOverlay o = overlay();
        o.start(X, Y, Z, doorModel(true), parts(door(false), door(true)), 1e9, AnimEasing.DEFAULT, 0); // swings for ever
        land(o);
        for (int i = 0; i < 5000; i++) o.frame(1 + i * 0.01); // warm-up (JIT, scratch growth)
        long a0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) o.frame(100 + i * 0.01);
        long a1 = mx.getThreadAllocatedBytes(tid);
        AnimBatch b = o.batches[LAYER_CUTOUT_MIPPED];
        check(b.vertices == 24 && b.runs == 1, "running door writes its 6 quads every frame (" + b.vertices + " vertices)");
        check(a1 - a0 < 16 * 1024, "steady state with an animation running: " + (a1 - a0) + " B over 20000 frames (< 16 KB = 0 B/frame within the MXBean noise)");
        o.clear();
        AnimSectionMask.clear();
        AnimOverlay idle = overlay();
        for (int i = 0; i < 5000; i++) idle.frame(i);
        long b0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) { if (idle.live()) idle.frame(i); }
        long b1 = mx.getThreadAllocatedBytes(tid);
        check(b1 - b0 < 16 * 1024, "idle: " + (b1 - b0) + " B over 20000 frames; the per-frame gate is one plain field read (AnimRenderer.live)");
        o.free();
        idle.free();
    }

    static boolean linear(AnimPose p1, java.util.function.DoubleFunction<AnimPose> at) {
        for (double f : new double[]{0, 0.13, 0.5, 0.77}) {
            AnimPose p = at.apply(f);
            if (Math.abs(p.degrees() - p1.degrees() * f) > 1e-9 || Math.abs(p.tx() - p1.tx() * f) > 1e-12 || Math.abs(p.ty() - p1.ty() * f) > 1e-12
                    || Math.abs(p.tz() - p1.tz() * f) > 1e-12 || Math.abs(p.px() - p1.px()) > 1e-12 || Math.abs(p.py() - p1.py()) > 1e-12
                    || Math.abs(p.pz() - p1.pz()) > 1e-12 || Math.abs(p.kx() - p1.kx()) > 1e-12 || Math.abs(p.ky() - p1.ky()) > 1e-12
                    || Math.abs(p.kz() - p1.kz()) > 1e-12)
                return false;
            boolean both = p1.degrees() != 0 && (p1.tx() != 0 || p1.ty() != 0 || p1.tz() != 0);
            if (both) return false;
        }
        return true;
    }

    static void linearity() {
        int bad = 0, n = 0;
        for (Facing f : Facing.values()) {
            for (boolean b : new boolean[]{false, true}) {
                n += 3;
                if (!linear(Poses.door(f, b, 1), x -> Poses.door(f, b, x))) bad++;
                if (!linear(Poses.trapdoor(f, b, 1), x -> Poses.trapdoor(f, b, x))) bad++;
                if (!linear(Poses.gateLeaf(f, b, 1), x -> Poses.gateLeaf(f, b, x))) bad++;
            }
            for (Mount m : Mount.values()) {
                n += 2;
                if (!linear(Poses.lever(m, f, 1), x -> Poses.lever(m, f, x))) bad++;
                Poses.Scale sc = Poses.button(m, f); // a scale now (RQ-FWA3-a): the thickness is linear in f
                if (Math.abs(sc.thickness(0.5) * 2 - sc.thickness(0) - sc.thickness(1)) > 1e-12 || Math.abs(sc.thickness(0) - 2.0 / 16) > 1e-12 || Math.abs(sc.thickness(1) - 1.02 / 16) > 1e-12) bad++;
            }
        }
        check(bad == 0, "every rigid pose is linear in f with a fixed pivot/axis and never rotates AND translates, the button thickness is linear (" + n + " poses, " + bad + " not)");
    }
}
