// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.gaps;

import dev.elemore.iroh.lod.client.*;
import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.render.LevelChoice;
import dev.elemore.iroh.lod.render.LodColumns;
import dev.elemore.iroh.lod.render.LodRenderer;
import dev.elemore.iroh.lod.render.LodSlots;
import dev.elemore.iroh.lod.seed.SeedLods;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryBudget;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LOD-GAPS: the Distant Terrain coverage invariant. Real store (native libiroh_lod or the Java store) in a temp dir, the
 * real Residency + LodClient + LodSlots + LodColumns driven in the game's frame order, and LevelChoice (the CPU twin of
 * cull.comp + lod.fsh's level test). Every column inside the LOD distance must be drawn by exactly one level or by near
 * terrain, after a bounded settling time and, while a runtime settings change settles, at every checked frame.
 * On fbef1718 (before LOD-GAPS) every scenario failed on both backends; the output is in knowledge/vista.md (LOD-GAPS).
 */
class LodGapsTest {
    static final int Y_AIR = 9, Y_TOP = 8, Y_LOW = 7;
    /** The camera (blocks); the glide moves it, every rig starts at (8, 8). Tests in this class run one at a time. */
    static double camX = 8, camZ = 8;

    /** One Distant Terrain configuration (the options screen) plus the renderer's rung (detailDiv, levels). */
    record Settings(int distance, int detail, int blend, int rdChunks, int rungDiv, int rungLevels, int pressure) {
        Settings(int distance, int detail, int blend, int rdChunks, int rungDiv, int rungLevels) {
            this(distance, detail, blend, rdChunks, rungDiv, rungLevels, 1);
        }
        Levels base() { return Levels.of(distance, rdChunks * 16, detail, blend); }
        @Override public String toString() {
            return "d" + distance + "/det" + detail + "/b" + blend + "/rd" + rdChunks + (rungDiv > 1 || rungLevels < 5 ? "/rung(div" + rungDiv + ",lv" + rungLevels + ")" : "")
                    + (pressure > 1 ? "/pressure" + pressure : "");
        }
    }

    // ---------------------------------------------------------------------------------------------- production functions

    /** The windows drawn (LodRenderer.effective: Levels.drawn with the rung and the memory-pressure step). */
    static Levels drawn(Settings s) {
        return Levels.drawn(s.base(), s.rungDiv(), s.rungLevels(), s.pressure());
    }

    /** Where the seed generator fills for those windows (LodSession -> SeedLods.aim -> plan). */
    static Levels seedWindows(Settings s) {
        return SeedLods.loadWindows(drawn(s));
    }

    /**
     * Levels drawing point (px, pz): the level has a meshed section in the point's column (geometry), cull.comp keeps the
     * section (its window, or the LOD-GAPS fallback over an incomplete column), and lod.fsh's lodChoose picks that level.
     * Column states are what the GPU holds (LodColumns' pairs taken so far).
     */
    static int drawsAt(Rig r, Levels lv, double px, double pz, double d, float n) {
        int c = 0, wx = (int) Math.floor(px), wz = (int) Math.floor(pz);
        LevelChoice.States st = r.sink.columns::state;
        int chosen = LevelChoice.choose(lv, d, n, false, wx, wz, st, true);
        for (int l = 0; l < LodColumns.LEVELS; l++) { // levels past the windows' count may still draw old terrain as a fallback
            int span = 32 << l, sx = Math.floorDiv(wx, span), sz = Math.floorDiv(wz, span);
            if (r.sink.columns.meshedIn(l, sx, sz) <= 0) continue;
            double[] range = Residency.range(new SectionKey(l, sx, 0, sz), camX, camZ);
            boolean[] cull = LevelChoice.cull(lv, l, sx, sz, range[0], range[1], false, st, true);
            if ((cull[0] || cull[1]) && chosen == l) c++;
        }
        return c;
    }

    // ---------------------------------------------------------------------------------------------- rig

    static long col(int x, int z) {
        return (long) x << 32 | (z & 0xFFFFFFFFL);
    }

    /** The renderer side without a GPU: LodSlots + LodColumns exactly as LodRenderer drives them, meshing {@code jobs} slots a frame. */
    static final class Sink implements LodClient.Sink {
        final LodSlots slots;
        final LodColumns columns = new LodColumns();
        final int jobs;

