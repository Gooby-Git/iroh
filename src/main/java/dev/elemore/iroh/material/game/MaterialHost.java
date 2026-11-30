package dev.elemore.iroh.material.game;

import dev.elemore.iroh.material.MaterialSnapshot;
import dev.elemore.iroh.material.MaterialSystem;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * NR-1: the process-wide {@link MaterialSystem} and its accounting. {@link #held()} is the running total of the
 * snapshot bytes reported by the system (sums to 0 after {@code clear}); retired snapshots are queued for the GPU owner
 * ({@code deferred.MaterialGpu}) which drops its copies after the frames in flight. Minecraft-free.
 */
public final class MaterialHost {
    private final AtomicLong held = new AtomicLong();
    private final List<MaterialSnapshot> retired = new ArrayList<>();
    private final MaterialSystem system = new MaterialSystem(held::addAndGet, this::retire);
    private long retiredCount;

    public MaterialSystem system() { return system; }

    public long held() { return held.get(); }

    public synchronized long retiredCount() { return retiredCount; }

    private synchronized void retire(MaterialSnapshot s) {
        retiredCount++;
        retired.add(s);
        while (retired.size() > 2) retired.remove(0); // CPU copies of older snapshots can go; GPU frees are by image
    }
}
