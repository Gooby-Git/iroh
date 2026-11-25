// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code, VistaServer), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.LodFeature;
import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.net.NetServer;
import dev.elemore.iroh.lod.store.LodPaths;
import dev.elemore.iroh.lod.threads.LodThreads;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server half of Distant Terrain (Vista DESIGN.md section 5): keeps {@code <world>/vista/<dimension>/} up to date. Runs on
 * dedicated servers (the jar is {@code environment "*"}; nothing here touches a client or GPU class) and on the integrated
 * server of singleplayer and LAN once the feature is active.
 * <ul>
 *   <li>A chunk that was generated, or loaded but never ingested, is captured a few seconds later (light has settled by
 *       then) and written to level 0 on a worker.</li>
 *   <li>Block changes mark the chunk; marked chunks are re-captured every 30 s while loaded, and on unload.</li>
 *   <li>Every 2 s the changed level-0 sections are cascaded up to level 4.</li>
 * </ul>
 * The server thread only copies chunk data (a palette container and two light arrays per section); everything else runs on
 * low-priority {@code iroh-lod-worker-N} threads.
 */
public final class LodServer {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final int SETTLE_TICKS = 100, RETRY_TICKS = 40, MAX_TRIES = 5;
    private static final int CAPTURES_PER_TICK = 64, MAX_QUEUED = 512;
    private static final int RESCAN_TICKS = 600, CASCADE_TICKS = 40, FLUSH_TICKS = 6000;
    private static final int BASE_WORKERS = 2;

    /** An extra piece of the server half (the seed card's structure pass and biome grid): started and ticked with it. */
    public interface Part {
        default void start(MinecraftServer server) {}
        default void tick(MinecraftServer server, long tick) {}
        default void stop() {}
    }

    private static final Map<ResourceKey<Level>, LevelLods> LEVELS = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Pending> INCOMING = new ConcurrentLinkedQueue<>();
    private static final PriorityQueue<Pending> DUE = new PriorityQueue<>((a, b) -> Long.compare(a.due, b.due));
    private static final AtomicBoolean CASCADING = new AtomicBoolean();
    private static final List<Part> PARTS = new CopyOnWriteArrayList<>();
    private static ThreadPoolExecutor workers;
    private static int idleTicks;
    private static volatile MinecraftServer server;
    /** The one flag every hook reads first (the LevelChunk mixin is on a hot path). */
    private static volatile boolean running;
    private static volatile String offReason = "not started";
    private static long tick;
    private static boolean registered;

    /** In {@code INCOMING}, {@code due} is a delay in ticks; in {@code DUE} it is the tick to act on. */
    private record Pending(ResourceKey<Level> dim, long pos, long due, int tries) {}

    private LodServer() {}