        Sink(int maxSlots, int jobs) {
            slots = new LodSlots(maxSlots);
            slots.listener = columns;
            this.jobs = jobs;
        }

        @Override public boolean accepts(SectionKey k) { return slots.hasRoom(k); }

        @Override public void upload(ResidencySlices.Slice s, ResidencyHeap.Span sp) {
            if (slots.add(s.key, 0, s.update) != LodSlots.Result.OK) throw new IllegalStateException("no slot after accepts");
        }

        @Override public void evict(SectionKey k, ResidencyHeap.Span sp) { slots.evict(k); }

        @Override public long fixedBytes() { return 0; }

        @Override public void expectFrom(Residency.Expect e) { columns.expect = e; }

        @Override public void expectChanged(long column) { columns.expectChanged(column); }

        @Override public boolean replaced(SectionKey k, Levels lv, double x, double z) { return columns.replaced(k, lv, x, z); }

        void begin() { slots.beginFrame(); }

        /** LodRenderer.prepare (section writes, meshing) then render's applyCoverage (column words to the GPU). */
        void prepare() {
            slots.takeWritePairs();
            slots.takeJobs(jobs);
            slots.takeReleases(Integer.MAX_VALUE);
            columns.update();
            columns.takePairs(LodRenderer.COVERAGE_PAIRS);
        }
    }

    /** The seed generator: SeedLods.plan's column choice, {@code rate} columns a frame, nearest (in cells) first. */
    static final class Seed {
        final LodStore store;
        final int stone;
        final LongOpenHashSet[] done = new LongOpenHashSet[Section.MAX_LEVEL + 1];
        int rate = 400;
        long generated;

        Seed(LodStore store, int stone) {
            this.store = store;
            this.stone = stone;
            for (int i = 0; i < done.length; i++) done[i] = new LongOpenHashSet();
        }

        List<long[]> plan(Levels lv, double x, double z) {
            List<long[]> out = new ArrayList<>();
            for (int level = 0; level < lv.count(); level++) {
                int span = 32 << level;
                float from = lv.loadFrom(level), to = lv.loadTo(level);
                int x0 = (int) Math.floor((x - to) / span), x1 = (int) Math.floor((x + to) / span);
                int z0 = (int) Math.floor((z - to) / span), z1 = (int) Math.floor((z + to) / span);
                for (int cx = x0; cx <= x1; cx++)
                    for (int cz = z0; cz <= z1; cz++) {
                        if (done[level].contains(col(cx, cz))) continue;
                        double dx = Math.max(Math.max(cx * span - x, x - (cx + 1.0) * span), 0);
                        double dz = Math.max(Math.max(cz * span - z, z - (cz + 1.0) * span), 0);
                        double dmin = Math.sqrt(dx * dx + dz * dz);
                        double fx = Math.max(Math.abs(cx * span - x), Math.abs((cx + 1.0) * span - x));
                        double fz = Math.max(Math.abs(cz * span - z), Math.abs((cz + 1.0) * span - z));
                        if (dmin > to || Math.sqrt(fx * fx + fz * fz) < from) continue;
                        out.add(new long[]{(long) (dmin * 64 / span), level, cx, cz});
                    }
            }
            out.sort(Comparator.comparingLong(a -> a[0]));
            return out;
        }

        /** Generates up to {@code max} columns of the plan; returns how many were left. */
        int tick(Levels lv, int max) {
            List<long[]> p = plan(lv, camX, camZ);
            int n = Math.min(max, p.size());
            for (int i = 0; i < n; i++) column(store, stone, (int) p.get(i)[1], (int) p.get(i)[2], (int) p.get(i)[3], done);
            generated += n;
            return p.size() - n;
        }

        void fill(Levels lv) {
            while (tick(lv, 1 << 20) > 0) { }
        }
    }

    static void column(LodStore store, int stone, int level, int x, int z, LongOpenHashSet[] done) {
        if (done != null && !done[level].add(col(x, z))) return;
        store.put(new SectionKey(level, x, Y_AIR, z), Section.filled(Cell.OPEN_AIR));
        store.put(new SectionKey(level, x, Y_TOP, z), Section.filled(stone));
        store.put(new SectionKey(level, x, Y_LOW, z), Section.filled(stone));
    }

    /** Every level's columns out to {@code radius(level)}: a world that is stored everywhere the windows can reach. */
    static void fullWorld(LodStore store, int stone, int maxDistance, int maxEdge) {
        fullWorld(store, stone, maxDistance, maxEdge, 0);
    }

