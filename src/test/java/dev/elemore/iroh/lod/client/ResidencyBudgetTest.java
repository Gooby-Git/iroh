// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryBudget;
import dev.elemore.iroh.memory.MemoryGuard;
import dev.elemore.iroh.memory.MemoryShares;
import dev.elemore.iroh.memory.MemoryShares.Owner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VL-5: the LOD budget (MemoryShares' elastic row, user budget, driver headroom), MemoryGuard's pressure call and the
 * client's elastic response, pure Java; the shedding cases run on a real store copy (owner's test world 5).
 */
class ResidencyBudgetTest {
    static final long MiB = 1L << 20, GiB = 1L << 30;
    static Path copy;
    static LodStore store;
    static final Levels LV = Levels.of(4096, 192, 800, 10);

    @BeforeAll
    static void open() throws Exception {
        if (!RealStores.available("minecraft/overworld")) return;
        copy = RealStores.copy("minecraft/overworld");
        store = new LodStore(copy);
    }

    @AfterAll
    static void close() throws Exception {
        if (store != null) store.close();
        RealStores.delete(copy);
    }

    // ------------------------------------------------------------------------------------------------ table + guard maths

    @Test
    void sharesLodRow() {
        long cap16 = MemoryBudget.autoCap(16 * GiB), cap8 = MemoryBudget.autoCap(8 * GiB);
        assertTrue(Owner.LOD.elastic, "LOD is the elastic owner");
        for (Owner o : Owner.values()) if (o != Owner.LOD) assertFalse(o.elastic, o + " is not elastic");
        assertEquals("iroh-lod", Owner.LOD.id);
        assertEquals(0.35, Owner.LOD.fraction, 1e-9, "default share 35% (VISTA-IN-IROH 2.7)");
        assertEquals((long) (cap16 * 0.35), Owner.LOD.ceiling(cap16), "16 GiB card: 35% of the 6 GiB cap");
        assertEquals((long) (cap8 * 0.35), Owner.LOD.ceiling(cap8));
        assertEquals(0, Owner.LOD.ceiling(0), "unknown cap: refuse, never guess");
        // the non-elastic owners that can be live together still stay under the WARN line; the LOD is left out on purpose
        long nonElastic = MemoryShares.worstCaseOptional(cap16, false);
        assertTrue(nonElastic <= (long) (cap16 * MemoryShares.OPTIONAL_LIMIT) + 1, "api-4 + pack + FSR under 85%");
        assertTrue(nonElastic + Owner.LOD.ceiling(cap16) > (long) (cap16 * MemoryShares.OPTIONAL_LIMIT),
                "with the LOD at its full ceiling the sum passes 85%: which is why the LOD must be elastic (sheds first)");
        // the property clamp
        String old = System.getProperty("iroh.lod.share");
        try {
            System.setProperty("iroh.lod.share", "0.9");
            assertEquals(0.60, MemoryShares.lodFraction(), 1e-9);
            System.setProperty("iroh.lod.share", "nonsense");
            assertEquals(0.35, MemoryShares.lodFraction(), 1e-9);
            System.setProperty("iroh.lod.share", "0.01");
            assertEquals(0.05, MemoryShares.lodFraction(), 1e-9);
        } finally {
            if (old == null) System.clearProperty("iroh.lod.share");
            else System.setProperty("iroh.lod.share", old);
        }
        // an LOD account refuses at its ceiling and at the guard's total, like every other owner
        long[] cap = {cap16};
        boolean[] ok = {true};
        MemoryShares.Account lod = new MemoryShares.Account(Owner.LOD, () -> cap[0], b -> ok[0]);
        assertTrue(lod.reserve(2000 * MiB));
        assertFalse(lod.reserve(256 * MiB), "2000 + 256 MiB passes the 2150 MiB share");
        ok[0] = false;
        assertFalse(lod.reserve(16 * MiB), "the guard's total check");
        assertEquals(2000 * MiB, lod.held());
    }

