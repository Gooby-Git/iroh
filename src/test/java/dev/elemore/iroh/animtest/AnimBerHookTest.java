package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.ber.BerGate;
import dev.elemore.iroh.anim.ber.BerMath;
import dev.elemore.iroh.anim.ber.LecternPages;
import dev.elemore.iroh.config.IrohOptions;
import net.vulkanmod.config.Config;

import java.nio.file.Files;

/** FWA-5: block-entity-renderer hook maths and gating, headless. ./gradlew animBerHookTest ; last line "# animber PASS n/n". */
public class AnimBerHookTest {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    /** Fraction of the lid the vanilla renderer draws for a returned openness: 1 - (1 - o)^3. */
    static double drawn(double o) { return 1 - Math.pow(1 - o, 3); }

    static void setConfig(Config c) throws Exception { IrohOptions.load(c, Files.createTempDirectory("iroh-anim-ber")); }

    public static void main(String[] args) throws Exception {
        // ---- chest ----
        for (AnimEasing e : new AnimEasing[]{AnimEasing.DEFAULT, AnimEasing.LINEAR, AnimEasing.BOUNCE}) {
            check(BerMath.chestOpenness(0f, true, e) == 0f && BerMath.chestOpenness(1f, true, e) == 1f
                    && BerMath.chestOpenness(0f, false, e) == 0f && BerMath.chestOpenness(1f, false, e) == 1f, "chest " + e + ": end values equal vanilla (0 and 1)");
            boolean inRange = true;
            for (int i = 0; i <= 1000; i++) {
                float v = BerMath.chestOpenness(i / 1000f, i % 2 == 0, e);
                if (!(v >= 0f && v <= 1f)) inRange = false;
            }
            check(inRange, "chest " + e + ": stays in [0,1]");
        }
        for (AnimEasing e : new AnimEasing[]{AnimEasing.DEFAULT, AnimEasing.LINEAR}) {
            for (boolean opening : new boolean[]{true, false}) {
                boolean mono = true; float prev = -1f;
                for (int i = 0; i <= 2000; i++) {
                    float v = BerMath.chestOpenness(i / 2000f, opening, e);
                    if (v < prev - 1e-6f) mono = false;
                    prev = v;
                }
                check(mono, "chest " + e + (opening ? " opening" : " closing") + ": monotonic in the linear openness");
            }
        }
        double worst = 0;
        for (int i = 1; i < 1000; i++) {
            double o = i / 1000.0;
            double want = dev.elemore.iroh.anim.pose.Curves.ease(o, AnimEasing.LINEAR);
            worst = Math.max(worst, Math.abs(drawn(BerMath.chestOpenness((float) o, true, AnimEasing.LINEAR)) - want));
        }
        check(worst < 1e-5, "chest: the renderer's cube is cancelled, drawn lid fraction == chosen curve (err " + worst + ")");

        // ---- shulker ----
        check(BerMath.shulkerBobPx(0f, 123.4, 0.5f, 100) == 0f && BerMath.shulkerBobPx(0.8f, 123.4, 0.5f, 100) == 0f, "shulker: no bob until 80 percent open (vanilla)");
        boolean ramp = true, bounded = true;
        for (int i = 0; i <= 200; i++) {
            float prog = 0.8f + i * 0.001f;
            float a = Math.abs(BerMath.shulkerBobPx(prog, 40, 1f, 100));
            if (a > 0.35f + 1e-6f) bounded = false;
        }
        for (int i = 0; i < 1000; i++) if (Math.abs(BerMath.shulkerBobPx(0.8005f, i * 0.37, 0.2f, 100)) > 0.01f) ramp = false;
        check(ramp, "shulker: amplitude ramps in from zero (no pop at 80 percent)");
        check(bounded, "shulker: bob never exceeds 0.35 px");
        boolean swings = false;
        for (int i = 0; i < 200; i++) if (BerMath.shulkerBobPx(1f, i, 0f, 100) > 0.3f) swings = true;
        check(swings, "shulker: fully open lid actually bobs");
        check(BerMath.posPhase(1, 2, 3) != BerMath.posPhase(2, 2, 3), "shulker: neighbours get different phases");

        // ---- bell ----
        check(BerMath.bellEnvelope(0f) == 1f && BerMath.bellEnvelope(40f) == 1f && BerMath.bellEnvelope(50f) == 0f && BerMath.bellEnvelope(60f) == 0f, "bell: envelope 1 up to tick 40 (vanilla), 0 at 50");
        boolean bm = true; float bp = 2f;
        for (int i = 0; i <= 600; i++) { float v = BerMath.bellEnvelope(i * 0.1f); if (v > bp + 1e-6f) bm = false; bp = v; }
        check(bm, "bell: envelope is non-increasing");

        // ---- lectern ----
        check(BerMath.flutterK(0f) == 0f && BerMath.flutterK(1f) == 0f && BerMath.flutterK(0.5f) > 0.85f, "lectern: flutter is 0 at both ends, peaks mid-way");
        float k0 = Math.min(1f, Math.max(0f, (float) ((((BerMath.flipArgForK(0.5f) + 0.25) % 1 + 1) % 1) * 1.6 - 0.3)));
        check(Math.abs(k0 - 0.5f) < 1e-4f, "lectern: flip argument inverts vanilla's page factor");
        LecternPages.reset();
        check(LecternPages.progress(7L, 3, 100.0, 100) < 0, "lectern: first sight of a book does not animate");
        check(LecternPages.progress(7L, 3, 101.0, 100) < 0, "lectern: unchanged page stays idle");
        float p1 = LecternPages.progress(7L, 4, 102.0, 100);
        check(p1 >= 0f && p1 < 0.01f, "lectern: page change starts a flutter at progress 0");
        check(LecternPages.progress(7L, 4, 106.0, 100) > 0.4f, "lectern: flutter advances");
        check(LecternPages.progress(7L, 4, 110.5, 100) < 0, "lectern: flutter ends after 8 ticks (page rests, vanilla pose)");
        check(LecternPages.progress(7L, 5, 300.0, 100) < 0, "lectern: a book unseen for 40+ ticks is a first sight again");
        for (int i = 0; i < 40; i++) LecternPages.progress(100 + i, 1, 500, 100);
        check(LecternPages.progress(7L, 5, 501.0, 100) < 0, "lectern: ring eviction is safe (more lecterns than slots)");
        long alloc = allocated();
        for (int i = 0; i < 100000; i++) {
            LecternPages.progress(i & 7, i >> 6, 1000 + i * 0.1, 100);
            BerMath.chestOpenness((i % 1000) / 1000f, (i & 1) == 0, AnimEasing.DEFAULT);
            BerMath.shulkerBobPx(0.95f, i, 0.3f, 100);
            BerMath.bellEnvelope(i % 60);
        }
        long delta = allocated() - alloc;
        check(delta < 64 * 1024, "no allocation per call over 100000 calls (" + delta + " B)");

        // ---- gate ----
        check(!BerGate.decide(false, true, false, false, true), "gate: master switch off -> vanilla");
        check(!BerGate.decide(true, false, false, false, true), "gate: feature off -> vanilla");
        check(!BerGate.decide(true, true, true, false, true), "gate: stock fwa mod loaded -> vanilla");
        check(!BerGate.decide(true, true, false, true, true), "gate: enhancedblockentities loaded -> chest/shulker/bell hooks skipped");
        check(BerGate.decide(true, true, false, true, false), "gate: enhancedblockentities does not affect the lectern hook");
        check(BerGate.decide(true, true, false, false, true), "gate: everything on, nothing in the way -> active");

        Config on = new Config();
        setConfig(on);
        check(Math.abs(BerGate.chestOpenness(0.5f, true) - BerMath.chestOpenness(0.5f, true, AnimEasing.DEFAULT)) < 1e-9f && BerGate.chestOpenness(0.5f, true) != 0.5f, "hooks on: chest openness is eased");
        check(BerGate.bellSin(0.7f, 45f) < 0.7f && BerGate.shulkerProgress(1f, 10.0, 1, 2, 3) != 1f, "hooks on: bell and shulker hooks act");
        Config off = new Config();
        off.animChest = false; off.animBell = false; off.animShulker = false; off.animLectern = false;
        setConfig(off);
        boolean same = true;
        for (int i = 0; i <= 100; i++) {
            float o = i / 100f;
            if (BerGate.chestOpenness(o, i % 2 == 0) != o) same = false;
            if (BerGate.bellSin(o, 45f) != o) same = false;
            if (BerGate.shulkerProgress(o, 77.7, 4, 5, 6) != o) same = false;
        }
        BerGate.lecternPrepare(9L, 1, 10.0); BerGate.lecternPrepare(9L, 2, 11.0);
        check(same && BerGate.lecternFlip(0.9f) == 0.9f, "gate off == vanilla for all four hooks (bit-identical)");
        Config master = new Config();
        master.animEnabled = false;
        setConfig(master);
        check(BerGate.chestOpenness(0.5f, true) == 0.5f && BerGate.bellSin(0.5f, 45f) == 0.5f, "master switch off == vanilla");
        setConfig(new Config());

        System.out.println("# animber " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        if (pass != total) System.exit(1);
    }

    static long allocated() {
        return ((com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean()).getThreadAllocatedBytes(Thread.currentThread().getId());
    }
}
