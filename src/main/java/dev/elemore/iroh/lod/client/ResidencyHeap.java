// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Span allocator originally Vista's SpanAllocator (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * VL-5: the CPU side of the LOD voxel heap as an ELASTIC set of fixed-size chunks (docs/VISTA-IN-IROH.md 2.5 "chunked
 * device-local buffers", 2.7 "elastic owner"). A packed section gets an exact span of 1 KiB units inside one chunk
 * (best fit, lowest chunk first, so the high chunks empty out first). A chunk is created only when no chunk has room,
 * Iroh's budget for the LOD allows it ({@code limitBytes}) and the {@link Gate} (MemoryShares' LOD account: its share
 * plus MemoryGuard's total check) agrees; it is freed as soon as it is empty. The GPU buffers behind the chunks are the
 * renderer's ({@link Backing}, card VL-6); tests back them with HeadlessGpuDevice buffers or plain objects.
 * <p>
 * Freed spans wait {@code reuseDelay} frames before reuse (a frame in flight may still mesh from the old bytes).
 * Render thread only.
 */
public final class ResidencyHeap {
    public static final int UNIT = 1024;

    /** The device memory behind a chunk. {@code create} returns null when refused; {@code free} must defer the real free past
     *  the frames in flight (Iroh's GpuResource.close does). */
    public interface Backing {
        Object create(int index, long bytes);

        void free(Object chunk);
    }

    /** The owner's account (game: {@code MemoryShares.Account.game(Owner.LOD)}). */
    public interface Gate {
        boolean reserve(long bytes);

        void release(long bytes);
    }

    /** Where a section lives: chunk index, first unit, units. */
    public record Span(int chunk, int unit, int units) {
        public long byteOffset() {
            return (long) unit * UNIT;
        }
    }

    private static final class Chunk {
        final Object gpu;
        final Spans spans;
        int live;

        Chunk(Object gpu, int units) {
            this.gpu = gpu;
            this.spans = new Spans(units);
        }
    }

    public final long chunkBytes;
    private final int chunkUnits, maxChunks, reuseDelay;
    private final Backing backing;
    private final Gate gate;
    private final List<Chunk> chunks = new ArrayList<>(); // index = chunk number; null = freed slot
    private final Map<SectionKey, Span> where = new HashMap<>();
    private final ArrayDeque<long[]> delayed = new ArrayDeque<>(); // {frame, chunk, unit, units}
    private long frame;
    public long created, freed, refusedChunks, refusedSpans;
    public String lastRefusal = "";

    /**
     * @param chunkBytes size of one chunk (game 256 MiB; a multiple of {@link #UNIT})
     * @param maxChunks  most chunks ever (the startup rung's voxel heap / chunkBytes)
     * @param reuseDelay frames a freed span waits (frames in flight)
     */
    public ResidencyHeap(long chunkBytes, int maxChunks, int reuseDelay, Backing backing, Gate gate) {
        if (chunkBytes <= 0 || chunkBytes % UNIT != 0 || chunkBytes / UNIT > Integer.MAX_VALUE) throw new IllegalArgumentException("chunk size " + chunkBytes);
        if (chunkBytes < ResidencySlices.MAX_PACKED) throw new IllegalArgumentException("chunk smaller than one packed section");
        this.chunkBytes = chunkBytes;
        this.chunkUnits = (int) (chunkBytes / UNIT);
        this.maxChunks = Math.max(1, maxChunks);
        this.reuseDelay = Math.max(0, reuseDelay);
        this.backing = backing;
        this.gate = gate;
    }

    /** Start of a render frame: spans freed {@code reuseDelay} frames ago become reusable; empty chunks are freed. */
    public void beginFrame() {
        frame++;
        while (!delayed.isEmpty() && delayed.peekFirst()[0] + reuseDelay < frame) {
            long[] d = delayed.pollFirst();
            Chunk c = chunks.get((int) d[1]);
            c.spans.free((int) d[2], (int) d[3]);
        }
        freeEmptyChunks();
    }

    /** RQ-VL5-a: while a shrink drains the chunks from this index up, new spans go only into the chunks below it (default: all). */
    public volatile int allocChunkLimit = Integer.MAX_VALUE;

    /**
     * A span for {@code bytes} of {@code key} (a key already placed is freed first: an update), or null when no chunk has
     * room and a new one is over {@code limitBytes} (what the LOD may hold in all), refused by the gate, refused by the
     * device, or past {@code maxChunks}.
     */
    public Span alloc(SectionKey key, int bytes, long limitBytes) {
        free(key);
        int units = Math.max(1, (bytes + UNIT - 1) / UNIT);
        for (int i = 0, n = Math.min(chunks.size(), allocChunkLimit); i < n; i++) {
            Chunk c = chunks.get(i);
            if (c == null) continue;
            int u = c.spans.alloc(units);
            if (u >= 0) return place(key, i, c, u, units);
        }
        int slot = chunks.indexOf(null);
        int live = liveChunks();
        if (live >= maxChunks) return refuse("all " + maxChunks + " chunks in use");
        if (heldBytes() + chunkBytes > limitBytes)
            return refuse("a new " + (chunkBytes >> 20) + " MiB chunk would pass the LOD limit " + (limitBytes >> 20) + " MiB (holds " + (heldBytes() >> 20) + ")");
        if (!gate.reserve(chunkBytes)) return refuse("share / guard refused a " + (chunkBytes >> 20) + " MiB chunk");
        int index = slot >= 0 ? slot : chunks.size();
        Object gpu;
        try {
            gpu = backing.create(index, chunkBytes);
        } catch (RuntimeException e) {
            gate.release(chunkBytes);
            throw e;
        }
        if (gpu == null) {
            gate.release(chunkBytes);
            return refuse("device refused a " + (chunkBytes >> 20) + " MiB chunk");
        }
        Chunk c = new Chunk(gpu, chunkUnits);
        if (slot >= 0) chunks.set(slot, c);
        else chunks.add(c);
        created++;
        int u = c.spans.alloc(units);
        return place(key, index, c, u, units);
    }

