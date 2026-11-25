// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * VL-5: the upload slices of the residency read path. One direct (off-heap) ring that the native store writes packed
 * sections into ({@code LodStore.getPackedInto}): in the game the LOD renderer hands in its persistently mapped
 * host-visible staging memory, so a section goes disk -> inflate scratch (Rust) -> this memory -> GPU copy, and never
 * through a Java {@code byte[]} (Vista's path copied it three times: byte[] from JNI, a direct buffer, the staging ring).
 * <p>
 * One producer (the residency thread: {@link #read}) and one consumer (the render thread: {@link #release}, in any
 * order). A slice never wraps the end of the ring (the GPU copy wants one range); the space it skips at the end is
 * released with it. Space comes back in allocation order once every earlier slice was released. Slices are 16-byte
 * aligned (the scatter and copy shaders read words).
 * <p>
 * Write-combined mapped memory is fine here: the Rust side inflates into a cached scratch buffer and copies the
 * finished bytes in one sequential memcpy (inflating straight into WC memory would read back its own window).
 */
public final class ResidencySlices {
    /** Largest packed section: header 8 + palette 32768 x 4 + indices 32768 x 16 bits = 196 616 bytes. */
    public static final int MAX_PACKED = 8 + 32768 * 4 + 32768 * 2;
    public static final int ALIGN = 16;

    /** One section's bytes in the ring: {@code [offset, offset + length)} of {@link #memory()}. */
    public static final class Slice {
        public final SectionKey key;
        public final int offset, length;
        /** true when the section was already resident and its stored content changed */
        public final boolean update;
        final long end; // monotonic position one past this slice (and the skipped tail before it, if any)
        boolean released;

        Slice(SectionKey key, int offset, int length, boolean update, long end) {
            this.key = key;
            this.offset = offset;
            this.length = length;
            this.update = update;
            this.end = end;
        }

        @Override
        public String toString() {
            return key + "@" + offset + "+" + length;
        }
    }

    /** What {@link #read} got: a slice, NOT_STORED (the store has no such section) or FULL (no room now: plan it again). */
    public enum Status { OK, NOT_STORED, FULL }

    /** The store call: write the packed section into {@code [offset, offset + capacity)} of {@code dst}; return as
     *  {@code LodStore.getPackedInto} does (length, -1 absent, {@code -(needed) - 2} too small). */
    @FunctionalInterface
    public interface Reader {
        int read(SectionKey key, ByteBuffer dst, int offset, int capacity);
    }

    private final ByteBuffer mem;
    private final int capacity;
    private long head, tail;                       // monotonic write / reclaim positions; used = head - tail
    private final ArrayDeque<Slice> order = new ArrayDeque<>(); // allocation order, for in-order reclaim
    private Status last = Status.OK;
    private long slices, bytes, retries, skipped, skips;

    /** @param memory a direct buffer (game: the renderer's mapped staging slice; tests: off-heap memory) */
    public ResidencySlices(ByteBuffer memory) {
        if (!memory.isDirect()) throw new IllegalArgumentException("upload slices need direct memory");
        if (memory.capacity() < MAX_PACKED + ALIGN) throw new IllegalArgumentException("ring smaller than one packed section");
        this.mem = memory;
        this.capacity = memory.capacity() & ~(ALIGN - 1);
    }

    public ByteBuffer memory() {
        return mem;
    }

    public int capacity() {
        return capacity;
    }

    public synchronized long used() {
        return head - tail;
    }

    /** Whether a full-size section might not fit right now (the planner then counts the candidate as pending, as Vista did at 64 MiB). */
    public synchronized boolean nearlyFull() {
        return capacity - (head - tail) < MAX_PACKED + ALIGN;
    }

    public synchronized Status lastStatus() {
        return last;
    }

    /**
     * Residency thread: reads {@code key} into the next free slice. Returns the slice, or null with {@link #lastStatus()}
     * NOT_STORED or FULL. The store call runs without holding the ring's lock (only the producer moves {@code head}).
     */
    public Slice read(SectionKey key, boolean update, Reader reader) {
        for (int attempt = 0; attempt < 3; attempt++) {
            long h, t;
            synchronized (this) {
                h = head;
                t = tail;
            }
            int pos = (int) (h % capacity);
            long free = capacity - (h - t);
            int toEnd = capacity - pos;
            int cap = (int) Math.min(Math.min(free, toEnd), MAX_PACKED);
            if (cap <= 0) return status(Status.FULL);
            int n = reader.read(key, mem, pos, cap);
            if (n == -1) return status(Status.NOT_STORED);
            if (n >= 0) return commit(key, update, pos, n, 0);
            int needed = -n - 2;
            retries++;
            // too small: the room left before the end of the ring is too short -> skip it if the start has room
            if (needed <= toEnd || needed > MAX_PACKED) return status(Status.FULL); // not an end-of-ring problem: wait
            long freeAfterSkip = free - toEnd;
            if (freeAfterSkip < needed) return status(Status.FULL);
            int m = reader.read(key, mem, 0, (int) Math.min(freeAfterSkip, MAX_PACKED));
            if (m == -1) return status(Status.NOT_STORED);
            if (m >= 0) return commit(key, update, 0, m, toEnd);
            // the section grew between the calls (a store write): try again from the top
        }
        return status(Status.FULL);
    }

    private synchronized Status setLast(Status s) {
        last = s;
        return s;
    }

    private Slice status(Status s) {
        setLast(s);
        return null;
    }

    private synchronized Slice commit(SectionKey key, boolean update, int pos, int n, int skip) {
        int span = (n + ALIGN - 1) & ~(ALIGN - 1);
        if (span == 0) span = ALIGN;
        head += skip + span;
        if (skip > 0) {
            skipped += skip;
            skips++;
        }
        Slice s = new Slice(key, pos, n, update, head);
        order.addLast(s);
        slices++;
        bytes += n;
        last = Status.OK;
        return s;
    }

    /** Render thread (any order, once the GPU copy that reads it has finished): the slice's space can be reused. */
    public synchronized void release(Slice s) {
        if (s == null || s.released) return;
        s.released = true;
        while (!order.isEmpty() && order.peekFirst().released) tail = order.pollFirst().end;
    }

    /** Releases every slice (dimension change, close): only when nothing on the GPU still reads the memory. */
    public synchronized void releaseAll() {
        for (Slice s : order) s.released = true;
        order.clear();
        tail = head;
    }

    /** How often a slice skipped the end of the ring (wrapped to the start). */
    public synchronized long endSkips() {
        return skips;
    }

    public synchronized int live() {
        return order.size();
    }

    public synchronized String stats() {
        return String.format("slices: %d live, %d / %d KiB used, %d read (%d MiB), %d end skips, %d retries",
                order.size(), (head - tail) >> 10, capacity >> 10, slices, bytes >> 20, skips, retries);
    }
}
