package dev.elemore.iroh.lod.server;


import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.net.LodPackets;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Structures in the LODs before the player reaches them (DESIGN.md section 18, phase S4). Seed LODs carry no
 * structures, so the server generates the real chunks of every surface structure that starts within
 * {@link LodConfig#serverStructureRange} of a player, plus a one-chunk margin (terrain adaptation), nearest first; the
 * normal capture puts them in the store and they stream like visited chunks. Landmark squares (citadels) go first.
 *
 * <p>Candidates come from each structure set's placement grid (random spread only: concentric rings are strongholds,
 * underground), filtered by the placement's own rules and the biome under the chunk; a candidate chunk is generated to
 * structure starts to see what really starts there. Paced like a pregen: a few chunks in flight, none while the server
 * runs behind.</p>
 */
public final class StructurePass {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    private static final TicketType<ChunkPos> TICKET = TicketType.create("vista_structure", Comparator.comparingLong(ChunkPos::toLong));
    private static final int VERSION = 1;
    private static final int REPLAN_BLOCKS = 256, PLAN_TICKS = 200, SAVE_TICKS = 1200;
    private static final int STARTS_IN_FLIGHT = 4, CHUNKS_IN_FLIGHT = 12;
    private static final long BUSY_NANOS = 40_000_000L;
    private static final int MARGIN_BLOCKS = 16, LANDMARK_LEAD = 1024;

    private static final Map<ServerLevel, StructurePass> PASSES = new HashMap<>();
    private static ExecutorService planner;

    private final ServerLevel level;
    private final LevelLods lods;
    private final Path doneFile;
    /** Candidate chunks already looked at (whatever they held), and landmark squares already queued. */
    private final LongOpenHashSet doneCandidates = new LongOpenHashSet();
    private final AtomicBoolean planning = new AtomicBoolean();
    private volatile List<long[]> plan = List.of(); // {chunk pos, surface y}, nearest first
    private int planIndex, planGeneration;
    private double planX = Double.NaN, planZ = Double.NaN;
    private final ArrayDeque<Long> chunkQueue = new ArrayDeque<>();
    private final LongOpenHashSet queued = new LongOpenHashSet();
    private int startsInFlight, chunksInFlight;
    private boolean dirty;
    public long candidatesChecked, structuresFound, chunksGenerated;

    private StructurePass(ServerLevel level, LevelLods lods) {
        this.level = level;
        this.lods = lods;
        this.doneFile = lods.store.root().resolve("structures.bin");
        read();
    }

    // ------------------------------------------------------------------------------------------------ lifecycle

    static void start() {
        planner = dev.elemore.iroh.lod.threads.LodThreads.budgeted(1, "structures", dev.elemore.iroh.lod.threads.LodThreads.IDLE);
    }

    static void stop() {
        for (StructurePass p : PASSES.values()) p.save();
        PASSES.clear();
        if (planner != null) planner.shutdownNow();
        planner = null;
    }

    /** Server tick. */
    static void tick(MinecraftServer server, long tick) {
        if (planner == null || !LodConfig.INSTANCE.serverStructurePass) return;
        boolean busy = server.getAverageTickTimeNanos() > BUSY_NANOS;
        for (ServerLevel level : server.getAllLevels()) {
            List<ServerPlayer> players = level.players();
            StructurePass p = PASSES.get(level);
            if (p == null) {
                if (players.isEmpty() || !level.dimensionType().hasSkyLight()) continue;
                p = new StructurePass(level, LodServer.lods(level));
                PASSES.put(level, p);
            }
            p.tick(players, tick, busy);
        }
    }

    public static String stats() {
        StringBuilder b = new StringBuilder();
        for (StructurePass p : PASSES.values())
            b.append(String.format("%s: %d candidates checked, %d structures, %d chunks generated, %d queued, %d planned left; ",
                    p.level.dimension().location(), p.candidatesChecked, p.structuresFound, p.chunksGenerated,
                    p.chunkQueue.size(), Math.max(0, p.plan.size() - p.planIndex)));
        return b.isEmpty() ? "structure pass idle" : b.toString();
    }

