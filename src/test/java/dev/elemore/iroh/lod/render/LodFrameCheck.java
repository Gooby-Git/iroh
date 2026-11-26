// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's GpuLodFrameCheck (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.IrohTargets;
import dev.elemore.iroh.gpu.GpuCore;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.data.SectionKey;

import static dev.elemore.iroh.lod.render.LodGpuCheck.*;

/**
 * Iroh port M3w, offline: Vista's Vulkan renderer driven FRAME-SHAPED on lavapipe through {@link LodDriver}, the class the game
 * runs, in the game's stage order (BEFORE_MAIN_PASS: feed, uploads, scatter, meshing; then the section listener's events;
 * then AFTER_OPAQUE_TERRAIN: coverage scatter, main depth copy, culls, draws, composite under the main stand-in) with Iroh's
 * upload order emulated by HeadlessGpuDevice (uploads land before the frame's commands). 20 frames: the camera moves and
 * turns, real sections "build" (with the hand-over fade) and "unload" through {@link Coverage} (checked against {@link VistaCoverageRef}, Vista's own) as Iroh's section listener
 * and the chunk events drive it in game, LOD sections are evicted and offered again, the material tables are rewritten
 * once. Checks: no exception from the device's own checks, device memory flat over the 20 frames, goldens at frames 0 /
 * 10 / 19 identical in a second run, LODs drawn, and no sky pixel at the real/LOD hand-over where terrain must show.
 * Last line "# gpulodframe PASS n/n".
 */
public final class LodFrameCheck {
    static final int FRAMES = 20, DISTANCE = 2048, TRANSITION_MS = 100, FRAME_MS = 50, MIN_SECTION = -4, SECTIONS_TALL = 24;
    static final int[] GOLDEN_FRAMES = {0, 10, 19};

    /** The batch as a LodSource: everything at first, a scripted evict / re-offer, one full material rewrite. */
    static final class BatchSource implements LodDriver.MaterialFeed {
        final LodBatch b;
        final List<SectionKey> churn = new ArrayList<>();
        BatchFeed feed;
        Levels lv;
        int pumps;
        long droppedSeen;

        BatchSource(LodBatch b) {
            this.b = b;
            List<SectionKey> l0 = new ArrayList<>();
            for (SectionKey k : b.sections.keySet()) if (k.level() == 0) l0.add(k);
            l0.sort(Comparator.comparingInt((SectionKey k) -> -(k.x() * k.x() + k.z() * k.z())).thenComparingInt(SectionKey::y));
            churn.addAll(l0.subList(0, Math.min(64, l0.size()))); // the farthest L0 sections
        }

        /** Vista's LodSource.pump at the same point of the frame (before the renderer's frame starts). */
        @Override
        public void pump(LodRenderer r) {
            int p = pumps++;
            if (p == 0) for (var e : b.sections.entrySet()) if (e.getKey().level() < lv.count()) feed.offer(e.getKey(), e.getValue(), false);
            if (p == WARM + 6) for (SectionKey k : churn) feed.evict(k);
            if (p == WARM + 9) for (SectionKey k : churn) feed.offer(k, b.sections.get(k), false);
            if (p == WARM + 12) r.materials(materials(), faces(), biomes(), BLOCKS, biomes().length / 4, true);
        }
    }

    /** The fade stamp of every section of the built columns (the replay's whole fade field) equal to the oracle's. */
    static boolean sameFades(Coverage a, VistaCoverageRef b) {
        for (int cz = -40; cz < 40; cz++)
            for (int cx = -40; cx < 40; cx++)
                for (int sy = MIN_SECTION; sy < MIN_SECTION + SECTIONS_TALL; sy++)
                    if (a.fadeAt(cx, sy, cz) != b.fadeAt(cx, sy, cz) || a.isBuilt(cx, sy, cz) != b.isBuilt(cx, sy, cz)) return false;
        return true;
    }

    static int WARM; // pumps spent in the warm-up (prepare-only frames)

    record Result(List<String> hashes, int errors, long memGrowth, long ownerGrowth, int[] lodPixels, int[][] seams, long dropped, long held,
                  long coverageWrites) {}

