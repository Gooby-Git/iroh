package dev.elemore.iroh.lod.server;


import dev.elemore.iroh.lod.net.LodPackets;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.DensityFunction;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Surface biomes for seed clients where the biome source can't travel in the worldgen bundle (Lithostitched's injector
 * source and the like: its placement comes from server datapacks). One biome per 32 x 32 blocks at the terrain's rough
 * surface, 16 x 16 per level-0 region (512 blocks), worked out on demand on low-priority threads and kept in
 * {@code <world>/vista/<dim>/biomegrid.bin}, so each region is computed once per world, whoever asks.
 */
public final class BiomeGrid {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    public static final int STEP = 32, SIDE = 16;
    private static final int VERSION = 1;
    private static final Map<ServerLevel, BiomeGrid> LEVELS = new ConcurrentHashMap<>();
    private static ExecutorService workers;

    private final ServerLevel level;
    private final Path file;
    private final List<String> names = new ArrayList<>();
    private final Map<String, Integer> ids = new HashMap<>();
    /** Region (ChunkPos-packed rx, rz) -> 256 indices into {@link #names}. */
    private final Long2ObjectOpenHashMap<short[]> regions = new Long2ObjectOpenHashMap<>();
    /** Regions being computed -> players waiting for them. */
    private final Map<Long, Set<ServerPlayer>> waiting = new HashMap<>();
    private boolean dirty;

    private BiomeGrid(ServerLevel level) {
        this.level = level;
        this.file = LodServer.lods(level).store.root().resolve("biomegrid.bin");
        read();
    }

    static void start() {
        workers = dev.elemore.iroh.lod.threads.LodThreads.budgeted(1, "biomegrid", dev.elemore.iroh.lod.threads.LodThreads.IDLE);
    }

    static void stop() {
        if (workers != null) workers.shutdownNow();
        workers = null;
        for (BiomeGrid g : LEVELS.values()) g.save();
        LEVELS.clear();
    }

    static void tick(long tick) {
        if (tick % 1200 == 0) for (BiomeGrid g : LEVELS.values()) g.save();
    }

    static BiomeGrid of(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, BiomeGrid::new);
    }

    /** A player wants these regions: sent now when known, else when worked out. */
    void request(ServerPlayer player, String dim, long[] keys) {
        for (long key : keys) {
            short[] r;
            synchronized (this) {
                r = regions.get(key);
                if (r == null) {
                    Set<ServerPlayer> w = waiting.get(key);
                    if (w != null) {
                        w.add(player);
                        continue;
                    }
                    w = new HashSet<>();
                    w.add(player);
                    waiting.put(key, w);
                }
            }
            if (r != null) send(player, dim, key, r);
            else if (workers != null) workers.execute(() -> compute(dim, key));
        }
    }

    private void compute(String dim, long key) {
        short[] out = new short[SIDE * SIDE];
        try {
            int rx = ChunkPos.getX(key), rz = ChunkPos.getZ(key);
            var src = level.getChunkSource();
            var rs = src.randomState();
            var biomes = src.getGenerator().getBiomeSource();
            DensityFunction surface = rs.router().initialDensityWithoutJaggedness();
            for (int i = 0; i < SIDE * SIDE; i++) {
                int x = (rx << 9) + (i % SIDE) * STEP + STEP / 2, z = (rz << 9) + (i / SIDE) * STEP + STEP / 2;
                int lo = level.getMinBuildHeight(), hi = level.getMaxBuildHeight() - 8;
                while (hi - lo > 8) { // the same rough surface the structure pass uses
                    int mid = (lo + hi) >>> 1;
                    if (surface.compute(new DensityFunction.SinglePointContext(x, mid, z)) > 0.390625) lo = mid;
                    else hi = mid;
                }
                int y = Math.max(lo + 8, level.getSeaLevel());
                Holder<Biome> b = biomes.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z), rs.sampler());
                out[i] = (short) idOf(b.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains"));
            }
        } catch (RuntimeException e) {
            LOG.warn("Distant Terrain: biome grid for region {} failed", new ChunkPos(key), e);
        }
        Set<ServerPlayer> w;
        synchronized (this) {
            regions.put(key, out);
            dirty = true;
            w = waiting.remove(key);
        }
        if (w != null) for (ServerPlayer p : w) if (!p.hasDisconnected()) send(p, dim, key, out);
    }

    private synchronized int idOf(String name) {
        return ids.computeIfAbsent(name, n -> {
            names.add(n);
            return names.size() - 1;
        });
    }

    private void send(ServerPlayer p, String dim, long key, short[] r) {
        // a palette of its own per packet: a region rarely holds more than a handful of biomes
        List<String> palette = new ArrayList<>();
        Map<Integer, Integer> local = new HashMap<>();
        byte[] idx = new byte[r.length];
        synchronized (this) {
            for (int i = 0; i < r.length; i++) {
                Integer l = local.get((int) r[i]);
                if (l == null) {
                    l = palette.size();
                    if (l > 255) l = 0;
                    else {
                        local.put((int) r[i], l);
                        palette.add(names.get(r[i]));
                    }
                }
                idx[i] = (byte) (int) l;
            }
        }
        if (ServerPlayNetworking.canSend(p, LodPackets.BiomeGrid.TYPE))
            ServerPlayNetworking.send(p, new LodPackets.BiomeGrid(dim, ChunkPos.getX(key), ChunkPos.getZ(key), palette, idx));
    }

    private synchronized void read() {
        if (!Files.exists(file)) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != VERSION) return;
            int n = in.readInt();
            for (int i = 0; i < n; i++) idOf(in.readUTF());
            int m = in.readInt();
            for (int i = 0; i < m; i++) {
                long key = in.readLong();
                short[] r = new short[SIDE * SIDE];
                for (int j = 0; j < r.length; j++) r[j] = in.readShort();
                regions.put(key, r);
            }
        } catch (IOException e) {
            LOG.warn("Distant Terrain: {} unreadable; biome grid starts over", file, e);
            regions.clear();
        }
    }

    private synchronized void save() {
        if (!dirty) return;
        dirty = false;
        try {
            Path tmp = file.resolveSibling("biomegrid.bin.tmp");
            try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(VERSION);
                out.writeInt(names.size());
                for (String n : names) out.writeUTF(n);
                out.writeInt(regions.size());
                for (var e : regions.long2ObjectEntrySet()) {
                    out.writeLong(e.getLongKey());
                    for (short v : e.getValue()) out.writeShort(v);
                }
            }
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("Distant Terrain: could not save {}", file, e);
        }
    }
}
