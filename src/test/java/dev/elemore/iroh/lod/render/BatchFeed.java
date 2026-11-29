// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.ResidencyHeap;
import dev.elemore.iroh.lod.client.ResidencySlices;
import dev.elemore.iroh.lod.data.SectionKey;

import java.util.ArrayDeque;

/**
 * VL-6 tests: feeds a recorded batch to {@link LodRenderer} through the SAME calls LodClient makes (Sink.accepts,
 * ResidencySlices.read into the renderer's mapped staging memory, ResidencyHeap.alloc, Sink.upload, slices released
 * {@code framesInFlight} frames later, Sink.evict), but in the batch's order and at Vista's 768 sections a frame, so the
 * slot table fills exactly as Vista's VkLods filled it (Vista's goldens depend on nothing else of the feed).
 */
final class BatchFeed implements LodDriver.Feed {
    static final int PER_FRAME = 768;
    static final ResidencyHeap.Gate ALLOW = new ResidencyHeap.Gate() {
        @Override public boolean reserve(long bytes) { return true; }
        @Override public void release(long bytes) {}
    };

    final LodRenderer r;
    final ResidencySlices slices;
    final ResidencyHeap heap;
    private final ArrayDeque<Object[]> queue = new ArrayDeque<>(); // {SectionKey, byte[], Boolean}
    private final ArrayDeque<Object[]> retiring = new ArrayDeque<>(); // {Long frame, Slice}
    private long frame;
    long dropped, uploaded;
    /** LOD-GAPS: the batch's sections per column, the planner's drawable count in the game (LodColumns: complete once all are meshed). */
    private final java.util.Map<Long, Integer> perColumn = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<SectionKey> offered = new java.util.HashSet<>();

    BatchFeed(LodRenderer r) {
        this.r = r;
        this.slices = new ResidencySlices(r.slicesMemory());
        this.heap = new ResidencyHeap(r.chunkBytes, r.maxChunks(), r.frames, r, ALLOW);
        r.expectFrom((l, x, z) -> perColumn.getOrDefault(dev.elemore.iroh.lod.client.Residency.column(l, x, z), -1));
    }

    /** Sections of levels the rung does not draw are not uploaded (Vista: VkLods.offer). */
    void offer(SectionKey key, byte[] packed, boolean update) {
        if (key.level() >= r.rung.levels()) return;
        if (offered.add(key)) { // distinct keys, like the store (a churned section offered again is the same section)
            long col = dev.elemore.iroh.lod.client.Residency.column(key.level(), key.x(), key.z());
            perColumn.merge(col, 1, Integer::sum);
            r.expectChanged(col);
        }
        queue.addLast(new Object[]{key, packed, update});
    }

    void evict(SectionKey key) {
        queue.removeIf(o -> o[0].equals(key));
        ResidencyHeap.Span sp = heap.free(key);
        if (sp != null) r.evict(key, sp);
    }

    int queued() {
        return queue.size();
    }

    /** Between LodRenderer.beginFrame and prepare, as LodClient.frame. */
    void frame() {
        frame++;
        heap.beginFrame();
        while (!retiring.isEmpty() && (Long) retiring.peekFirst()[0] + r.frames <= frame)
            slices.release((ResidencySlices.Slice) retiring.pollFirst()[1]);
        int n = 0;
        while (n < PER_FRAME && !queue.isEmpty()) {
            Object[] o = queue.peekFirst();
            SectionKey k = (SectionKey) o[0];
            byte[] b = (byte[]) o[1];
            if (!r.accepts(k)) {
                queue.pollFirst();
                dropped++;
                continue;
            }
            ResidencySlices.Slice sl = slices.read(k, (Boolean) o[2], (key, dst, off, cap) -> {
                if (b.length > cap) return -b.length - 2;
                dst.put(off, b);
                return b.length;
            });
            if (sl == null) break; // ring full: the rest next frame
            queue.pollFirst();
            ResidencyHeap.Span span = heap.alloc(k, sl.length, Long.MAX_VALUE);
            if (span == null) {
                slices.release(sl);
                dropped++;
                continue;
            }
            r.upload(sl, span);
            retiring.addLast(new Object[]{frame, sl});
            uploaded++;
            n++;
        }
    }

    @Override
    public void frame(double camX, double camZ, dev.elemore.iroh.lod.client.Levels effective, long uploadBytes, long nowMs) {
        frame();
    }

    @Override
    public void close() {
        heap.clear();
        slices.releaseAll();
    }
}