    private Span refuse(String why) {
        refusedSpans++;
        if (why.contains("chunk")) refusedChunks++;
        lastRefusal = why;
        return null;
    }

    private Span place(SectionKey key, int index, Chunk c, int unit, int units) {
        Span s = new Span(index, unit, units);
        c.live++;
        where.put(key, s);
        return s;
    }

    /** Frees {@code key}'s span (after the reuse delay); returns the span it had, or null. */
    public Span free(SectionKey key) {
        Span s = where.remove(key);
        if (s == null) return null;
        Chunk c = chunks.get(s.chunk());
        c.live--;
        if (reuseDelay == 0) c.spans.free(s.unit(), s.units());
        else delayed.addLast(new long[]{frame, s.chunk(), s.unit(), s.units()});
        return s;
    }

    /** Frees every chunk with no live section and no span waiting for reuse. */
    public int freeEmptyChunks() {
        int n = 0;
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            if (c == null || c.live > 0 || waiting(i)) continue;
            chunks.set(i, null);
            backing.free(c.gpu);
            gate.release(chunkBytes);
            freed++;
            n++;
        }
        while (!chunks.isEmpty() && chunks.get(chunks.size() - 1) == null) chunks.remove(chunks.size() - 1);
        return n;
    }

    private boolean waiting(int chunk) {
        for (long[] d : delayed) if (d[1] == chunk) return true;
        return false;
    }

    /** Freed spans still waiting out the reuse delay (LOD-GAPS: room that comes back in a frame or two). */
    public int delayedFrees() {
        return delayed.size();
    }

    public Span span(SectionKey key) {
        return where.get(key);
    }

    public boolean holds(SectionKey key) {
        return where.containsKey(key);
    }

    public Map<SectionKey, Span> placements() {
        return java.util.Collections.unmodifiableMap(where);
    }

    /** The GPU object of chunk {@code i} (renderer: the buffer a span's bytes go into). */
    public Object chunk(int i) {
        Chunk c = i < chunks.size() ? chunks.get(i) : null;
        return c == null ? null : c.gpu;
    }

    public int liveChunks() {
        int n = 0;
        for (Chunk c : chunks) if (c != null) n++;
        return n;
    }

    public long heldBytes() {
        return liveChunks() * chunkBytes;
    }

    public long usedBytes() {
        long u = 0;
        for (Span s : where.values()) u += s.units();
        return u * UNIT;
    }

    public int resident() {
        return where.size();
    }

    /** Keys whose span is in a chunk numbered {@code from} or higher (relocation after a shrink). */
    public List<SectionKey> keysFromChunk(int from) {
        List<SectionKey> out = new ArrayList<>();
        for (var e : where.entrySet()) if (e.getValue().chunk() >= from) out.add(e.getKey());
        return out;
    }

    /** Close: every chunk freed, the account emptied. */
    public void clear() {
        where.clear();
        delayed.clear();
        for (Chunk c : chunks)
            if (c != null) {
                backing.free(c.gpu);
                gate.release(chunkBytes);
                freed++;
            }
        chunks.clear();
    }

    public String stats() {
        return String.format("heap: %d sections, %d chunks x %d MiB = %d MiB held, %d MiB used, %d created / %d freed, %d refused (%s)",
                where.size(), liveChunks(), chunkBytes >> 20, heldBytes() >> 20, usedBytes() >> 20, created, freed, refusedSpans, lastRefusal);
    }

    /** Best-fit allocator of unit spans, lowest address on ties, merging neighbours on free (Vista's SpanAllocator). */
    static final class Spans {
        private final TreeMap<Integer, Integer> byStart = new TreeMap<>();
        private final TreeMap<Integer, TreeSet<Integer>> byLength = new TreeMap<>();
        private long used;

        Spans(int units) {
            add(0, units);
        }

        int alloc(int units) {
            Map.Entry<Integer, TreeSet<Integer>> fit = byLength.ceilingEntry(units);
            if (fit == null) return -1;
            int start = fit.getValue().first();
            int len = fit.getKey();
            remove(start, len);
            if (len > units) add(start + units, len - units);
            used += units;
            return start;
        }

        void free(int start, int units) {
            used -= units;
            Map.Entry<Integer, Integer> before = byStart.floorEntry(start - 1);
            if (before != null && before.getKey() + before.getValue() == start) {
                remove(before.getKey(), before.getValue());
                units += before.getValue();
                start = before.getKey();
            }
            Integer afterLen = byStart.get(start + units);
            if (afterLen != null) {
                remove(start + units, afterLen);
                units += afterLen;
            }
            add(start, units);
        }

        long usedUnits() {
            return used;
        }

        private void add(int start, int len) {
            byStart.put(start, len);
            byLength.computeIfAbsent(len, k -> new TreeSet<>()).add(start);
        }

        private void remove(int start, int len) {
            byStart.remove(start);
            TreeSet<Integer> s = byLength.get(len);
            s.remove(start);
            if (s.isEmpty()) byLength.remove(len);
        }
    }
}