    /** Entrypoint: hooks the server lifecycle. Idempotent; costs nothing per tick until a server starts active. */
    public static synchronized void register() {
        if (registered) return;
        registered = true;
        // STARTING, not STARTED: the spawn chunks load (and fire CHUNK_LOAD) before STARTED, and a fresh world has nothing else.
        ServerLifecycleEvents.SERVER_STARTING.register(LodServer::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(LodServer::stop);
        ServerTickEvents.END_SERVER_TICK.register(s -> tick());
        ServerChunkEvents.CHUNK_GENERATE.register((level, chunk) -> queue(level, chunk.getPos().toLong(), SETTLE_TICKS, 0));
        ServerChunkEvents.CHUNK_LOAD.register(LodServer::loaded);
        ServerChunkEvents.CHUNK_UNLOAD.register(LodServer::unloaded);
        NetServer.register();
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register((h, sender, s) -> NetServer.joined(h.player));
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register((h, s) -> NetServer.left(h.player));
    }

    public static void addPart(Part part) {
        PARTS.add(part);
    }

    /** Why the server half is not running (null while it is). */
    public static String offReason() {
        return running ? null : offReason;
    }

    public static boolean running() {
        return running;
    }

    /** Whether this server may run the half, and why not. Test seam: {@code -Diroh.lod.server=true} forces it on. */
    static String inactiveReason(boolean dedicated) {
        if (LodFeature.vistaPresent()) return "the Vista mod is installed";
        if (!LodConfig.INSTANCE.enabled) return "turned off in the settings";
        if (!dedicated && !LodFeature.active() && !Boolean.getBoolean("iroh.lod.server")) return LodFeature.offReason();
        return null;
    }

    private static void start(MinecraftServer s) {
        boolean dedicated = s.isDedicatedServer();
        try {
            LodServerConfig.load(dedicated);
            String why = inactiveReason(dedicated);
            if (why != null) {
                offReason = why;
                LOG.info("Distant Terrain server half: off ({})", why);
                return;
            }
            server = s;
            BlockIds.reset();
            tick = 0;
            workers = new ThreadPoolExecutor(BASE_WORKERS, BASE_WORKERS, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                    LodThreads.factory("worker", LodThreads.LOW));
            NetServer.start(s);
            GapFill.start();
            for (Part p : PARTS) p.start(s);
            running = true;
            LOG.info("Distant Terrain server half: on ({}, worker threads {}..{})", dedicated ? "dedicated server" : "integrated server",
                    BASE_WORKERS, maxWorkers());
        } catch (Throwable t) {
            running = false;
            offReason = "start failed: " + t;
            LOG.error("Distant Terrain server half: start failed, off for this world", t);
            stopQuietly();
        }
    }

    private static int maxWorkers() {
        return Math.max(BASE_WORKERS, LodThreads.cpuThreads());
    }

    private static void stop(MinecraftServer s) {
        if (!running) return;
        running = false;
        stopQuietly();
    }

    private static void stopQuietly() {
        GapFill.stop();
        for (Part p : PARTS) {
            try {
                p.stop();
            } catch (RuntimeException e) {
                LOG.warn("Distant Terrain: a server part did not stop cleanly", e);
            }
        }
        Visited.stop();
        Importer.cancelAll();
        NetServer.stop();
        ThreadPoolExecutor w = workers;
        if (w != null) {
            for (LevelLods lods : LEVELS.values()) {
                for (long pos : lods.dirtyChunks) captureNow(lods, pos);
                lods.dirtyChunks.clear();
            }
            w.submit(() -> LEVELS.values().forEach(l -> l.cascade(true)));
            w.shutdown();
            try {
                if (!w.awaitTermination(60, TimeUnit.SECONDS)) LOG.warn("Distant Terrain: workers still busy at shutdown; recent LOD changes may be lost");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (LevelLods lods : LEVELS.values()) {
            try {
                lods.close();
            } catch (IOException e) {
                LOG.error("Distant Terrain: could not close the store for {}", lods.level.dimension().location(), e);
            }
        }
        LEVELS.clear();
        INCOMING.clear();
        DUE.clear();
        workers = null;
        server = null;
    }

    public static LevelLods lods(ServerLevel level) {
        return LEVELS.computeIfAbsent(level.dimension(), k -> {
            ResourceLocation id = k.location();
            Path root = LodPaths.dimension(level.getServer().getWorldPath(LevelResource.ROOT), id.getNamespace(), id.getPath());
            try {
                return new LevelLods(level, root);
            } catch (IOException e) {
                throw new UncheckedIOException("Distant Terrain: could not open " + root, e);
            }
        });
    }

    public static Iterable<LevelLods> all() {
        return LEVELS.values();
    }

    static ThreadPoolExecutor workers() {
        return workers;
    }

    /** LevelChunk mixin, every block change: one volatile read when the half is off. */
    public static void blockChanged(ServerLevel level, ChunkPos pos) {
        if (running && workers != null) lods(level).dirtyChunks.add(pos.toLong());
    }

    private static void loaded(ServerLevel level, LevelChunk chunk) {
        if (!running || workers == null) return;
        LevelLods lods = lods(level);
        long pos = chunk.getPos().toLong();
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        // The presence check may read a pack file's header, so it runs on a worker.
        workers.execute(() -> {
            if (!lods.hasChunk(cx, cz)) queue(level, pos, SETTLE_TICKS, 0);
        });
    }

    private static void unloaded(ServerLevel level, LevelChunk chunk) {
        if (!running || workers == null) return;
        LevelLods lods = lods(level);
        long pos = chunk.getPos().toLong();
        boolean dirty = lods.dirtyChunks.remove(pos);
        if (!dirty && lods.hasChunk(chunk.getPos().x, chunk.getPos().z)) return;
        if (workers.getQueue().size() >= MAX_QUEUED) {
            lods.backlog.add(pos); // it is being saved now; read it back from disk once the workers catch up
            return;
        }
        capture(lods, chunk);
    }

    private static void queue(ServerLevel level, long pos, int delay, int tries) {
        if (!running || workers == null) return;
        if (tries == 0 && !lods(level).pending.add(pos)) return;
        INCOMING.add(new Pending(level.dimension(), pos, delay, tries));
    }

    private static void tick() {
        MinecraftServer srv = server;
        if (!running || srv == null) return;
        tick++;
        NetServer.tick();
        Visited.tick(srv, tick);
        for (Part p : PARTS) p.tick(srv, tick);
        for (Pending p; (p = INCOMING.poll()) != null; ) DUE.add(new Pending(p.dim, p.pos, tick + p.due, p.tries));
        int budget = CAPTURES_PER_TICK;
        while (budget > 0 && !DUE.isEmpty() && DUE.peek().due <= tick && workers.getQueue().size() < MAX_QUEUED) {
            Pending p = DUE.poll();
            ServerLevel level = srv.getLevel(p.dim);
            if (level == null) continue;
            LevelLods lods = lods(level);
            LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(p.pos), ChunkPos.getZ(p.pos));
            if (chunk == null) {
                lods.pending.remove(p.pos); // unloaded already; the unload hook captured it
                continue;
            }
            if (lods.hasChunk(chunk.getPos().x, chunk.getPos().z) && !lods.dirtyChunks.contains(p.pos)) {
                lods.pending.remove(p.pos); // already delivered by an earlier capture
                continue;
            }
            if (!chunk.isLightCorrect() && p.tries < MAX_TRIES) {
                DUE.add(new Pending(p.dim, p.pos, tick + RETRY_TICKS, p.tries + 1));
                continue;
            }
            capture(lods, chunk);
            budget--;
        }
        if (tick % RESCAN_TICKS == 0) {
            for (LevelLods lods : LEVELS.values()) {
                for (Long pos : lods.dirtyChunks.toArray(Long[]::new)) {
                    lods.dirtyChunks.remove(pos);
                    captureNow(lods, pos);
                }
            }
        }
        if (tick % CASCADE_TICKS == 0 && CASCADING.compareAndSet(false, true)) {
            workers.execute(() -> {
                try {
                    LEVELS.values().forEach(l -> l.cascade(false));
                } finally {
                    CASCADING.set(false);
                }
            });
        }
        if (tick % FLUSH_TICKS == 0) workers.execute(() -> LEVELS.values().forEach(l -> l.store.flush()));
        pace();
        if (tick % 20 == 0 && workers.getQueue().size() < 64) drainBacklog();
    }

    /** Pregen pace: up to the CPU budget while the queue is backed up, two otherwise. */
    private static void pace() {
        int max = maxWorkers();
        int q = workers.getQueue().size();
        if (q > 64 && workers.getCorePoolSize() < max) {
            workers.setMaximumPoolSize(max);
            workers.setCorePoolSize(max);
            workers.prestartAllCoreThreads();
            LOG.info("Distant Terrain: {} chunks queued; using {} workers until it drains", q, max);
        }
        idleTicks = q == 0 ? idleTicks + 1 : 0;
        if (idleTicks > 400 && workers.getCorePoolSize() > BASE_WORKERS) {
            workers.setCorePoolSize(BASE_WORKERS);
            workers.setMaximumPoolSize(BASE_WORKERS);
        }
    }

    /** Up to 32 backlogged chunks a second, read back the way {@code /irohlod import} reads them. */
    private static void drainBacklog() {
        for (LevelLods lods : LEVELS.values()) {
            int n = 0;
            for (var it = lods.backlog.iterator(); it.hasNext() && n < 32; n++) {
                long pos = it.next();
                it.remove();
                ChunkPos cp = new ChunkPos(pos);
                Importer.read(lods.level, cp).thenAcceptAsync(tag -> tag.ifPresent(t -> {
                    if (ChunkSerializer.getChunkTypeFromTag(t) != net.minecraft.world.level.chunk.status.ChunkType.LEVELCHUNK) return;
                    lods.ingest(Importer.snapshotOf(lods.level, lods, cp.x, cp.z, t));
                }), workers);
            }
        }
    }

    /** Ingested and not changed since: a new copy would be the same. */
    public static boolean isCurrent(LevelLods lods, int cx, int cz) {
        return lods.hasChunk(cx, cz) && !lods.dirtyChunks.contains(ChunkPos.asLong(cx, cz));
    }

    public static int queueDepth() {
        ThreadPoolExecutor w = workers;
        return w == null ? 0 : w.getQueue().size();
    }

    private static void captureNow(LevelLods lods, long pos) {
        LevelChunk chunk = lods.level.getChunkSource().getChunkNow(ChunkPos.getX(pos), ChunkPos.getZ(pos));
        if (chunk != null) capture(lods, chunk);
    }

    private static void capture(LevelLods lods, LevelChunk chunk) {
        long pos = chunk.getPos().toLong();
        ChunkSnapshot snap = ChunkSnapshot.capture(lods.level, chunk, lods.ids);
        workers.execute(() -> {
            try {
                lods.ingest(snap);
            } catch (RuntimeException e) {
                LOG.error("Distant Terrain: ingest of chunk {} failed", new ChunkPos(pos), e);
            } finally {
                lods.pending.remove(pos);
            }
        });
    }

    /**
     * A chunk generated only as far as light (the seed card's structure pass): captured straight from the generator's
     * chunk, which never becomes a full level chunk here. Server thread, while the chunk is still held by a ticket.
     */
    public static void captureGenerated(ServerLevel level, net.minecraft.world.level.chunk.ChunkAccess chunk) {
        if (!running || workers == null) return;
        LevelLods lods = lods(level);
        long pos = chunk.getPos().toLong();
        lods.pending.add(pos);
        ChunkSnapshot snap = ChunkSnapshot.capture(level, chunk, lods.ids);
        workers.execute(() -> {
            try {
                lods.ingest(snap);
            } catch (RuntimeException e) {
                LOG.error("Distant Terrain: ingest of generated chunk {} failed", new ChunkPos(pos), e);
            } finally {
                lods.pending.remove(pos);
            }
        });
    }

    /** For the importer and the gap sweep: same worker pool, same ingest path. */
    static void submit(LevelLods lods, ChunkSnapshot snap, Runnable done) {
        ThreadPoolExecutor w = workers;
        if (w == null) {
            done.run();
            return;
        }
        w.execute(() -> {
            try {
                lods.ingest(snap);
            } catch (RuntimeException e) {
                LOG.error("Distant Terrain: import of chunk {},{} failed", snap.cx(), snap.cz(), e);
            } finally {
                done.run();
            }
        });
    }
}