    @Test
    void guardExcess() {
        MemoryBudget b = new MemoryBudget(0);
        b.sample(16 * GiB, 0, 0, 3 * GiB); // cap 6 GiB, 50%
        assertEquals(0, MemoryGuard.excess(b, 0), "under the WARN line: nothing to shed");
        b.sample(16 * GiB, 0, 0, (long) (5.4 * GiB)); // 90%
        assertEquals((long) (5.4 * GiB) - (long) (6 * GiB * MemoryGuard.RELIEF_FRACTION), MemoryGuard.excess(b, 0), "WARN: back to 80%");
        b.sample(16 * GiB, 0, 0, 4 * GiB); // 66%: fine, but a 1.5 GiB optional request was refused
        assertEquals(4 * GiB + (long) (1.5 * GiB) - (long) (6 * GiB * 0.8), MemoryGuard.excess(b, (long) (1.5 * GiB)), "room for a refused request");
        assertEquals(0, MemoryGuard.excess(b, 256 * MiB), "a request that fits under 80% asks for nothing");
        // driver budget drop: the cap follows the driver's headroom, the same usage is now over the WARN line
        b.sample(16 * GiB, 10 * GiB, (long) (8.3 * GiB), 4 * GiB);
        assertTrue(b.cap() < 6 * GiB && MemoryGuard.excess(b, 0) > 0, "driver budget drop -> pressure (cap " + (b.cap() >> 20) + " MiB)");
        b.outOfMemory();
        assertEquals(0, MemoryGuard.excess(b, GiB), "after an out-of-memory the world is closing: no pressure calls");
    }

    @Test
    void limitTerms() {
        ResidencyBudget rb = new ResidencyBudget();
        long cap = 6 * GiB;
        assertEquals(Owner.LOD.ceiling(cap), rb.limit(cap, 0, 0, 0, 0), "auto = the share");
        assertEquals(1024 * MiB, rb.limit(cap, 0, 0, 1024, 0), "lod.budgetMiB caps it further");
        assertEquals(500 * MiB, rb.limit(cap, 14 * GiB, 13 * GiB, 0, 500 * MiB), "driver headroom 1 GiB - 1.5 GiB reserve: no growth past what it holds");
        assertEquals(500 * MiB + 2 * GiB - MemoryBudget.DESKTOP_RESERVE, rb.limit(cap, 14 * GiB, 12 * GiB, 0, 500 * MiB), "headroom term");
        long e = rb.pressure(300 * MiB, 1000 * MiB, 0);
        assertEquals(700 * MiB, e);
        assertEquals(700 * MiB, rb.limit(cap, 0, 0, 0, 1000 * MiB), "elastic limit after pressure");
        assertEquals(ResidencyBudget.FLOOR, rb.pressure(5 * GiB, 700 * MiB, 1000), "never below the floor");
        rb.relax(5_000);
        assertEquals(ResidencyBudget.FLOOR, rb.elastic(), "no relax within 10 s of the last pressure");
        rb.relax(11_001);
        assertEquals(ResidencyBudget.FLOOR + 64 * MiB, rb.elastic(), "first relax step: + max(25%, 64 MiB)");
        rb.relax(12_000);
        assertEquals(ResidencyBudget.FLOOR + 64 * MiB, rb.elastic(), "steps are 5 s apart");
        for (long t = 16_001; rb.shrunk() && t < 1_000_000; t += 5_000) rb.relax(t);
        assertFalse(rb.shrunk(), "relaxes back to no elastic limit");
    }

    @Test
    void ladder() {
        StringBuilder why = new StringBuilder();
        List<String> tried = new ArrayList<>();
        ResidencyBudget.Rung r = ResidencyBudget.pick(ResidencyBudget.LADDER, 700 * MiB, 32 * MiB, x -> x.quadBytes(), x -> {
            tried.add(x.name());
            return !x.name().equals("medium"); // the device refuses medium's objects
        }, why);
        assertEquals("small", r.name(), "full/large over the limit, medium refused by the device -> small (" + why + ")");
        assertEquals(List.of("medium", "small"), tried, "rungs over the limit are not even tried");
        assertNull(ResidencyBudget.pick(ResidencyBudget.LADDER, 32 * MiB, 32 * MiB, x -> x.quadBytes(), x -> true, new StringBuilder()), "nothing fits 32 MiB");
    }