    static void fullWorld(LodStore store, int stone, int maxDistance, int maxEdge, int extra) {
        for (int level = 0; level <= Section.MAX_LEVEL; level++) {
            int span = 32 << level;
            double r = Math.min(maxDistance, (double) maxEdge * (1 << level)) + 2 * Levels.KEEP + 2 * span + extra;
            int n = (int) Math.ceil(r / span) + 1;
            for (int x = -n; x <= n; x++)
                for (int z = -n; z <= n; z++) {
                    double dx = Math.max(Math.max(x * span - camX, camX - (x + 1.0) * span), 0);
                    double dz = Math.max(Math.max(z * span - camZ, camZ - (z + 1.0) * span), 0);
                    if (Math.hypot(dx, dz) <= r) column(store, stone, level, x, z, null);
                }
        }
    }

    static final class Rig implements AutoCloseable {
        final Path dir;
        final LodStore store;
        final int stone;
        final Sink sink;
        final LodClient c;
        final MemoryBudget mb = new MemoryBudget(0);
        long now = 1_000_000;
        long frames;

        Rig(boolean nativeStore, int maxSlots, int jobs) throws Exception {
            camX = camZ = 8;
            dir = Files.createTempDirectory("iroh-lod-gaps");
            String old = System.getProperty("iroh.lod.nativeStore");
            System.setProperty("iroh.lod.nativeStore", Boolean.toString(nativeStore));
            try {
                store = new LodStore(dir);
            } finally {
                if (old == null) System.clearProperty("iroh.lod.nativeStore");
                else System.setProperty("iroh.lod.nativeStore", old);
            }
            assertEquals(nativeStore, store.isNative(), "backend");
            stone = store.blocks.idOf("minecraft:stone", BlockClass.SOLID);
            mb.sample(16L << 30, 14L << 30, 2L << 30, 1L << 30);
            sink = new Sink(maxSlots, jobs);
            ResidencyHeap heap = new ResidencyHeap(32L << 20, 64, 2, new ResidencyHeap.Backing() {
                @Override public Object create(int index, long bytes) { return new Object(); }
                @Override public void free(Object chunk) { }
            }, new ResidencyHeap.Gate() {
                @Override public boolean reserve(long b) { return true; }
                @Override public void release(long b) { }
            });
            c = new LodClient(store, new ResidencySlices(ByteBuffer.allocateDirect(32 << 20)), heap, new ResidencyBudget(), sink, mb,
                    () -> 0, 2, false, false);
        }

        /** One game frame: renderer.beginFrame, client.frame (uploads 6 MiB), renderer.prepare (meshing); the planner every 3rd frame. */
        void frame(Levels drawn) {
            now += 16;
            frames++;
            sink.begin();
            c.frame(camX, camZ, drawn, 6L << 20, now);
            sink.prepare();
            if (frames % 3 == 0) c.step(now);
        }

        boolean idle() {
            return c.residency.candidates == 0 && c.residency.ready.isEmpty() && c.residency.evict.isEmpty() && sink.slots.remeshQueued() == 0;
        }

