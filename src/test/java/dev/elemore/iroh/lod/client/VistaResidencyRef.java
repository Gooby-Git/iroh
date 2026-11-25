// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. TEST ORACLE: Vista's Residency (owner code, ~/Projects/vista branch iroh-port e9beb8a,
// src/main/java/com/vista/client/Residency.java) with only the type names swapped to Iroh's ports (VistaStore -> LodStore,
// com.vista.data -> lod.data, Vista.LOG -> stderr, Pins.rects -> a field, VistaConfig.landmarks -> true). Do not "fix" it:
// lodResidencyTest compares the new Residency against these exact rules.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.PackFile;
import dev.elemore.iroh.lod.store.LodStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Worker thread deciding what should be in VRAM (DESIGN.md section 8). Everything in range is loaded, nearest
 * first, whether visible or not; a section leaves only when it is {@link Levels#KEEP} blocks past its range.
 * Its only real work is reading packed bytes from the store; the render thread copies them straight to the GPU.
 */
final class VistaResidencyRef implements Runnable {
    static final long READY_BYTES = 64L << 20;

    record Loaded(SectionKey key, byte[] packed, boolean update) {}

    private final LodStore store;
    final ConcurrentLinkedQueue<Loaded> ready = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<SectionKey> evict = new ConcurrentLinkedQueue<>();
    final AtomicLong readyBytes = new AtomicLong();
    /** Keys queued or resident. The render thread removes evicted ones. */
    final Set<SectionKey> known = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<SectionKey> changed = new ConcurrentLinkedQueue<>();
    private final java.util.function.Consumer<SectionKey> listener = changed::add;

    volatile double camX, camZ;
    volatile Levels levels;
    private volatile boolean running = true;
    private double plannedX = Double.NaN, plannedZ = Double.NaN;
    private Levels plannedLevels;
    private long plannedAt;
    volatile int candidates, lastPlanMs;
    /** Every non-empty stored section in range at the last plan (for the pop-in measurement). */
    volatile List<SectionKey> lastWanted = List.of();

    private final Set<SectionKey> pinned;
    /** Per level: no loads past this distance while the budget is full (reset once the camera moves 256 blocks). */
    private final double[] cap = filled(dev.elemore.iroh.lod.data.Section.MAX_LEVEL + 1);

    private static double[] filled(int n) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, Double.MAX_VALUE);
        return a;
    }

    private volatile double capX = Double.NaN, capZ = Double.NaN;

    /**
     * Zoom (a spyglass, DESIGN.md section 8b): set by the render thread each frame. While the view is magnified, the
     * sections the magnified windows need inside a cone around the view are loaded too, one stage (2x, 4x, 8x, 16x) at a
     * time, ahead of everything else. The render thread draws the highest stage whose sections are all in.
     */
    volatile double zoom = 1, camY;
    volatile float fwdX, fwdY, fwdZ, coneHalf;
    volatile int minY;
    static final double ZOOM_MIN = 1.6;
    static final int MAX_STAGE = 16;
    /** Stage zoom factors with the sections each one needs, for the cone around {@code fwd}. */
    record ZoomPlan(float fwdX, float fwdY, float fwdZ, float coneHalf, int[] stages, List<List<SectionKey>> keys, boolean[] missing) {}
    /**
     * Set by the render thread when a zoom-only section found no room in the VRAM budget: no more zoom sections are
     * queued (they would only be dropped again) and the zoomed stages stay undrawn, until the zoom ends.
     */
    volatile boolean zoomBudgetFull;
    volatile ZoomPlan zoomPlan;
    private float plannedFwdX, plannedFwdY, plannedFwdZ;
    private double plannedZoom = 1;
    private long zoomSeenAt;
    private java.util.Set<SectionKey> zoomKeep = java.util.Set.of();
    static final long ZOOM_KEEP_MS = 15_000;

    static int[] stagesFor(double zoom) {
        int n = 0;
        for (int s = 2; s <= MAX_STAGE && s <= zoom + 1e-3; s *= 2) n++;
        int[] out = new int[n];
        for (int i = 0, s = 2; i < n; i++, s *= 2) out[i] = s;
        return out;
    }

    /** Pins.rects in Vista (a static there). */
    volatile List<int[]> pinRects = List.of();

    /** Landmark pinning applies here (Overworld only). */
    volatile boolean pinsApply;

    VistaResidencyRef(LodStore store, Set<SectionKey> pinned) {
        this.store = store;
        this.pinned = pinned;
        store.listeners.add(listener);
    }

    /** Render thread, budget full: stop loading this level past this distance for now. */
    synchronized void cap(int level, double distance) {
        cap[level] = Math.min(cap[level], distance);
        capX = camX;
        capZ = camZ;
    }

    private synchronized double capFor(int level) {
        if (!Double.isNaN(capX) && Math.hypot(camX - capX, camZ - capZ) > Levels.KEEP) {
            java.util.Arrays.fill(cap, Double.MAX_VALUE);
            capX = capZ = Double.NaN;
        }
        return cap[level];
    }

    void stop() {
        running = false;
        store.listeners.remove(listener);
    }

    @Override
    public void run() {
        while (running) {
            try {
                Levels lv = levels;
                long now = System.currentTimeMillis();
                boolean moved = Double.isNaN(plannedX) || Math.abs(camX - plannedX) > 16 || Math.abs(camZ - plannedZ) > 16;
                double z = zoom;
                if (z >= ZOOM_MIN || plannedZoom >= ZOOM_MIN) {
                    // zooming: replan when the stages change or the view turns by a quarter of the cone
                    float dot = fwdX * plannedFwdX + fwdY * plannedFwdY + fwdZ * plannedFwdZ;
                    if (stagesFor(z).length != stagesFor(plannedZoom).length || dot < Math.cos(coneHalf * 0.25)) moved = true;
                }
                if (lv != null && (moved || lv != plannedLevels || now - plannedAt > 2000
                        || readyBytes.get() < READY_BYTES / 2 && candidates > 0 && now - plannedAt > 250)) {
                    plan(lv);
                    plannedAt = now;
                } else if (lv != null && !changed.isEmpty()) {
                    // Store changes alone (seed generation streams thousands): handle just those keys. A full plan walks
                    // every column of every level and used to run every 50 ms while seeds were generating.
                    applyChanges(lv);
                }
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                System.err.println("Vista: residency planning failed" + ": " + e);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    void plan(Levels lv) {
        long t0 = System.nanoTime();
        double cx = camX, cz = camZ;
        plannedX = cx;
        plannedZ = cz;
        plannedLevels = lv;
        double zm = zoom;
        float fx = fwdX, fy = fwdY, fz = fwdZ, half = coneHalf;
        double cy = camY;
        int bottom = minY;
        plannedZoom = zm;
        plannedFwdX = fx;
        plannedFwdY = fy;
        plannedFwdZ = fz;
        long now = System.currentTimeMillis();
        int[] stages = zm >= ZOOM_MIN ? stagesFor(zm) : new int[0];
        if (stages.length > 0) zoomSeenAt = now;
        else {
            zoomBudgetFull = false;
            if (now - zoomSeenAt > ZOOM_KEEP_MS) zoomKeep = java.util.Set.of();
        }

        for (SectionKey k; (k = changed.poll()) != null; ) {
            if (!known.contains(k)) continue;
            byte[] b = store.getPackedOrUniform(k);
            if (b != null) offer(new Loaded(k, b, true));
        }

        // Landmarks: their level-2 sections, anywhere within reach, are pinned (only when level 3 exists to replace them).
        List<int[]> pinCand = new ArrayList<>();
        java.util.Set<SectionKey> pinNow = new java.util.HashSet<>();
        if (pinsApply && true && lv.count() > 3) {
            float reach = lv.loadTo(lv.count() - 1);
            for (int[] r : pinRects) {
                int span = 32 << 2;
                for (int x = Math.floorDiv(r[0], span); x * span < r[2]; x++)
                    for (int z = Math.floorDiv(r[1], span); z * span < r[3]; z++) {
                        double dmin = range(new SectionKey(2, x, 0, z), cx, cz)[0];
                        if (dmin > reach) continue;
                        pinCand.add(new int[]{x, z});
                        for (int y = 0; y < PackFile.HEIGHT; y++) pinNow.add(new SectionKey(2, x, y, z));
                    }
            }
        }
        pinned.retainAll(pinNow);

        // Evict what is past its range plus KEEP.
        for (SectionKey k : known) {
            if (pinned.contains(k) || zoomKeep.contains(k)) continue;
            if (k.level() >= lv.count()) {
                evict.add(k);
                known.remove(k);
                continue;
            }
            double[] r = range(k, cx, cz);
            if (r[1] < lv.loadFrom(k.level()) - Levels.KEEP || r[0] > lv.loadTo(k.level()) + Levels.KEEP) {
                evict.add(k);
                known.remove(k);
            }
        }

        // Candidates in range, nearest first.
        List<long[]> cand = new ArrayList<>();
        for (int level = 0; level < lv.count(); level++) columns(level, lv.loadFrom(level), lv.loadTo(level), cx, cz, capFor(level), cand);
        cand.sort((a, b) -> Long.compare(a[0], b[0]));
        for (int[] p : pinCand) cand.add(0, new long[]{-1, 2, p[0], p[1]}); // landmarks first
        pending = 0;
        List<SectionKey> wanted = new ArrayList<>();

        // Zoom stages first, lowest stage first: each needs its windows' sections inside the cone.
        List<List<SectionKey>> stageKeys = new ArrayList<>();
        boolean[] missing = new boolean[stages.length];
        java.util.Set<SectionKey> keep = new java.util.HashSet<>();
        for (int si = 0; si < stages.length; si++) {
            int st = stages[si];
            Levels ls = lv.zoomed(st);
            List<long[]> zc = new ArrayList<>();
            for (int level = 0; level < ls.count(); level++) columns(level, ls.loadFrom(level), ls.loadTo(level), cx, cz, Double.MAX_VALUE, zc);
            zc.sort((a, b) -> Long.compare(a[0], b[0]));
            List<SectionKey> mine = new ArrayList<>();
            for (long[] c : zc) {
                int level = (int) c[1], span = 32 << level;
                boolean column = false, coneTouched = false;
                for (int y = 0; y < PackFile.HEIGHT; y++) {
                    SectionKey k = new SectionKey(level, (int) c[2], y, (int) c[3]);
                    if (!Levels.inCone(c[2] * span, bottom + (long) y * span, c[3] * span, span, cx, cy, cz, fx, fy, fz, half)) continue;
                    coneTouched = true;
                    if (!known.contains(k) && !store.has(k)) continue;
                    column = true;
                    if (zoomBudgetFull && !known.contains(k)) {
                        missing[si] = true;
                        continue;
                    }
                    if (consider(k, false, wanted)) {
                        mine.add(k);
                        keep.add(k);
                    }
                }
                // nothing at this level here, but a coarser level has terrain: the finer data hasn't arrived
                if (coneTouched && !column && !missing[si] && coarserHas(level, (int) c[2], (int) c[3])) missing[si] = true;
            }
            stageKeys.add(mine);
        }
        if (stages.length > 0) zoomKeep = keep;
        zoomPlan = stages.length == 0 ? null : new ZoomPlan(fx, fy, fz, half, stages, stageKeys, missing);

        // Surface first (2026-11-18, the user): every column's sky-lit layer, nearest first, then everything underground
        // (buried rock, Alex's Caves, other cave biomes), so the world's top layer is in view as early as possible.
        List<SectionKey> below = new ArrayList<>();
        for (long[] c : cand) {
            int level = (int) c[1], x = (int) c[2], z = (int) c[3];
            if (c[0] < 0) { // landmarks: whole columns, pinned, first
                for (int y = PackFile.HEIGHT - 1; y >= 0; y--) consider(new SectionKey(level, x, y, z), true, wanted);
                continue;
            }
            if (readyBytes.get() > READY_BYTES) { // the queue is full: the rest is planned again once it drains
                pending++;
                continue;
            }
            store.surfaceSplit(level, x, z, k -> consider(k, false, wanted), below::add);
        }
        for (SectionKey k : below) {
            if (readyBytes.get() > READY_BYTES && !known.contains(k)) {
                pending++;
                continue;
            }
            consider(k, false, wanted);
        }
        candidates = pending;
        lastWanted = wanted;
        lastPlanMs = (int) ((System.nanoTime() - t0) / 1_000_000);
    }

    private int pending;

    /** Changed sections only: resident ones are re-read, new ones in their level's window are queued. */
    void applyChanges(Levels lv) {
        double cx = plannedX, cz = plannedZ;
        List<SectionKey> sink = new ArrayList<>();
        int n = 0;
        for (SectionKey k; n < 8192 && (k = changed.poll()) != null; n++) {
            if (known.contains(k)) {
                byte[] b = store.getPackedOrUniform(k);
                if (b != null) offer(new Loaded(k, b, true));
                continue;
            }
            int level = k.level();
            if (level >= lv.count()) continue;
            double[] r = range(k, cx, cz);
            if (r[0] > lv.loadTo(level) || r[1] < lv.loadFrom(level) || r[0] > capFor(level)) continue;
            consider(k, false, sink);
        }
    }

    /** Whether any coarser level holds a section in the column over level {@code level} column (x, z). */
    private boolean coarserHas(int level, int x, int z) {
        for (int l = level + 1; l <= dev.elemore.iroh.lod.data.Section.MAX_LEVEL; l++) {
            int sh = l - level;
            for (int y = 0; y < PackFile.HEIGHT; y++)
                if (store.has(new SectionKey(l, x >> sh, y, z >> sh))) return true;
        }
        return false;
    }

    /** Columns of a level whose horizontal range overlaps [from, to], as {dmin, level, x, z}. */
    private static void columns(int level, float from, float to, double cx, double cz, double cap, List<long[]> out) {
        int span = 32 << level;
        int x0 = (int) Math.floor((cx - to) / span), x1 = (int) Math.floor((cx + to) / span);
        int z0 = (int) Math.floor((cz - to) / span), z1 = (int) Math.floor((cz + to) / span);
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++) {
                double dx = Math.max(Math.max(x * span - cx, cx - (x + 1.0) * span), 0);
                double dz = Math.max(Math.max(z * span - cz, cz - (z + 1.0) * span), 0);
                double dmin = Math.sqrt(dx * dx + dz * dz);
                double fx = Math.max(Math.abs(x * span - cx), Math.abs((x + 1.0) * span - cx));
                double fz = Math.max(Math.abs(z * span - cz), Math.abs((z + 1.0) * span - cz));
                double dmax = Math.sqrt(fx * fx + fz * fz);
                if (dmin > to || dmax < from || dmin > cap) continue;
                out.add(new long[]{(long) dmin, level, x, z});
            }
    }

    /**
     * Queues a section if it is stored and not open air. @return true when it is one to draw (queued now, already
     * known, or waiting for room in the ready queue)
     */
    private boolean consider(SectionKey k, boolean pin, List<SectionKey> wanted) {
        if (!known.contains(k) && !store.has(k)) return false;
        if (pin) pinned.add(k);
        if (known.contains(k)) {
            wanted.add(k);
            return true;
        }
        Integer u = store.uniformValue(k);
        if (u != null && BlockClass.open(store.blocks.classOf(Cell.block(u)))) return false; // empty air: nothing to draw
        wanted.add(k);
        if (readyBytes.get() > READY_BYTES) {
            pending++;
            return true;
        }
        byte[] b = store.getPackedOrUniform(k);
        if (b == null) return false;
        known.add(k);
        offer(new Loaded(k, b, false));
        return true;
    }

    private void offer(Loaded l) {
        readyBytes.addAndGet(l.packed().length);
        ready.add(l);
    }

    /** Horizontal {min, max} distance from the camera to a section. */
    static double[] range(SectionKey k, double cx, double cz) {
        int span = 32 << k.level();
        double dx = Math.max(Math.max(k.x() * (double) span - cx, cx - (k.x() + 1.0) * span), 0);
        double dz = Math.max(Math.max(k.z() * (double) span - cz, cz - (k.z() + 1.0) * span), 0);
        double fx = Math.max(Math.abs(k.x() * (double) span - cx), Math.abs((k.x() + 1.0) * span - cx));
        double fz = Math.max(Math.abs(k.z() * (double) span - cz), Math.abs((k.z() + 1.0) * span - cz));
        return new double[]{Math.sqrt(dx * dx + dz * dz), Math.sqrt(fx * fx + fz * fz)};
    }
}
