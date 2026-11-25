package dev.elemore.iroh.lod.seed;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * The terrain search of a seed column ({@link SeedGen#column}): per grid point, the first y above the ground and the
 * fluid on it, from the game's own interpolated noise. The Java search below drives a real {@link NoiseChunk}; when the
 * dimension's density graph exports ({@link GraphExport}) and the native backend is loaded, the same search runs
 * natively on it ({@code native/vista-native/src/column.rs}) for columns without aquifers, with the same result
 * ({@code TerrainParityTest}) and far less work: the noise chunk fills whole cells and flat-cache windows up front,
 * the native search computes only the densities it reads.
 */
public final class Terrain {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    private final NoiseGeneratorSettings settings, wideSettings;
    private final RandomState rs;
    private final int seaLevel;
    /** Native density graph, 0 when not exported (unsupported functions, no native backend, -Diroh.lod.nativeSeed=false). */
    private volatile long graph;
    /** Why the native search isn't used, for /vistac stats; null when it is. */
    public final String nativeWhyNot;
    private final boolean fluidSolid;

    public Terrain(NoiseGeneratorSettings settings, RandomState rs) {
        this.settings = settings;
        this.rs = rs;
        this.seaLevel = settings.seaLevel();
        NoiseGeneratorSettings st = settings;
        this.wideSettings = new NoiseGeneratorSettings(st.noiseSettings(), st.defaultBlock(), st.defaultFluid(), st.noiseRouter(),
                st.surfaceRule(), st.spawnTarget(), st.seaLevel(), st.disableMobGeneration(), false, false, st.useLegacyRandomSource());
        BlockState fluid = settings.defaultFluid();
        this.fluidSolid = isSolid(fluid);
        String why = null;
        long h = 0;
        if (!dev.elemore.iroh.lod.nat.LodNativeLoader.hasSeed()) why = "no native seed backend (public build or library missing)";
        else if ("false".equals(System.getProperty("iroh.lod.nativeSeed"))) why = "turned off (-Diroh.lod.nativeSeed=false)";
        else {
            try {
                h = dev.elemore.iroh.lod.nat.LodSeedNative.graphOpen(GraphExport.export(rs));
            } catch (GraphExport.Unsupported e) {
                why = "density function not supported natively: " + e.getMessage();
            } catch (RuntimeException | java.io.IOException e) {
                why = e.toString();
            }
        }
        this.graph = h;
        this.nativeWhyNot = why;
        if (why != null) LOG.info("Distant Terrain: seed terrain search runs in Java ({})", why);
        else LOG.info("Distant Terrain: seed terrain search runs natively");
    }

    /** Noise cell width (in noise units) a level samples with: 4, 4, 8, 16 and 32 blocks. */
    public static int hSize(int level, NoiseSettings base) {
        int s = 1 << level;
        return level <= 1 ? base.noiseSizeHorizontal() : Math.min(8, Math.max(base.noiseSizeHorizontal(), level == 4 ? 8 : s >> 1));
    }

    /** Noise cell height a level samples with: 8, 8, 8, 16 and 32 blocks (vanilla's are 8). */
    public static int vSize(int level, NoiseSettings base) {
        return level >= 4 ? Math.max(base.noiseSizeVertical(), 8) : level == 3 ? Math.max(base.noiseSizeVertical(), 4) : base.noiseSizeVertical();
    }

    /** Tests: the native graph's handle. */
    long graphHandle() {
        return graph;
    }

    public boolean isNative() {
        return graph != 0;
    }

    /** Native calls in flight, and whether the graph should go once they end. Guarded by {@code this}. */
    private int users;
    private boolean closing;

    /** Frees the native graph now, or when the last column still running on it (any thread) finishes. */
    void close() {
        synchronized (this) {
            closing = true;
            if (users > 0) return;
        }
        free();
    }

    public synchronized boolean closing() {
        return closing;
    }

    private synchronized long acquire() {
        if (closing || graph == 0) return 0;
        users++;
        return graph;
    }

    private void release() {
        synchronized (this) {
            if (--users > 0 || !closing) return;
        }
        free();
    }

    private synchronized void free() {
        long h = graph;
        graph = 0;
        if (h != 0) dev.elemore.iroh.lod.nat.LodSeedNative.graphClose(h);
    }

    /**
     * The native band + sample for a column without aquifers, into {@code grid}. @return false when there is no native
     * graph (the caller runs the Java search)
     */
    boolean nativeColumn(int s, int x0, int z0, int n, NoiseSettings base, int hSize, int vSize, Grid grid) {
        long h = acquire();
        if (h == 0) return false;
        try {
            return nativeColumn(h, s, x0, z0, n, base, hSize, vSize, grid);
        } finally {
            release();
        }
    }

    private boolean nativeColumn(long h, int s, int x0, int z0, int n, NoiseSettings base, int hSize, int vSize, Grid grid) {
        int[] p = {s, x0, z0, n, base.minY(), base.height(), base.noiseSizeHorizontal(), base.noiseSizeVertical(), hSize, vSize,
                seaLevel, fluidSolid ? 1 : 0, GraphExport.ROOT_FINAL, GraphExport.ROOT_INITIAL_NO_JAGGEDNESS};
        int gg = grid.g * grid.g;
        int[] out = new int[1 + 3 * gg];
        try {
            dev.elemore.iroh.lod.nat.LodSeedNative.seedColumn(h, p, out);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        grid.fullHeight = out[0] != 0;
        BlockState lava = Blocks.LAVA.defaultBlockState(), air = Blocks.AIR.defaultBlockState(), fluid = settings.defaultFluid();
        for (int i = 0; i < gg; i++) {
            grid.h[i] = out[1 + 3 * i];
            grid.fluidTop[i] = out[2 + 3 * i];
            grid.fluidState[i] = switch (out[3 + 3 * i]) {
                case 1 -> air;
                case 2 -> fluid;
                case 3 -> lava;
                default -> null;
            };
        }
        return true;
    }

    /** Per grid point (the column's cells plus one each side): first y above the ground, and the fluid on it. */
    public static final class Grid {
        final int g;
        final int[] h, fluidTop;
        final BlockState[] fluidState;
        /** Native search only: the banded search failed and the whole height was searched. */
        boolean fullHeight;

        public Grid(int g) {
            this.g = g;
            h = new int[g * g];
            fluidTop = new int[g * g];
            fluidState = new BlockState[g * g];
        }

        void clampBorder() {
            for (int i = 0; i < g; i++) {
                copy(i, 0, i, 1);
                copy(i, g - 1, i, g - 2);
                copy(0, i, 1, i);
                copy(g - 1, i, g - 2, i);
            }
        }

        private void copy(int x, int z, int fx, int fz) {
            fx = Math.max(1, Math.min(g - 2, fx));
            fz = Math.max(1, Math.min(g - 2, fz));
            int to = z * g + x, from = fz * g + fx;
            h[to] = h[from];
            fluidTop[to] = fluidTop[from];
            fluidState[to] = fluidState[from];
        }
    }

    /**
     * The height band worth sampling over a column: from below the lowest preliminary surface (or the sea floor) to well
     * above the highest, on noise cell boundaries.
     */
    int[] band(int x0, int z0, int span, int ch, NoiseSettings base) {
        int step = Math.max(16, span / 16);
        NoiseChunk pre = new NoiseChunk(Math.max(1, span / 16), rs, x0, z0, base, DensityFunctions.BeardifierMarker.INSTANCE,
                wideSettings, NoiseBasedChunkGenerator.createFluidPicker(settings), Blender.empty());
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (int x = x0 - step; x <= x0 + span + step; x += step)
            for (int z = z0 - step; z <= z0 + span + step; z += step) {
                int p = pre.preliminarySurfaceLevel(x, z);
                lo = Math.min(lo, p);
                hi = Math.max(hi, p);
            }
        int bottom = base.minY(), top = base.minY() + base.height();
        lo = Math.max(bottom, Math.floorDiv(Math.min(lo, seaLevel) - 48, ch) * ch);
        hi = Math.min(top, Math.floorDiv(hi + 112 + ch - 1, ch) * ch);
        if (hi - lo < 4 * ch) hi = Math.min(top, lo + 4 * ch);
        return new int[]{lo, hi};
    }

    /**
     * Fills the grid from the terrain between {@code lo} and {@code hi}. With {@code banded}, false when some column's
     * ground reaches the band's top or none was found in it (the caller then samples the whole height).
     */
    boolean sample(int s, int x0, int z0, int n, int hSize, int vSize, int lo, int hi, boolean aquifers, Grid grid, boolean banded) {
        NoiseSettings ns = new NoiseSettings(lo, hi - lo, hSize, vSize);
        int cw = ns.getCellWidth(), span = n * s;
        if (aquifers) {
            // One noise chunk per chunk: the aquifer covers exactly one.
            for (int cx = x0 >> 4; cx < (x0 + span) >> 4; cx++)
                for (int cz = z0 >> 4; cz < (z0 + span) >> 4; cz++) {
                    NoiseChunk nc = new NoiseChunk(16 / cw, rs, cx << 4, cz << 4, ns, DensityFunctions.BeardifierMarker.INSTANCE, settings,
                            NoiseBasedChunkGenerator.createFluidPicker(settings), Blender.empty());
                    if (!scan(nc, ns, 16 / cw, cx << 4, cz << 4, s, x0, z0, n, grid, banded)) return false;
                }
            return true;
        }
        NoiseChunk nc = new NoiseChunk(span / cw + 2, rs, x0 - cw, z0 - cw, ns, DensityFunctions.BeardifierMarker.INSTANCE, wideSettings,
                NoiseBasedChunkGenerator.createFluidPicker(settings), Blender.empty());
        return scan(nc, ns, span / cw + 2, x0 - cw, z0 - cw, s, x0, z0, n, grid, banded);
    }

    private boolean scan(NoiseChunk nc, NoiseSettings ns, int cells, int ox, int oz, int s, int x0, int z0, int n, Grid grid, boolean banded) {
        int cw = ns.getCellWidth(), ch = ns.getCellHeight(), per = Math.max(1, cw / s);
        int cellCountY = Math.floorDiv(ns.height(), ch), minCellY = Math.floorDiv(ns.minY(), ch);
        int bandTop = ns.minY() + ns.height(), g = grid.g;
        boolean ok = true;
        nc.initializeForFirstCellX();
        for (int cx = 0; cx < cells && ok; cx++) {
            nc.advanceCellX(cx);
            int cellX0 = ox + cx * cw;
            for (int cz = 0; cz < cells && ok; cz++) {
                int cellZ0 = oz + cz * cw;
                for (int ix = 0; ix < per && ok; ix++)
                    for (int iz = 0; iz < per && ok; iz++) {
                        int bx = cellX0 + ix * s + (s >> 1), bz = cellZ0 + iz * s + (s >> 1);
                        int gx = Math.floorDiv(bx - x0, s), gz = Math.floorDiv(bz - z0, s);
                        if (gx < -1 || gx > n || gz < -1 || gz > n) continue;
                        int gi = (gz + 1) * g + gx + 1;
                        double fx = (bx - cellX0) / (double) cw, fz = (bz - cellZ0) / (double) cw;
                        int ground = Integer.MIN_VALUE, fTop = Integer.MIN_VALUE;
                        BlockState fState = null;
                        // Down the cells testing only each one's bottom: the first that isn't air (open air above it,
                        // so the surface is inside it, overhangs aside) is searched by halves. Fluid first means water
                        // on top: the same again for the ground under it.
                        for (int cy = cellCountY - 1; cy >= 0 && ground == Integer.MIN_VALUE; cy--) {
                            nc.selectCellYZ(cy, cz);
                            int yBase = (minCellY + cy) * ch;
                            boolean wantSolid = fTop != Integer.MIN_VALUE;
                            BlockState b = stateAt(nc, yBase, 0, bx, fx, bz, fz);
                            if (wantSolid ? !isSolid(b) : isAir(b)) continue;
                            int top = wantSolid ? Math.min(yBase + ch - 1, fTop - 1) : yBase + ch - 1;
                            int lo = yBase, hi = top + 1; // lo matches, hi (or above) doesn't
                            BlockState atLo = b;
                            if (top > yBase) {
                                BlockState t = stateAt(nc, top, (top - yBase) / (double) ch, bx, fx, bz, fz);
                                if (wantSolid ? isSolid(t) : !isAir(t)) {
                                    lo = top;
                                    atLo = t;
                                } else {
                                    hi = top;
                                    while (hi - lo > 1) {
                                        // floor((lo + hi) / 2) without overflow: (lo + hi) >>> 1 gave y ~ 2^31 when
                                        // lo + hi < 0 (ground below y 0 under water), fixed 2026-11-22 (V-M3w)
                                        int mid = lo + ((hi - lo) >> 1);
                                        BlockState m = stateAt(nc, mid, (mid - yBase) / (double) ch, bx, fx, bz, fz);
                                        if (wantSolid ? isSolid(m) : !isAir(m)) {
                                            lo = mid;
                                            atLo = m;
                                        } else hi = mid;
                                    }
                                }
                            }
                            if (!wantSolid && !isSolid(atLo)) {
                                fTop = lo + 1;
                                fState = atLo;
                                cy++; // look for the ground from this same cell
                                continue;
                            }
                            ground = lo + 1;
                        }
                        if (banded && (ground == Integer.MIN_VALUE || ground >= bandTop - 1 || fTop >= bandTop - 1)) ok = false;
                        grid.h[gi] = ground == Integer.MIN_VALUE ? ns.minY() : ground;
                        grid.fluidTop[gi] = fTop;
                        grid.fluidState[gi] = fState;
                    }
            }
            nc.swapSlices();
        }
        nc.stopInterpolation();
        return ok;
    }

    private static BlockState stateAt(NoiseChunk nc, int y, double fy, int x, double fx, int z, double fz) {
        nc.updateForY(y, fy);
        nc.updateForX(x, fx);
        nc.updateForZ(z, fz);
        return nc.getInterpolatedState(); // null = the default block
    }

    /** Ground: the default block (null), or anything that isn't air or a free-flowing fluid. */
    private static boolean isSolid(BlockState st) {
        return st == null || !st.isAir() && (st.getFluidState().isEmpty() || st.blocksMotion());
    }

    private static boolean isAir(BlockState st) {
        return st != null && st.isAir();
    }

}
