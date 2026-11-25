// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code, NetServer), relicensed into Iroh.

package dev.elemore.iroh.lod.net;

import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.IdTable;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.server.LevelLods;
import dev.elemore.iroh.lod.server.Landmarks;
import dev.elemore.iroh.lod.server.LodServer;
import dev.elemore.iroh.lod.server.Visited;
import dev.elemore.iroh.lod.store.LodPaths;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.lod.store.PackFile;
import dev.elemore.iroh.lod.threads.LodThreads;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * Streams the server's LODs to players running Distant Terrain (DESIGN.md section 5). One thread does all of it: walking each
 * player's range nearest first, offering (key, hash), reading the wanted sections as stored and sending them within
 * {@link #BYTES_PER_SECOND}. The server thread only hands over events. The singleplayer host reads the store directly.
 */
public final class NetServer {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    static final int BYTES_PER_SECOND = 2 << 20;
    static final int RUN_MS = 250, OFFERS_PER_RUN = 4096, PACKET_BYTES = 512 << 10, IDS_PER_PACKET = 2048;
    static final int REPLAN_BLOCKS = 64, PRESENCE_RUNS = 20;
    /** Each dimension's plain worldgen bundle (empty: can't be shared), built on first use. */
    private static final Map<String, byte[]> BUNDLES = new ConcurrentHashMap<>();
    private static int farTick;

    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, Consumer<SectionKey>> LISTENERS = new ConcurrentHashMap<>();
    private static Thread thread;
    private static volatile boolean running;
    private static volatile MinecraftServer server;
    private static String serverId;
    /** Overworld landmark squares {minX, minZ, maxX, maxZ}, as the clients pin them (client {@code Pins}, at most 16). */
    private static volatile List<int[]> pins = List.of();

    /**
     * What the seed card (VL-4) plugs in: a dimension's worldgen bundle and the biome grid. Without it the server streams
     * everything it has and answers no biome requests; clients then draw no seed terrain from this server.
     */
    public interface SeedHooks {
        /** The plain bundle for a dimension, or null when it cannot be shared. */
        byte[] bundle(ServerLevel level);

        /** Seals the bundle and cuts it into packet-sized parts. */
        List<byte[]> sealAndSplit(byte[] plain, int partBytes);

        /** A seed client asks for biome-grid regions (ChunkPos-packed rx, rz); answer with {@link LodPackets.BiomeGrid}. */
        void biomeRequest(ServerLevel level, ServerPlayer player, String dim, long[] regions);
    }

    private static volatile SeedHooks seedHooks;

    public static void setSeedHooks(SeedHooks hooks) {
        seedHooks = hooks;
    }

    private NetServer() {}

    static final class Session {
        final ServerPlayer player;
        final int distance;
        volatile ServerLevel level;
        ServerLevel planned;
        double px = Double.NaN, pz = Double.NaN;
        List<SectionKey> candidates = List.of();
        int cursor;
        final Long2LongOpenHashMap offered = new Long2LongOpenHashMap();
        final ConcurrentLinkedQueue<Long> wants = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<SectionKey> reoffer = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Long> mapWants = new ConcurrentLinkedQueue<>();
        volatile boolean mapIndexWanted;
        int sentBlocks, sentBiomes;
        volatile double x, y, z;
        /** From the client's View packet: its full-detail distance, and its zoom cone while magnified (stage 1 = none). */
        volatile int detail = 800, stage = 1;
        volatile float fx, fy, fz, coneHalf;
        volatile boolean replan;
        /** Dimensions where the client draws seed terrain (visited-only streaming), and presence sent. */
        final java.util.Set<String> seedDims = ConcurrentHashMap.newKeySet();
        final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap presenceSent = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
        int protocol = LodPackets.PROTOCOL, runs;

        Session(ServerPlayer player, int distance) {
            this.player = player;
            this.distance = Math.max(256, Math.min(12288, distance));
            this.level = player.serverLevel();
        }
    }

    public static void register() {
        LodPackets.register();
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.ClientHello.TYPE, (p, ctx) -> {
            if (p.protocol() != LodPackets.PROTOCOL) {
                LOG.warn("Distant Terrain: {} runs protocol {}, this server {}; no LODs for them", ctx.player().getName().getString(), p.protocol(), LodPackets.PROTOCOL);
                return;
            }
            Session s = new Session(ctx.player(), p.distance());
            s.protocol = p.protocol();
            SESSIONS.put(ctx.player().getUUID(), s);
        });
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.BiomeWant.TYPE, (p, ctx) -> {
            if (!LodConfig.INSTANCE.serverShareSeedTerrain || p.regions().length > 1024) return;
            ServerLevel level = ctx.player().serverLevel();
            if (!level.dimension().location().toString().equals(p.dim())) return;
            SeedHooks h = seedHooks;
            if (h != null) h.biomeRequest(level, ctx.player(), p.dim(), p.regions());
        });
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.Prefs.TYPE, (p, ctx) -> {
            Session s = SESSIONS.get(ctx.player().getUUID());
            if (s == null) return;
            boolean seed = (p.flags() & 1) != 0 && LodConfig.INSTANCE.serverShareSeedTerrain;
            if (seed ? s.seedDims.add(p.dim()) : s.seedDims.remove(p.dim())) s.replan = true;
        });
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.MapWant.TYPE, (p, ctx) -> {
            Session s = SESSIONS.get(ctx.player().getUUID());
            if (s == null) return;
            if (p.chunks().length == 0) s.mapIndexWanted = true;
            else for (long k : p.chunks()) if (s.mapWants.size() < 8192) s.mapWants.add(k);
        });
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.View.TYPE, (p, ctx) -> {
            Session s = SESSIONS.get(ctx.player().getUUID());
            if (s == null) return;
            s.detail = Math.max(256, Math.min(2048, p.detail()));
            s.stage = Math.max(1, Math.min(16, p.stage()));
            s.fx = p.fx();
            s.fy = p.fy();
            s.fz = p.fz();
            s.coneHalf = Math.max(0f, Math.min(1.6f, p.coneHalf()));
            s.replan = true;
        });
        ServerPlayNetworking.registerGlobalReceiver(LodPackets.Want.TYPE, (p, ctx) -> {
            Session s = SESSIONS.get(ctx.player().getUUID());
            if (s != null) for (long k : p.keys()) s.wants.add(k);
        });
    }

    public static void start(MinecraftServer s) {
        server = s;
        serverId = serverId(s);
        pins = Landmarks.overworld(s.getWorldData().worldGenOptions().seed()).stream().limit(16)
                .map(l -> new int[]{l.x() - l.radius(), l.z() - l.radius(), l.x() + l.radius(), l.z() + l.radius()}).toList();
        running = true;
        thread = LodThreads.thread(NetServer::loop, "net", LodThreads.NORMAL);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.start();
    }

    public static void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        SESSIONS.clear();
        BUNDLES.clear();
        for (LevelLods l : LodServer.all()) {
            Consumer<SectionKey> c = LISTENERS.remove(l.level.dimension().location().toString());
            if (c != null) l.store.listeners.remove(c);
        }
        server = null;
    }

    /** A player joined: tell their client this server has LODs (not the singleplayer host, who reads the store itself). */
    public static void joined(ServerPlayer p) {
        MinecraftServer s = server;
        if (s == null) return;
        if (ServerPlayNetworking.canSend(p, LodPackets.Landmarks.TYPE))
            ServerPlayNetworking.send(p, new LodPackets.Landmarks(Landmarks.overworld(s.getWorldData().worldGenOptions().seed())));
        if (s.isSingleplayerOwner(p.getGameProfile())) return;
        if (ServerPlayNetworking.canSend(p, LodPackets.Hello.TYPE)) ServerPlayNetworking.send(p, new LodPackets.Hello(LodPackets.PROTOCOL, serverId));
    }

    public static void left(ServerPlayer p) {
        SESSIONS.remove(p.getUUID());
    }

    /** Server thread, every tick: positions and dimensions for the network thread; far players every 5 ticks. */
    public static void tick() {
        for (Session s : SESSIONS.values()) {
            s.x = s.player.getX();
            s.y = s.player.getEyeY();
            s.z = s.player.getZ();
            s.level = s.player.serverLevel();
        }
        if (++farTick % 5 == 0 && LodConfig.INSTANCE.serverSharePlayerPositions) sendFarPlayers();
    }

    /**
     * Each Distant Terrain player hears about the others in the same dimension that are past entity range (where the real model
     * stops) and within their LOD distance. Spectators and invisible players are never sent. About 40 bytes each.
     */
    private static void sendFarPlayers() {
        MinecraftServer s = server;
        if (s == null) return;
        // a little inside entity tracking ((view distance - 1) x 16) so the figure is there before the real model leaves;
        // the client hides a figure while the real player is tracked
        double near = Math.max(48, s.getPlayerList().getViewDistance() * 16 - 32);
        for (ServerPlayer me : s.getPlayerList().getPlayers()) {
            if (!ServerPlayNetworking.canSend(me, LodPackets.FarPlayers.TYPE)) continue;
            Session to = SESSIONS.get(me.getUUID()); // the singleplayer host has none: it sees as far as Distant Terrain draws
            double reach = to != null ? to.distance : 12288;
            List<LodPackets.FarPlayer> list = new ArrayList<>();
            for (ServerPlayer o : me.serverLevel().players()) {
                if (o == me || o.isSpectator() || o.isInvisible()) continue;
                double d = Math.hypot(o.getX() - me.getX(), o.getZ() - me.getZ());
                if (d < near || d > reach) continue;
                list.add(new LodPackets.FarPlayer(o.getUUID(), o.getX(), o.getY(), o.getZ(), o.getYRot(), stateOf(o)));
            }
            ServerPlayNetworking.send(me, new LodPackets.FarPlayers(list)); // empty lists clear the client's figures
        }
    }

    static int stateOf(ServerPlayer p) {
        if (p.isSleeping()) return 6;
        if (p.isPassenger()) return 5;
        if (p.isFallFlying()) return 4;
        if (p.isSwimming()) return 3;
        if (p.isCrouching()) return 2;
        if (p.isSprinting()) return 1;
        return 0;
    }

    private static void loop() {
        while (running) {
            long t0 = System.currentTimeMillis();
            for (Session s : SESSIONS.values()) {
                try {
                    run(s);
                } catch (RuntimeException e) {
                    LOG.error("Distant Terrain: streaming to {} failed", s.player.getName().getString(), e);
                }
            }
            try {
                Thread.sleep(Math.max(10, RUN_MS - (System.currentTimeMillis() - t0)));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void run(Session s) {
        ServerLevel level = s.level;
        LevelLods lods = LodServer.lods(level);
        String dim = level.dimension().location().toString();
        LISTENERS.computeIfAbsent(dim, d -> {
            Consumer<SectionKey> c = k -> {
                for (Session o : SESSIONS.values()) if (o.planned == level) o.reoffer.add(k); // filtered on the network thread
            };
            lods.store.listeners.add(c);
            return c;
        });
        if (s.planned != level) {
            s.planned = level;
            s.offered.clear();
            s.wants.clear();
            s.mapWants.clear();
            s.sentBlocks = s.sentBiomes = 0;
            s.px = Double.NaN;
            synchronized (s.presenceSent) {
                s.presenceSent.clear();
            }
            sendBundle(s, level, dim);
        }
        boolean seed = s.seedDims.contains(dim);
        Visited visited = seed ? Visited.of(level) : null;
        sendIds(s, dim, lods.store.blocks, 0);
        sendIds(s, dim, lods.store.biomes, 1);
        boolean planNow = Double.isNaN(s.px) || s.replan || Math.hypot(s.x - s.px, s.z - s.pz) > REPLAN_BLOCKS;
        if (visited != null && (planNow || ++s.runs % PRESENCE_RUNS == 0)) presence(s, dim, visited);
        if (planNow) plan(s, lods.store, level.getMinBuildHeight(), level.dimension() == net.minecraft.world.level.Level.OVERWORLD, visited);
        offer(s, dim, lods.store);
        send(s, dim, lods.store);
        maps(s, dim, lods.store, level);
    }

    /**
     * Map columns for Xaero (DESIGN.md section 12), after the sections each round: up to 128 chunks, 64 a packet.
     * A few kilobytes a chunk, so a whole 512-block region is well under a megabyte.
     */
    private static void maps(Session s, String dim, LodStore store, ServerLevel level) {
        if (s.mapIndexWanted) {
            s.mapIndexWanted = false;
            List<int[]> regions = store.regions(0);
            int[] flat = new int[regions.size() * 2];
            for (int i = 0; i < regions.size(); i++) { flat[i * 2] = regions.get(i)[0]; flat[i * 2 + 1] = regions.get(i)[1]; }
            ServerPlayNetworking.send(s.player, new LodPackets.MapIndex(dim, flat));
        }
        int sectionsY = (level.getHeight() + 31) / 32;
        for (int round = 0; round < 2 && !s.mapWants.isEmpty(); round++) {
            List<Long> keys = new ArrayList<>(64);
            List<byte[]> data = new ArrayList<>(64);
            for (Long k; keys.size() < 64 && (k = s.mapWants.poll()) != null; ) {
                byte[] d = dev.elemore.iroh.lod.data.MapColumns.of(store, net.minecraft.world.level.ChunkPos.getX(k), net.minecraft.world.level.ChunkPos.getZ(k), sectionsY);
                keys.add(k);
                data.add(d == null ? new byte[0] : d);
            }
            ServerPlayNetworking.send(s.player, new LodPackets.MapData(dim, keys.stream().mapToLong(Long::longValue).toArray(), data));
        }
    }

    private static void sendIds(Session s, String dim, IdTable table, int kind) {
        int sent = kind == 0 ? s.sentBlocks : s.sentBiomes;
        int size = table.size();
        while (sent < size) {
            int n = Math.min(IDS_PER_PACKET, size - sent);
            List<String> names = new ArrayList<>(n);
            byte[] classes = new byte[n];
            for (int i = 0; i < n; i++) {
                names.add(table.nameOf(sent + i));
                classes[i] = (byte) table.classOf(sent + i);
            }
            ServerPlayNetworking.send(s.player, new LodPackets.Ids(dim, kind, sent, names, classes));
            sent += n;
        }
        if (kind == 0) s.sentBlocks = sent;
        else s.sentBiomes = sent;
    }

    /**
     * Every stored, non-empty section in the player's range, nearest first. Level 0 reaches the client's own full-detail
     * distance (its View packet; 800 if it never sent one), and every coarser level reaches in all the way to the player,
     * so wherever the client has one level it has the coarser ones too: a smaller detail setting, a level hand-over or a
     * zoom ending never meets a level the server didn't send. While the client is zoomed, the magnified windows' sections
     * inside its view cone go first, stage by stage (the same stages {@code Residency} loads and draws). In the Overworld,
     * landmark squares' level-2 sections out to the full distance come first: the client draws level 2 there instead of
     * the coarser levels, so without them a landmark past level 2's own window would be a hole.
     */
    /**
     * Seed clients: the visited chunks of every region in range whose bits changed since last sent, so the client knows
     * where the sections it gets are real (it never forgets a chunk, so only additions matter).
     */
    private static void presence(Session s, String dim, Visited visited) {
        int r = (s.distance >> 9) + 1, rx0 = (int) Math.floor(s.x) >> 9, rz0 = (int) Math.floor(s.z) >> 9;
        for (int rx = rx0 - r; rx <= rx0 + r; rx++)
            for (int rz = rz0 - r; rz <= rz0 + r; rz++) {
                long[] bits = visited.region(rx, rz);
                if (bits == null) continue;
                long h = java.util.Arrays.hashCode(bits) * 0x9E3779B97F4A7C15L + 1;
                long key = net.minecraft.world.level.ChunkPos.asLong(rx, rz);
                synchronized (s.presenceSent) {
                    if (s.presenceSent.get(key) == h) continue;
                    s.presenceSent.put(key, h);
                }
                ServerPlayNetworking.send(s.player, new LodPackets.Presence(dim, rx, rz, bits));
            }
    }

    /** Protocol 4 clients get the dimension's worldgen when they enter it (DESIGN.md section 18, S5). */
    private static void sendBundle(Session s, ServerLevel level, String dim) {
        if (!LodConfig.INSTANCE.serverShareSeedTerrain) return;
        if (!ServerPlayNetworking.canSend(s.player, LodPackets.SeedBundle.TYPE)) {
            LOG.info("Distant Terrain: {} can't receive terrain generators", s.player.getName().getString());
            return;
        }
        SeedHooks h = seedHooks;
        if (h == null) return;
        byte[] plain = BUNDLES.computeIfAbsent(dim, d -> {
            byte[] b = h.bundle(level);
            return b == null ? new byte[0] : b;
        });
        if (plain.length == 0) return;
        List<byte[]> parts = h.sealAndSplit(plain, 512 << 10);
        for (int i = 0; i < parts.size(); i++) ServerPlayNetworking.send(s.player, new LodPackets.SeedBundle(dim, i, parts.size(), parts.get(i)));
    }

    private static void plan(Session s, LodStore store, int minY, boolean overworld, Visited visited) {
        s.px = s.x;
        s.pz = s.z;
        s.replan = false;
        LevelWindows lv = LevelWindows.of(s.distance, 0, s.detail, 48); // the client's real windows may start a little further out
        java.util.LinkedHashSet<SectionKey> keys = new java.util.LinkedHashSet<>();
        if (overworld && lv.count() > 3) {
            float reach = lv.loadTo(lv.count() - 1);
            int span = 32 << 2;
            for (int[] r : pins)
                for (int x = Math.floorDiv(r[0], span); x * span < r[2]; x++)
                    for (int z = Math.floorDiv(r[1], span); z * span < r[3]; z++) {
                        double dx = Math.max(Math.max(x * span - s.px, s.px - (x + 1.0) * span), 0);
                        double dz = Math.max(Math.max(z * span - s.pz, s.pz - (z + 1.0) * span), 0);
                        if (Math.sqrt(dx * dx + dz * dz) > reach) continue;
                        if (visited != null && !visited.anyIn(x * 8, z * 8, 8)) continue;
                        for (int y = 0; y < PackFile.HEIGHT; y++) {
                            SectionKey k = new SectionKey(2, x, y, z);
                            if (store.has(k)) keys.add(k);
                        }
                    }
        }
        int stage = s.stage;
        float fx = s.fx, fy = s.fy, fz = s.fz, half = s.coneHalf;
        for (int st = 2; st <= stage; st *= 2) {
            LevelWindows ls = lv.zoomed(st);
            List<long[]> cone = new ArrayList<>();
            for (int level = 0; level < ls.count(); level++) columns(level, ls.loadFrom(level), ls.loadTo(level), s.px, s.pz, cone);
            cone.sort((a, b) -> Long.compare(a[0], b[0]));
            for (long[] c : cone) {
                int level = (int) c[1], span = 32 << level;
                if (visited != null && !visited.anyIn((int) c[2] * (2 << level), (int) c[3] * (2 << level), 2 << level)) continue;
                for (int y = 0; y < PackFile.HEIGHT; y++) {
                    SectionKey k = new SectionKey(level, (int) c[2], y, (int) c[3]);
                    if (store.has(k) && LevelWindows.inCone(c[2] * span, minY + (long) y * span, c[3] * span, span, s.px, s.y, s.pz, fx, fy, fz, half))
                        keys.add(k);
                }
            }
        }
        List<long[]> cand = new ArrayList<>();
        for (int level = 0; level < lv.count(); level++) columns(level, 0, lv.loadTo(level) + LevelWindows.KEEP / 2f, s.px, s.pz, cand);
        cand.sort((a, b) -> Long.compare(a[0], b[0]));
        // Surface first: every column's sky-lit layer nearest first, then everything underground (LodStore.surfaceSplit).
        List<SectionKey> below = new ArrayList<>();
        for (long[] c : cand) {
            int w = 2 << (int) c[1];
            if (visited != null && !visited.anyIn((int) c[2] * w, (int) c[3] * w, w)) continue; // the client generates it
            store.surfaceSplit((int) c[1], (int) c[2], (int) c[3], keys::add, below::add);
        }
        keys.addAll(below);
        s.candidates = new ArrayList<>(keys);
        s.cursor = 0;
    }

    /** Columns of a level whose horizontal range overlaps [from, to] around (px, pz), as {dmin, level, x, z}. */
    private static void columns(int level, float from, float to, double px, double pz, List<long[]> out) {
        int span = 32 << level;
        int x0 = (int) Math.floor((px - to) / span), x1 = (int) Math.floor((px + to) / span);
        int z0 = (int) Math.floor((pz - to) / span), z1 = (int) Math.floor((pz + to) / span);
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++) {
                double dx = Math.max(Math.max(x * span - px, px - (x + 1.0) * span), 0);
                double dz = Math.max(Math.max(z * span - pz, pz - (z + 1.0) * span), 0);
                double dmin = Math.sqrt(dx * dx + dz * dz);
                double fx = Math.max(Math.abs(x * span - px), Math.abs((x + 1.0) * span - px));
                double fz = Math.max(Math.abs(z * span - pz), Math.abs((z + 1.0) * span - pz));
                if (dmin > to || Math.sqrt(fx * fx + fz * fz) < from) continue;
                out.add(new long[]{(long) dmin, level, x, z});
            }
    }

    private static void offer(Session s, String dim, LodStore store) {
        List<Long> keys = new ArrayList<>(), hashes = new ArrayList<>();
        for (SectionKey k; keys.size() < OFFERS_PER_RUN && (k = s.reoffer.poll()) != null; )
            if (s.offered.containsKey(k.pack())) add(s, store, k, keys, hashes); // changed since we offered it
        while (s.cursor < s.candidates.size() && keys.size() < OFFERS_PER_RUN) add(s, store, s.candidates.get(s.cursor++), keys, hashes);
        if (keys.isEmpty()) return;
        long[] k = new long[keys.size()], h = new long[keys.size()];
        for (int i = 0; i < k.length; i++) {
            k[i] = keys.get(i);
            h[i] = hashes.get(i);
        }
        ServerPlayNetworking.send(s.player, new LodPackets.Offer(dim, k, h));
    }

    private static void add(Session s, LodStore store, SectionKey k, List<Long> keys, List<Long> hashes) {
        Integer u = store.uniformValue(k);
        if (u != null && BlockClass.open(store.blocks.classOf(Cell.block(u)))) return; // empty air: the client assumes it
        long h = store.hash(k);
        long p = k.pack();
        if (h == 0 || s.offered.containsKey(p) && s.offered.get(p) == h) return;
        s.offered.put(p, h);
        keys.add(p);
        hashes.add(h);
    }

    private static void send(Session s, String dim, LodStore store) {
        int budget = BYTES_PER_SECOND * RUN_MS / 1000;
        List<Long> keys = new ArrayList<>();
        List<PackFile.Stored> stored = new ArrayList<>();
        int bytes = 0;
        for (Long k; budget > 0 && (k = s.wants.poll()) != null; ) {
            PackFile.Stored st = store.getStored(SectionKey.unpack(k));
            if (st == null) continue;
            int len = st.uniform() ? 20 : st.payload().length + 20;
            keys.add(k);
            stored.add(st);
            bytes += len;
            budget -= len;
            if (bytes >= PACKET_BYTES) {
                flush(s, dim, keys, stored);
                bytes = 0;
            }
        }
        flush(s, dim, keys, stored);
    }

    private static void flush(Session s, String dim, List<Long> keys, List<PackFile.Stored> stored) {
        if (keys.isEmpty()) return;
        long[] k = new long[keys.size()];
        for (int i = 0; i < k.length; i++) k[i] = keys.get(i);
        ServerPlayNetworking.send(s.player, new LodPackets.Sections(dim, k, new ArrayList<>(stored)));
        keys.clear();
        stored.clear();
    }

    /** A random id per world, kept in {@code <world>/vista/server-id} (the folder keeps the Vista name, see docs/VISTA-IN-IROH.md 2.8): the client's cache folder name. */
    private static String serverId(MinecraftServer s) {
        Path f = LodPaths.serverIdFile(s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT));
        try {
            if (Files.exists(f)) return Files.readString(f).trim();
            Files.createDirectories(f.getParent());
            String id = UUID.randomUUID().toString();
            Files.writeString(f, id);
            return id;
        } catch (IOException e) {
            return "unknown";
        }
    }

    public static int sessions() {
        return SESSIONS.size();
    }
}
