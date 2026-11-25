package dev.elemore.iroh.lod.seed;

import dev.elemore.iroh.lod.net.LevelWindows;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.PackedSection;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * A recorded Vista batch for the offline M3 checks, made WITHOUT a game: Vista's own seed search ({@link Terrain}, the
 * search SeedGen.column runs, Java path) on vanilla overworld worldgen for a fixed seed, for every level-window column a
 * set of camera poses can see, turned into LOD sections in the store's format ({@link PackedSection}). The block choice
 * is simplified (no surface rules, biomes, canopies or structures: stone, dirt, grass / sand / snow cap, water to the
 * fluid top); heights and fluids are the real search's. Cached (gzip) under {@code iroh.lod.batchDir}.
 */
public final class SeedBatch {
    public static final int VERSION = 3; // 3: the search midpoint overflow fixed (V-M3w)
    /** Grid points whose search returned the documented overflow quirk (h ~ 2^31 under deep water); see sampleColumn. */
    public static final java.util.concurrent.atomic.AtomicInteger QUIRKS = new java.util.concurrent.atomic.AtomicInteger();
    public static final int AIR = 0, STONE = 1, DIRT = 2, GRASS = 3, SAND = 4, WATER = 5, SNOW = 6;
    public static final int SEA = 63;

    /** Per level column: ground tops (first air / fluid y above the ground) and fluid tops (MIN_VALUE: none), 32 x 32. */
    public record Column(int level, int sx, int sz, int[] top, int[] water) {}

    /** A camera pose: horizontal position, yaw/pitch in degrees (yaw 0 = +Z, 90 = -X), height above the ground. */
    public record Pose(String name, double x, double z, float yaw, float pitch, double above) {}

    public final long seed;
    public final int minY;
    public final Map<Long, Column> columns;
    public final LinkedHashMap<SectionKey, byte[]> sections;

    private SeedBatch(long seed, int minY, Map<Long, Column> columns, LinkedHashMap<SectionKey, byte[]> sections) {
        this.seed = seed;
        this.minY = minY;
        this.columns = columns;
        this.sections = sections;
    }

    public static long colKey(int level, int sx, int sz) {
        return ((long) level << 56) ^ ((long) (sx & 0xFFFFFFF) << 28) ^ (sz & 0xFFFFFFF);
    }

    public Column column(int level, int sx, int sz) {
        return columns.get(colKey(level, sx, sz));
    }

    /** Ground top at a block position from the finest level column that has it (Integer.MIN_VALUE: not generated). */
    public int top(int level, double x, double z) {
        int span = 32 << level, s = 1 << level;
        int sx = Math.floorDiv((int) Math.floor(x), span), sz = Math.floorDiv((int) Math.floor(z), span);
        Column c = column(level, sx, sz);
        if (c == null) return Integer.MIN_VALUE;
        int cx = Math.floorMod((int) Math.floor(x), span) / s, cz = Math.floorMod((int) Math.floor(z), span) / s;
        return c.top[cz * 32 + cx];
    }

    public int water(int level, double x, double z) {
        int span = 32 << level, s = 1 << level;
        Column c = column(level, Math.floorDiv((int) Math.floor(x), span), Math.floorDiv((int) Math.floor(z), span));
        if (c == null) return Integer.MIN_VALUE;
        return c.water[(Math.floorMod((int) Math.floor(z), span) / s) * 32 + Math.floorMod((int) Math.floor(x), span) / s];
    }

    /** Top of the solid cells of a level-L column at (x, z): the ground top rounded up to the cell grid (what the mesh shows). */
    public int cellTop(int level, double x, double z) {
        int t = top(level, x, z);
        if (t == Integer.MIN_VALUE) return t;
        int s = 1 << level;
        return minY + Math.floorDiv(t - minY + s - 1, s) * s;
    }

    public static SeedBatch loadOrMake(Path dir, long seed, Pose[] poses, int distance, int detail, int rd, int blend, double halfWedgeDeg)
            throws Exception {
        Files.createDirectories(dir);
        String id = seed + "-" + distance + "-" + detail + "-" + rd + "-" + (int) halfWedgeDeg + "-" + Arrays.hashCode(Arrays.stream(poses)
                .mapToDouble(p -> p.x * 31 + p.z * 7 + p.yaw).toArray()) + "-v" + VERSION;
        Path f = dir.resolve("seed-" + id + ".vbatch.gz");
        if (Files.exists(f)) return read(f);
        SeedBatch b = make(seed, poses, distance, detail, rd, blend, halfWedgeDeg);
        b.write(f);
        return b;
    }

