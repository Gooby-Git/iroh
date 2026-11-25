// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.threads.LodThreads;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chunks a player has been near, per dimension (DESIGN.md section 18, phase S3): {@code <world>/vista/<dim>/visited.bin} (the store folder keeps its Vista name, docs/VISTA-IN-IROH.md section 2.8),
 * one 32 x 32 bitmap per level-0 file region. A chunk is visited when it is within a player's view distance; structure
 * chunks the server generated for the LODs count too. Clients drawing seed LODs are offered only sections over visited
 * chunks and told which chunks those are, so everything else shows the seed version.
 *
 * <p>An existing world gets its history once, in the background: every chunk the LOD store has whose saved
 * {@code InhabitedTime} is above zero, widened by 8 chunks (a player there saw that far).</p>
 */
public final class Visited {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final int VERSION = 1, WIDEN = 8, MARK_TICKS = 20, SAVE_TICKS = 1200;
    private static final Map<ServerLevel, Visited> LEVELS = new ConcurrentHashMap<>();

    private final ServerLevel level;
    private final Path file;
    /** Region (cx >> 5, cz >> 5) packed as a ChunkPos long -> 16 longs, bit (z & 31) * 32 + (x & 31). */
    private final Long2ObjectOpenHashMap<long[]> regions = new Long2ObjectOpenHashMap<>();
    /** Regions changed since the network thread last looked (it re-sends their presence). */
    private final LongOpenHashSet changed = new LongOpenHashSet();
    private volatile boolean dirty;

    private Visited(ServerLevel level, Path dir) {
        this.level = level;
        this.file = dir.resolve("visited.bin");
        boolean existed = Files.exists(file);
        read();
        if (!existed) backfill(dir);
    }