    private void tick(List<ServerPlayer> players, long tick, boolean busy) {
        if (!players.isEmpty() && tick % PLAN_TICKS == 0) {
            ServerPlayer first = players.get(0);
            double x = first.getX(), z = first.getZ();
            boolean moved = Double.isNaN(planX) || Math.hypot(x - planX, z - planZ) > REPLAN_BLOCKS;
            if ((moved || planIndex >= plan.size()) && planning.compareAndSet(false, true)) {
                planX = x;
                planZ = z;
                List<double[]> centres = new ArrayList<>();
                for (ServerPlayer pl : players) centres.add(new double[]{pl.getX(), pl.getZ()});
                LongOpenHashSet done = new LongOpenHashSet(doneCandidates); // the planner reads a copy
                int gen = ++planGeneration;
                plan = new ArrayList<>();
                planIndex = 0;
                planner.execute(() -> {
                    try {
                        // Rings outward, each handed over as soon as it is planned: near structures start at once.
                        long t0 = System.currentTimeMillis();
                        int total = 0, range = Math.max(256, Math.min(LodConfig.INSTANCE.serverStructureRange, 12288));
                        for (int from = -1, to = 512; from < range; from = to, to *= 2) {
                            long r0 = System.currentTimeMillis();
                            List<long[]> ring = plan(centres, done, from, Math.min(to, range));
                            total += ring.size();
                            LOG.info("Distant Terrain: structure ring {}-{}: {} candidates in {} ms (placement {} x {} ms, height {} ms, biome {} x {} ms)", from, Math.min(to, range), ring.size(), System.currentTimeMillis() - r0,
                                    nPlace, tPlace / 1_000_000, tHeight / 1_000_000, nBiome, tBiome / 1_000_000);
                            nPlace = nBiome = tPlace = tHeight = tBiome = 0;
                            level.getServer().execute(() -> {
                                if (planGeneration != gen) return;
                                List<long[]> next = new ArrayList<>(plan.subList(planIndex, plan.size()));
                                next.addAll(ring);
                                plan = next;
                                planIndex = 0;
                            });
                        }
                        LOG.info("Distant Terrain: structure plan for {}: {} candidates in {} ms", level.dimension().location(), total, System.currentTimeMillis() - t0);
                    } catch (RuntimeException e) {
                        LOG.warn("Distant Terrain: structure planning failed for {}", level.dimension().location(), e);
                    } finally {
                        planning.set(false);
                    }
                });
            }
        }
        if (tick % SAVE_TICKS == 0 && dirty) save();
        if (busy) return;
        // Structure chunks first (finish what was found), then look at more candidates.
        while (chunksInFlight < CHUNKS_IN_FLIGHT && !chunkQueue.isEmpty()) generate(chunkQueue.poll());
        while (startsInFlight < STARTS_IN_FLIGHT && chunkQueue.size() < 256 && planIndex < plan.size()) {
            long[] c = plan.get(planIndex++);
            if (c[2] == 1) { // landmark chunk
                int lx = ChunkPos.getX(c[0]), lz = ChunkPos.getZ(c[0]);
                if (!lods.hasChunk(lx, lz)) enqueue(c[0]);
                else Visited.mark(level, lx, lz); // already real: stream it to seed clients all the same
                continue;
            }
            if (doneCandidates.contains(c[0])) continue;
            check(c[0], (int) c[1]);
        }
    }

    // ------------------------------------------------------------------------------------------------ planning