    static SeedBatch make(long seed, Pose[] poses, int distance, int detail, int rd, int blend, double halfWedgeDeg) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var noises = lookup.lookupOrThrow(Registries.NOISE);
        RandomState rs = RandomState.create(settings, noises, seed);
        System.setProperty("iroh.lod.nativeSeed", "false"); // the Java search (no native library needed)
        NoiseSettings base = settings.noiseSettings();
        int minY = base.minY(), height = base.height();
        LevelWindows lv = LevelWindows.of(distance, rd, detail, blend);
        // columns each level's window needs inside the poses' wedges
        List<int[]> todo = new ArrayList<>();
        for (int level = 0; level < lv.count(); level++) {
            int span = 32 << level;
            float from = Math.max(0, lv.loadFrom(level)), to = lv.loadTo(level);
            int r = (int) Math.ceil(to / span) + 1;
            for (int sz = -r; sz <= r; sz++)
                for (int sx = -r; sx <= r; sx++) {
                    boolean want = false;
                    for (Pose p : poses) {
                        double x0 = sx * span - p.x, z0 = sz * span - p.z;
                        double nx = Math.max(Math.max(x0, -(x0 + span)), 0), nz = Math.max(Math.max(z0, -(z0 + span)), 0);
                        double dmin = Math.hypot(nx, nz), dmax = Math.hypot(Math.max(Math.abs(x0), Math.abs(x0 + span)), Math.max(Math.abs(z0), Math.abs(z0 + span)));
                        if (dmax < from || dmin > to) continue;
                        double cx = x0 + span / 2.0, cz = z0 + span / 2.0, d = Math.hypot(cx, cz);
                        if (d < span * 1.5) { want = true; break; }
                        double yaw = Math.toRadians(p.yaw);
                        double fx = -Math.sin(yaw), fz = Math.cos(yaw);
                        double ang = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (cx * fx + cz * fz) / d))));
                        double slack = Math.toDegrees(Math.asin(Math.min(1, span * 0.7072 / d)));
                        if (ang - slack <= halfWedgeDeg) { want = true; break; }
                    }
                    if (want) todo.add(new int[]{level, sx, sz});
                }
        }
        Map<Long, Column> cols = new ConcurrentHashMap<>();
        ThreadLocal<Terrain> terrains = ThreadLocal.withInitial(() -> new Terrain(settings, rs));
        long t0 = System.nanoTime();
        IntStream.range(0, todo.size()).parallel().forEach(i -> {
            int[] c = todo.get(i);
            cols.put(colKey(c[0], c[1], c[2]), sampleColumn(terrains.get(), base, c[0], c[1], c[2], minY, height));
        });
        System.out.printf(Locale.ROOT, "     seed batch: %d columns searched in %.1f s (Java seed search, %d threads); %d grid points hit the search's overflow quirk%n",
                todo.size(), (System.nanoTime() - t0) / 1e9, Runtime.getRuntime().availableProcessors(), QUIRKS.get());
        LinkedHashMap<SectionKey, byte[]> secs = new LinkedHashMap<>();
        todo.sort(Comparator.comparingInt((int[] c) -> c[0]).thenComparingInt(c -> c[2]).thenComparingInt(c -> c[1]));
        for (int[] c : todo) addSections(secs, cols.get(colKey(c[0], c[1], c[2])), minY, height);
        return new SeedBatch(seed, minY, new HashMap<>(cols), secs);
    }

    static Column sampleColumn(Terrain t, NoiseSettings base, int level, int sx, int sz, int minY, int height) {
        int s = 1 << level, n = 32, span = n * s, x0 = sx * span, z0 = sz * span;
        int hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base), ch = vSize * 4;
        Terrain.Grid grid = new Terrain.Grid(n + 2);
        int[] band = t.band(x0, z0, span, ch, base);
        if (!t.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], false, grid, true))
            t.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), false, grid, false);
        int g = n + 2;
        int[] top = new int[n * n], water = new int[n * n];
        for (int cz = 0; cz < n; cz++)
            for (int cx = 0; cx < n; cx++) {
                int gi = (cz + 1) * g + cx + 1;
                int raw = grid.h[gi];
                if (raw > minY + height) {
                    // The search's (lo + hi) >>> 1 overflow quirk (TerrainParityTest.overflowingSearchMatches): h ~ 2^31 under
                    // deep water. SeedGen.column uses h as is; here the lowest valid neighbour stands in (a sea floor).
                    QUIRKS.incrementAndGet();
                    raw = Integer.MAX_VALUE;
                    for (int d = 0; d < 4; d++) {
                        int ni = gi + (d == 0 ? 1 : d == 1 ? -1 : d == 2 ? g : -g);
                        if (grid.h[ni] <= minY + height) raw = Math.min(raw, grid.h[ni]);
                    }
                    if (raw == Integer.MAX_VALUE) raw = minY + 1;
                }
                int tp = Math.max(minY, Math.min(minY + height, raw));
                top[cz * n + cx] = tp;
                water[cz * n + cx] = grid.fluidTop[gi] > tp ? Math.min(minY + height, grid.fluidTop[gi]) : Integer.MIN_VALUE;
            }
        return new Column(level, sx, sz, top, water);
    }

    static void addSections(Map<SectionKey, byte[]> out, Column c, int minY, int height) {
        int s = 1 << c.level, span = 32 * s;
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (int i = 0; i < 1024; i++) {
            lo = Math.min(lo, c.top[i]);
            hi = Math.max(hi, Math.max(c.top[i], c.water[i]));
        }
        int tall = (height + span - 1) / span;
        int sy0 = Math.max(0, Math.floorDiv(lo - 6 * s - minY, span)), sy1 = Math.min(tall - 1, Math.floorDiv(hi - minY, span));
        for (int sy = sy0; sy <= sy1; sy++) {
            int[] cells = new int[Section.VOLUME];
            boolean any = false;
            for (int cz = 0; cz < 32; cz++)
                for (int cx = 0; cx < 32; cx++) {
                    int top = c.top[cz * 32 + cx], wat = c.water[cz * 32 + cx];
                    int biome = wat != Integer.MIN_VALUE ? 1 : top > 170 ? 2 : 0;
                    for (int cy = 0; cy < 32; cy++) {
                        int y0 = minY + sy * span + cy * s;
                        int block;
                        if (y0 < top) {
                            boolean sandy = top <= SEA + 2;
                            if (y0 >= top - s) block = top > 170 ? SNOW : sandy ? SAND : GRASS;
                            else if (y0 >= top - 4 - s) block = sandy ? SAND : DIRT;
                            else block = STONE;
                        } else if (wat != Integer.MIN_VALUE && y0 < wat) block = WATER;
                        else block = AIR;
                        boolean lit = block == AIR || block == WATER || y0 >= top - s;
                        cells[Section.index(cx, cy, cz)] = Cell.of(block, lit ? 15 : 0, 0, biome);
                        if (block != AIR) any = true;
                    }
                }
            if (any) out.put(new SectionKey(c.level, c.sx, sy, c.sz), PackedSection.encode(cells));
        }
    }

    void write(Path f) throws IOException {
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp))))) {
            o.writeInt(0x56535442);
            o.writeInt(VERSION);
            o.writeLong(seed);
            o.writeInt(minY);
            o.writeInt(columns.size());
            for (Column c : columns.values()) {
                o.writeInt(c.level);
                o.writeInt(c.sx);
                o.writeInt(c.sz);
                for (int v : c.top) o.writeInt(v);
                for (int v : c.water) o.writeInt(v);
            }
            o.writeInt(sections.size());
            for (var e : sections.entrySet()) {
                SectionKey k = e.getKey();
                o.writeInt(k.level());
                o.writeInt(k.x());
                o.writeInt(k.y());
                o.writeInt(k.z());
                o.writeInt(e.getValue().length);
                o.write(e.getValue());
            }
        }
        Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    static SeedBatch read(Path f) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
            if (in.readInt() != 0x56535442 || in.readInt() != VERSION) throw new IOException("not a v" + VERSION + " batch: " + f);
            long seed = in.readLong();
            int minY = in.readInt();
            int nc = in.readInt();
            Map<Long, Column> cols = new HashMap<>();
            for (int i = 0; i < nc; i++) {
                int l = in.readInt(), x = in.readInt(), z = in.readInt();
                int[] t = new int[1024], w = new int[1024];
                for (int k = 0; k < 1024; k++) t[k] = in.readInt();
                for (int k = 0; k < 1024; k++) w[k] = in.readInt();
                cols.put(colKey(l, x, z), new Column(l, x, z, t, w));
            }
            int ns = in.readInt();
            LinkedHashMap<SectionKey, byte[]> secs = new LinkedHashMap<>();
            for (int i = 0; i < ns; i++) {
                SectionKey k = new SectionKey(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                secs.put(k, b);
            }
            return new SeedBatch(seed, minY, cols, secs);
        }
    }
}