    public static Visited of(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, l -> new Visited(l, LodServer.lods(l).store.root()));
    }

    static void stop() {
        for (Visited v : LEVELS.values()) v.save();
        LEVELS.clear();
    }

    /** Server tick: chunks around every player. */
    static void tick(net.minecraft.server.MinecraftServer server, long tick) {
        if (tick % MARK_TICKS == 0) {
            int r = server.getPlayerList().getViewDistance();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p.isSpectator()) continue; // spectators fly through without the world loading for them as players
                Visited v = of(p.serverLevel());
                ChunkPos c = p.chunkPosition();
                v.markSquare(c.x, c.z, r);
            }
        }
        if (tick % SAVE_TICKS == 0) for (Visited v : LEVELS.values()) if (v.dirty) v.save();
    }

    public static void mark(ServerLevel level, int cx, int cz) {
        of(level).set(cx, cz);
    }

    private void markSquare(int cx, int cz, int r) {
        synchronized (regions) {
            for (int x = cx - r; x <= cx + r; x++)
                for (int z = cz - r; z <= cz + r; z++) setLocked(x, z);
        }
    }

    private void set(int cx, int cz) {
        synchronized (regions) {
            setLocked(cx, cz);
        }
    }

    private void setLocked(int cx, int cz) {
        long key = ChunkPos.asLong(cx >> 5, cz >> 5);
        long[] bits = regions.get(key);
        if (bits == null) regions.put(key, bits = new long[16]);
        int i = (cz & 31) * 32 + (cx & 31);
        long m = 1L << (i & 63);
        if ((bits[i >> 6] & m) != 0) return;
        bits[i >> 6] |= m;
        changed.add(key);
        dirty = true;
    }

    public boolean isVisited(int cx, int cz) {
        synchronized (regions) {
            long[] bits = regions.get(ChunkPos.asLong(cx >> 5, cz >> 5));
            if (bits == null) return false;
            int i = (cz & 31) * 32 + (cx & 31);
            return (bits[i >> 6] & 1L << (i & 63)) != 0;
        }
    }

    /** Whether any chunk in [cx0, cx0 + w) x [cz0, cz0 + w) is visited (w a power of two, aligned). */
    public boolean anyIn(int cx0, int cz0, int w) {
        synchronized (regions) {
            if (w >= 32) {
                for (int rx = cx0 >> 5; rx < (cx0 + w) >> 5; rx++)
                    for (int rz = cz0 >> 5; rz < (cz0 + w) >> 5; rz++) {
                        long[] bits = regions.get(ChunkPos.asLong(rx, rz));
                        if (bits != null) for (long b : bits) if (b != 0) return true;
                    }
                return false;
            }
            long[] bits = regions.get(ChunkPos.asLong(cx0 >> 5, cz0 >> 5));
            if (bits == null) return false;
            for (int z = cz0; z < cz0 + w; z++)
                for (int x = cx0; x < cx0 + w; x++) {
                    int i = (z & 31) * 32 + (x & 31);
                    if ((bits[i >> 6] & 1L << (i & 63)) != 0) return true;
                }
            return false;
        }
    }

    public int regionCount() {
        synchronized (regions) {
            return regions.size();
        }
    }

    /** A copy of a region's bitmap (16 longs), or null when nothing in it is visited. */
    public long[] region(int rx, int rz) {
        synchronized (regions) {
            long[] bits = regions.get(ChunkPos.asLong(rx, rz));
            return bits == null ? null : bits.clone();
        }
    }

    /** Regions changed since the last call. */
    public List<Long> drainChanged() {
        synchronized (regions) {
            List<Long> out = new ArrayList<>(changed);
            changed.clear();
            return out;
        }
    }

    // ------------------------------------------------------------------------------------------------ backfill

    /** Existing world: chunks with InhabitedTime > 0 among those the LOD store holds, widened, read in the background. */
    private void backfill(Path dir) {
        LevelLods lods = LodServer.lods(level);
        Thread t = LodThreads.thread(() -> {
            long t0 = System.currentTimeMillis();
            int found = 0, read = 0;
            try {
                for (int[] r : lods.store.regions(0)) {
                    List<ChunkPos> inhabited = new ArrayList<>();
                    List<java.util.concurrent.CompletableFuture<?>> pending = new ArrayList<>();
                    for (int x = 0; x < 32; x++)
                        for (int z = 0; z < 32; z++) {
                            int cx = r[0] * 32 + x, cz = r[1] * 32 + z;
                            if (!lods.hasChunk(cx, cz)) continue;
                            ChunkPos cp = new ChunkPos(cx, cz);
                            read++;
                            pending.add(Importer.read(level, cp).thenAccept(tag -> tag.ifPresent(nbt -> {
                                if (inhabitedOf(nbt) > 0) synchronized (inhabited) {
                                    inhabited.add(cp);
                                }
                            })));
                        }
                    for (var f : pending) {
                        try {
                            f.get(30, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        }
                    }
                    for (ChunkPos cp : inhabited) markSquare(cp.x, cp.z, WIDEN);
                    found += inhabited.size();
                }
                save();
                LOG.info("Distant Terrain: visited map for {} built from {} saved chunks ({} inhabited) in {} s",
                        level.dimension().location(), read, found, (System.currentTimeMillis() - t0) / 1000);
            } catch (RuntimeException e) {
                LOG.warn("Distant Terrain: building the visited map for {} failed", level.dimension().location(), e);
            }
        }, "visited-backfill", LodThreads.IDLE);
        t.start();
    }

    private static long inhabitedOf(CompoundTag nbt) {
        if (nbt.contains("InhabitedTime")) return nbt.getLong("InhabitedTime");
        return nbt.contains("Level") ? nbt.getCompound("Level").getLong("InhabitedTime") : 0;
    }

    // ------------------------------------------------------------------------------------------------ file

    private void read() {
        if (!Files.exists(file)) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != VERSION) return;
            int n = in.readInt();
            synchronized (regions) {
                for (int i = 0; i < n; i++) {
                    long key = in.readLong();
                    long[] bits = new long[16];
                    for (int j = 0; j < 16; j++) bits[j] = in.readLong();
                    regions.put(key, bits);
                }
            }
        } catch (IOException e) {
            LOG.warn("Distant Terrain: {} unreadable; visited chunks start over", file, e);
        }
    }

    void save() {
        dirty = false;
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("visited.bin.tmp");
            try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(VERSION);
                synchronized (regions) {
                    out.writeInt(regions.size());
                    for (var e : regions.long2ObjectEntrySet()) {
                        out.writeLong(e.getLongKey());
                        for (long b : e.getValue()) out.writeLong(b);
                    }
                }
            }
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("Distant Terrain: could not save {}", file, e);
        }
    }
}