    /** Background: candidate chunks in range of any player, nearest first, landmark squares ahead of everything. */
    private List<long[]> plan(List<double[]> centres, LongOpenHashSet doneCandidates, int from, int range) {
        List<long[]> out = new ArrayList<>(); // {chunk pos, surface y, landmark?, distance}
        if (level.dimension() == Level.OVERWORLD) {
            for (LodPackets.Landmark l : Landmarks.overworld(level.getSeed())) {
                double d = nearest(centres, l.x(), l.z());
                if (d - l.radius() > Math.min(LodConfig.INSTANCE.serverStructureRange, 12288)) continue;
                int r = l.radius();
                for (int cx = (l.x() - r) >> 4; cx <= (l.x() + r) >> 4; cx++)
                    for (int cz = (l.z() - r) >> 4; cz <= (l.z() + r) >> 4; cz++) {
                        // Landmarks rank as if a kilometre nearer: ahead of most structures, not of those close by.
                        long rank = (long) nearest(centres, cx * 16 + 8, cz * 16 + 8) - LANDMARK_LEAD;
                        if (from < 0 ? rank <= range : rank > from && rank <= range)
                            out.add(new long[]{ChunkPos.asLong(cx, cz), 0, 1, rank});
                    }
            }
        }
        var src = level.getChunkSource();
        ChunkGeneratorStructureState state = src.getGeneratorState();
        ChunkGenerator gen = src.getGenerator();
        var rs = src.randomState();
        LongOpenHashSet seen = new LongOpenHashSet();
        for (Holder<StructureSet> set : state.possibleStructureSets()) {
            if (!(set.value().placement() instanceof RandomSpreadStructurePlacement spread)) continue;
            List<Structure> visible = new ArrayList<>();
            for (StructureSet.StructureSelectionEntry e : set.value().structures())
                if (visibleStep(e.structure().value().step())) visible.add(e.structure().value());
            if (visible.isEmpty()) continue;
            int cell = spread.spacing() * 16;
            for (double[] c : centres) {
                int gx0 = Math.floorDiv((int) c[0] - range, cell), gx1 = Math.floorDiv((int) c[0] + range, cell);
                int gz0 = Math.floorDiv((int) c[1] - range, cell), gz1 = Math.floorDiv((int) c[1] + range, cell);
                for (int gx = gx0; gx <= gx1; gx++)
                    for (int gz = gz0; gz <= gz1; gz++) {
                        ChunkPos p = spread.getPotentialStructureChunk(state.getLevelSeed(), gx, gz);
                        long key = p.toLong();
                        if (doneCandidates.contains(key) || !seen.add(key)) continue;
                        double d = nearest(centres, p.getMiddleBlockX(), p.getMiddleBlockZ());
                        if (d > range || d <= from) continue;
                        long t0 = System.nanoTime();
                        boolean ok = spread.isStructureChunk(state, p.x, p.z);
                        long t1 = System.nanoTime();
                        tPlace += t1 - t0;
                        nPlace++;
                        if (!ok) continue;
                        int bx = p.getMiddleBlockX(), bz = p.getMiddleBlockZ();
                        int y = roughSurface(rs, bx, bz);
                        long t2 = System.nanoTime();
                        var biome = gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(y), QuartPos.fromBlock(bz), rs.sampler());
                        long t3 = System.nanoTime();
                        tHeight += t2 - t1;
                        tBiome += t3 - t2;
                        nBiome++;
                        boolean fits = false;
                        for (Structure s : visible) if (s.biomes().contains(biome)) fits = true;
                        if (fits) out.add(new long[]{key, y, 0, (long) d});
                    }
            }
        }
        out.sort(Comparator.comparingLong(a -> a[3]));
        return out;
    }

    /**
     * The terrain's rough surface at a column, the way the game's preliminary surface level finds it (first cell from the
     * top where the density without jaggedness is solid): a few dozen samples instead of a whole noise column.
     */
    private int roughSurface(net.minecraft.world.level.levelgen.RandomState rs, int x, int z) {
        var f = rs.router().initialDensityWithoutJaggedness();
        // That density has no caves and falls with height, so a binary search to 8 blocks finds the same level.
        int lo = level.getMinBuildHeight(), hi = level.getMaxBuildHeight() - 8;
        while (hi - lo > 8) {
            int mid = (lo + hi) >>> 1;
            if (f.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, mid, z)) > 0.390625) lo = mid;
            else hi = mid;
        }
        return lo;
    }

    private long tPlace, tHeight, tBiome, nPlace, nBiome;

    private static boolean visibleStep(GenerationStep.Decoration step) {
        return switch (step) {
            case RAW_GENERATION, LAKES, LOCAL_MODIFICATIONS, SURFACE_STRUCTURES, VEGETAL_DECORATION, TOP_LAYER_MODIFICATION -> true;
            default -> false;
        };
    }

    private static double nearest(List<double[]> centres, double x, double z) {
        double best = Double.MAX_VALUE;
        for (double[] c : centres) best = Math.min(best, Math.hypot(x - c[0], z - c[1]));
        return best;
    }

    // ------------------------------------------------------------------------------------------------ work

    /** Generates a candidate to structure starts and queues the chunks of what really starts there. */
    private void check(long pos, int surfaceY) {
        ChunkPos cp = new ChunkPos(pos);
        int radius = 33 - ChunkLevel.byStatus(ChunkStatus.STRUCTURE_STARTS);
        var src = level.getChunkSource();
        src.addRegionTicket(TICKET, cp, radius, cp);
        startsInFlight++;
        src.getChunkFutureMainThread(cp.x, cp.z, ChunkStatus.STRUCTURE_STARTS, true).whenCompleteAsync((res, err) -> {
            startsInFlight--;
            src.removeRegionTicket(TICKET, cp, radius, cp);
            candidatesChecked++;
            doneCandidates.add(pos);
            dirty = true;
            if (err != null || res == null || !res.isSuccess()) return;
            ChunkAccess chunk = res.orElse(null);
            if (chunk == null) return;
            for (Map.Entry<Structure, StructureStart> e : chunk.getAllStarts().entrySet()) {
                StructureStart start = e.getValue();
                if (!start.isValid() || !visibleStep(e.getKey().step())) continue;
                BoundingBox box = start.getBoundingBox();
                if (box.maxY() < surfaceY - 6) continue; // buried: nothing to see from afar
                structuresFound++;
                LOG.info("Distant Terrain: generating {} at {}, {} for the LODs", level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.STRUCTURE)
                        .getKey(e.getKey()), box.getCenter().getX(), box.getCenter().getZ());
                for (int cx = (box.minX() - MARGIN_BLOCKS) >> 4; cx <= (box.maxX() + MARGIN_BLOCKS) >> 4; cx++)
                    for (int cz = (box.minZ() - MARGIN_BLOCKS) >> 4; cz <= (box.maxZ() + MARGIN_BLOCKS) >> 4; cz++)
                        if (!lods.hasChunk(cx, cz)) enqueue(ChunkPos.asLong(cx, cz));
                        else Visited.mark(level, cx, cz);
            }
        }, level.getServer());
    }

    private void enqueue(long pos) {
        if (queued.add(pos)) chunkQueue.add(pos);
    }

    /**
     * Generates one chunk as far as light (blocks, structures and light are all a LOD needs) and captures it from the
     * generator's chunk. It never becomes a full chunk for this, so the server thread pays nothing for it: no entity
     * or block-entity loading, and no Lootr/Clavis loot pricing of every chest (one such tick took 40 s on 2026-11-14).
     * It is saved at that stage and finishes generating as usual when a player gets near.
     */
    private void generate(long pos) {
        ChunkPos cp = new ChunkPos(pos);
        var src = level.getChunkSource();
        int radius = 33 - ChunkLevel.byStatus(ChunkStatus.LIGHT);
        src.addRegionTicket(TICKET, cp, radius, cp);
        chunksInFlight++;
        src.getChunkFutureMainThread(cp.x, cp.z, ChunkStatus.LIGHT, true).whenCompleteAsync((res, err) -> {
            chunksInFlight--;
            queued.remove(pos);
            try {
                if (err == null && res != null && res.isSuccess()) {
                    ChunkAccess chunk = res.orElse(null);
                    if (chunk != null) {
                        if (chunk instanceof net.minecraft.world.level.chunk.LevelChunk) {
                            // already a full chunk (loaded for some other reason): the ordinary capture takes it
                        } else LodServer.captureGenerated(level, chunk);
                        chunksGenerated++;
                        Visited.mark(level, cp.x, cp.z);
                    }
                }
            } finally {
                src.removeRegionTicket(TICKET, cp, radius, cp);
            }
        }, level.getServer());
    }

    // ------------------------------------------------------------------------------------------------ progress

    private void read() {
        if (!Files.exists(doneFile)) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(doneFile)))) {
            if (in.readInt() != VERSION) return;
            int n = in.readInt();
            for (int i = 0; i < n; i++) doneCandidates.add(in.readLong());
        } catch (IOException e) {
            LOG.warn("Distant Terrain: structure pass progress unreadable, starting over", e);
            doneCandidates.clear();
        }
    }

    private void save() {
        dirty = false;
        try {
            Files.createDirectories(doneFile.getParent());
            Path tmp = doneFile.resolveSibling("structures.bin.tmp");
            try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(VERSION);
                out.writeInt(doneCandidates.size());
                for (long v : doneCandidates) out.writeLong(v);
            }
            Files.move(tmp, doneFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("Distant Terrain: could not save structure pass progress", e);
        }
    }
}
