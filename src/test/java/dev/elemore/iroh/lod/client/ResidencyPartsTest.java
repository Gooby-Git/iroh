// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** VL-5 pure unit cases: the slice ring (wrap, full, out-of-order release, too-small retry) and the chunked heap. */
class ResidencyPartsTest {
    static SectionKey key(int i) {
        return new SectionKey(0, i, 0, 0);
    }

    /** A fake store: section i has {@code len[i]} bytes of value i; returns the LodStore.getPackedInto convention. */
    static ResidencySlices.Reader fake(int... len) {
        return (k, dst, off, cap) -> {
            int i = k.x();
            if (i >= len.length || len[i] < 0) return -1;
            if (len[i] > cap) return -len[i] - 2;
            for (int b = 0; b < len[i]; b++) dst.put(off + b, (byte) i);
            return len[i];
        };
    }

    @Test
    void ringWrapsFillsAndReclaimsInOrder() {
        int cap = 2 * ResidencySlices.MAX_PACKED + 64;
        ResidencySlices r = new ResidencySlices(ByteBuffer.allocateDirect(cap));
        int big = 150_000;
        ResidencySlices.Reader rd = fake(big, big, big, -1, 100);
        ResidencySlices.Slice a = r.read(key(0), false, rd), b = r.read(key(1), false, rd);
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(0, a.offset);
        assertNull(r.read(key(2), false, rd), "no room for a third");
        assertEquals(ResidencySlices.Status.FULL, r.lastStatus());
        assertNull(r.read(key(3), false, rd));
        assertEquals(ResidencySlices.Status.NOT_STORED, r.lastStatus());
        r.release(b); // out of order: nothing reclaimed until a is released
        assertNull(r.read(key(2), false, rd), "b released first: a still pins the start");
        r.release(a);
        assertEquals(0, r.used(), "both reclaimed");
        ResidencySlices.Slice c = r.read(key(2), false, rd);
        assertNotNull(c, "fits now: skips the end of the ring and wraps");
        assertEquals(0, c.offset, "wrapped to the start");
        assertEquals(1, r.endSkips());
        for (int i = 0; i < big; i += 997) assertEquals(2, r.memory().get(c.offset + i), "bytes written in place");
        ResidencySlices.Slice d = r.read(key(4), false, rd);
        assertNotNull(d);
        assertEquals(0, d.offset % ResidencySlices.ALIGN);
        r.release(c);
        r.release(d);
        assertEquals(0, r.used());
        assertThrows(IllegalArgumentException.class, () -> new ResidencySlices(ByteBuffer.allocate(1 << 20)), "heap buffers refused");
    }

    @Test
    void heapChunksComeAndGo() {
        long[] gate = {0};
        int[] live = {0};
        List<Integer> refuseAt = new ArrayList<>(List.of(3));
        ResidencyHeap h = new ResidencyHeap(256 * 1024, 8, 1, new ResidencyHeap.Backing() {
            @Override public Object create(int index, long bytes) {
                if (refuseAt.contains(index)) return null;
                live[0]++;
                return index;
            }

            @Override public void free(Object c) {
                live[0]--;
            }
        }, new ResidencyHeap.Gate() {
            @Override public boolean reserve(long b) { gate[0] += b; return true; }
            @Override public void release(long b) { gate[0] -= b; }
        });
        long limit = 1L << 30;
        // 100 KiB sections: two per 256 KiB chunk
        for (int i = 0; i < 6; i++) assertNotNull(h.alloc(key(i), 100 * 1024, limit), "section " + i);
        assertEquals(3, h.liveChunks());
        assertNull(h.alloc(key(6), 100 * 1024, limit), "device refuses chunk 3");
        assertEquals(3 * 256 * 1024, gate[0], "a refused chunk releases its reservation");
        assertNull(h.alloc(key(7), 100 * 1024, 3 * 256 * 1024), "over the LOD limit");
        refuseAt.clear();
        // free both sections of chunk 1: freed after the reuse delay, then the chunk itself
        SectionKey inChunk1a = null, inChunk1b = null;
        for (var e : h.placements().entrySet())
            if (e.getValue().chunk() == 1) {
                if (inChunk1a == null) inChunk1a = e.getKey();
                else inChunk1b = e.getKey();
            }
        h.free(inChunk1a);
        h.free(inChunk1b);
        h.beginFrame();
        assertEquals(3, h.liveChunks(), "spans still waiting the reuse delay");
        h.beginFrame();
        h.beginFrame();
        assertEquals(2, h.liveChunks(), "empty chunk freed");
        assertEquals(2 * 256 * 1024, gate[0]);
        ResidencyHeap.Span s = h.alloc(key(8), 200 * 1024, limit);
        assertEquals(1, s.chunk(), "the freed slot is reused first (lowest chunk)");
        assertEquals(List.of(key(8)), h.keysFromChunk(1).stream().filter(k -> k.equals(key(8))).toList());
        h.clear();
        assertEquals(0, gate[0]);
        assertEquals(0, live[0]);
    }
}
