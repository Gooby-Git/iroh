// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.api.GpuBuffer;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryBudget;
import dev.elemore.iroh.memory.MemoryGuard;
import dev.elemore.iroh.memory.MemoryShares;
import dev.elemore.iroh.memory.MemoryShares.Owner;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * VL-5 on a real Vulkan device (lavapipe, HeadlessGpuDevice: CPU only, capped): the LOD voxel heap's chunks are real
 * device buffers (GpuCore, owner iroh-lod), slices are uploaded into them straight from the slice memory, and Iroh's
 * usage fed to the guard is the device's real allocated bytes. Checks: (1) the LOD stays inside its share of the cap;
 * (2) at the WARN line the guard's pressure call makes the LOD free whole chunks (device memory really returned) BEFORE
 * an optional owner's request that would otherwise be refused, which then fits; (3) the startup rung ladder: a rung
 * refused midway frees what it took and a smaller rung is chosen, nothing leaks; (4) close returns every byte.
 * {@code ./gradlew lodResidencyGpuTest}; last line {@code # lodgpubudget PASS|FAIL n/n}.
 */
public final class ResidencyGpuBudgetTest {
    static final long MiB = 1L << 20;
    static int pass, total;

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    public static void main(String[] args) throws Exception {
        if (!RealStores.available("minecraft/overworld")) {
            System.out.println("# lodgpubudget SKIP no store copy under " + RealStores.ROOT);
            return;
        }
        Path copy = RealStores.copy("minecraft/overworld");
        HeadlessGpuDevice dev = new HeadlessGpuDevice(1L << 30, false);
        try (LodStore store = new LodStore(copy)) {
            GpuCore core = new GpuCore(dev, 1.0); // per-owner ceilings come from MemoryShares here, not GpuCore's api-4 share
            run(dev, core, store);
        } finally {
            dev.close();
            RealStores.delete(copy);
        }
        System.out.println("# lodgpubudget " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }

    /** The guard as the game feeds it: a 1 GiB "card" (auto cap 512 MiB), Iroh's usage = the device's allocated bytes. */
    static void sample(MemoryBudget mb, HeadlessGpuDevice dev) {
        dev.flush(); // deferred frees run (the game's epoch)
        mb.sample(1L << 30, 0, 0, dev.allocatedBytes());
    }

    static void run(HeadlessGpuDevice dev, GpuCore core, LodStore store) {
        MemoryBudget mb = new MemoryBudget(0);
        sample(mb, dev);
        long baseline = dev.allocatedBytes();
        List<GpuBuffer> essential = new ArrayList<>();
        essential.add(core.createBuffer("iroh", "base renderer", 150 * MiB, GpuCore.STORAGE)); // terrain arena etc. (essential)
        sample(mb, dev);
        check("guard cap from the 1 GiB device: " + (mb.cap() >> 20) + " MiB, LOD ceiling " + (Owner.LOD.ceiling(mb.cap()) >> 20) + " MiB",
                mb.cap() == 512 * MiB);

        MemoryShares.Account lodAcc = new MemoryShares.Account(Owner.LOD, mb::cap, b -> mb.allow(b, false));
        long chunk = 16 * MiB;
        ResidencyHeap heap = new ResidencyHeap(chunk, 64, 2, new ResidencyHeap.Backing() {
            @Override public Object create(int index, long bytes) {
                return core.createBuffer("iroh-lod", "voxel chunk " + index, bytes, GpuCore.STORAGE);
            }

            @Override public void free(Object c) {
                ((GpuBuffer) c).close();
            }
        }, new ResidencyHeap.Gate() {
            @Override public boolean reserve(long b) { return lodAcc.reserve(b); }
            @Override public void release(long b) { lodAcc.release(b); }
        });
        ResidencySlices slices = new ResidencySlices(ByteBuffer.allocateDirect(32 << 20));
        long[] uploads = {0};
        LodClient.Sink sink = new LodClient.Sink() {
            @Override public void upload(ResidencySlices.Slice s, ResidencyHeap.Span sp) {
                // the zero-copy hand-off: the slice memory itself is the upload source (game: mapped staging, a GPU copy)
                ByteBuffer src = slices.memory().slice(s.offset, (s.length + 3) & ~3);
                core.upload((GpuBuffer) heap.chunk(sp.chunk()), sp.byteOffset(), src);
                uploads[0] += s.length;
            }

            @Override public void evict(SectionKey k, ResidencyHeap.Span sp) {}

            @Override public long fixedBytes() { return 0; }
        };
        LodClient c = new LodClient(store, slices, heap, new ResidencyBudget(), sink, mb, () -> 0, 2, false, true);
        Levels lv = Levels.of(4096, 192, 800, 10);
        long[] now = {0};
        Runnable settle = () -> {
            c.residency.camX = c.residency.camZ = 0;
            c.residency.levels = lv;
            for (int f = 0; f < 4000; f++) {
                now[0] += 16;
                core.frameStart();
                if (f == 0 || c.residency.candidates > 0 || c.residency.replan) c.residency.plan(lv);
                c.frame(0, 0, lv, 64 * MiB, now[0]);
                sample(mb, dev);
                if (f > 3 && c.residency.candidates == 0 && !c.residency.replan && c.residency.ready.isEmpty()) {
                    for (int g = 0; g < 4; g++) { // spans past the reuse delay, empty chunks freed, frees run
                        core.frameStart();
                        c.frame(0, 0, lv, 64 * MiB, now[0] += 16);
                        sample(mb, dev);
                    }
                    break;
                }
            }
        };
        try {
            settle.run();
            long lodDev = core.ownerBytes("iroh-lod");
            System.out.println("  loaded: " + c.stats() + " | " + mb.summary());
            check("LOD inside its share: " + (lodDev >> 20) + " MiB device buffers <= " + (Owner.LOD.ceiling(mb.cap()) >> 20) + " MiB, "
                    + (uploads[0] >> 20) + " MiB uploaded straight from the slices", lodDev <= Owner.LOD.ceiling(mb.cap()) && lodDev == heap.heldBytes()
                    && uploads[0] > 0 && c.dropped > 0);

            // the world grows (essential memory, never refused) until Iroh sits over the WARN line
            long want = (long) (mb.cap() * 0.88) - dev.allocatedBytes();
            essential.add(core.createBuffer("iroh", "world growth", (want + 3) & ~3L, GpuCore.STORAGE));
            sample(mb, dev);
            long devBefore = dev.allocatedBytes();
            check("Iroh over the WARN line: " + mb.summary(), mb.state() == MemoryBudget.State.WARN);
            long packWant = 64 * MiB;
            check("control: a " + (packWant >> 20) + " MiB optional request would be refused now", !mb.allow(packWant, false));

            long excess = MemoryGuard.dispatchPressure(mb); // MemoryGuard.tick's once-a-second call
            settle.run();
            long devAfter = dev.allocatedBytes();
            System.out.println("  after pressure (excess " + (excess >> 20) + " MiB): " + c.stats() + " | " + mb.summary());
            check("pressure freed whole chunks on the device: " + ((devBefore - devAfter) >> 20) + " MiB returned for " + (excess >> 20) + " MiB asked",
                    devBefore - devAfter >= excess - chunk && core.ownerBytes("iroh-lod") == heap.heldBytes());
            check("guard back under the WARN line: " + mb.summary(), mb.state() == MemoryBudget.State.OK);
            MemoryShares.Account packAcc = new MemoryShares.Account(Owner.PACK, mb::cap, b -> mb.allow(b, false));
            boolean packOk = packAcc.reserve(packWant);
            GpuBuffer packBuf = packOk ? core.createBuffer("pack", "colortex", packWant, GpuCore.STORAGE) : null;
            sample(mb, dev);
            check("eviction before refusal: the same " + (packWant >> 20) + " MiB pack request is granted and allocated (" + packAcc.lastRefusal() + ")",
                    packOk && packBuf != null && dev.allocatedBytes() <= mb.cap());
            if (packBuf != null) packBuf.close();
            packAcc.release(packWant);
        } finally {
            c.close();
        }
        sample(mb, dev);
        check("close: every LOD chunk freed on the device, account empty (" + (core.ownerBytes("iroh-lod") >> 20) + " MiB, " + (lodAcc.held() >> 20) + " MiB)",
                core.ownerBytes("iroh-lod") == 0 && lodAcc.held() == 0 && core.ownerResources("iroh-lod") == 0);

        // startup rung ladder (Vista VkLods' rungs, fixed objects scaled 1/16 for the 1 GiB lavapipe cap); a 40 MiB LOD budget
        MemoryShares.Account ladderAcc = new MemoryShares.Account(Owner.LOD, () -> 40 * MiB * 100 / 35, b -> true);
        long before = settled(dev);
        List<GpuBuffer> took = new ArrayList<>();
        List<String> tried = new ArrayList<>();
        StringBuilder why = new StringBuilder();
        ResidencyBudget.Rung r = ResidencyBudget.pick(ResidencyBudget.LADDER, Long.MAX_VALUE, chunk, x -> 0, rung -> {
            tried.add(rung.name());
            long[] sizes = {rung.quadBytes() / 16, (long) rung.slots() * 96, 4L * rung.region() * 20 * 6};
            for (long sz : sizes) {
                long b = (sz + 3) & ~3L;
                GpuBuffer buf = ladderAcc.reserve(b) ? core.createBuffer("iroh-lod", rung.name() + " object", b, GpuCore.STORAGE) : null;
                if (buf == null) { // refused midway: free what this rung took
                    for (GpuBuffer t : took) {
                        ladderAcc.release(t.bytes());
                        t.close();
                    }
                    took.clear();
                    return false;
                }
                took.add(buf);
            }
            return true;
        }, why);
        long rungBytes = 0;
        for (GpuBuffer t : took) rungBytes += t.bytes();
        long after = settled(dev);
        System.out.println("  ladder: tried " + tried + " -> " + (r == null ? "none" : r.name()) + "; " + why);
        check("ladder: the first rung whose objects fit the 40 MiB share is chosen after refusals (" + (r == null ? "none" : r.name()) + ")",
                r != null && tried.size() > 1 && tried.get(tried.size() - 1).equals(r.name()));
        check("ladder: refused rungs left nothing behind: device +" + ((after - before) >> 20) + " MiB = the chosen rung's " + (rungBytes >> 20)
                + " MiB, account " + (ladderAcc.held() >> 20) + " MiB", after - before == rungBytes && ladderAcc.held() == rungBytes);
        for (GpuBuffer t : took) t.close();
        for (GpuBuffer e : essential) e.close();
        check("everything freed: device back to the baseline (" + (settled(dev) >> 20) + " MiB vs " + (baseline >> 20) + ")", settled(dev) == baseline);
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + dev.validationErrors.size() + " errors",
                HeadlessGpuDevice.VALIDATION && dev.validationErrors.isEmpty());
    }

    static long settled(HeadlessGpuDevice dev) {
        dev.flush();
        return dev.allocatedBytes();
    }
}
