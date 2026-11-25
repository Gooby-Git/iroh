package dev.elemore.iroh.lod.seed;

import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.server.BlockIds;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Predicate;

/**
 * Seed LODs (DESIGN.md section 18): terrain made from the world's own generator without the server's chunk system.
 * Level 0 runs the real noise, biome and surface steps on a throwaway {@link ProtoChunk}; coarser levels sample the
 * router's final density once per cell column and ask the real surface rules for the top cell. No carvers, features or
 * structures: real structure chunks come from the server (S4). Thread-safe: one instance serves all workers.
 */
public final class SeedGen {
    private final NoiseBasedChunkGenerator gen;
    private final NoiseGeneratorSettings settings;
    private final RandomState rs;
    private final LevelHeightAccessor height;
    private final Registry<Biome> biomes;
    private final BiomeManager biomeManager;
    private final BlockIds ids;
    private final boolean hasSky;
    private final StructureManager noStructures;
    private final int minY, maxY, seaLevel;
    /** The settings without aquifers or ore veins: both are sized for one chunk and overrun a column-wide noise chunk. */
    private final NoiseGeneratorSettings wideSettings;

    /**
     * @param biomeManager any biome manager carrying the world's zoom seed; its source is swapped per chunk
     */
    public SeedGen(NoiseBasedChunkGenerator gen, RandomState rs, LevelHeightAccessor height, Registry<Biome> biomes,
                   BiomeManager biomeManager, BlockIds ids, boolean hasSky) {
        this.gen = gen;
        this.settings = gen.generatorSettings().value();
        this.rs = rs;
        this.height = height;
        this.biomes = biomes;
        this.biomeManager = biomeManager;
        this.ids = ids;
        this.hasSky = hasSky;
        this.noStructures = new NoStructures();
        this.minY = height.getMinBuildHeight();
        this.maxY = height.getMaxBuildHeight();
        this.seaLevel = settings.seaLevel();
        NoiseGeneratorSettings st = settings;
        this.wideSettings = new NoiseGeneratorSettings(st.noiseSettings(), st.defaultBlock(), st.defaultFluid(), st.noiseRouter(),
                st.surfaceRule(), st.spawnTarget(), st.seaLevel(), st.disableMobGeneration(), false, false, st.useLegacyRandomSource());
        this.terrain = new Terrain(settings, rs);
    }

    /** The terrain search (Java, or native when the dimension's density graph exports). */
    public final Terrain terrain;

    /** Frees the native graph; only once no column runs any more. */
    public void close() {
        terrain.close();
    }

    public int minY() {
        return minY;
    }

    /** Level-0 sections stacked in the dimension (32 blocks each). */
    public int sectionsTall() {
        return (maxY - minY + 31) >> 5;
    }

    /** A structure manager that knows no structures: the beardifier then adds nothing (the server sends real ones). */
    private static final class NoStructures extends StructureManager {
        NoStructures() {
            super(null, null, null);
        }

        @Override
        public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<net.minecraft.world.level.levelgen.structure.Structure> p) {
            return List.of();
        }

