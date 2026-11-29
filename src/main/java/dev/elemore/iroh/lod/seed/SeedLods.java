package dev.elemore.iroh.lod.seed;


import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.data.IdTable;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.server.BlockIds;
import dev.elemore.iroh.lod.store.LodStore;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The store the renderer reads when seed LODs are on (DESIGN.md section 18, phase S2): seed-generated sections with the
 * real ones merged over them, cell by cell, wherever the real store has the chunk. Each level is generated only inside
 * its own ring around the camera, at its own cell size, nearest first, on low-priority workers.
 *
 * <p>Real sections are merged when a column is generated and whenever the real store changes a section of a column
 * already generated. Real data never turns back into seed data, so the seed copy of a merged cell is not kept.
 */
public final class SeedLods implements AutoCloseable {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    /**
     * 3 (2026-11-14): trunks and dome crowns. 4 (2026-11-22): the terrain search's midpoint overflow fixed (ground tops
     * ~2^31 under deep water became full-height columns). Older progress is dropped so every column regenerates (old data
     * shows meanwhile).
     */
    private static final int VERSION = 4;
    private static final int REPLAN_BLOCKS = 64, REPLAN_MS = 500;
    private static final boolean EXACT_L0 = false;
    private static final long LEARN_MS = 300_000;
    private static final int LEARN_COLUMNS = 400;

    public final LodStore view;
    private final LodStore real;
    private final SeedGen gen;
    private final boolean hasSky, overworld;
    private final int levelsTall;
    private final Path doneFile;
    private final LongOpenHashSet[] done = new LongOpenHashSet[Section.MAX_LEVEL + 1];
    /**
     * Columns the view holds completely (a superset of {@link #done}): generated, or entirely real and copied. Only these
     * take real changes as they come; a partly real column waits for generation, which merges both, since a section
     * written with only its real chunks would show the rest as a hole.
     */
    private final LongOpenHashSet[] copied = new LongOpenHashSet[Section.MAX_LEVEL + 1];
    /** Columns the planner already handed to {@link #copyReal} this session (whatever it found). */
    private final LongOpenHashSet[] copyTried = new LongOpenHashSet[Section.MAX_LEVEL + 1];
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers;
    private final Thread planner;
    private final Canopies canopies;
    private long lastLearn;
    private final Consumer<SectionKey> realListener;
    private final int[][] blockMap = {new int[0]}, biomeMap = {new int[0]};
    private volatile boolean closed;
    private volatile double camX = Double.NaN, camZ = Double.NaN;
    private volatile int distance = 4096;
    /** LOD-GAPS: the windows the renderer draws ({@code LodRenderer.effective}: rung, memory-pressure step), not the raw config. */
    private volatile Levels windows = Levels.of(4096, 128, 800, 48);
    /** Landmark squares {minX, minZ, maxX, maxZ} kept at level 2 or finer (the client's pins); set by the client half. */
    private volatile java.util.function.Supplier<java.util.List<int[]>> pins = java.util.List::of;

    public void setPins(java.util.function.Supplier<java.util.List<int[]>> p) {
        pins = p == null ? java.util.List::of : p;
    }
    public volatile long generated, merged, genNanos, copiedCount;
    private final long[] levelNanos = new long[Section.MAX_LEVEL + 1], levelCount = new long[Section.MAX_LEVEL + 1];

    private SeedLods(LodStore real, Path root, boolean overworld, boolean hasSky,
                     java.util.function.Function<LodStore, SeedGen> genFor) throws IOException {
        this.real = real;
        this.view = new LodStore(root);
        this.hasSky = hasSky;
        this.overworld = overworld;
        SeedGen g;
        try {
            g = genFor.apply(view);
        } catch (RuntimeException | LinkageError e) {
            view.close();
            throw e;
        }
        this.gen = g;
        this.canopies = overworld ? new Canopies(root.resolve("canopies.json")) : null;
        gen.canopies = canopies;
        this.levelsTall = gen.sectionsTall();
        for (int l = 0; l <= Section.MAX_LEVEL; l++) {
            done[l] = new LongOpenHashSet();
            copied[l] = new LongOpenHashSet();
            copyTried[l] = new LongOpenHashSet();
        }
        this.doneFile = root.resolve("seedgen.bin");
        readDone();
        // SCHED_IDLE workers (Sched): they only take CPU time the game leaves idle.
        // Sched.CPU_THREADS of them at most, all Vista catch-up pools together (the user wants the CPU left to the game).
        this.workers = dev.elemore.iroh.lod.threads.LodThreads.budgeted(dev.elemore.iroh.lod.threads.LodThreads.cpuThreads(), "seed", dev.elemore.iroh.lod.threads.LodThreads.IDLE);
        this.realListener = this::realChanged;
        real.listeners.add(realListener);
        this.planner = dev.elemore.iroh.lod.threads.LodThreads.thread(this::planLoop, "seed-plan", dev.elemore.iroh.lod.threads.LodThreads.LOW);
        planner.start();
    }

