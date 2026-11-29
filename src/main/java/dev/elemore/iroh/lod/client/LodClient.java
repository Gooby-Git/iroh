// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryBudget;
import dev.elemore.iroh.memory.MemoryGuard;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * VL-5: Distant Terrain's client data plane for one dimension's store: the {@link Residency} thread, the upload slices
 * it reads into, the elastic voxel heap and the LOD budget. The renderer (card VL-6) is the {@link Sink}: once a frame
 * (BEFORE_MAIN_PASS) it calls {@link #frame}, which hands it evictions and ready sections (a slice of mapped staging
 * memory + the heap span to copy it into) up to {@code lod.uploadMiBPerFrame}, and releases each slice
 * {@code framesInFlight} frames later, when the GPU copy that read it is done.
 * <p>
 * Memory (docs/VISTA-IN-IROH.md 2.7): the LOD is MemoryShares' elastic owner. A MemoryGuard pressure call (85% of the cap,
 * a driver-budget drop, or a refused optional allocation) lowers the elastic limit; the next frame evicts the coarsest,
 * farthest sections down to it, caps the residency planner so they are not read again, and evicts what still sits in the
 * chunks past the new limit so the planner reloads it into the low chunks (relocation by reload) and the high chunks
 * are freed. A section that does not fit is dropped and caps the planner (Vista's rule).
 * <p>
 * Dimension change = close this client and open one on the other store. Render thread, apart from the thread it owns.
 */
public final class LodClient implements AutoCloseable {
    /** The renderer side. */
    public interface Sink {
        /** Record this frame's GPU copy of {@code slice} ({@code [offset, offset + length)} of the slice memory) into {@code span}. */
        void upload(ResidencySlices.Slice slice, ResidencyHeap.Span span);

        /** The section is gone (its span is freed after the reuse delay). */
        void evict(SectionKey key, ResidencyHeap.Span span);

        /** Device bytes of the renderer's fixed objects (slot table, quad heap, lists, targets), counted in the LOD limit. */
        long fixedBytes();

        /** VL-6: whether the renderer can take {@code key} now (a free section slot); false = dropped like a heap refusal. */
        default boolean accepts(SectionKey key) {
            return true;
        }

        /** LOD-GAPS: where the drawable count of each column comes from (the planner), for the renderer's column table. */
        default void expectFrom(Residency.Expect expect) {}

        /** LOD-GAPS: the planner's count for a column changed ({@link Residency#column} key). */
        default void expectChanged(long column) {}

        /**
         * LOD-GAPS: whether a section the planner no longer wants may go now without a hole: wherever it could still be
         * drawn, the level that replaces it is complete. true = evict at once (the pre-LOD-GAPS behaviour).
         */
        default boolean replaced(SectionKey key, Levels levels, double camX, double camZ) {
            return true;
        }

        /** LOD-GAPS: slots freed this frame come back next frame (a refusal now is not a full renderer). */
        default boolean roomComing() {
            return false;
        }

        Sink NONE = new Sink() {
            @Override public void upload(ResidencySlices.Slice slice, ResidencyHeap.Span span) {}
            @Override public void evict(SectionKey key, ResidencyHeap.Span span) {}
            @Override public long fixedBytes() { return 0; }
        };
    }

    public final LodStore store;
    public final ResidencySlices slices;
    public final ResidencyHeap heap;
    public final ResidencyBudget budget;
    public final Residency residency;
    private final Sink sink;
    private final MemoryBudget memory;
    private final IntSupplier userBudgetMiB;
    private final int framesInFlight;
    private final Thread thread;
    private final ArrayDeque<Object[]> retiring = new ArrayDeque<>(); // {Long frame, Slice}
    private final MemoryGuard.PressureListener listener;
    private final boolean registered;
    private volatile long shedRequest;
    /** Pressure calls this soon after a shed are ignored: the guard's next sample (once a second, VMA statistics after the
     *  epoch-deferred frees) must see what the last shed returned, or one episode would be shed twice. */
    public static final long SHED_COOLDOWN_MS = 2000;
    private long lastShedAt = Long.MIN_VALUE / 2;
    /** Sections evicted only to move them out of chunks past the shrunk limit: reloaded once those chunks are freed. */
    private final java.util.Set<SectionKey> relocating = new java.util.HashSet<>();
    private int relocateTo = -1;
    /** Debug / tests: the sections the last shed episode evicted by priority (not the relocated ones). */
    public final List<SectionKey> lastShed = new ArrayList<>();
    /**
     * RQ-VL5-a (owner option A): elastic step 1 halves the full-detail window (1 = full, 2 = halved) so the horizon stays;
     * step 2 is the coarsest / farthest eviction of {@link #shedTo}. Restored once the elastic limit has fully relaxed and
     * {@link #RESTORE_QUIET_MS} passed without pressure (the limit grows back slowly, so this does not flap).
     */
    private volatile int detailDiv = 1;
    /** Off = skip step 1 (straight to farthest eviction, the pre-RQ-VL5-a behaviour; tests and a debug switch). */
    public volatile boolean windowStep = true;
    public static final long RESTORE_QUIET_MS = 30_000;
    private Levels effSource, effLevels;
    private int effDiv;
    private long frame;
    private boolean closed;
    public long uploaded, uploadedBytes, evicted, dropped, skipped, shedEvicted, relocated, sheds, leftLate, leaveTimeouts;
    /**
     * LOD-GAPS: sections the planner let go of, still resident (and drawable) until the level that replaces them is complete
     * where they could be drawn ({@link Sink#replaced}), {@link #LEAVE_MAX_MS} passed, or room is needed. Insertion order =
     * oldest first. Old terrain never disappears before its replacement shows (a settings change used to open rings).
     */
    private final java.util.LinkedHashMap<SectionKey, Long> leaving = new java.util.LinkedHashMap<>();
    public static final long LEAVE_MAX_MS = 30_000;
    /** Refusals per {@link #SHED_COOLDOWN_MS} that wait for room coming back instead of capping the planner. */
    static final int SOFT_DROPS = 2048;
    private int softDrops;
    private long softSince = Long.MIN_VALUE / 2;
    /** Leaving sections checked per frame (round robin from the oldest). */
    static final int LEAVE_CHECKS = 4096;

    /**
     * @param memory         the guard's budget (game: {@link MemoryGuard#BUDGET})
     * @param userBudgetMiB  {@code lod.budgetMiB} (0 = auto)
     * @param startThread    start the residency thread (tests drive {@link Residency#step} themselves)
     * @param listenToGuard  register for MemoryGuard pressure calls
     */
    public LodClient(LodStore store, ResidencySlices slices, ResidencyHeap heap, ResidencyBudget budget, Sink sink,
                     MemoryBudget memory, IntSupplier userBudgetMiB, int framesInFlight, boolean startThread, boolean listenToGuard) {
        this.store = store;
        this.slices = slices;
        this.heap = heap;
        this.budget = budget;
        this.sink = sink == null ? Sink.NONE : sink;
        this.memory = memory;
        this.userBudgetMiB = userBudgetMiB;
        this.framesInFlight = Math.max(1, framesInFlight);
        this.residency = new Residency(store, slices, java.util.concurrent.ConcurrentHashMap.newKeySet());
        this.sink.expectFrom(residency::expectedOf);
        this.listener = (excess, b) -> requestShed(excess);
        this.registered = listenToGuard;
        if (listenToGuard) MemoryGuard.addPressureListener(listener);
        if (startThread) {
            thread = new Thread(residency, "iroh-lod-residency");
            thread.setDaemon(true);
            thread.start();
        } else thread = null;
    }

    /** A pressure call (any thread): shed {@code excess} bytes at the next frame. */
    public void requestShed(long excess) {
        if (excess > 0) shedRequest = Math.max(shedRequest, excess);
    }

    /** Everything the LOD holds on the device (heap chunks + the renderer's fixed objects). */
    public long held() {
        return heap.heldBytes() + sink.fixedBytes();
    }

    /** The LOD's limit now. */
    public long limit() {
        return budget.limit(memory, userBudgetMiB.getAsInt(), held());
    }

    /**
     * Render thread, once a frame before the LOD passes.
     * @param uploadBytes most slice bytes handed to the renderer this frame ({@code lod.uploadMiBPerFrame})
     * @param nowMs       wall clock (elastic relax timing)
     */
    public void frame(double camX, double camZ, Levels levels, long uploadBytes, long nowMs) {
        if (closed) return;
        frame++;
        heap.beginFrame();
        if (relocateTo >= 0 && heap.liveChunks() <= relocateTo) { // the high chunks are gone: reload what was moved out
            relocateTo = -1;
            heap.allocChunkLimit = Integer.MAX_VALUE;
            residency.replan = true;
        }
        while (!retiring.isEmpty() && (Long) retiring.peekFirst()[0] + framesInFlight <= frame)
            slices.release((ResidencySlices.Slice) retiring.pollFirst()[1]);
        residency.camX = camX;
        residency.camZ = camZ;
        if (detailDiv > 1 && !budget.shrunk() && nowMs - budget.lastPressure() >= RESTORE_QUIET_MS) {
            detailDiv = 1; // pressure is over: the full-detail window comes back (the planner loads the rings out again)
            residency.replan = true;
        }
        residency.levels = levels; // the caller (LodDriver) already applied the pressure step: renderer.effective(), the same windows the draw uses

        long fixed = sink.fixedBytes();
        long s = shedRequest;
        if (s > 0) {
            shedRequest = 0;
            if (nowMs - lastShedAt >= SHED_COOLDOWN_MS) {
                lastShedAt = nowMs;
                shed(s, camX, camZ, nowMs);
            }
        }
        long limit = limit();
        // user budget lowered / driver headroom gone (not while a shrink waits for its chunks to be freed)
        if (relocateTo < 0 && held() > limit && heap.resident() > 0) shedTo(limit, camX, camZ);
        budget.relax(nowMs);

        for (Long col; (col = residency.expectChanged.poll()) != null; ) sink.expectChanged(col);
        for (SectionKey k; (k = residency.evict.poll()) != null; ) if (heap.holds(k)) leaving.putIfAbsent(k, nowMs);
        leave(levels, camX, camZ, nowMs);

        long heapLimit = Math.max(0, limit - fixed);
        long sent = 0;
        while (sent < uploadBytes) {
            ResidencySlices.Slice sl = residency.ready.poll();
            if (sl == null) break;
            SectionKey k = sl.key;
            if (!heap.holds(k) && !residency.known.contains(k)) { // evicted while it waited
                skipped++;
                slices.release(sl);
                continue;
            }
            ResidencyHeap.Span old = heap.span(k);
            ResidencyHeap.Span span = sink.accepts(k) ? heap.alloc(k, sl.length, heapLimit) : null; // VL-6: no slot = no room
            if (span == null) {
                dropped++;
                slices.release(sl);
                if (old != null) sink.evict(k, old); // an update lost its old span too
                leaving.remove(k);
                residency.known.remove(k);
                // LOD-GAPS: room held by leaving sections, or freed in the last frames, comes back after the reuse delay: read it
                // again at the next plan instead of capping its level (a cap there was a ring until the camera moved 256 blocks)
                if (nowMs - softSince > SHED_COOLDOWN_MS) {
                    softSince = nowMs;
                    softDrops = 0;
                }
                if ((!leaving.isEmpty() || heap.delayedFrees() > 0 || sink.roomComing()) && softDrops++ < SOFT_DROPS) {
                    relocating.remove(k);
                    for (int i = 0; i < 256 && !leaving.isEmpty(); i++) evictOne(leaving.keySet().iterator().next());
                    residency.replan = true;
                    continue;
                }
                // nextDown: Vista capped AT the distance, so the sections at exactly that distance (the camera's own column at
                // dmin 0) were read and dropped again at every plan; VL-5 caps just below it
                if (!relocating.remove(k)) {
                    // a section only a zoom wants must never cap the ordinary windows: the zoom stops loading instead (VL-8)
                    // a fallback section that does not fit caps its level too: the next coarser one fills in (LOD-GAPS)
                    if (inBaseWindows(k) || residency.fallback.contains(k)) residency.cap(k.level(), Math.nextDown(Residency.range(k, camX, camZ)[0]));
                    else residency.zoomBudgetFull = true;
                }
                continue;
            }
            relocating.remove(k);
            leaving.remove(k);
            sink.upload(sl, span);
            retiring.addLast(new Object[]{frame, sl});
            uploaded++;
            uploadedBytes += sl.length;
            sent += sl.length;
        }
    }

    /** Whether the ordinary (unzoomed) windows load this section, keep margin included. */
    private boolean inBaseWindows(SectionKey k) {
        Levels lv = residency.levels;
        if (lv == null || k.level() >= lv.count()) return false;
        double[] r = Residency.range(k, residency.camX, residency.camZ);
        return r[1] >= lv.loadFrom(k.level()) - Levels.KEEP && r[0] <= lv.loadTo(k.level()) + Levels.KEEP;
    }

    /** LOD-GAPS: leaving sections go once replaced (or wanted again, or too old). */
    private void leave(Levels levels, double camX, double camZ, long nowMs) {
        if (leaving.isEmpty()) return;
        int n = 0;
        List<SectionKey> go = new ArrayList<>(), stay = new ArrayList<>();
        for (var it = leaving.entrySet().iterator(); it.hasNext() && n < LEAVE_CHECKS; n++) {
            var e = it.next();
            SectionKey k = e.getKey();
            if (!heap.holds(k) || residency.known.contains(k)) { // gone already, or the planner wants it again
                it.remove();
                continue;
            }
            if (nowMs - e.getValue() >= LEAVE_MAX_MS) {
                leaveTimeouts++;
                go.add(k);
            } else if (sink.replaced(k, levels, camX, camZ)) go.add(k);
            else stay.add(k);
        }
        for (SectionKey k : go) {
            evictOne(k);
            leftLate++;
        }
        // round robin: the ones checked and kept go to the back, so the next frame checks the rest first
        if (leaving.size() > LEAVE_CHECKS) for (SectionKey k : stay) leaving.put(k, leaving.remove(k));
    }

    /** Sections still resident after the planner let them go (LOD-GAPS). */
    public int leaving() {
        return leaving.size();
    }

    private void evictOne(SectionKey k) {
        leaving.remove(k);
        ResidencyHeap.Span sp = heap.free(k);
        if (sp != null) sink.evict(k, sp);
        evicted++;
    }

    /** The levels the planner (and, once the renderer asks, the draw) use now: {@code levels} with the pressure step applied. */
    public Levels effective(Levels levels) {
        int d = detailDiv;
        if (d <= 1 || levels == null) return levels;
        if (levels != effSource || d != effDiv) { // one instance per source: the planner replans on identity change
            effSource = levels;
            effDiv = d;
            effLevels = levels.withDetailDiv(d);
        }
        return effLevels;
    }

    /** 1 = full-detail window, 2 = halved by memory pressure (RQ-VL5-a). */
    public int detailDiv() {
        return detailDiv;
    }

    /**
     * A pressure episode: lower the elastic limit by {@code excess}, first halve the full-detail window (evicting what the
     * halved plan no longer wants: the horizon stays), then shed coarsest / farthest only for what is still over.
     */
    private void shed(long excess, double camX, double camZ, long nowMs) {
        sheds++;
        long limit = budget.pressure(excess, held(), nowMs);
        limit = Math.min(limit, budget.limit(memory, userBudgetMiB.getAsInt(), held()));
        Levels lv = residency.levels;
        if (windowStep && detailDiv == 1 && lv != null) {
            detailDiv = 2;
            Levels half = effective(lv);
            if (half.same(lv)) detailDiv = 1; // the window cannot shrink any more: straight to step 2
            else {
                residency.levels = half;
                residency.replan = true;
                lastShed.clear();
                for (SectionKey k : new ArrayList<>(heap.placements().keySet())) {
                    double[] r = Residency.range(k, camX, camZ);
                    if (k.level() >= half.count() || r[1] < half.loadFrom(k.level()) || r[0] > half.loadTo(k.level())) {
                        evictOne(k);
                        residency.known.remove(k);
                        shedEvicted++;
                    }
                }
            }
        }
        shedTo(limit, camX, camZ);
    }

    /**
     * Evicts coarsest / farthest first until the used heap fits in the chunks the limit allows (90% full, room for
     * updates), caps the planner per level at the nearest evicted distance, then evicts what still lies in chunks past
     * that count (the planner reloads them into the low chunks; their chunks are freed once empty).
     */
    void shedTo(long limit, double camX, double camZ) {
        long heapLimit = Math.max(0, limit - sink.fixedBytes());
        int keepChunks = (int) (heapLimit / heap.chunkBytes);
        long target = (long) (keepChunks * heap.chunkBytes * 0.9);
        if (heap.usedBytes() > target) {
            lastShed.clear();
            List<Object[]> order = new ArrayList<>(heap.resident()); // {key, dmin}
            for (SectionKey k : heap.placements().keySet()) order.add(new Object[]{k, Residency.range(k, camX, camZ)[0]});
            order.sort((a, b) -> {
                SectionKey ka = (SectionKey) a[0], kb = (SectionKey) b[0];
                if (ka.level() != kb.level()) return Integer.compare(kb.level(), ka.level());
                return Double.compare((Double) b[1], (Double) a[1]);
            });
            long used = heap.usedBytes();
            int lastLevel = -1;
            double lastD = -1;
            for (Object[] o : order) {
                SectionKey k = (SectionKey) o[0];
                // stop at the target, but never inside one (level, distance) group: the planner cap goes just below that
                // distance, so a kept section of the same group could never be read again after a relocation
                if (used <= target && (k.level() != lastLevel || (Double) o[1] != lastD)) break;
                lastLevel = k.level();
                lastD = (Double) o[1];
                ResidencyHeap.Span sp = heap.span(k);
                used -= (long) sp.units() * ResidencyHeap.UNIT;
                evictOne(k);
                residency.known.remove(k);
                residency.cap(k.level(), Math.nextDown((Double) o[1]));
                lastShed.add(k);
                shedEvicted++;
            }
        }
        List<SectionKey> move = heap.keysFromChunk(keepChunks);
        for (SectionKey k : move) {
            evictOne(k);
            residency.known.remove(k);
            relocating.add(k);
            relocated++;
        }
        // reloading now would find the high chunks still held (freed spans wait the reuse delay): plan again once they are freed
        if (!move.isEmpty()) {
            relocateTo = keepChunks;
            heap.allocChunkLimit = keepChunks; // sections loaded meanwhile (the window step's rings) must not refill the draining chunks
        }
    }

    /** Wall-clock ms of the last shed episode. */
    public long lastShedAt() {
        return lastShedAt;
    }

    /** Test / debug: run one residency step on the caller's thread (no thread started). */
    public void step(long nowMs) {
        residency.step(nowMs);
    }

    public String stats() {
        return String.format("lod: held %d / limit %d MiB%s; %d uploaded (%d MiB), %d evicted, %d dropped, %d skipped, %d shed + %d relocated in %d episodes; %d leaving (%d left once replaced, %d timed out), %d fallback columns; %s; %s; residency plan %d ms, %d candidates, %d ready",
                held() >> 20, limit() >> 20, budget.shrunk() ? " (elastic " + (budget.elastic() >> 20) + ")" : "",
                uploaded, uploadedBytes >> 20, evicted, dropped, skipped, shedEvicted, relocated, sheds, leaving.size(), leftLate, leaveTimeouts,
                residency.fallbackColumns, heap.stats(), slices.stats(), residency.lastPlanMs, residency.candidates, residency.ready.size());
    }

    /**
     * VL-6: stops the residency thread (it reads the store and writes into the slice memory) and waits for it; nothing else.
     * Any thread: the integrated server's stop (before it closes the stores) and world unload (before the staging is freed).
     */
    public void stopReading() {
        residency.stop();
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) LOG_STOP.warn("Distant Terrain: the residency thread did not stop within 2 s");
        }
    }

    private static final org.apache.logging.log4j.Logger LOG_STOP = org.apache.logging.log4j.LogManager.getLogger("Iroh");

    /** Frees everything this client holds. The caller makes sure no frame in flight still reads the slices or the heap. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (registered) MemoryGuard.removePressureListener(listener);
        residency.stop();
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (SectionKey k : new ArrayList<>(heap.placements().keySet())) {
            ResidencyHeap.Span sp = heap.span(k);
            sink.evict(k, sp);
        }
        heap.clear();
        relocating.clear();
        leaving.clear();
        retiring.clear();
        residency.ready.clear();
        residency.known.clear();
        slices.releaseAll();
    }
}
