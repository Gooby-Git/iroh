package dev.elemore.iroh.material;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * NR-4: the one material system every native render tier reads. Holds the current {@link MaterialSnapshot}; a resource
 * reload builds a NEW snapshot off to the side and swaps it in only when the build succeeded, so a failed or interrupted
 * reload leaves the last good materials in place and readers (render thread, workers) never see a half-built table.
 * <p>
 * Per frame: {@link #snapshot()} (one volatile read) and {@link #generation()} (to know when to re-upload); no allocation.
 * Memory: every install reports the byte delta of the GPU copies to the {@link MemoryReport} (game: the owner of the upload,
 * which also accounts the device allocation against Iroh's cap; the base renderer's materials are essential, so there is no
 * optional share to refuse them). The replaced snapshot goes to {@code onRetire} so the owner can free its GPU copies after
 * the frames in flight.
 */
public final class MaterialSystem {

    /** Receives the change in bytes held by the current snapshot (positive on growth, negative on release). */
    @FunctionalInterface
    public interface MemoryReport {
        void held(long deltaBytes);
    }

    /** Fills a builder during a reload (game: walks the stitched atlas and the pack's sidecars). */
    @FunctionalInterface
    public interface Source {
        void fill(MaterialBuilder builder) throws Exception;
    }

    private volatile MaterialSnapshot current = MaterialSnapshot.EMPTY;
    private final AtomicInteger generation = new AtomicInteger();
    private final MemoryReport memory;
    private final Consumer<MaterialSnapshot> onRetire;
    private volatile String lastError;

    public MaterialSystem(MemoryReport memory, Consumer<MaterialSnapshot> onRetire) {
        this.memory = memory == null ? d -> {} : memory;
        this.onRetire = onRetire == null ? s -> {} : onRetire;
    }

    public MaterialSnapshot snapshot() {
        return current;
    }

    /** Bumps on every install and clear. */
    public int generation() {
        return generation.get();
    }

    public String lastError() {
        return lastError;
    }

    /** Resource reload. Returns true when the new snapshot was installed; on failure the old one stays and {@link #lastError} says why. */
    public synchronized boolean reload(MaterialSettings settings, int atlasW, int atlasH, Source source) {
        MaterialSnapshot next;
        try {
            MaterialBuilder b = new MaterialBuilder(settings, atlasW, atlasH);
            source.fill(b);
            next = b.build();
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof AssertionError)) throw (Error) t; // OOM etc. are not a reload failure
            lastError = t.toString();
            return false;
        }
        lastError = null;
        install(next);
        return true;
    }

    public synchronized void install(MaterialSnapshot next) {
        MaterialSnapshot old = current;
        current = next;
        generation.incrementAndGet();
        memory.held(next.gpuBytes() - old.gpuBytes());
        if (old != MaterialSnapshot.EMPTY) onRetire.accept(old);
    }

    /** World leave or shutdown: drop the snapshot (and its memory). */
    public synchronized void clear() {
        if (current != MaterialSnapshot.EMPTY) install(MaterialSnapshot.EMPTY);
    }
}