    // ------------------------------------------------------------------------------------------------ client on a real store

    /** A client on the real store with chunks as plain objects and the LOD account against {@code mb}. */
    static final class Rig {
        final MemoryBudget mb = new MemoryBudget(0);
        long base; // device memory of everything else in Iroh
        final MemoryShares.Account account;
        final List<SectionKey> evictedOrder = new ArrayList<>();
        final LodClient c;
        int userMiB;
        long now;

        Rig(long base, long chunk, boolean guard) {
            this.base = base;
            sample();
            account = new MemoryShares.Account(Owner.LOD, mb::cap, b -> mb.allow(b, false));
            ResidencyHeap heap = new ResidencyHeap(chunk, 256, 2, new ResidencySimTest.ObjectBacking(), new ResidencyHeap.Gate() {
                @Override public boolean reserve(long b) { return account.reserve(b); }
                @Override public void release(long b) { account.release(b); }
            });
            LodClient.Sink sink = new LodClient.Sink() {
                @Override public void upload(ResidencySlices.Slice s, ResidencyHeap.Span sp) {}
                @Override public void evict(SectionKey k, ResidencyHeap.Span sp) { evictedOrder.add(k); }
                @Override public long fixedBytes() { return 0; }
            };
            c = new LodClient(store, new ResidencySlices(ByteBuffer.allocateDirect(64 << 20)), heap, new ResidencyBudget(), sink, mb, () -> userMiB, 2, false, guard);
        }

        /** A guard sample: 16 GiB heap, no driver numbers, usage = everything else + what the LOD holds now. */
        void sample() {
            long held = c == null ? 0 : c.held();
            mb.sample(16 * GiB, 0, 0, base + held);
        }

        void settle(double x, double z) {
            c.residency.camX = x;
            c.residency.camZ = z;
            c.residency.levels = c.effective(LV);
            for (int f = 0; f < 4000; f++) {
                now += 16;
                if (f == 0 || c.residency.candidates > 0 || c.residency.replan) c.residency.plan(c.effective(LV));
                c.frame(x, z, c.effective(LV), Long.MAX_VALUE, now);
                sample(); // stricter than the game's once a second: the account's total check sees every chunk
                if (f > 3 && c.residency.candidates == 0 && !c.residency.replan && c.residency.ready.isEmpty()) break;
            }
            for (int f = 0; f < 4; f++) c.frame(x, z, c.effective(LV), Long.MAX_VALUE, now += 16); // spans past the reuse delay, empty chunks freed
            sample();
        }
    }

    /** Farthest reach of what is resident: the largest far-edge distance of any held section from the camera. */
    static double horizon(LodClient c, double x, double z) {
        double h = 0;
        for (SectionKey k : c.heap.placements().keySet()) h = Math.max(h, Residency.range(k, x, z)[1]);
        return h;
    }

    /** The pre-RQ-VL5-a behaviour (step 1 off): the same modest shed removes the far rings and the horizon collapses. */
    @Test
    void withoutWindowStepTheHorizonCollapses() {
        Assumptions.assumeTrue(store != null, "no store copy");
        Rig rig = new Rig(4100 * MiB, 32 * MiB, true);
        try {
            rig.c.windowStep = false;
            rig.settle(0, 0);
            double horizon0 = horizon(rig.c, 0, 0);
            MemoryGuard.dispatchPressure(rig.mb);
            rig.settle(0, 0);
            double horizon1 = horizon(rig.c, 0, 0);
            System.out.println("RQ-VL5-a baseline (step off): horizon " + (int) horizon0 + " -> " + (int) horizon1);
            assertTrue(horizon1 < horizon0 * 0.5, "old behaviour: the horizon collapses (" + (int) horizon1 + ")");
        } finally {
            rig.c.close();
        }
    }