    /** Real sections the listener has built: columns within the render distance, nearest first, a few per frame. */
    static int covMismatch, covCompared;

    /** The production hand-off {@link Coverage} and Vista's own Coverage (the oracle) see the same events. */
    static void listenerEvents(Coverage cov, VistaCoverageRef ref, Set<Long> built, Cam c, long now, int perFrame) {
        int ccx = (int) Math.floor(c.x()) >> 4, ccz = (int) Math.floor(c.z()) >> 4;
        // unload: columns past the render distance (+2 chunks), as the client's chunk events do (the renderer resets them)
        for (Iterator<Long> it = built.iterator(); it.hasNext(); ) {
            long k = it.next();
            int cx = (int) (k >> 32), cz = (int) k;
            if (Math.hypot(cx * 16 + 8 - c.x(), cz * 16 + 8 - c.z()) <= RD + 32) continue;
            for (int sy = MIN_SECTION; sy < MIN_SECTION + SECTIONS_TALL; sy++) { cov.section(cx, sy, cz, false, now); ref.section(cx, sy, cz, false, now); }
            cov.column(cx, cz, false, y -> false); ref.column(cx, cz, false, y -> false);
            it.remove();
        }
        // build: the nearest unbuilt columns inside the render distance
        List<long[]> want = new ArrayList<>();
        for (int dz = -RD / 16 - 1; dz <= RD / 16 + 1; dz++)
            for (int dx = -RD / 16 - 1; dx <= RD / 16 + 1; dx++) {
                int cx = ccx + dx, cz = ccz + dz;
                double d = Math.hypot(cx * 16 + 8 - c.x(), cz * 16 + 8 - c.z());
                long key = (long) cx << 32 | (cz & 0xFFFFFFFFL);
                if (d <= RD && !built.contains(key)) want.add(new long[]{key, (long) (d * 1000)});
            }
        want.sort(Comparator.comparingLong(a -> a[1]));
        for (int i = 0; i < Math.min(perFrame, want.size()); i++) {
            long key = want.get(i)[0];
            int cx = (int) (key >> 32), cz = (int) key;
            cov.column(cx, cz, true, y -> false); ref.column(cx, cz, true, y -> false); // chunk load: nothing built yet
            for (int sy = MIN_SECTION; sy < MIN_SECTION + SECTIONS_TALL; sy++) { cov.section(cx, sy, cz, true, now); ref.section(cx, sy, cz, true, now); }
            built.add(key);
        }
    }

    static Cam camAt(LodBatch b, int frame) {
        Cam c0 = cam(b, POSES[0]);
        double yaw = Math.toRadians(POSES[0].yaw() + 0.5 * frame), pitch = Math.toRadians(POSES[0].pitch());
        Vector3f fwd = new Vector3f((float) (-Math.sin(yaw) * Math.cos(pitch)), (float) Math.sin(pitch), (float) (Math.cos(yaw) * Math.cos(pitch)));
        double x = c0.x() + c0.fwd().x * 4.0 * frame, z = c0.z() + c0.fwd().z * 4.0 * frame;
        int top = Math.max(b.top(0, x, z), b.water(0, x, z));
        double y = Math.max(c0.y(), top + 12);
        return new Cam(x, y, z, c0.proj(), new Matrix4f().lookAlong(fwd, new Vector3f(0, 1, 0)), fwd);
    }

    /** RQ-VL5-a: the memory-pressure window step the feed reports (1 = none: the Vista goldens). */
    static int PRESSURE = 1;

    /** R-VL9c: composite mode of the run (NOW = the golden path) and, per frame, the LOD depth hash + wall ms of the frame. */
    static LodRenderer.Composite MODE = LodRenderer.Composite.NOW;
    static final List<String> DEPTHS = new ArrayList<>();
    static final List<Double> FRAME_MS_LOG = new ArrayList<>();
    static boolean CAPTURE, PACK_COLOUR;
    static long colourDrawsSeen, depthOnlyDrawsSeen;

