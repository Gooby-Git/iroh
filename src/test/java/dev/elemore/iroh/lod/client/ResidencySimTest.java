// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VL-5 residency simulator over a REAL store copy (owner's test world 5): the new zero-copy {@link Residency} and Vista's
 * Residency ({@link VistaResidencyRef}, the oracle) plan the same camera paths (stand, glide, teleport, dimension change)
 * and must reach identical resident sets and identical wanted sets at every step; every slice's bytes must equal the
 * packed bytes Vista's path returns as a byte[]. A small ring variant proves the ring-full / wrap / pending paths
 * converge to the same sets.
 */
class ResidencySimTest {
    static Path overworld, threshold;
    static LodStore ow, th;
    static final Levels LV = Levels.of(4096, 12 * 16, 800, 10); // pack values (distance bounded to the clone's 4096)

    @BeforeAll
    static void open() throws Exception {
        Assumptions.assumeTrue(RealStores.available("minecraft/overworld"), "no store copy under " + RealStores.ROOT + " (VL-2 lod-world-check.sh makes it)");
        overworld = RealStores.copy("minecraft/overworld");
        ow = new LodStore(overworld);
        if (RealStores.available("citadels/threshold")) {
            threshold = RealStores.copy("citadels/threshold");
            th = new LodStore(threshold);
        }
        System.out.println("store native: " + ow.isNative());
        if (Boolean.getBoolean("iroh.lod.nativeRequired")) assertTrue(ow.isNative(), "native store required");
    }

    @AfterAll
    static void close() throws Exception {
        if (ow != null) ow.close();
        if (th != null) th.close();
        RealStores.delete(overworld);
        RealStores.delete(threshold);
    }

    /** Both planners side by side on one store. */
    static final class Pair {
        final LodStore store;
        final ResidencySlices slices;
        final Residency mine;
        final VistaResidencyRef ref;
        long contentChecks, contentMismatches, fallbackSeen;

        Pair(LodStore store, int ringBytes) {
            this.store = store;
            this.slices = new ResidencySlices(ByteBuffer.allocateDirect(ringBytes));
            this.mine = new Residency(store, slices, java.util.concurrent.ConcurrentHashMap.newKeySet());
            this.ref = new VistaResidencyRef(store, java.util.concurrent.ConcurrentHashMap.newKeySet());
        }

        /** Plans and drains both until neither has anything pending; asserts identical sets. Returns the resident count. */
        int settle(String what, double x, double z, Levels lv, boolean checkBytes) {
            mine.camX = ref.camX = x;
            mine.camZ = ref.camZ = z;
            Map<SectionKey, byte[]> refBytes = new HashMap<>();
            for (int i = 0; ; i++) {
                assertTrue(i < 2000, what + ": did not settle");
                ref.plan(lv);
                for (VistaResidencyRef.Loaded l; (l = ref.ready.poll()) != null; ) {
                    ref.readyBytes.addAndGet(-l.packed().length);
                    if (checkBytes) refBytes.put(l.key(), l.packed());
                }
                ref.evict.clear();
                if (ref.candidates == 0) break;
            }
            for (int i = 0; ; i++) {
                assertTrue(i < 2000, what + ": new residency did not settle");
                mine.plan(lv);
                for (ResidencySlices.Slice s; (s = mine.ready.poll()) != null; ) {
                    if (checkBytes && refBytes.containsKey(s.key)) {
                        contentChecks++;
                        byte[] want = refBytes.get(s.key);
                        ByteBuffer got = slices.memory().duplicate().position(s.offset).limit(s.offset + s.length).slice();
                        if (want.length != s.length || !got.equals(ByteBuffer.wrap(want))) contentMismatches++;
                    }
                    slices.release(s);
                }
                mine.evict.clear();
                if (mine.candidates == 0 && mine.ready.isEmpty()) break;
            }
            assertEquals(0, slices.used(), what + ": every slice released");
            // LOD-GAPS: Iroh also loads fallback columns (a drawn column with nothing of its own level stored gets the
            // nearest level that has terrain there); every other section is Vista's set exactly
            Set<SectionKey> a = new HashSet<>(mine.known), b = new HashSet<>(ref.known);
            Set<SectionKey> extra = new HashSet<>(a);
            extra.removeAll(b);
            // a fallback section of an earlier plan stays while inside its own level's keep band (Vista's eviction rule)
            for (SectionKey k : extra) {
                double[] r = Residency.range(k, x, z);
                boolean kept = k.level() < lv.count() && r[1] >= lv.loadFrom(k.level()) - Levels.KEEP && r[0] <= lv.loadTo(k.level()) + Levels.KEEP;
                assertTrue(mine.fallback.contains(k) || kept, what + ": " + k + " is loaded only by Iroh and is no fallback section");
            }
            a.removeAll(extra);
            fallbackSeen += extra.size();
            if (!a.equals(b)) {
                Set<SectionKey> onlyMine = new HashSet<>(a), onlyRef = new HashSet<>(b);
                onlyMine.removeAll(b);
                onlyRef.removeAll(a);
                fail(what + ": resident sets differ: " + a.size() + " vs Vista " + b.size() + ", only new " + first(onlyMine) + ", only Vista " + first(onlyRef));
            }
            Set<SectionKey> wantedMine = new HashSet<>(mine.lastWanted);
            wantedMine.removeAll(mine.fallback);
            assertEquals(new HashSet<>(ref.lastWanted), wantedMine, what + ": wanted sets differ (fallback sections aside)");
            assertEquals(0, contentMismatches, what + ": slice bytes differ from Vista's byte[]");
            return a.size();
        }

        static String first(Set<SectionKey> s) {
            return s.stream().limit(3).toList() + (s.size() > 3 ? " (+" + (s.size() - 3) + ")" : "");
        }
    }