    /** RQ-VL5-a (owner option A): a modest shed halves the full-detail window and keeps the horizon; a huge one still evicts farthest. */
    @Test
    void pressureKeepsHorizonThenFallsBackToFarthest() {
        Assumptions.assumeTrue(store != null, "no store copy");
        Rig rig = new Rig(4100 * MiB, 32 * MiB, true);
        try {
            rig.settle(0, 0);
            long held0 = rig.c.held();
            double horizon0 = horizon(rig.c, 0, 0);
            assertEquals(MemoryBudget.State.WARN, rig.mb.state(), "Iroh at " + rig.mb.summary());
            assertTrue(horizon0 > 3000, "the full set reaches the horizon (" + (int) horizon0 + ")");

            long excess = MemoryGuard.dispatchPressure(rig.mb);
            rig.settle(0, 0);
            long held1 = rig.c.held();
            double horizon1 = horizon(rig.c, 0, 0);
            System.out.println("RQ-VL5-a: shed " + ((held0 - held1) >> 20) + " MiB of " + (excess >> 20) + " asked; horizon " + (int) horizon0 + " -> "
                    + (int) horizon1 + " | " + rig.c.stats());
            assertTrue(held0 - held1 >= excess - rig.c.heap.chunkBytes, "shed what was asked (to within a chunk)");
            assertTrue(horizon1 >= horizon0 * 0.95, "the horizon stays (" + (int) horizon1 + " of " + (int) horizon0 + " blocks)");
            assertEquals(4096, rig.c.effective(LV).distance(), "the planner's horizon distance is unchanged");
            assertEquals(2, rig.c.detailDiv(), "step 1: the full-detail window is halved");
            

            // step 2: a shed far beyond what the halved window frees evicts coarsest / farthest as before
            rig.now += LodClient.SHED_COOLDOWN_MS + 1;
            rig.c.requestShed(rig.c.held() - 100 * MiB);
            rig.settle(0, 0);
            double horizon2 = horizon(rig.c, 0, 0);
            System.out.println("RQ-VL5-a: after a huge shed: held " + (rig.c.held() >> 20) + " MiB, horizon " + (int) horizon2 + " | " + rig.c.stats());
            assertTrue(horizon2 < horizon1, "farthest eviction still happens when the window step is not enough");
            assertTrue(rig.c.held() <= 200 * MiB, "held " + (rig.c.held() >> 20));

            // pressure clears: the elastic limit relaxes and the full window comes back (no flapping before that)
            long t = rig.now;
            for (int i = 0; i < 4000 && rig.c.detailDiv() != 1; i++) {
                rig.mb.sample(16 * GiB, 0, 0, 1 * GiB + rig.c.held()); // plenty of room: no pressure
                rig.c.frame(0, 0, rig.c.effective(LV), Long.MAX_VALUE, t += 1000);
                if (i < 5) assertEquals(2, rig.c.detailDiv(), "not restored straight after the pressure");
                
            }
            
            assertEquals(1, rig.c.detailDiv(), "full-detail window restored once the pressure cleared");
            assertFalse(rig.c.budget.shrunk());
        } finally {
            rig.c.close();
        }
    }

