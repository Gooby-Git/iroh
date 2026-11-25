// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.threads.LodThreads;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps the store in step with the world's region files. A chunk can be saved fully generated without ever reaching
 * the store: the game crashed or quit while its sections were held in {@link WriteBack}, or it unloaded into the
 * backlog just before a quit. A pregen never loads it again, so nothing else would bring it back, and it shows as a
 * hole in the distant terrain. This sweep reads each region file's header, and every chunk the header lists that the
 * store lacks is read through the chunk map (as {@code /irohlod import} does) and ingested if it is fully generated.
 * First sweep 20 s after the server starts, then every 5 minutes; only while the workers are nearly idle.
 */
final class GapFill implements Runnable {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final long FIRST_MS = 20_000, EVERY_MS = 300_000;
    private static Thread thread;
    private static volatile boolean running;

    /** Per dimension: chunks found not fully generated, by the region header timestamp they had then. */
    private final Map<LevelLods, Map<Long, Integer>> unfinished = new HashMap<>();
    private final Map<LevelLods, Importer> parsers = new HashMap<>();

    static void start() {
        stop();
        running = true;
        thread = LodThreads.thread(new GapFill(), "gapfill", LodThreads.IDLE);
        thread.start();
    }

    static void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        thread = null;
    }

    @Override
    public void run() {
        try {
            Thread.sleep(FIRST_MS);
            while (running) {
                for (LevelLods lods : LodServer.all()) {
                    if (!running) return;
                    if (lods.level == null || Importer.running(lods.level) != null) continue;
                    sweep(lods);
                }
                Thread.sleep(EVERY_MS);
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            LOG.error("Distant Terrain: gap sweep failed", e);
        }
    }

    private void sweep(LevelLods lods) throws InterruptedException {
        Path dir = Importer.regionDir(lods.level);
        Map<Long, Integer> skip = unfinished.computeIfAbsent(lods, k -> new HashMap<>());
        int filled = 0;
        try {
            for (int[] r : Importer.regionFiles(dir)) {
                ByteBuffer head = header(dir.resolve("r." + r[0] + "." + r[1] + ".mca"));
                if (head == null) continue;
                for (int i = 0; i < 1024 && running; i++) {
                    if (head.getInt(i * 4) == 0) continue;
                    int cx = r[0] * 32 + (i & 31), cz = r[1] * 32 + (i >> 5);
                    long pos = ChunkPos.asLong(cx, cz);
                    int stamp = head.getInt(4096 + i * 4);
                    if (lods.hasChunk(cx, cz) || lods.pending.contains(pos)) continue;
                    Integer was = skip.get(pos);
                    if (was != null && was == stamp) continue;
                    while (LodServer.queueDepth() > 16) Thread.sleep(200);
                    if (fill(lods, cx, cz)) {
                        skip.remove(pos);
                        filled++;
                        Thread.sleep(4); // at most a few hundred chunks a second: pregen and play keep the disk
                    } else skip.put(pos, stamp);
                }
            }
        } catch (IOException e) {
            LOG.warn("Distant Terrain: gap sweep of {} stopped: {}", dir, e.toString());
        }
        if (filled > 0) LOG.info("Distant Terrain: filled {} chunks of {} that were saved but missing from the LOD store", filled, lods.level.dimension().location());
    }

    /** Reads the chunk from disk and queues it; false when it isn't fully generated. */
    private boolean fill(LevelLods lods, int cx, int cz) {
        Optional<CompoundTag> tag = Importer.read(lods.level, new ChunkPos(cx, cz)).join();
        if (tag.isEmpty() || ChunkSerializer.getChunkTypeFromTag(tag.get()) != ChunkType.LEVELCHUNK) return false;
        if (lods.hasChunk(cx, cz)) return true; // arrived meanwhile
        Importer parser = parsers.computeIfAbsent(lods, k -> Importer.parser(k.level));
        ChunkSnapshot snap = parser.parse(cx, cz, tag.get());
        long pos = ChunkPos.asLong(cx, cz);
        if (!lods.pending.add(pos)) return true;
        LodServer.submit(lods, snap, () -> lods.pending.remove(pos));
        return true;
    }

    /** Location table and timestamps (8 KiB), or null for a file too short to have them. */
    private static ByteBuffer header(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            if (ch.size() < 8192) return null;
            ByteBuffer b = ByteBuffer.allocate(8192);
            while (b.hasRemaining() && ch.read(b, b.position()) > 0) { }
            return b.flip();
        }
    }
}