        @Override
        public boolean shouldGenerateStructures() {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------- level 0

    /**
     * One chunk as Vista cell words per 16-block chunk section ({@code Ingest.applyCells}'s layout: 4096 words in y, z, x
     * order, {@code null} for open air).
     */
    public int[][] chunk(int cx, int cz) {
        ProtoChunk proto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, height, biomes, null);
        // The inner steps, run here: the public ones queue onto the game's shared worldgen pool and would wait
        // behind the server's own chunk generation.
        gen.doCreateBiomes(Blender.empty(), rs, noStructures, proto);
        proto.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES); // surface steps check it
        var ns = settings.noiseSettings().clampToHeightAccessor(proto.getHeightAccessorForGeneration());
        int cellH = ns.getCellHeight(), cellCount = Math.floorDiv(ns.height(), cellH);
        if (cellCount > 0) gen.doFill(Blender.empty(), noStructures, rs, proto, Math.floorDiv(ns.minY(), cellH), cellCount);
        proto.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.NOISE);
        gen.buildSurface(proto, new WorldGenerationContext(gen, height), rs, noStructures,
                biomeManager.withDifferentSource(proto), biomes, Blender.empty());
        return cellsOf(proto);
    }

    private int[][] cellsOf(ProtoChunk proto) {
        LevelChunkSection[] sections = proto.getSections();
        int n = sections.length;
        int[][] out = new int[n][];
        // Sky light: 15 down to the first block that stops light, then 0 (no sideways spread: far away it can't be seen).
        int[] skyTop = new int[256];
        for (int z = 0; z < 16; z++)
            for (int x = 0; x < 16; x++)
                skyTop[z << 4 | x] = proto.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1; // first sky-lit y
        IdentityHashMap<BlockState, Integer> local = new IdentityHashMap<>();
        IdentityHashMap<Holder<Biome>, Integer> localBiomes = new IdentityHashMap<>();
        for (int i = 0; i < n; i++) {
            LevelChunkSection s = sections[i];
            int baseY = minY + (i << 4);
            boolean airOnly = s.hasOnlyAir();
            boolean lit = true;
            for (int c = 0; c < 256 && lit; c++) if (skyTop[c] > baseY) lit = false;
            if (airOnly && (lit || !hasSky)) continue; // open air: null, as Ingest expects
            PalettedContainerRO<Holder<Biome>> bio = s.getBiomes();
            int[] biomeIds = new int[64];
            for (int q = 0; q < 64; q++) {
                Holder<Biome> b = bio.get(q & 3, q >> 4, q >> 2 & 3);
                Integer id = localBiomes.get(b);
                if (id == null) localBiomes.put(b, id = ids.biome(b));
                biomeIds[q] = id;
            }
            int[] cells = new int[4096];
            for (int y = 0; y < 16; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        BlockState st = s.getBlockState(x, y, z);
                        int block = 0;
                        if (!st.isAir()) {
                            Integer id = local.get(st);
                            if (id == null) {
                                BlockIds.classifyState(st); // terrain states from noise and surface rules: plain blocks
                                local.put(st, id = ids.block(st));
                            }
                            block = id;
                        }
                        int sky = hasSky && baseY + y >= skyTop[z << 4 | x] ? 15 : 0;
                        cells[y << 8 | z << 4 | x] = Cell.of(block, sky, 0, biomeIds[(y >> 2) << 4 | (z >> 2) << 2 | (x >> 2)]);
                    }
            out[i] = cells;
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------------- levels 1-4

    /**
     * One column of sections at {@code level} (cell size 2^level), as cells per section y in {@link Section#index}
     * order, {@code null} for open air. Terrain is the game's own interpolated noise, sampled once per LOD cell column
     * with noise cells no finer than the LOD cell, and only in a height band around the surface (the whole height where
     * the terrain leaves it). LevelWindows 0-2 sample chunk by chunk with aquifers, so lakes above sea level are there; levels
     * 3-4 use one noise chunk over the whole column and the sea level alone. The surface rules give the top cell and the
     * cells down an exposed face (dirt under grass, sandstone under sand, badlands bands); deeper is the default block.
     */
    public int[][] column(int level, int sx, int sz) {
        int s = 1 << level, n = Section.SIZE, span = n * s;
        int x0 = sx * span, z0 = sz * span;
        int tall = (sectionsTall() + (1 << level) - 1) >> level;
        NoiseSettings base = settings.noiseSettings().clampToHeightAccessor(height);
        // Noise cells 4, 4, 8, 16 and 32 blocks wide; 8, 8, 8, 16 and 32 tall (vanilla's are 4 x 8).
        int hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base);
        boolean aquifers = level <= 1 && settings.isAquifersEnabled();
        int ch = vSize * 4;
        int g = n + 2;
        Terrain.Grid grid = new Terrain.Grid(g);
        long t0 = System.nanoTime(), t1, t2;
        if (!aquifers && terrain.nativeColumn(s, x0, z0, n, base, hSize, vSize, grid)) {
            // band and sample in one native call (docs/RUST_PLAN.md R4); the same grid as the Java search below
            t1 = t0;
            t2 = System.nanoTime();
            if (grid.fullHeight) fallbacks[level]++;
            nativeColumns[level]++;
        } else {
            int[] band = terrain.band(x0, z0, span, ch, base);
            t1 = System.nanoTime();
            if (!terrain.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], aquifers, grid, true)) {
                fallbacks[level]++;
                terrain.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), aquifers, grid, false);
            }
            t2 = System.nanoTime();
        }
        phaseNanos[level][0] += t1 - t0;
        phaseNanos[level][1] += t2 - t1;
        if (aquifers) grid.clampBorder(); // border points come from the chunk beside: copy the edge instead

        NoiseChunk nc = new NoiseChunk(1, rs, x0, z0, new NoiseSettings(base.minY(), base.height(), hSize, vSize),
                DensityFunctions.BeardifierMarker.INSTANCE, wideSettings, NoiseBasedChunkGenerator.createFluidPicker(settings), Blender.empty());
        Climate.Sampler climate = nc.cachedClimateSampler(rs.router(), settings.spawnTarget());
        Probe probe = new Probe(new ChunkPos(x0 >> 4, z0 >> 4), height, biomes);
        SurfaceRules.Context ctx = new SurfaceRules.Context(rs.surfaceSystem(), rs, probe, nc,
                pos -> biomeAt(pos.getX(), pos.getY(), pos.getZ(), climate), biomes, new WorldGenerationContext(gen, height));
        SurfaceRules.SurfaceRule rule = settings.surfaceRule().apply(ctx);
        BlockState stone = settings.defaultBlock();
        int stoneId = blockId(stone);
        int maxRuleCells = Math.max(2, 64 >> level);
        IdentityHashMap<BlockState, Integer> local = new IdentityHashMap<>();
        IdentityHashMap<Holder<Biome>, Integer> localBiomes = new IdentityHashMap<>();
        int[] h = grid.h;
        int[][] out = new int[tall][];
        for (int cz = 0; cz < n; cz++)
            for (int cx = 0; cx < n; cx++) {
                int bx = x0 + cx * s + (s >> 1), bz = z0 + cz * s + (s >> 1);
                int gi = (cz + 1) * g + cx + 1;
                // first air (or fluid) y above the ground, kept inside the world (the search once returned y ~ 2^31 under deep water)
                int top = Math.max(height.getMinBuildHeight(), Math.min(height.getMaxBuildHeight(), h[gi]));
                int water = grid.fluidTop[gi] > top ? grid.fluidTop[gi] : Integer.MIN_VALUE;
                Holder<Biome> biome = biomeAt(bx, Math.max(top, water), bz, climate);
                Integer bid = localBiomes.get(biome);
                if (bid == null) localBiomes.put(biome, bid = ids.biome(biome));
                int fluidId = 0;
                if (water != Integer.MIN_VALUE) {
                    BlockState fs = grid.fluidState[gi];
                    Integer known = local.get(fs);
                    if (known == null) local.put(fs, known = blockId(fs));
                    fluidId = known;
                }
                probe.aim(bx, bz, top, h, cx + 1, cz + 1, g, s);
                // A tree crown over dry ground: leaves from a few blocks under the canopy height up to it.
                // Crowns are domes (lower and thinner away from the trunk), with the trunk standing under its crown.
                int crownLo = Integer.MAX_VALUE, crownHi = Integer.MIN_VALUE, leafId = 0, logId = -1;
                Canopies cs = canopies;
                if (cs != null && water == Integer.MIN_VALUE && top > seaLevel) {
                    Canopies.Canopy c = cs.of(biome.unwrapKey().map(k -> k.location().toString()).orElse(""));
                    int t = c == null ? -1 : Canopies.tree(c, bx, bz, s);
                    if (t >= 0) {
                        int d2 = t >> 1;
                        int drop = s >= 4 ? 0 : d2 >= 5 ? 2 : d2 >= 3 ? 1 : 0;
                        crownHi = top + c.height() + Canopies.jitter(bx, bz) - drop;
                        crownLo = crownHi - Math.max(3, c.height() / 2) + drop;
                        Integer known = local.get(c.leaves());
                        if (known == null) local.put(c.leaves(), known = blockId(c.leaves()));
                        leafId = known;
                        if ((t & 1) != 0 && c.log() != null) {
                            Integer lk = local.get(c.log());
                            if (lk == null) local.put(c.log(), lk = blockId(c.log()));
                            logId = lk;
                        }
                    }
                }
                int topCellY = Math.floorDiv(top - 1 - minY, s); // the cell holding the highest ground block
                // Cells down to the lowest neighbour show from the side: the rules decide those too.
                int lowest = Math.min(Math.min(h[gi - 1], h[gi + 1]), Math.min(h[gi - g], h[gi + g]));
                int ruleFrom = Math.max(topCellY - maxRuleCells, Math.min(topCellY - 1, Math.floorDiv(lowest - 1 - minY, s)));
                for (int cy = 0; cy < tall * n; cy++) {
                    int yLo = minY + cy * s, yMid = yLo + (s >> 1);
                    int cell;
                    if (cy > topCellY) {
                        if (water != Integer.MIN_VALUE && yMid < water) {
                            int depth = water - (yLo + s);
                            cell = Cell.of(fluidId, hasSky ? Math.max(0, 15 - Math.max(0, depth)) : 0, 0, bid);
                        } else if (yLo + s > crownLo && yLo < crownHi) {
                            cell = Cell.of(leafId, hasSky ? 15 : 0, 0, bid);
                        } else if (logId >= 0 && yLo < crownLo) {
                            cell = Cell.of(logId, hasSky ? 15 : 0, 0, bid); // the trunk under the crown
                        } else if (yLo >= crownHi && crownHi != Integer.MIN_VALUE) {
                            break; // nothing higher in this column
                        } else continue; // open air: the section's fill value
                    } else if (cy >= ruleFrom) {
                        int y = cy == topCellY ? top - 1 : yLo + s - 1;
                        int depth = top - 1 - y; // blocks of ground above this one
                        ctx.updateXZ(bx, bz);
                        ctx.updateY(depth + 1, 1, water, bx, y, bz);
                        BlockState st = rule.tryApply(bx, y, bz);
                        int id;
                        if (st == null) id = stoneId;
                        else {
                            Integer known = local.get(st);
                            if (known == null) local.put(st, known = blockId(st));
                            id = known;
                        }
                        cell = Cell.of(id, 0, 0, bid);
                    } else {
                        cell = Cell.of(stoneId, 0, 0, bid);
                    }
                    int sy = cy / n;
                    if (sy >= tall) break;
                    int[] sec = out[sy];
                    if (sec == null) {
                        sec = out[sy] = new int[Section.VOLUME];
                        java.util.Arrays.fill(sec, Cell.of(0, hasSky ? 15 : 0, 0, 0));
                    }
                    sec[Section.index(cx, cy - sy * n, cz)] = cell;
                }
            }
        phaseNanos[level][2] += System.nanoTime() - t2;
        return out;
    }

    /**
     * The in-game check of the native search: random columns of levels 2-4 within {@code radius} blocks of (x, z),
     * searched by the Java code (with whatever other mods do to the game's noise chunk, C2ME's included) and natively,
     * point by point. Slow (the Java search is the slow one); run off the render thread.
     */
    public String nativeCheck(int columns, int x, int z, int radius) {
        if (!terrain.isNative()) return "native search not in use: " + terrain.nativeWhyNot;
        NoiseSettings base = settings.noiseSettings().clampToHeightAccessor(height);
        java.util.Random r = new java.util.Random();
        int same = 0, points = 0;
        long javaNs = 0, nativeNs = 0;
        StringBuilder bad = new StringBuilder();
        int done = 0;
        for (int i = 0; i < columns; i++) {
            if (terrain.closing()) break; // the world closed
            done++;
            int level = 2 + i % 3, s = 1 << level, n = Section.SIZE, span = n * s;
            int sx = Math.floorDiv(x + r.nextInt(2 * radius + 1) - radius, span), sz = Math.floorDiv(z + r.nextInt(2 * radius + 1) - radius, span);
            int x0 = sx * span, z0 = sz * span, hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base), ch = vSize * 4;
            Terrain.Grid a = new Terrain.Grid(n + 2), b = new Terrain.Grid(n + 2);
            long t0 = System.nanoTime();
            int[] band = terrain.band(x0, z0, span, ch, base);
            boolean full = false;
            if (!terrain.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], false, a, true)) {
                full = true;
                terrain.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), false, a, false);
            }
            long t1 = System.nanoTime();
            if (!terrain.nativeColumn(s, x0, z0, n, base, hSize, vSize, b)) break;
            long t2 = System.nanoTime();
            javaNs += t1 - t0;
            nativeNs += t2 - t1;
            int diff = full != b.fullHeight ? 1 : 0, first = -1;
            for (int gi = 0; gi < a.h.length; gi++) {
                points++;
                if (a.h[gi] != b.h[gi] || a.fluidTop[gi] != b.fluidTop[gi] || a.fluidState[gi] != b.fluidState[gi]) {
                    diff++;
                    if (first < 0) first = gi;
                }
            }
            if (diff == 0) same++;
            else if (bad.length() < 400) bad.append(String.format(" L%d %d,%d: %d differ (point %d: java %d/%d, native %d/%d);", level, sx, sz, diff,
                    first, first < 0 ? 0 : a.h[first], first < 0 ? 0 : a.fluidTop[first], first < 0 ? 0 : b.h[first], first < 0 ? 0 : b.fluidTop[first]));
        }
        if (done == 0) return "native check stopped: the world closed";
        return String.format("native check: %d of %d columns identical (%d points); Java %.0f ms/column, native %.1f ms/column%s",
                same, done, points, javaNs / 1e6 / done, nativeNs / 1e6 / done, bad.length() == 0 ? "" : ";" + bad);
    }

    /** Tree canopies by biome; null for none. */
    public volatile Canopies canopies;

    /** Time per level in band / sample / fill, and full-height fallbacks: for /vistac stats. */
    public final long[][] phaseNanos = new long[Section.MAX_LEVEL + 1][3];
    public final long[] fallbacks = new long[Section.MAX_LEVEL + 1];
    /** Columns whose search ran natively. */
    public final long[] nativeColumns = new long[Section.MAX_LEVEL + 1];

    private int blockId(BlockState st) {
        BlockIds.classifyState(st);
        return ids.block(st);
    }

    private Holder<Biome> biomeAt(int x, int y, int z, Climate.Sampler sampler) {
        return gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z), sampler);
    }

    /**
     * A chunk standing in for the real one while the surface rules run on a coarse column: its heightmap answers from
     * the sampled heights around the column being worked on (the rules' "steep" test reads one block either side).
     */
    static final class Probe extends ProtoChunk {
        private int baseX, baseZ, top;
        private float slopeX, slopeZ;

        Probe(ChunkPos pos, LevelHeightAccessor height, Registry<Biome> biomes) {
            super(pos, UpgradeData.EMPTY, height, biomes, null);
        }

        void aim(int x, int z, int top, int[] h, int gx, int gz, int stride, int cell) {
            this.baseX = x & 15;
            this.baseZ = z & 15;
            this.top = top;
            this.slopeX = (h[gz * stride + gx + 1] - h[gz * stride + gx - 1]) / (2f * cell);
            this.slopeZ = (h[(gz + 1) * stride + gx] - h[(gz - 1) * stride + gx]) / (2f * cell);
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            return top - 1 + Math.round(slopeX * (x - baseX) + slopeZ * (z - baseZ));
        }
    }
}