    @Test
    void pressureShedsBeforeRefusal() {
        Assumptions.assumeTrue(store != null, "no store copy");
        Rig rig = new Rig(4100 * MiB, 32 * MiB, true);
        try {
            rig.settle(0, 0);
            long held0 = rig.c.held();
            Set<SectionKey> before = new HashSet<>(rig.c.heap.placements().keySet());
            System.out.println("loaded: " + rig.c.stats() + " | guard " + rig.mb.summary());
            assertTrue(held0 > 512 * MiB, "the stand set needs real memory");
            assertEquals(MemoryBudget.State.WARN, rig.mb.state(), "Iroh at " + rig.mb.summary());

            // another optional owner (shader pack images) wants 900 MiB: at this moment the guard's total would refuse it
            assertFalse(rig.mb.allow(900 * MiB, false), "without the LOD giving way a 900 MiB request is refused");
            MemoryShares.Account pack = new MemoryShares.Account(Owner.PACK, rig.mb::cap, b -> {
                boolean ok = rig.mb.allow(b, false);
                if (!ok) MemoryGuard.requestRoom(b); // what MemoryGuard.allowOptional does
                return ok;
            });

            // the guard's once-a-second pressure call (WARN line) reaches the client through its listener, BEFORE anyone asks
            long excess = MemoryGuard.dispatchPressure(rig.mb);
            assertTrue(excess > 0 && excess < held0, "WARN: a partial shed is asked for (" + (excess >> 20) + " MiB)");
            rig.settle(0, 0);
            long held1 = rig.c.held();
            List<SectionKey> shed = new ArrayList<>(rig.c.lastShed);
            System.out.println("after pressure (excess " + (excess >> 20) + " MiB): " + rig.c.stats() + " | guard " + rig.mb.summary());
            assertTrue(held1 <= rig.c.budget.elastic(), "held " + (held1 >> 20) + " <= elastic " + (rig.c.budget.elastic() >> 20));
            assertTrue(held0 - held1 >= excess - rig.c.heap.chunkBytes, "shed what the guard asked for (to within one chunk): "
                    + ((held0 - held1) >> 20) + " MiB of " + (excess >> 20));
            assertTrue(held0 - held1 <= excess + 6 * rig.c.heap.chunkBytes, "and not much more: " + ((held0 - held1) >> 20) + " MiB");
            assertEquals(MemoryBudget.State.OK, rig.mb.state(), "guard back under the WARN line: " + rig.mb.summary());
            assertTrue(pack.reserve(900 * MiB), "the same 900 MiB request now fits: eviction before refusal (" + pack.lastRefusal() + ")");
            rig.base += 900 * MiB; // the pack's images exist now
            rig.sample();

            // RQ-VL5-a: step 1 (halved full-detail window) did the shedding; the coarsest/farthest prefix rule is checked in
            // pressureKeepsHorizonThenFallsBackToFarthest. Here: the horizon stays and the high chunks are gone.
            Set<SectionKey> after = new HashSet<>(rig.c.heap.placements().keySet());
            System.out.println("window step " + rig.c.detailDiv() + "; " + before.size() + " -> " + after.size() + " sections; relocated " + rig.c.relocated
                    + "; chunks " + rig.c.heap.liveChunks() + "; caps" + capLine(rig.c.residency));
            assertEquals(2, rig.c.detailDiv());
            assertTrue(rig.c.heap.liveChunks() * rig.c.heap.chunkBytes <= rig.c.budget.elastic(), "the high chunks were freed");

            // a request the guard refuses: it asks for room, the next pressure call frees it from the LOD, the retry fits
            assertFalse(pack.reserve(600 * MiB), "600 MiB more is refused now (" + rig.mb.summary() + ")");
            // a pressure call inside the cool-down after a shed is ignored (the guard has not seen the frees yet)
            long sheds = rig.c.sheds;
            rig.c.requestShed(256 * MiB);
            rig.c.frame(0, 0, rig.c.effective(LV), 0, rig.c.lastShedAt() + LodClient.SHED_COOLDOWN_MS - 100);
            assertEquals(sheds, rig.c.sheds, "no second shed within " + LodClient.SHED_COOLDOWN_MS + " ms");
            rig.now = Math.max(rig.now, rig.c.lastShedAt()) + LodClient.SHED_COOLDOWN_MS;
            long excess2 = MemoryGuard.dispatchPressure(rig.mb);
            rig.settle(0, 0);
            System.out.println("after a refused 600 MiB (excess " + (excess2 >> 20) + "): " + rig.c.stats() + " | guard " + rig.mb.summary());
            assertTrue(pack.reserve(600 * MiB) || rig.c.held() <= ResidencyBudget.FLOOR + rig.c.heap.chunkBytes,
                    "the retry fits, or the LOD is down to its floor (" + pack.lastRefusal() + ")");
            rig.base += pack.held() > 900 * MiB ? 600 * MiB : 0;
            after = new HashSet<>(rig.c.heap.placements().keySet());

            // staying put does not bring them back while the pressure is recent
            rig.settle(0, 0);
            assertEquals(after, new HashSet<>(rig.c.heap.placements().keySet()), "capped: the planner does not reload them");

            // the pack frees again, the guard stays calm: the elastic limit relaxes and the LOD fills back up
            rig.base -= pack.held();
            pack.release(pack.held());
            for (int i = 0; i < 200 && rig.c.budget.shrunk(); i++) rig.c.frame(0, 0, rig.c.effective(LV), 0, rig.now += 5_001);
            assertFalse(rig.c.budget.shrunk(), "elastic limit gone after a quiet period");
            rig.settle(400, 0); // a camera move past KEEP resets the planner caps (Vista's rule)
            rig.settle(0, 0);
            System.out.println("relaxed: " + rig.c.stats());
            assertTrue(rig.c.held() >= held0 - 4 * rig.c.heap.chunkBytes, "the LOD fills back up (" + (rig.c.held() >> 20) + " of " + (held0 >> 20) + " MiB)");
        } finally {
            rig.c.close();
        }
        assertEquals(0, rig.account.held(), "close empties the LOD account");
    }