    /**
     * Seed LODs for a singleplayer dimension, or {@code null} where they don't apply (a generator other than the noise
     * one, or no sky: the Nether's roof would be all a column search finds).
     */
    public static SeedLods open(ServerLevel level, LodStore real) {
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator) || !level.dimensionType().hasSkyLight()) return null;
        var rl = level.dimension().location();
        Path root = level.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .resolve("vista").resolve("seed").resolve(rl.getNamespace()).resolve(rl.getPath());
        try {
            var src = level.getChunkSource();
            return new SeedLods(real, root, level.dimension() == net.minecraft.world.level.Level.OVERWORLD, true,
                    view -> new SeedGen((NoiseBasedChunkGenerator) src.getGenerator(), src.randomState(), level,
                            level.registryAccess().registryOrThrow(Registries.BIOME), level.getBiomeManager(),
                            new BlockIds(view.blocks, view.biomes), true));
        } catch (IOException | RuntimeException e) {
            LOG.error("Distant Terrain: seed LODs unavailable for {}", rl, e);
            return null;
        }
    }

    /** For the client opener ({@code com.vista.client.ClientSeed}): a view over {@code real}, generated by {@code genFor}'s generator. */
    public static SeedLods create(LodStore real, Path root, boolean overworld, boolean hasSky,
                                  java.util.function.Function<LodStore, SeedGen> genFor) throws IOException {
        return new SeedLods(real, root, overworld, hasSky, genFor);
    }

    /** Asked before generating a column: false when its inputs (the server's biomes) aren't here yet; try again later. */
    public interface Gate {
        boolean ready(int x0, int z0, int span);
    }

    public volatile Gate gate;

    /** {@link SeedGen#nativeCheck} around a point. */
    public String nativeCheck(int columns, int x, int z) {
        return gen.nativeCheck(columns, x, z, Math.min(distance, 4096));
    }

    /** One level-0 column at the origin: a smoke test of a generator built away from its server. */
    public void smokeTest() {
        gen.column(0, 0, 0);
    }

    /**
     * The server marked chunks of a level-0 region real after their sections may already have been merged: merge again
     * every complete column over it.
     */
    public void presenceChanged(int rx, int rz) {
        if (closed) return;
        int cx0 = rx << 5, cz0 = rz << 5;
        for (int level = 0; level <= Section.MAX_LEVEL; level++) {
            int chunksWide = 2 << level, tall = (levelsTall + (1 << level) - 1) >> level;
            for (int x = Math.floorDiv(cx0, chunksWide); x * chunksWide < cx0 + 32; x++)
                for (int z = Math.floorDiv(cz0, chunksWide); z * chunksWide < cz0 + 32; z++) {
                    if (!isCopied(level, x, z)) continue;
                    for (int y = 0; y < tall; y++) {
                        SectionKey k = new SectionKey(level, x, y, z);
                        if (LodStore.inRange(k)) realChanged(k);
                    }
                }
        }
    }

    /** Client tick: where the camera is and the windows to fill. */
    public void aim(double x, double z, int distance, int detail, int renderBlocks) {
        aim(x, z, Levels.of(distance, renderBlocks, detail, 48));
    }

    /**
     * Client tick (LOD-GAPS): the camera and the windows the renderer DRAWS this frame. A smaller memory rung or the
     * pressure step moves every ring in; generating for the configured windows instead left the rings between them empty.
     */
    public void aim(double x, double z, Levels drawn) {
        this.camX = x;
        this.camZ = z;
        if (drawn == null) return;
        this.distance = drawn.distance();
        this.windows = drawn;
    }

    /**
     * Client: the spyglass (DESIGN.md 8b). While zoomed, the magnified windows' finer levels are generated in a cone
     * around the view first, so the zoomed stages have data to draw (they used to wait forever for it past the normal
     * windows). {@code half} is the cone's half angle in radians; a zoom under 1.6 means none.
     */
    public void aimZoom(double zoom, float fwdX, float fwdZ, float half) {
        int stage = 1;
        while (stage < 16 && stage * 2 <= zoom + 1e-3) stage *= 2;
        if (zoom < 1.6) stage = 1;
        this.zoomStage = stage;
        double len = Math.hypot(fwdX, fwdZ);
        if (len > 1e-3) {
            this.zoomFx = fwdX / len;
            this.zoomFz = fwdZ / len;
        }
        this.zoomHalf = Math.max(0.05f, half);
    }

    private volatile int zoomStage = 1;
    private volatile double zoomFx = 1, zoomFz;
    private volatile float zoomHalf = 0.3f;

    public String stats() {
        int d = 0;
        synchronized (done) {
            for (LongOpenHashSet s : done) d += s.size();
        }
        StringBuilder per = new StringBuilder();
        for (int l = 0; l <= Section.MAX_LEVEL; l++)
            if (levelCount[l] > 0) per.append(String.format(" L%d %d x %.0f ms (band %.0f, sample %.0f, fill %.0f, %d full)", l, levelCount[l], levelNanos[l] / 1e6 / levelCount[l],
                    gen.phaseNanos[l][0] / 1e6 / levelCount[l], gen.phaseNanos[l][1] / 1e6 / levelCount[l], gen.phaseNanos[l][2] / 1e6 / levelCount[l], gen.fallbacks[l]));
        long nat = 0;
        for (long v : gen.nativeColumns) nat += v;
        String search = gen.terrain.isNative() ? nat + " searched natively" : "search in Java: " + gen.terrain.nativeWhyNot;
        return String.format("seed: %d columns done, %d generated (%.1f ms avg;%s; %s), %d real copied, %d merges, %d running, %d queued, %d workers",
                d, generated, generated == 0 ? 0 : genNanos / 1e6 / generated, per, search, copiedCount, merged, running.size(),
                workers.getQueue().size(), workers.getMaximumPoolSize());
    }

    // ------------------------------------------------------------------------------------------------ planning

    private void planLoop() {
        double px = Double.NaN, pz = Double.NaN;
        List<long[]> queue = new ArrayList<>();
        int qi = 0;
        long lastSave = System.currentTimeMillis();
        boolean busy = false;
        while (!closed) {
            try {
                Thread.sleep(busy ? 20 : REPLAN_MS); // keep the workers fed while there is work queued
            } catch (InterruptedException e) {
                return;
            }
            double x = camX, z = camZ;
            if (Double.isNaN(x)) continue;
            int zs = zoomStage;
            boolean turned = zs > 1 && (zs != plannedStage || zoomFx * plannedFx + zoomFz * plannedFz < Math.cos(zoomHalf * 0.25));
            if (Double.isNaN(px) || Math.hypot(x - px, z - pz) > REPLAN_BLOCKS || qi >= queue.size() || turned || zs != plannedStage) {
                px = x;
                pz = z;
                plannedStage = zs;
                plannedFx = zoomFx;
                plannedFz = zoomFz;
                queue = plan(x, z);
                qi = 0;
            }
            int room = workers.getMaximumPoolSize() * 2 - workers.getQueue().size() - workers.getActiveCount();
            while (room > 0 && qi < queue.size()) {
                long[] c = queue.get(qi++);
                int level = (int) c[1], cx = (int) c[2], cz = (int) c[3];
                boolean copy = c[4] == 0;
                long key = colKey(level, cx, cz) ^ (copy ? 1L << 63 : 0);
                if ((copy ? isCopied(level, cx, cz) || !tryCopy(level, cx, cz) : isDone(level, cx, cz))) continue;
                if (copy && !realUnder(level, cx, cz)) continue; // nothing real there: no job needed
                if (!running.add(key)) continue;
                room--;
                workers.execute(() -> {
                    try {
                        if (!closed) {
                            if (copy) copyReal(level, cx, cz);
                            else generate(level, cx, cz);
                        }
                    } catch (RuntimeException e) {
                        LOG.warn("Distant Terrain: seed generation of L{} {},{} failed", level, cx, cz, e);
                        if (!copy) markDone(level, cx, cz); // don't retry a column that throws every time
                    } finally {
                        running.remove(key);
                    }
                });
            }
            busy = qi < queue.size();
            if (canopies != null && System.currentTimeMillis() - lastLearn > LEARN_MS) {
                lastLearn = System.currentTimeMillis();
                double lx = x, lz = z;
                workers.execute(() -> learn(lx, lz));
            }
            if (System.currentTimeMillis() - lastSave > 60_000) {
                lastSave = System.currentTimeMillis();
                saveDone();
            }
        }
    }

    private int plannedStage = 1;
    private double plannedFx = 1, plannedFz;

    /** LOD-GAPS: where the generator fills, for the drawn windows: the same rings, with a crossfade of at least 48 blocks. */
    public static Levels loadWindows(Levels drawn) {
        return drawn.widened(48);
    }

    /** Columns still to generate, every level inside its load window, ordered by distance in that level's own cells. */
    private List<long[]> plan(double x, double z) {
        Levels lv = loadWindows(windows);
        List<long[]> out = new ArrayList<>();
        // Spyglass: each zoom stage's finer windows inside the view cone, lowest stage first, ahead of everything else.
        int zs = zoomStage;
        double fx0 = zoomFx, fz0 = zoomFz;
        float half = zoomHalf;
        for (int st = 2, si = 0; st <= zs; st *= 2, si++) {
            Levels lz = lv.zoomed(st);
            for (int level = 0; level < lz.count(); level++) {
                float from = level < lv.count() ? lv.loadTo(level) : 0, to = lz.loadTo(level);
                if (to <= from + 1) continue; // no further than unzoomed: already planned
                int span = 32 << level;
                int x0 = (int) Math.floor((x - to) / span), x1 = (int) Math.floor((x + to) / span);
                int z0 = (int) Math.floor((z - to) / span), z1 = (int) Math.floor((z + to) / span);
                for (int cx = x0; cx <= x1; cx++)
                    for (int cz = z0; cz <= z1; cz++) {
                        double rx = (cx + 0.5) * span - x, rz = (cz + 0.5) * span - z, d = Math.hypot(rx, rz);
                        if (d > to || d + span < from) continue;
                        double ang = Math.acos(Math.max(-1, Math.min(1, (rx * fx0 + rz * fz0) / Math.max(d, 1e-6))));
                        if (ang > half + Math.atan(span * 0.75 / Math.max(d, 1))) continue;
                        if (isDone(level, cx, cz)) continue;
                        long rank = -(1L << 42) + ((long) si << 36) + (long) (d * 64 / span);
                        if (!isCopied(level, cx, cz) && !wasTried(level, cx, cz)) out.add(new long[]{rank - (1L << 35), level, cx, cz, 0});
                        out.add(new long[]{rank, level, cx, cz, 1});
                    }
            }
        }
        for (int level = 0; level < lv.count(); level++) {
            int span = 32 << level;
            float from = lv.loadFrom(level), to = lv.loadTo(level);
            int x0 = (int) Math.floor((x - to) / span), x1 = (int) Math.floor((x + to) / span);
            int z0 = (int) Math.floor((z - to) / span), z1 = (int) Math.floor((z + to) / span);
            for (int cx = x0; cx <= x1; cx++)
                for (int cz = z0; cz <= z1; cz++) {
                    boolean isDone = isDone(level, cx, cz);
                    if (isDone && isCopied(level, cx, cz)) continue;
                    double dx = Math.max(Math.max(cx * span - x, x - (cx + 1.0) * span), 0);
                    double dz = Math.max(Math.max(cz * span - z, z - (cz + 1.0) * span), 0);
                    double dmin = Math.sqrt(dx * dx + dz * dz);
                    double fx = Math.max(Math.abs(cx * span - x), Math.abs((cx + 1.0) * span - x));
                    double fz = Math.max(Math.abs(cz * span - z), Math.abs((cz + 1.0) * span - z));
                    if (dmin > to || Math.sqrt(fx * fx + fz * fz) < from) continue;
                    // On screen a cell shrinks with distance and grows with its level: rank by distance in cells.
                    long rank = (long) (dmin * 64 / span);
                    // Real sections first everywhere (cheap), then seed generation.
                    if (!isCopied(level, cx, cz) && !wasTried(level, cx, cz)) out.add(new long[]{rank - (1L << 40), level, cx, cz, 0});
                    if (!isDone) out.add(new long[]{rank, level, cx, cz, 1});
                }
        }
        // Landmark squares draw level 2 out to the full distance (DESIGN.md section 14): fill them first.
        if (overworld && lv.count() > 3) {
            float reach = lv.loadTo(lv.count() - 1);
            int span = 32 << 2;
            for (int[] r : pins.get())
                for (int cx = Math.floorDiv(r[0], span); cx * span < r[2]; cx++)
                    for (int cz = Math.floorDiv(r[1], span); cz * span < r[3]; cz++) {
                        if (isDone(2, cx, cz)) continue;
                        double dx = Math.max(Math.max(cx * span - x, x - (cx + 1.0) * span), 0);
                        double dz = Math.max(Math.max(cz * span - z, z - (cz + 1.0) * span), 0);
                        if (Math.sqrt(dx * dx + dz * dz) <= reach) {
                            if (!isCopied(2, cx, cz) && !wasTried(2, cx, cz)) out.add(new long[]{-(1L << 41), 2, cx, cz, 0});
                            out.add(new long[]{-1, 2, cx, cz, 1});
                        }
                    }
        }
        out.sort((a, b) -> Long.compare(a[0], b[0]));
        return out;
    }

    // ------------------------------------------------------------------------------------------------ work

    private boolean realUnder(int level, int sx, int sz) {
        int chunksWide = 2 << level, cx0 = sx * chunksWide, cz0 = sz * chunksWide;
        for (int x = 0; x < chunksWide; x++)
            for (int z = 0; z < chunksWide; z++) if (real.hasChunk(cx0 + x, cz0 + z)) return true;
        return false;
    }

    /**
     * Canopies learned from real level-0 columns around the camera (up to {@link #LEARN_COLUMNS} a round). Columns
     * generated before a biome was learned keep their guess until generated again.
     */
    private void learn(double x, double z) {
        if (closed) return;
        int cx = (int) Math.floor(x / 32), cz = (int) Math.floor(z / 32), n = 0;
        for (int r = 0; r < 64 && n < LEARN_COLUMNS; r++)
            for (int dx = -r; dx <= r && n < LEARN_COLUMNS; dx++)
                for (int dz = -r; dz <= r && n < LEARN_COLUMNS; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int sx = cx + dx, sz = cz + dz;
                    if (!real.hasChunk(sx * 2, sz * 2) && !real.hasChunk(sx * 2 + 1, sz * 2 + 1)) continue;
                    canopies.learn(real, sx, sz, levelsTall);
                    n++;
                }
        canopies.settle();
        canopies.save();
    }

    /** Marks a column tried for copying; false when it already was. */
    private boolean tryCopy(int level, int x, int z) {
        synchronized (done) {
            return copyTried[level].add(xz(x, z));
        }
    }

    private boolean wasTried(int level, int x, int z) {
        synchronized (done) {
            return copyTried[level].contains(xz(x, z));
        }
    }

    /**
     * Worker: an entirely real column's sections into the view before any seed generation, so they show at once. A partly
     * real one is left to {@link #generate}.
     */
    private void copyReal(int level, int sx, int sz) {
        int chunksWide = 2 << level, cx0 = sx * chunksWide, cz0 = sz * chunksWide;
        boolean all = true;
        for (int x = 0; x < chunksWide && all; x++)
            for (int z = 0; z < chunksWide && all; z++) all = real.hasChunk(cx0 + x, cz0 + z);
        if (!all) return;
        {
            int tall = (levelsTall + (1 << level) - 1) >> level;
            int fill = Cell.of(0, hasSky ? 15 : 0, 0, 0);
            for (int sy = tall - 1; sy >= 0; sy--) { // top-down: the surface reaches the renderer first
                SectionKey k = new SectionKey(level, sx, sy, sz);
                if (!LodStore.inRange(k)) continue;
                synchronized (view.lockFor(k)) {
                    int[] r = real.get(k);
                    if (r == null) continue;
                    int[] cells = view.get(k);
                    if (cells == null) java.util.Arrays.fill(cells = new int[Section.VOLUME], fill);
                    overlay(k, cells, r);
                    view.put(k, cells);
                }
            }
            copiedCount++;
        }
        synchronized (done) {
            copied[level].add(xz(sx, sz));
        }
    }

    /** Worker: one column of sections at a level, seed data under the real chunks the real store has. */
    private void generate(int level, int sx, int sz) {
        long t0 = System.nanoTime();
        int tall = (levelsTall + (1 << level) - 1) >> level;
        int fill = Cell.of(0, hasSky ? 15 : 0, 0, 0);
        int[][] sections = new int[tall][];
        int chunksWide = 2 << level; // chunks under the column on each axis
        int cx0 = sx * chunksWide, cz0 = sz * chunksWide;
        boolean allReal = true;
        for (int x = 0; x < chunksWide && allReal; x++)
            for (int z = 0; z < chunksWide && allReal; z++) allReal = real.hasChunk(cx0 + x, cz0 + z);
        boolean ranGen = false;
        Gate g = gate;
        if (!allReal && g != null && !g.ready(sx * (32 << level), sz * (32 << level), 32 << level)) return; // retried on a later plan
        if (!allReal) {
            ranGen = true;
            if (level == 0 && EXACT_L0) { // whole chunks through the real generator: slower, and caves don't show this far out
                for (int q = 0; q < 4; q++) {
                    int qx = q & 1, qz = q >> 1;
                    if (real.hasChunk(cx0 + qx, cz0 + qz)) continue;
                    int[][] c = gen.chunk(cx0 + qx, cz0 + qz);
                    for (int i = 0; i < c.length; i++) {
                        int sy = i >> 1;
                        if (sy >= tall) break;
                        if (c[i] == null && sections[sy] == null) continue;
                        if (sections[sy] == null) java.util.Arrays.fill(sections[sy] = new int[Section.VOLUME], fill);
                        int[] dst = sections[sy], src = c[i];
                        int yOff = (i & 1) * 16;
                        for (int y = 0; y < 16; y++)
                            for (int z = 0; z < 16; z++)
                                for (int x = 0; x < 16; x++)
                                    dst[Section.index(qx * 16 + x, yOff + y, qz * 16 + z)] = src == null ? fill : src[y << 8 | z << 4 | x];
                    }
                }
            } else {
                int[][] c = gen.column(level, sx, sz);
                System.arraycopy(c, 0, sections, 0, Math.min(c.length, tall));
            }
        }
        for (int sy = tall - 1; sy >= 0; sy--) { // top-down: the surface reaches the renderer first
            SectionKey k = new SectionKey(level, sx, sy, sz);
            if (!LodStore.inRange(k)) continue;
            synchronized (view.lockFor(k)) {
                int[] cells = sections[sy];
                int[] r = real.get(k);
                if (r != null) {
                    if (cells == null) java.util.Arrays.fill(cells = new int[Section.VOLUME], fill);
                    overlay(k, cells, r);
                }
                if (cells == null) {
                    if (!ranGen || !view.has(k)) continue; // open air, never stored: nothing to draw
                    java.util.Arrays.fill(cells = new int[Section.VOLUME], fill); // regenerated to air: clear the old one
                }
                view.put(k, cells);
            }
        }
        markDone(level, sx, sz);
        if (ranGen) {
            long dt = System.nanoTime() - t0;
            synchronized (levelNanos) {
                generated++;
                genNanos += dt;
                levelNanos[level] += dt;
                levelCount[level]++;
            }
        }
    }

    /** The real store changed a section: merge it into the view if its column is already there. */
    private void realChanged(SectionKey k) {
        if (closed || !isCopied(k.level(), k.x(), k.z())) return;
        workers.execute(() -> {
            if (closed) return;
            synchronized (view.lockFor(k)) {
                int[] r = real.get(k);
                if (r == null) return;
                int[] cells = view.get(k);
                if (cells == null) java.util.Arrays.fill(cells = new int[Section.VOLUME], Cell.of(0, hasSky ? 15 : 0, 0, 0));
                overlay(k, cells, r);
                view.put(k, cells);
                merged++;
            }
        });
    }

    /** Copies the real cells whose chunk the real store has over {@code cells}, ids translated to the view's. */
    private void overlay(SectionKey k, int[] cells, int[] r) {
        int level = k.level(), n = Section.SIZE;
        int chunksWide = 2 << level, cellsPerChunk = Math.max(1, 16 >> level);
        int cx0 = k.x() * chunksWide, cz0 = k.z() * chunksWide;
        for (int z = 0; z < n; z += cellsPerChunk)
            for (int x = 0; x < n; x += cellsPerChunk) {
                // A cell is at most 16 blocks: every cell sits inside one chunk.
                int ccx = cx0 + ((x << level) >> 4), ccz = cz0 + ((z << level) >> 4);
                if (!real.hasChunk(ccx, ccz)) continue;
                for (int dz = 0; dz < cellsPerChunk; dz++)
                    for (int dx = 0; dx < cellsPerChunk; dx++)
                        for (int y = 0; y < n; y++) {
                            int i = Section.index(x + dx, y, z + dz);
                            cells[i] = remap(r[i]);
                        }
            }
    }

    private int remap(int cell) {
        int b = Cell.block(cell), bio = Cell.biome(cell);
        return Cell.of(map(blockMap, real.blocks, view.blocks, b), Cell.sky(cell), Cell.blockLight(cell),
                Math.min(LodStore.BIOME_OVERFLOW, map(biomeMap, real.biomes, view.biomes, bio)));
    }

    private static int map(int[][] holder, IdTable from, IdTable to, int id) {
        int[] m = holder[0];
        if (id < m.length && m[id] >= 0) return m[id];
        synchronized (holder) {
            m = holder[0];
            if (id >= m.length) {
                int[] g = java.util.Arrays.copyOf(m, Math.max(id + 1, m.length * 2 + 64));
                java.util.Arrays.fill(g, m.length, g.length, -1);
                holder[0] = m = g;
            }
            if (m[id] < 0) m[id] = to.idOf(from.nameOf(id), from.classOf(id));
            return m[id];
        }
    }

    // ------------------------------------------------------------------------------------------------ bookkeeping

    private static long colKey(int level, int x, int z) {
        return (long) level << 58 | (x & 0x1FFFFFFFL) << 29 | z & 0x1FFFFFFFL;
    }

    private static long xz(int x, int z) {
        return (long) x << 32 | z & 0xFFFFFFFFL;
    }

    private boolean isDone(int level, int x, int z) {
        synchronized (done) {
            return done[level].contains(xz(x, z));
        }
    }

    private void markDone(int level, int x, int z) {
        synchronized (done) {
            done[level].add(xz(x, z));
            copied[level].add(xz(x, z));
        }
    }

    /** Whether the view holds level {@code level} column (x, z) completely (generated, or entirely real and copied). */
    public boolean columnReady(int level, int x, int z) {
        return level >= 0 && level <= Section.MAX_LEVEL && isCopied(level, x, z);
    }

    private boolean isCopied(int level, int x, int z) {
        synchronized (done) {
            return copied[level].contains(xz(x, z));
        }
    }

    private void readDone() {
        if (!Files.exists(doneFile)) return;
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(doneFile)))) {
            int v = in.readInt();
            if (v != VERSION) return;
            for (LongOpenHashSet[] sets : new LongOpenHashSet[][]{done, copied})
                for (int l = 0; l <= Section.MAX_LEVEL; l++) {
                    int n = in.readInt();
                    for (int i = 0; i < n; i++) sets[l].add(in.readLong());
                }
            for (int l = 0; l <= Section.MAX_LEVEL; l++) copied[l].addAll(done[l]);
        } catch (IOException e) {
            LOG.warn("Distant Terrain: seed progress unreadable, starting over", e);
            for (LongOpenHashSet s : done) s.clear();
            for (LongOpenHashSet s : copied) s.clear();
        }
    }

    private void saveDone() {
        try {
            Path tmp = doneFile.resolveSibling("seedgen.bin.tmp");
            try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(VERSION);
                synchronized (done) {
                    for (LongOpenHashSet[] sets : new LongOpenHashSet[][]{done, copied})
                        for (LongOpenHashSet s : sets) {
                            out.writeInt(s.size());
                            for (long v : s) out.writeLong(v);
                        }
                }
            }
            view.flush(); // progress never claims a column the store hasn't written
            Files.move(tmp, doneFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Distant Terrain: could not save seed progress", e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        real.listeners.remove(realListener);
        planner.interrupt();
        workers.getQueue().clear(); // queued columns stay undone; a running one finishes (an interrupt would close the store's files)
        workers.shutdown();
        boolean idle = false;
        try {
            idle = workers.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        gen.close(); // the native graph goes once no column (worker or /vistac nativecheck) still runs on it
        saveDone();
        try {
            view.close();
        } catch (IOException e) {
            LOG.warn("Distant Terrain: closing the seed view store failed", e);
        }
    }
}
