// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VL-5 acceptance "0 byte[] allocations per section on the read path", on a real store copy with the native store:
 * (1) exact: the thread's allocated bytes per section read into a slice vs Vista's getPackedOrUniform byte[] path;
 * (2) JFR (jdk.ObjectAllocationSample unthrottled + jdk.ObjectAllocationInNewTLAB / OutsideTLAB, with stacks): no
 * byte[] allocation whose stack passes through the residency read path or the planner, while the Vista path (negative
 * control) shows them.
 */
class ResidencyAllocTest {
    static Path copy;
    static LodStore store;
    static List<SectionKey> keys;

    @BeforeAll
    static void open() throws Exception {
        if (!RealStores.available("minecraft/overworld")) return;
        copy = RealStores.copy("minecraft/overworld");
        store = new LodStore(copy);
        // the stand set at 4096 (what a world join reads)
        ResidencySlices sl = new ResidencySlices(ByteBuffer.allocateDirect(64 << 20));
        Residency r = new Residency(store, sl, java.util.concurrent.ConcurrentHashMap.newKeySet());
        r.camX = r.camZ = 0;
        Levels lv = Levels.of(4096, 192, 800, 10);
        for (int i = 0; i < 1000; i++) {
            r.plan(lv);
            for (ResidencySlices.Slice s; (s = r.ready.poll()) != null; ) sl.release(s);
            if (r.candidates == 0) break;
        }
        keys = new ArrayList<>(r.known);
        r.stop();
    }

    @AfterAll
    static void close() throws Exception {
        if (store != null) store.close();
        RealStores.delete(copy);
    }

    static long allocated() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getCurrentThreadAllocatedBytes();
    }

    /** The new read path: straight into the slice ring, released at once. Returns bytes read. */
    static long readSlices(ResidencySlices sl, ResidencySlices.Reader reader) {
        long n = 0;
        for (SectionKey k : keys) {
            ResidencySlices.Slice s = sl.read(k, false, reader);
            if (s != null) {
                n += s.length;
                sl.release(s);
            }
        }
        return n;
    }

    /** Vista's read path (negative control). */
    static long readArrays() {
        long n = 0;
        for (SectionKey k : keys) {
            byte[] b = store.getPackedOrUniform(k);
            if (b != null) n += b.length;
        }
        return n;
    }

    @Test
    void noByteArraysOnTheReadPath() throws Exception {
        Assumptions.assumeTrue(store != null, "no store copy");
        assertTrue(store.isNative() || !Boolean.getBoolean("iroh.lod.nativeRequired"), "native store required");
        Assumptions.assumeTrue(store.isNative(), "the Java fallback store returns byte[] by design (macOS); this checks the native path");
        ResidencySlices sl = new ResidencySlices(ByteBuffer.allocateDirect(8 << 20));
        ResidencySlices.Reader reader = store::getPackedInto;
        for (int w = 0; w < 3; w++) { // warm up (JIT, page cache)
            readSlices(sl, reader);
            readArrays();
        }
        long a0 = allocated();
        long bytesNew = readSlices(sl, reader);
        long a1 = allocated();
        long bytesOld = readArrays();
        long a2 = allocated();
        double perNew = (a1 - a0) / (double) keys.size(), perOld = (a2 - a1) / (double) keys.size();
        System.out.printf("read path, %d sections (%d MiB packed): slices %.1f B allocated / section, Vista byte[] path %.0f B / section%n",
                keys.size(), bytesNew >> 20, perNew, perOld);
        assertEquals(bytesOld, bytesNew, "same bytes either way");
        assertTrue(perOld > 1000, "negative control: the byte[] path allocates the packed bytes");
        assertTrue(perNew < 128, "slice path: no packed bytes on the heap (" + perNew + " B / section is only the Slice record + key)");

        // JFR with stacks
        Path jfr = Files.createTempFile("vl5-alloc", ".jfr");
        try (Recording rec = new Recording()) {
            rec.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "off");
            rec.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace();
            rec.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace();
            rec.start();
            readSlices(sl, reader);
            // the whole planner from an empty state too (has / uniform / skyLit / read for every candidate)
            Residency r = new Residency(store, new ResidencySlices(ByteBuffer.allocateDirect(64 << 20)), java.util.concurrent.ConcurrentHashMap.newKeySet());
            r.camX = r.camZ = 0;
            Levels lv = Levels.of(4096, 192, 800, 10);
            r.plan(lv);
            r.stop();
            readArrays(); // negative control inside the same recording
            rec.stop();
            rec.dump(jfr);
        }
        int newPath = 0, oldPath = 0, events = 0;
        List<String> examples = new ArrayList<>();
        for (RecordedEvent e : RecordingFile.readAllEvents(jfr)) {
            if (!e.getEventType().getName().startsWith("jdk.ObjectAllocation")) continue;
            events++;
            String cls = e.getClass("objectClass").getName();
            if (!"byte[]".equals(cls) && !"[B".equals(cls)) continue;
            if (e.getStackTrace() == null) continue;
            boolean mine = false, vista = false;
            for (RecordedFrame f : e.getStackTrace().getFrames()) {
                String m = f.getMethod().getType().getName() + "." + f.getMethod().getName();
                if (m.endsWith("ResidencySlices.read") || m.endsWith("Residency.plan") || m.endsWith("LodStore.getPackedInto")) mine = true;
                if (m.endsWith("LodStore.getPackedOrUniform") || m.endsWith("ResidencyAllocTest.readArrays")) vista = true;
            }
            if (mine && !vista) {
                newPath++;
                if (examples.size() < 3) examples.add(e.getStackTrace().getFrames().stream().limit(8).map(f -> f.getMethod().getName()).toList().toString());
            }
            if (vista) oldPath++;
        }
        Files.deleteIfExists(jfr);
        System.out.println("JFR: " + events + " allocation events; byte[] on the slice read path / planner: " + newPath + ", on Vista's byte[] path: " + oldPath);
        assertTrue(oldPath > 0, "negative control: JFR sees the byte[] path");
        assertEquals(0, newPath, "no byte[] on the residency read path " + examples);
    }
}