    static Result run(LodBatch b, boolean savePngs) throws Exception {
        install(GpuCore.OWNER_SHARE);
        long baseline = dev.allocatedBytes();
        int errors = 0;
        List<String> hashes = new ArrayList<>();
        int[] lodPx = new int[GOLDEN_FRAMES.length];
        int[][] seams = new int[GOLDEN_FRAMES.length][];
        long memAfter0 = 0, memMax = 0, owner0 = 0, ownerMax = 0, dropped, held, covWrites;
        BatchSource src = new BatchSource(b);
        LodRenderer lods = newLods(); // sets LodGpuCheck.feed
        src.feed = feed;
        Coverage cov = new Coverage(MIN_SECTION, TRANSITION_MS);
        VistaCoverageRef ref = new VistaCoverageRef(MIN_SECTION, TRANSITION_MS);
        LodDriver.Feed base = feed;
        LodDriver.Feed pf = new LodDriver.Feed() {
            @Override public void frame(double x, double z, Levels lv, long bytes, long nowMs) { base.frame(x, z, lv, bytes, nowMs); }
            @Override public int detailDiv() { return PRESSURE; }
            @Override public void close() { base.close(); }
        };
        lods.pressureDiv = PRESSURE;
        lods.compositeMode(MODE);
        lods.packColour = PACK_COLOUR;
        DEPTHS.clear();
        FRAME_MS_LOG.clear();
        LodDriver d = new LodDriver(lods, pf, cov, src);
        Set<Long> built = new HashSet<>();
        long now = 100_000;
        try {
            // warm-up: BEFORE_MAIN_PASS only (uploads + meshing of the whole batch), as the first seconds in a world do
            Cam c0 = camAt(b, 0);
            d.aim(c0.x(), c0.z(), Levels.of(DISTANCE, RD, DETAIL, BLEND));
            src.lv = lods.effective(Levels.of(DISTANCE, RD, DETAIL, BLEND));
            WARM = 0;
            do {
                core.frameStart();
                d.beforeMainPass(now, Long.MAX_VALUE);
                dev.flush();
                WARM++;
            } while ((feed.queued() > 0 || lods.remeshQueued() > 0) && WARM < 3000);
            // the real terrain the player stands in is already built: columns within half the render distance
            for (int i = 0; i < 4; i++) listenerEvents(cov, ref, built, c0, now - 10_000, 40);
            for (int f = 0; f < FRAMES; f++) {
                now += FRAME_MS;
                Cam c = camAt(b, f);
                try {
                    core.frameStart();
                    d.beforeMainPass(now, Long.MAX_VALUE);        // FrameStage.BEFORE_MAIN_PASS (the driver promotes cov's ended fades)
                    ref.promote(now);
                    listenerEvents(cov, ref, built, c, now, 6);        // the frame's section intake (listener + chunk events)
                    covCompared++;
                    if (!Arrays.equals(cov.maskWords(), ref.maskWords()) || !sameFades(cov, ref)) covMismatch++;
                    ByteBuffer[] main = mainStandIn(b, c, cov.maskWords()); // the game's opaque terrain up to here
                    IrohTargets.upload(mainC, main[0]);
                    IrohTargets.upload(mainD, main[1]);
                    LodView v = view(c, DISTANCE, true, true, 1e9f, 1e9f);
                    long t0 = System.nanoTime();
                    d.afterOpaque(v, f, now);                     // FrameStage.AFTER_OPAQUE_TERRAIN
                    dev.flush();
                    FRAME_MS_LOG.add((System.nanoTime() - t0) / 1e6);
                    if (CAPTURE) {
                        float[] dp = floats(lods.targets()[1]);
                        int[] bits = new int[dp.length];
                        for (int i = 0; i < bits.length; i++) bits[i] = Float.floatToRawIntBits(dp[i]);
                        DEPTHS.add(sha(bits));
                    }
                } catch (RuntimeException e) {
                    errors++;
                    System.out.println("     frame " + f + ": " + e);
                }
                if (cov.pendingWrites() != 0) {
                    errors++;
                    System.out.println("     frame " + f + ": " + cov.pendingWrites() + " coverage writes left over");
                }
                long mem = dev.allocatedBytes(), own = core.ownerBytes(LodRenderer.OWNER);
                if (f == 0) {
                    memAfter0 = memMax = mem;
                    owner0 = ownerMax = own;
                }
                memMax = Math.max(memMax, mem);
                ownerMax = Math.max(ownerMax, own);
                int gi = Arrays.binarySearch(GOLDEN_FRAMES, f);
                if (gi >= 0) {
                    int[] px = pixels(mainC);
                    hashes.add(sha(px));
                    int[] lc = pixels(lods.targets()[0]);
                    int n = 0;
                    for (int v2 : lc) if ((v2 >>> 24) != 0) n++;
                    lodPx[gi] = n;
                    seams[gi] = savePngs ? seams(b, c, cov.maskWords(), px) : null;
                    if (savePngs) png("frame-" + f, px);
                }
            }
            dropped = feed.dropped;
            held = lods.framesHeld;
            covWrites = lods.coverageWrites;
            colourDrawsSeen = lods.colourDraws;
            depthOnlyDrawsSeen = lods.depthOnlyDraws;
        } finally {
            d.close(); // the session's close: Residency feed, then every "vista" object (frees are deferred: flush runs them)
            if (core.ownerBytes(LodRenderer.OWNER) != 0) {
                errors++;
                System.out.println("     vista still holds " + core.ownerBytes(LodRenderer.OWNER) + " bytes after close");
            }
            core.freeOwner("test");
            dev.flush();
            long left = dev.allocatedBytes() - baseline;
            if (left > 0) {
                errors++;
                System.out.println("     " + left + " bytes of device memory left after close");
            }
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }
        return new Result(hashes, errors, memMax - memAfter0, ownerMax - owner0, lodPx, seams, dropped, held, covWrites);
    }

