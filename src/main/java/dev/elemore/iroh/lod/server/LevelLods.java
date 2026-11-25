// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.data.Downsampler;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.ChunkBuffer;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.lod.store.PackFile;
import dev.elemore.iroh.lod.threads.LodThreads;
import net.minecraft.server.level.ServerLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One dimension's server-side LODs: its store, the chunks waiting to be (re)ingested, and the sections whose coarser
 * parents need rebuilding. Level 0 is written by the store's native write-back ({@link LodStore#ingestChunk}, flushed by
 * {@link #cascade}); levels 1-4 by the cascade.
 */
public final class LevelLods {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    /**
     * The store's ingest flushes its own write-back past 384 held sections ({@code ingest.rs MAX_HELD}) and that internal flush
     * does not report which sections it wrote, so their parents would never be rebuilt (measured by LevelLodsTest: 1936
     * chunks in a burst lose most of the cascade). Only a call to {@code flushHeld} returns the keys, and it writes just the
     * sections older than 4 s or beyond 384, so below that limit it writes nothing: past this many held sections everything is
     * written out (a section still waiting for its other chunks is simply written again later), which keeps the store under
     * its own limit even with every worker adding a chunk (at most 16 sections each for a 512-high dimension). Costs write
     * amplification only in sustained bursts (pregen); the proper fix is for the store to return the keys of its internal
     * flush (VL-2 follow-up), after which this guard can go.
     */
    static final int FLUSH_AT = 180;

    /** Null in client-only mode (a server without Iroh Distant Terrain: VL-5). */
    public final ServerLevel level;
    public final LodStore store;
    public final BlockIds ids;
    /** Chunks with block changes since their last ingest. */
    final Set<Long> dirtyChunks = ConcurrentHashMap.newKeySet();
    /** Chunks queued for capture, so a load and a generate event don't queue one twice. */
    final Set<Long> pending = ConcurrentHashMap.newKeySet();
    /** Chunks unloaded while the workers were backed up; read back from the region files once they catch up. */
    final Set<Long> backlog = ConcurrentHashMap.newKeySet();
    @SuppressWarnings("unchecked")
    private final Set<SectionKey>[] dirty = new Set[Section.MAX_LEVEL + 1];
    private final ThreadLocal<Downsampler> downsampler;
    private record Sized(ChunkBuffer buffer, int sections) {}
    private final ThreadLocal<Sized> buffers = new ThreadLocal<>();
    private final Object cascadeLock = new Object();
    volatile long ingested, rebuilt;

    LevelLods(ServerLevel level, Path root) throws IOException {
        this(level, new LodStore(root));
    }

    /** Client-only mode: the same ingest and cascade into the client's own cache. */
    public LevelLods(LodStore store) {
        this(null, store);
    }

    private LevelLods(ServerLevel level, LodStore store) {
        this.level = level;
        this.store = store;
        this.ids = new BlockIds(store.blocks, store.biomes);
        for (int l = 1; l <= Section.MAX_LEVEL; l++) dirty[l] = ConcurrentHashMap.newKeySet();
        this.downsampler = ThreadLocal.withInitial(() -> new Downsampler(store.blocks));
        store.startUpgrade();
        backfillTop();
    }

    /**
     * A store made before the top level existed (level 4) has the level below it but nothing on top: marks every parent of
     * the stored sections and cascades them on a background thread, then leaves {@code <root>/L4.built} so it runs once.
     * Stopped part way (no marker), it simply runs again; unchanged sections are not rewritten.
     */
    private void backfillTop() {
        int below = Section.MAX_LEVEL - 1;
        Path marker = store.root().resolve("L" + Section.MAX_LEVEL + ".built");
        if (Files.exists(marker)) return;
        Thread t = LodThreads.thread(() -> {
            try {
                Thread.sleep(10_000); // after the world has finished loading
                int marked = 0;
                for (int[] r : store.regions(below)) {
                    if (store.closed()) return;
                    for (int lx = 0; lx < PackFile.COLUMNS; lx++)
                        for (int lz = 0; lz < PackFile.COLUMNS; lz++)
                            for (int y = 0; y < PackFile.HEIGHT; y++) {
                                SectionKey k = new SectionKey(below, r[0] * PackFile.COLUMNS + lx, y, r[1] * PackFile.COLUMNS + lz);
                                if (store.has(k) && dirty[Section.MAX_LEVEL].add(k.parent())) marked++;
                            }
                }
                if (marked > 0) {
                    LOG.info("Distant Terrain: building level {} for {} sections of {}", Section.MAX_LEVEL, marked, store.root());
                    synchronized (cascadeLock) {
                        if (store.closed()) return;
                        cascadeLevels();
                    }
                    LOG.info("Distant Terrain: level {} built for {}", Section.MAX_LEVEL, store.root());
                }
                if (!store.closed()) Files.writeString(marker, "level " + Section.MAX_LEVEL + " built from level " + below + "\n");
            } catch (InterruptedException ignored) {
            } catch (RuntimeException | IOException e) {
                LOG.warn("Distant Terrain: building level {} for {} stopped", Section.MAX_LEVEL, store.root(), e);
            }
        }, "top-backfill", LodThreads.IDLE);
        t.start();
    }

    /** Whether a chunk is ingested, counting chunks whose sections are still in the write-back cache. */
    public boolean hasChunk(int cx, int cz) {
        return store.holdsChunk(cx, cz) || store.hasChunk(cx, cz);
    }

    /** Worker thread: one chunk into level 0 (held a few seconds by the store), parents marked at the next cascade. */
    public void ingest(ChunkSnapshot snap) {
        ChunkBuffer buf = buffer(snap.states().length);
        snap.fill(buf, ids);
        ingestBuffer(snap.cx(), snap.cz(), snap.hasSky(), buf);
    }

    /** Worker thread: a chunk already in hand-over form (see {@link ChunkBuffer}). */
    public void ingestBuffer(int cx, int cz, boolean hasSky, ChunkBuffer buf) {
        if (store.heldCount() > FLUSH_AT) markChanged(store.flushHeld(true));
        store.ingestChunk(cx, cz, hasSky, buf);
        ingested++;
    }

    private ChunkBuffer buffer(int sections) {
        Sized b = buffers.get();
        if (b == null || b.sections() < sections) buffers.set(b = new Sized(new ChunkBuffer(Math.max(sections, 24)), Math.max(sections, 24)));
        return b.buffer();
    }

    private void markChanged(List<SectionKey> level0) {
        for (SectionKey k : level0) dirty[1].add(k.parent());
    }

    public int dirtySections() {
        int n = 0;
        for (int l = 1; l <= Section.MAX_LEVEL; l++) n += dirty[l].size();
        return n;
    }

    /**
     * Worker thread: writes level-0 sections held long enough, then rebuilds every marked parent, level by level, so each
     * level sees its finished children.
     * @param all write every held section first (shutdown, end of an import)
     */
    public void cascade(boolean all) {
        markChanged(store.flushHeld(all));
        synchronized (cascadeLock) {
            cascadeLevels();
        }
    }

    private void cascadeLevels() {
        Downsampler ds = downsampler.get();
        int[][] kids = new int[8][];
        for (int l = 1; l <= Section.MAX_LEVEL; l++) {
            List<SectionKey> keys = new ArrayList<>(dirty[l]);
            dirty[l].removeAll(keys);
            keys.sort(Comparator.comparingInt(SectionKey::x).thenComparingInt(SectionKey::z).thenComparingInt(SectionKey::y));
            if (store.isNative()) { // one native call per level: children read, merged and written without Java in between
                for (SectionKey key : store.cascade(keys)) {
                    rebuilt++;
                    if (l < Section.MAX_LEVEL) dirty[l + 1].add(key.parent());
                }
                continue;
            }
            for (SectionKey key : keys) {
                boolean any = false;
                for (int o = 0; o < 8; o++) {
                    kids[o] = store.get(key.child(o));
                    any |= kids[o] != null;
                }
                if (!any) continue;
                if (store.put(key, ds.downsample(kids))) {
                    rebuilt++;
                    if (l < Section.MAX_LEVEL) dirty[l + 1].add(key.parent());
                }
            }
        }
    }

    void close() throws IOException {
        cascade(true);
        store.close();
    }
}
