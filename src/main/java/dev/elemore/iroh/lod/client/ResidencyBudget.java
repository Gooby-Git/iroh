// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.memory.MemoryBudget;
import dev.elemore.iroh.memory.MemoryShares;

import java.util.List;
import java.util.function.Predicate;

/**
 * VL-5: how much device memory Distant Terrain may hold (docs/VISTA-IN-IROH.md 2.7). Pure Java (lodResidencyTest).
 * <pre>
 *   limit = min( MemoryShares LOD ceiling of Iroh's cap        (35% of the cap; the cap already follows the driver budget)
 *              , lod.budgetMiB when set                         (user / Proctor clone bound, 512..8192)
 *              , held + driver headroom - 1.5 GiB               (VK_EXT_memory_budget: what the process may still add)
 *              , the elastic limit                              (lowered by MemoryGuard pressure, relaxed slowly) )
 * </pre>
 * The elastic limit drops to {@code held - excess} on a pressure call (never under {@link #FLOOR}), stays there while
 * the guard reports pressure, and grows back by a quarter (at least 64 MiB) every {@link #RELAX_STEP_MS} once there was
 * no pressure for {@link #RELAX_AFTER_MS}, so a shrink does not bounce straight back into the next WARN.
 */
public final class ResidencyBudget {
    public static final long MiB = 1L << 20;
    /** The LOD never shrinks itself below this under pressure (the smallest rung's heap; the guard's own limits still apply). */
    public static final long FLOOR = 64 * MiB;
    public static final long RELAX_AFTER_MS = 10_000, RELAX_STEP_MS = 5_000;

    private long elastic = Long.MAX_VALUE;
    private long lastPressure = Long.MIN_VALUE / 2, lastRelax = Long.MIN_VALUE / 2;
    public int pressureCalls;

    /**
     * @param cap          Iroh's cap now ({@link MemoryBudget#cap()}; 0 before the first sample = nothing optional)
     * @param driverBudget the driver's budget for the heap (0 = not known: that term is skipped)
     * @param driverUsage  the process's usage of that heap
     * @param userMiB      {@code lod.budgetMiB} (0 = automatic)
     * @param held         what the LOD holds now
     */
    public synchronized long limit(long cap, long driverBudget, long driverUsage, int userMiB, long held) {
        long l = MemoryShares.Owner.LOD.ceiling(cap);
        if (userMiB > 0) l = Math.min(l, userMiB * MiB);
        if (driverBudget > 0) l = Math.min(l, held + Math.max(0, driverBudget - driverUsage - MemoryBudget.DESKTOP_RESERVE));
        return Math.max(0, Math.min(l, elastic));
    }

    /** Same, from the guard's budget object. */
    public long limit(MemoryBudget b, int userMiB, long held) {
        return limit(b.cap(), b.driverBudget(), b.driverUsage(), userMiB, held);
    }

    /** A guard pressure call: Iroh should shed {@code excess} bytes; the LOD takes all of it if it can. Returns the new elastic limit. */
    public synchronized long pressure(long excess, long held, long now) {
        pressureCalls++;
        lastPressure = now;
        long target = Math.max(FLOOR, held - Math.max(0, excess));
        elastic = Math.min(elastic, target);
        return elastic;
    }

    /** Called every frame: grows the elastic limit back after a quiet period. */
    public synchronized void relax(long now) {
        if (elastic == Long.MAX_VALUE) return;
        if (now - lastPressure < RELAX_AFTER_MS || now - lastRelax < RELAX_STEP_MS) return;
        lastRelax = now;
        long grown = elastic + Math.max(elastic / 4, 64 * MiB);
        elastic = grown >= (8192L << 20) ? Long.MAX_VALUE : grown; // past the largest possible LOD budget: no elastic limit
    }

    /** Time of the last guard pressure call (RQ-VL5-a: the full-detail window is restored only after a quiet period). */
    public synchronized long lastPressure() {
        return lastPressure;
    }

    public synchronized long elastic() {
        return elastic;
    }

    public synchronized boolean shrunk() {
        return elastic != Long.MAX_VALUE;
    }

    // ------------------------------------------------------------------------------------------------ startup ladder

    /**
     * One memory rung (Vista VkLods' ladder): section slots, the most voxel heap it may grow to (in chunks), the quad heap,
     * list region size, mesh jobs per frame, levels drawn, detail divisor. The renderer (VL-6) allocates a rung's fixed
     * objects; the voxel heap is elastic inside {@code voxelBytes}.
     */
    public record Rung(String name, int slots, long voxelBytes, long quadBytes, int region, int jobs, int levels, int detailDiv) {}

    public static final List<Rung> LADDER = List.of(
            new Rung("full", 131072, 1L << 30, 1L << 30, 24576, 64, 5, 1),
            new Rung("large", 65536, 512L << 20, 768L << 20, 16384, 64, 5, 1),
            new Rung("medium", 32768, 256L << 20, 384L << 20, 8192, 48, 4, 1),
            new Rung("small", 16384, 128L << 20, 192L << 20, 4096, 32, 3, 2),
            new Rung("minimal", 8192, 64L << 20, 96L << 20, 2048, 16, 2, 2));

    /**
     * The first rung whose {@code fixed} bytes plus one voxel chunk fit {@code limit}, and whose allocation
     * ({@code tryAllocate}: all of the rung's objects or none; it must free what it took before returning false)
     * succeeds. Null when none does. {@code refusals} collects why each skipped rung was skipped.
     */
    public static Rung pick(List<Rung> ladder, long limit, long chunkBytes, java.util.function.ToLongFunction<Rung> fixed,
                            Predicate<Rung> tryAllocate, StringBuilder refusals) {
        for (Rung r : ladder) {
            long need = fixed.applyAsLong(r) + Math.min(chunkBytes, r.voxelBytes());
            if (need > limit) {
                refusals.append(r.name()).append(": needs ").append(need >> 20).append(" MiB, limit ").append(limit >> 20).append(" MiB; ");
                continue;
            }
            if (tryAllocate.test(r)) return r;
            refusals.append(r.name()).append(": allocation refused; ");
        }
        return null;
    }
}