    static int cmp(double[] a, double[] b) {
        return a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]);
    }

    static double[] max(double[] a, double[] b) {
        return cmp(a, b) >= 0 ? a : b;
    }

    static double[] min(double[] a, double[] b) {
        return cmp(a, b) <= 0 ? a : b;
    }

    static String capLine(Residency r) {
        StringBuilder b = new StringBuilder();
        for (int l = 4; l >= 0; l--) {
            double v = r.capOf(l);
            b.append(" L").append(l).append('=').append(v == Double.MAX_VALUE ? "-" : String.valueOf((int) v));
        }
        return b.toString();
    }

    @Test
    void userBudgetLoweredMidSession() {
        Assumptions.assumeTrue(store != null, "no store copy");
        Rig rig = new Rig(1 * GiB, 32 * MiB, false);
        try {
            rig.settle(0, 0);
            long held0 = rig.c.held();
            rig.userMiB = 512;
            rig.settle(0, 0);
            System.out.println("lod.budgetMiB 0 -> 512: " + (held0 >> 20) + " -> " + (rig.c.held() >> 20) + " MiB; " + rig.c.stats());
            assertTrue(rig.c.held() <= 512 * MiB, "held within the new user budget");
            assertTrue(rig.c.dropped + rig.c.shedEvicted > 0);
        } finally {
            rig.c.close();
        }
    }

    @Test
    void noRoomDropsAndCaps() {
        Assumptions.assumeTrue(store != null, "no store copy");
        // Iroh is nearly at its cap from the start: the LOD gets what fits, drops the rest and caps the planner (no thrash)
        Rig rig = new Rig(5700 * MiB, 32 * MiB, false);
        try {
            rig.settle(0, 0);
            rig.settle(0, 0);
            long dropped = rig.c.dropped;
            rig.settle(0, 0);
            System.out.println("near the cap: " + rig.c.stats() + " | " + rig.mb.summary() + " | caps" + capLine(rig.c.residency));
            assertTrue(dropped > 0, "some sections dropped");
            assertEquals(dropped, rig.c.dropped, "converged: nothing is read and dropped again while standing still");
            assertTrue(rig.c.held() + 5700 * MiB <= rig.mb.cap(), "never past Iroh's cap");
        } finally {
            rig.c.close();
        }
    }
}
