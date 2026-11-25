// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.nat.LodNative;
import dev.elemore.iroh.lod.nat.LodNativeLoader;
import dev.elemore.iroh.lod.store.LodStore;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * VL-5 RQ-VDES-b: JNI vs FFM (Java 25 final API) on the residency read path, measured, not assumed. Needs the
 * {@code ffi-bench} build of libiroh_lod (JNI exports + plain C twins in src/ffi.rs), loaded as THE native library so
 * both paths run the same compiled store on the same handle. Real store copy (owner's test world 5, stand set at 4096).
 * Interleaved rounds; per path the median ns per section of: the full read (pread + inflate + copy into a direct
 * slice), and the bare crossing (abi()). {@code ./gradlew lodReadBench}; last line {@code # lodffm ...}.
 */
public final class LodReadBench {
    public static void main(String[] args) throws Throwable {
        String lib = System.getProperty("iroh.lod.native");
        if (lib == null || !LodNativeLoader.load()) throw new IllegalStateException("load the ffi-bench libiroh_lod via -Diroh.lod.native");
        int rounds = Integer.getInteger("rounds", 7);
        Path copy = RealStores.copy("minecraft/overworld");
        try (Arena arena = Arena.ofConfined()) {
            // keys: the stand set a world join reads
            long[] keys;
            try (LodStore store = new LodStore(copy)) {
                ResidencySlices sl = new ResidencySlices(ByteBuffer.allocateDirect(64 << 20));
                Residency r = new Residency(store, sl, java.util.concurrent.ConcurrentHashMap.newKeySet());
                Levels lv = Levels.of(4096, 192, 800, 10);
                for (int i = 0; i < 1000; i++) {
                    r.plan(lv);
                    for (ResidencySlices.Slice s; (s = r.ready.poll()) != null; ) sl.release(s);
                    if (r.candidates == 0) break;
                }
                List<SectionKey> ks = new ArrayList<>(r.known);
                ks.sort((a, b) -> Long.compare(a.pack(), b.pack())); // file order, as the planner's column sweep mostly is
                keys = ks.stream().mapToLong(SectionKey::pack).toArray();
                r.stop();
            }
            long h = LodNative.storeOpen(copy.toAbsolutePath().toString());
            Linker linker = Linker.nativeLinker();
            SymbolLookup look = SymbolLookup.libraryLookup(Path.of(lib), arena);
            FunctionDescriptor readDesc = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT);
            MethodHandle ffm = linker.downcallHandle(look.find("iroh_lod_ffi_get_packed_into").orElseThrow(), readDesc);
            MethodHandle ffmCrit = linker.downcallHandle(look.find("iroh_lod_ffi_get_packed_into").orElseThrow(), readDesc, Linker.Option.critical(false));
            MethodHandle abi = linker.downcallHandle(look.find("iroh_lod_ffi_abi").orElseThrow(), FunctionDescriptor.of(ValueLayout.JAVA_INT));
            MethodHandle abiCrit = linker.downcallHandle(look.find("iroh_lod_ffi_abi").orElseThrow(), FunctionDescriptor.of(ValueLayout.JAVA_INT), Linker.Option.critical(false));
            int cap = ResidencySlices.MAX_PACKED;
            ByteBuffer dst = ByteBuffer.allocateDirect(cap);
            MemorySegment seg = MemorySegment.ofBuffer(dst);

            String[] names = {"jni", "ffm", "ffm-critical"};
            double[][] read = new double[3][rounds], cross = new double[3][rounds];
            long[] sums = new long[3];
            for (int w = 0; w < 2; w++) for (int p = 0; p < 3; p++) sums[p] = readAll(p, keys, h, dst, seg, cap, ffm, ffmCrit); // warm-up
            if (sums[0] != sums[1] || sums[0] != sums[2]) throw new IllegalStateException("paths disagree: " + Arrays.toString(sums));
            int calls = 5_000_000;
            for (int r = 0; r < rounds; r++)
                for (int i = 0; i < 3; i++) {
                    int p = (i + r) % 3; // rotate the order each round
                    long t0 = System.nanoTime();
                    long s = readAll(p, keys, h, dst, seg, cap, ffm, ffmCrit);
                    long t1 = System.nanoTime();
                    if (s != sums[0]) throw new IllegalStateException("bytes differ");
                    read[p][r] = (t1 - t0) / (double) keys.length;
                    long t2 = System.nanoTime();
                    long acc = crossAll(p, calls, abi, abiCrit);
                    long t3 = System.nanoTime();
                    if (acc != (long) calls * LodNative.ABI) throw new IllegalStateException("abi");
                    cross[p][r] = (t3 - t2) / (double) calls;
                }
            System.out.printf("  %d sections, %d MiB packed per pass, %d rounds interleaved, load1 %.1f%n", keys.length, sums[0] >> 20, rounds,
                    java.lang.management.ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
            double[] mr = new double[3], mc = new double[3];
            for (int p = 0; p < 3; p++) {
                mr[p] = median(read[p]);
                mc[p] = median(cross[p]);
                System.out.printf("  %-13s read %8.0f ns/section (min %.0f max %.0f)   crossing %6.1f ns/call%n", names[p], mr[p], min(read[p]), max(read[p]), mc[p]);
            }
            double gain = (mr[0] - Math.min(mr[1], mr[2])) / mr[0] * 100;
            boolean wins = gain >= 5;
            System.out.printf("# lodffm jni=%.0fns ffm=%.0fns ffmCritical=%.0fns crossJni=%.1fns crossFfm=%.1fns crossFfmCritical=%.1fns gain=%.1f%% verdict=%s%n",
                    mr[0], mr[1], mr[2], mc[0], mc[1], mc[2], gain, wins ? "FFM_WINS" : "KEEP_JNI");
        } finally {
            RealStores.delete(copy);
        }
    }

    static long readAll(int path, long[] keys, long h, ByteBuffer dst, MemorySegment seg, int cap, MethodHandle ffm, MethodHandle ffmCrit) throws Throwable {
        long sum = 0;
        for (long k : keys) {
            int n = switch (path) {
                case 0 -> LodNative.storeGetPackedInto(h, k, true, dst, 0, cap);
                case 1 -> (int) ffm.invokeExact(h, k, 1, seg, cap);
                default -> (int) ffmCrit.invokeExact(h, k, 1, seg, cap);
            };
            if (n < 0) throw new IllegalStateException("read " + n);
            sum += n;
        }
        return sum;
    }

    static long crossAll(int path, int calls, MethodHandle abi, MethodHandle abiCrit) throws Throwable {
        long acc = 0;
        for (int i = 0; i < calls; i++)
            acc += switch (path) {
                case 0 -> LodNative.abi();
                case 1 -> (int) abi.invokeExact();
                default -> (int) abiCrit.invokeExact();
            };
        return acc;
    }

    static double median(double[] a) {
        double[] b = a.clone();
        Arrays.sort(b);
        return b[b.length / 2];
    }

    static double min(double[] a) {
        return Arrays.stream(a).min().orElse(0);
    }

    static double max(double[] a) {
        return Arrays.stream(a).max().orElse(0);
    }
}