    @Test
    void standGlideTeleport() {
        Pair p = new Pair(ow, 64 << 20);
        int stand = p.settle("stand (0,0)", 0, 0, LV, true);
        System.out.println("stand: " + stand + " resident, " + p.contentChecks + " slices byte-identical to Vista's byte[], " + p.fallbackSeen + " fallback sections (LOD-GAPS)");
        assertTrue(stand > 1000, "the store copy should hold thousands of sections around spawn, got " + stand);
        assertTrue(p.contentChecks >= stand, "every section's bytes checked");
        int steps = 0, minR = Integer.MAX_VALUE, maxR = 0;
        for (int x = -2048; x <= 2048; x += 128, steps++) {
            int n = p.settle("glide x=" + x, x, 300, LV, false);
            minR = Math.min(minR, n);
            maxR = Math.max(maxR, n);
        }
        System.out.println("glide: " + steps + " steps identical, resident " + minR + ".." + maxR);
        int far = p.settle("teleport (40000,-40000)", 40000, -40000, LV, false);
        int back = p.settle("teleport back (0,0)", 0, 0, LV, true);
        System.out.println("teleport: far " + far + ", back " + back + " (stand was " + stand + ")");
        assertEquals(stand, back, "teleport back = the stand set");
        assertTrue(far < stand / 10, "far away holds (almost) nothing");
        // other level windows: full pack distance and a short one
        int pack = p.settle("stand at the pack's 12288", 0, 0, Levels.of(12288, 192, 800, 10), false);
        int small = p.settle("stand at 1024", 0, 0, Levels.of(1024, 192, 800, 0), false);
        System.out.println("levels: 12288 -> " + pack + ", 1024 -> " + small);
    }

    @Test
    void smallRingSameSets() {
        // a 1 MiB ring (5 max-size sections): ring-full, end-of-ring skips and pending candidates on every plan
        Pair p = new Pair(ow, 1 << 20);
        int n = 0;
        for (int x = -512; x <= 512; x += 256) n = p.settle("small ring x=" + x, x, -200, LV, true);
        System.out.println("small ring: identical sets, last " + n + " resident, " + p.slices.endSkips() + " end-of-ring skips, "
                + p.mine.ringFull + " ring-full reads, " + p.contentChecks + " byte checks, " + p.slices.stats());
        assertTrue(p.slices.endSkips() > 0, "the ring wrapped");
        assertTrue(p.mine.ringFull > 0 || p.mine.candidates == 0, "ring-full path seen");
    }

    @Test
    void dimensionChange() {
        Assumptions.assumeTrue(th != null, "no citadels/threshold copy");
        // overworld client with a heap and the guard budget, then a dimension change: close it, open one on the other store
        dev.elemore.iroh.memory.MemoryBudget mb = new dev.elemore.iroh.memory.MemoryBudget(0);
        mb.sample(16L << 30, 14L << 30, 2L << 30, 1L << 30);
        long[] gateHeld = {0};
        ResidencyHeap.Gate gate = new ResidencyHeap.Gate() {
            @Override public boolean reserve(long b) { gateHeld[0] += b; return true; }
            @Override public void release(long b) { gateHeld[0] -= b; }
        };
        int[] sinkLive = {0};
        LodClient.Sink sink = new LodClient.Sink() {
            @Override public void upload(ResidencySlices.Slice s, ResidencyHeap.Span sp) { if (!s.update) sinkLive[0]++; }
            @Override public void evict(SectionKey k, ResidencyHeap.Span sp) { sinkLive[0]--; }
            @Override public long fixedBytes() { return 0; }
        };
        ResidencyHeap heap = new ResidencyHeap(32L << 20, 64, 2, new ObjectBacking(), gate);
        LodClient c = new LodClient(ow, new ResidencySlices(ByteBuffer.allocateDirect(64 << 20)), heap, new ResidencyBudget(), sink, mb, () -> 0, 2, false, false);
        Pair refOw = new Pair(ow, 64 << 20);
        int want = refOw.settle("overworld reference", 0, 0, LV, false);
        for (int f = 0; f < 400 && (f < 3 || c.residency.candidates > 0 || !c.residency.ready.isEmpty()); f++) {
            c.residency.camX = 0;
            c.residency.camZ = 0;
            c.residency.levels = LV;
            c.residency.plan(LV);
            c.frame(0, 0, LV, Long.MAX_VALUE, f * 16L);
        }
        Set<SectionKey> held = new HashSet<>(heap.placements().keySet());
        int all = held.size();
        held.removeAll(c.residency.fallback); // LOD-GAPS: plus the fallback columns
        assertEquals(new HashSet<>(refOw.ref.known), held, "client resident = Vista's set (fallback sections aside)");
        assertEquals(want + (all - held.size()), sinkLive[0], "the renderer saw every section once");
        System.out.println("overworld client: " + c.stats());
        c.close();
        assertEquals(0, heap.heldBytes(), "dimension change: every chunk freed");
        assertEquals(0, gateHeld[0], "dimension change: the LOD account is empty");
        assertEquals(0, c.slices.used(), "dimension change: every slice released");
        assertEquals(0, sinkLive[0], "dimension change: the renderer was told about every section");
        Pair p = new Pair(th, 64 << 20);
        int n = p.settle("threshold (0,0)", 0, 0, LV, true);
        System.out.println("dimension change: overworld " + want + " sections freed, threshold " + n + " resident, identical to Vista");
    }

    /** Chunks as plain objects (pure-Java tests). */
    static final class ObjectBacking implements ResidencyHeap.Backing {
        int live;

        @Override public Object create(int index, long bytes) {
            live++;
            return new Object();
        }

        @Override public void free(Object chunk) {
            live--;
        }
    }
}