    /** {sky pixels where terrain (real or LOD) must show, at a real-section edge / the real radius (borderline), pixels checked}. */
    static int[] seams(LodBatch b, Cam c, int[] mask, int[] composite) {
        Levels lv = Levels.of(DISTANCE, RD, DETAIL, BLEND);
        int skyPx = rgba(SKY[0], SKY[1], SKY[2]);
        int seam = 0, edge = 0, ring = 0;
        for (int py = 1; py < H - 1; py++)
            for (int px = 1; px < W - 1; px++) {
                Vector3f dir = ray(c, px, py);
                double t = march(b, c, mask, dir, RD + 96, false, true, lv);
                if (t < 0) continue;
                double hd = Math.hypot(dir.x * t, dir.z * t);
                if (hd < 8 || hd > RD + 64) continue; // the whole real area (partly built, partly unloaded) and past it
                boolean all = true;
                for (int k = 0; k < 8 && all; k++) all = march(b, c, mask, ray(c, px + (k % 3) - 1, py + (k / 3) - 1), RD + 128, false, true, lv) >= 0;
                if (!all) continue;
                ring++;
                if (composite[py * W + px] != skyPx) continue;
                double wx = c.x() + dir.x * t, wy = c.y() + dir.y * t, wz = c.z() + dir.z * t;
                double ex = Math.abs(wx - 16 * Math.rint(wx / 16)), ey = Math.abs(wy - 16 * Math.rint(wy / 16)), ez = Math.abs(wz - 16 * Math.rint(wz / 16));
                if (Math.min(ex, Math.min(ey, ez)) < 0.75 || Math.abs(hd - RD) < 1.5) edge++;
                else seam++;
            }
        return new int[]{seam, edge, ring};
    }

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(System.getProperty("seed", "12345"));
        out = Path.of(System.getProperty("iroh.lod.gpuOut", "build/lodgpu"));
        Files.createDirectories(out);
        if (!LodBatch.available()) {
            System.out.println("SKIP Vista's recorded seed batch is missing: " + LodBatch.file() + " (-Plodbatch=<file>)");
            System.out.println("# lodframe SKIP (no batch)");
            System.exit(0);
        }
        LodBatch batch = LodBatch.read(LodBatch.file());
        long t0 = System.nanoTime();
        Result a = run(batch, true);
        System.out.printf(Locale.ROOT, "     run 1: %.1f s, %d warm-up frames, coverage writes %d, dropped %d%n", (System.nanoTime() - t0) / 1e9, WARM, a.coverageWrites(), a.dropped());
        Result r2 = run(batch, false);
        check("20 frame-shaped frames (BEFORE_MAIN_PASS, listener events, AFTER_OPAQUE_TERRAIN) with no error from the headless device's checks ("
                + a.errors() + " / " + r2.errors() + ")", a.errors() == 0 && r2.errors() == 0);
        check("device memory flat over the 20 frames (growth " + a.memGrowth() + " bytes; Vista's own objects " + a.ownerGrowth() + ")",
                a.memGrowth() <= 0 && a.ownerGrowth() <= 0);
        check("coverage reached the GPU through the scatter (" + a.coverageWrites() + " word writes) and no frame was held (" + a.held() + ")",
                a.coverageWrites() > 0 && a.held() == 0);
        check("hand-off: production Coverage == Vista's Coverage (mask + fade field) at every frame (" + covMismatch + " mismatches of " + covCompared + ")",
                covCompared > 0 && covMismatch == 0);
        for (int i = 0; i < GOLDEN_FRAMES.length; i++) {
            int f = GOLDEN_FRAMES[i];
            int[] s = a.seams()[i];
            check("frame " + f + ": LODs drawn (" + a.lodPixels()[i] + " of " + W * H + " pixels)", a.lodPixels()[i] > W * H / 50);
            check("frame " + f + ": no sky at the hand-over where terrain must show (" + s[0] + " hard, " + s[1] + " at a section edge of " + s[2] + ")",
                    s[2] > 0 && s[0] <= s[2] / 1000 && s[1] <= s[2] / 500);
            check("frame " + f + ": golden identical in a second run (" + a.hashes().get(i).substring(0, 12) + ")", a.hashes().get(i).equals(r2.hashes().get(i)));
        }
        // RQ-VL5-a: under a forced window step (full-detail window halved) the draw still covers the horizon and has no hole where L0 was
        PRESSURE = 2;
        Result pr = run(batch, true);
        PRESSURE = 1;
        check("pressure step: no device error (" + pr.errors() + ")", pr.errors() == 0);
        for (int i = 0; i < GOLDEN_FRAMES.length; i++) {
            int[] s = pr.seams()[i];
            check("pressure step, frame " + GOLDEN_FRAMES[i] + ": LOD coverage kept (" + pr.lodPixels()[i] + " vs " + a.lodPixels()[i] + " pixels)",
                    pr.lodPixels()[i] >= a.lodPixels()[i] * 0.9);
            check("pressure step, frame " + GOLDEN_FRAMES[i] + ": no sky where the L0 band was (" + s[0] + " hard, " + s[1] + " at a section edge of " + s[2] + ")",
                    s[2] > 0 && s[0] <= s[2] / 1000 && s[1] <= s[2] / 500);
        }
        check("pressure step draws coarser near-mid detail than the full window (frame hashes differ)", !pr.hashes().equals(a.hashes()));
        // Vista iroh-port's recorded frame goldens (IROH-PORT.md 11.5): frames 0, 10, 19
        String golden = System.getProperty("golden", "").isEmpty() ? "aa4fd625fa00437028474dabfebb017c6fa748bd0aaad034a98316e1da66891b,"
                + "dff7cc0d515d9ded3d4492bce43d0ef872884a461abbda0075a1fb71f11a9607,bbd596acfe190810ad61bc34416e8e347f9df1bfb4e3052f1b09f7515fdafa38"
                : System.getProperty("golden");
        if (!golden.isEmpty()) {
            String[] g = golden.split(",");
            for (int i = 0; i < Math.min(g.length, a.hashes().size()); i++) check("golden frame " + GOLDEN_FRAMES[i] + " " + g[i], g[i].equals(a.hashes().get(i)));
        }
        System.out.println("     goldens (frames 0, 10, 19): " + String.join(",", a.hashes()));
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + vkErrors + " errors", HeadlessGpuDevice.VALIDATION && vkErrors == 0);
        System.out.println("# lodframe " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