        @Override
        public void close() throws Exception {
            c.close();
            store.close();
            try (var s = Files.walk(dir)) {
                for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(q);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------- the invariant

    static final float[] DITHER = {0.05f, 0.5f, 0.95f};

    /** Near terrain (Iroh's realCoverage with every chunk of the render distance square built). */
    static boolean near(double px, double pz, int rdChunks) {
        int cx = Math.floorDiv((int) Math.floor(px), 16), cz = Math.floorDiv((int) Math.floor(pz), 16);
        int ccx = Math.floorDiv((int) Math.floor(camX), 16), ccz = Math.floorDiv((int) Math.floor(camZ), 16);
        if (Math.abs(cx - ccx) > rdChunks || Math.abs(cz - ccz) > rdChunks) return false;
        double lx = cx * 16 - 1 - camX, hx = lx + 18, lz = cz * 16 - 1 - camZ, hz = lz + 18;
        double nx = Math.max(Math.max(lx, -hx), 0), nz = Math.max(Math.max(lz, -hz), 0);
        return nx * nx + nz * nz < (double) rdChunks * 16 * rdChunks * 16;
    }

    record Report(int points, int uncovered, int overlap, String rings) {
        boolean ok() { return uncovered == 0 && overlap == 0; }
        @Override public String toString() {
            return points + " points: " + uncovered + " uncovered, " + overlap + " drawn twice" + (rings.isEmpty() ? "" : "; uncovered by radius " + rings);
        }
    }

    /** Samples a grid inside {@code reach}: each point must be near terrain or drawn by exactly one level, for every dither value. */
    static Report check(Rig r, Levels lv, int rdChunks, double reach, int spacing) {
        int points = 0, unc = 0, over = 0;
        TreeMap<Integer, int[]> bins = new TreeMap<>();
        int n = (int) Math.ceil(reach / spacing);
        for (int i = -n; i <= n; i++)
            for (int j = -n; j <= n; j++) {
                double px = camX + i * spacing + 0.5, pz = camZ + j * spacing + 0.5;
                double d = Math.hypot(px - camX, pz - camZ);
                if (d > reach || near(px, pz, rdChunks)) continue;
                points++;
                int bin = (int) (d / 64) * 64;
                int[] b = bins.computeIfAbsent(bin, k -> new int[2]);
                b[0]++;
                boolean u = false;
                for (float dn : DITHER) {
                    int c = drawsAt(r, lv, px, pz, d, dn);
                    if (c == 0) u = true;
                    if (c > 1) over++;
                }
                if (u) {
                    unc++;
                    b[1]++;
                }
            }
        StringBuilder rings = new StringBuilder();
        for (var e : bins.entrySet())
            if (e.getValue()[1] > 0)
                rings.append(String.format("[%d-%d: %d/%d]", e.getKey(), e.getKey() + 64, e.getValue()[1], e.getValue()[0]));
        return new Report(points, unc, over, rings.toString());
    }

    /** Runs frames until the client is idle (bounded), checking continuity every 15 frames inside {@code keepReach}. */
    static int settle(Rig r, Settings s, Seed seed, double keepReach, List<String> breaks, String what) {
        Levels lv = drawn(s);
        int frame = 0, idleFor = 0;
        for (; frame < 3600 && idleFor < 30; frame++) {
            if (seed != null) seed.tick(seedWindows(s), seed.rate);
            r.frame(lv);
            if (keepReach > 0 && frame % 15 == 0) {
                Report c = check(r, lv, s.rdChunks(), keepReach, 48);
                if (c.uncovered() > 0 || c.overlap() > 0) breaks.add(what + " frame " + frame + ": " + c);
            }
            boolean seedIdle = seed == null || seed.plan(seedWindows(s), camX, camZ).isEmpty();
            idleFor = r.idle() && seedIdle ? idleFor + 1 : 0;
        }
        return frame;
    }

    static double reach(Levels lv) {
        return lv.distance() - 2;
    }

    // ---------------------------------------------------------------------------------------------- scenarios

    static boolean nativeAvailable() {
        return dev.elemore.iroh.lod.nat.LodNativeLoader.load();
    }

    static void backend(boolean nat) {
        if (nat) {
            if (Boolean.getBoolean("iroh.lod.nativeRequired")) assertTrue(nativeAvailable(), "libiroh_lod required");
            Assumptions.assumeTrue(nativeAvailable(), "no libiroh_lod (./gradlew lodNative)");
        }
    }

    static final Settings START = new Settings(4096, 800, 10, 12, 1, 5);

    static List<Settings> sequence(long seed, int n) {
        Random rnd = new Random(seed);
        int[] dist = {1024, 1536, 2048, 3072, 4096}, det = {256, 384, 512, 800, 1024}, blend = {0, 10, 48, 96}, rd = {4, 8, 12, 16};
        List<Settings> out = new ArrayList<>();
        Settings cur = START;
        for (int i = 0; i < n; i++) {
            switch (rnd.nextInt(5)) { // one option at a time, as the options screen changes them (or the memory guard)
                case 0 -> cur = new Settings(dist[rnd.nextInt(dist.length)], cur.detail(), cur.blend(), cur.rdChunks(), 1, 5);
                case 1 -> cur = new Settings(cur.distance(), det[rnd.nextInt(det.length)], cur.blend(), cur.rdChunks(), 1, 5);
                case 2 -> cur = new Settings(cur.distance(), cur.detail(), blend[rnd.nextInt(blend.length)], cur.rdChunks(), 1, 5);
                case 3 -> cur = new Settings(cur.distance(), cur.detail(), cur.blend(), rd[rnd.nextInt(rd.length)], 1, 5);
                default -> cur = new Settings(cur.distance(), cur.detail(), cur.blend(), cur.rdChunks(), 1, 5, cur.pressure() == 1 ? 2 : 1);
            }
            out.add(cur);
        }
        return out;
    }

    /** A world stored everywhere; random runtime setting changes: holes after settling, and holes during the change. */
    @ParameterizedTest(name = "native={0}")
    @ValueSource(booleans = {true, false})
    void settingChangesFullWorld(boolean nat) throws Exception {
        backend(nat);
        try (Rig r = new Rig(nat, 131072, 64)) {
            long t0 = System.nanoTime();
            fullWorld(r.store, r.stone, 4096, 1024);
            System.out.printf("full world stored in %d ms (native=%s)%n", (System.nanoTime() - t0) / 1_000_000, nat);
            List<String> fails = new ArrayList<>(), breaks = new ArrayList<>();
            settle(r, START, null, 0, breaks, "start");
            Report first = check(r, drawn(START), START.rdChunks(), reach(drawn(START)), 16);
            System.out.println("start " + START + ": " + first);
            if (!first.ok()) fails.add("start " + START + ": " + first);
            Settings prev = START;
            List<Settings> seq = new ArrayList<>(sequence(7, 12));
            seq.addAll(sequence(21, 12));
            for (Settings s : seq) {
                double keep = Math.min(reach(drawn(prev)), reach(drawn(s))) - 64;
                int frames = settle(r, s, null, keep, breaks, prev + " -> " + s);
                Report end = check(r, drawn(s), s.rdChunks(), reach(drawn(s)), 16);
                System.out.println(prev + " -> " + s + " settled in " + frames + " frames: " + end);
                if (!end.ok()) fails.add(prev + " -> " + s + " after settling: " + end);
                prev = s;
            }
            breaks.stream().limit(12).forEach(b -> System.out.println("  during change: " + b));
            System.out.println("frames with holes during a change: " + breaks.size());
            assertTrue(fails.isEmpty(), "holes after settling:\n" + String.join("\n", fails));
            assertTrue(breaks.isEmpty(), () -> breaks.size() + " checks during setting changes saw holes, first: " + breaks.get(0));
        }
    }

    /** A smaller rung (full-detail window halved, three levels) over seed-generated terrain: steady state must be whole. */
    @ParameterizedTest(name = "native={0}")
    @ValueSource(booleans = {true, false})
    void smallRungSeedWorld(boolean nat) throws Exception {
        backend(nat);
        try (Rig r = new Rig(nat, 131072, 64)) {
            Settings s = new Settings(4096, 800, 10, 12, 2, 3);
            Seed seed = new Seed(r.store, r.stone);
            seed.fill(seedWindows(s));
            List<String> breaks = new ArrayList<>();
            settle(r, s, seed, 0, breaks, "small rung");
            Report end = check(r, drawn(s), s.rdChunks(), reach(drawn(s)), 16);
            System.out.println("small rung " + s + " over seed terrain (" + seed.generated + " columns): " + end);
            assertTrue(end.ok(), "small rung over seed terrain: " + end);
        }
    }

    /** Seed terrain while settings change: after the generator and the client settle, no holes. */
    @ParameterizedTest(name = "native={0}")
    @ValueSource(booleans = {true, false})
    void settingChangesSeedWorld(boolean nat) throws Exception {
        backend(nat);
        try (Rig r = new Rig(nat, 131072, 64)) {
            Seed seed = new Seed(r.store, r.stone);
            seed.fill(seedWindows(START));
            List<String> fails = new ArrayList<>(), breaks = new ArrayList<>();
            settle(r, START, seed, 0, breaks, "start");
            Settings prev = START;
            for (Settings s : sequence(11, 8)) {
                double keep = Math.min(reach(drawn(prev)), reach(drawn(s))) - 64;
                settle(r, s, seed, keep, breaks, prev + " -> " + s);
                Report end = check(r, drawn(s), s.rdChunks(), reach(drawn(s)), 16);
                System.out.println("seed " + prev + " -> " + s + ": " + end);
                if (!end.ok()) fails.add(prev + " -> " + s + ": " + end);
                prev = s;
            }
            breaks.stream().limit(12).forEach(b -> System.out.println("  during change: " + b));
            System.out.println("frames with holes during a change: " + breaks.size());
            assertTrue(fails.isEmpty(), "holes after settling:\n" + String.join("\n", fails));
            assertTrue(breaks.isEmpty(), () -> breaks.size() + " checks during setting changes saw holes, first: " + breaks.get(0));
        }
    }

    /** Fewer slots than the windows want (a smaller memory rung): drops cap the planner; no ring may open inside the horizon. */
    @ParameterizedTest(name = "native={0}")
    @ValueSource(booleans = {true, false})
    void slotLimited(boolean nat) throws Exception {
        backend(nat);
        try (Rig r = new Rig(nat, 9000, 64)) {
            fullWorld(r.store, r.stone, 4096, 1024);
            List<String> breaks = new ArrayList<>();
            Settings big = new Settings(4096, 800, 10, 12, 1, 5), small = new Settings(1536, 512, 10, 12, 1, 5);
            settle(r, big, null, 0, breaks, "big");
            Report a = check(r, drawn(big), big.rdChunks(), reach(drawn(big)), 16);
            String ringA = ring(r, drawn(big), big.rdChunks());
            System.out.println("slot-limited " + big + ": " + a + " (" + r.sink.slots.resident() + " resident, " + r.c.dropped + " dropped); " + ringA);
            settle(r, small, null, 0, breaks, "small");
            Report b = check(r, drawn(small), small.rdChunks(), reach(drawn(small)), 16);
            System.out.println("after lowering the distance " + small + ": " + b + " (" + r.sink.slots.resident() + " resident)");
            assertTrue(ringA.isEmpty(), "a ring of nothing inside the horizon: " + ringA);
            assertTrue(b.ok(), "the distance now fits the slots, yet: " + b);
        }
    }

    /** Flying at 30 blocks a second (0.5 a frame) for 20 s at steady settings: no hole opens at any checked frame. */
    @ParameterizedTest(name = "native={0}")
    @ValueSource(booleans = {true, false})
    void glide(boolean nat) throws Exception {
        backend(nat);
        try (Rig r = new Rig(nat, 131072, 64)) {
            fullWorld(r.store, r.stone, 3072, 1024, 700);
            Settings s = new Settings(3072, 800, 10, 12, 1, 5);
            List<String> breaks = new ArrayList<>();
            settle(r, s, null, 0, breaks, "glide start");
            Levels lv = drawn(s);
            int checks = 0;
            for (int f = 0; f < 1200; f++) {
                camX += 0.5;
                r.frame(lv);
                if (f % 10 == 0) {
                    checks++;
                    Report c = check(r, lv, s.rdChunks(), reach(lv) - 64, 48);
                    if (!c.ok()) breaks.add(String.format("x=%.0f: %s", camX, c));
                }
            }
            breaks.stream().limit(8).forEach(b -> System.out.println("  glide: " + b));
            System.out.println("glide " + s + " over " + (camX - 8) + " blocks: " + checks + " checks, " + breaks.size() + " with holes; " + r.c.stats());
            assertTrue(breaks.isEmpty(), () -> breaks.size() + " glide checks saw holes, first: " + breaks.get(0));
        }
    }

    /**
     * "A ring of nothing": along some ray from the camera, an uncovered stretch with covered terrain beyond it (the horizon
     * may shrink under a memory limit; a hole inside it may not).
     */
    static String ring(Rig r, Levels lv, int rdChunks) {
        int rays = 360, bad = 0;
        String first = "";
        for (int a = 0; a < rays; a++) {
            double th = 2 * Math.PI * a / rays, cx = Math.cos(th), cz = Math.sin(th);
            double gapAt = -1;
            for (double d = 4; d < lv.distance() - 2; d += 8) {
                double px = camX + cx * d, pz = camZ + cz * d;
                if (near(px, pz, rdChunks)) continue;
                boolean covered = drawsAt(r, lv, px, pz, d, 0.5f) > 0;
                if (!covered && gapAt < 0) gapAt = d;
                if (covered && gapAt >= 0) {
                    bad++;
                    if (first.isEmpty()) first = String.format("ray %d deg: nothing from %.0f to %.0f", a, gapAt, d);
                    break;
                }
            }
        }
        return bad == 0 ? "" : bad + " of " + rays + " rays cross a ring, e.g. " + first;
    }
}
