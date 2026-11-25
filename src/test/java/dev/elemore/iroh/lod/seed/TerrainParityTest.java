package dev.elemore.iroh.lod.seed;

import dev.elemore.iroh.lod.nat.LodNativeLoader;
import dev.elemore.iroh.lod.nat.LodSeedNative;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The native terrain search against the Java one on vanilla worldgen: every grid point's ground, fluid top and fluid
 * must be the same, for every level that runs natively (docs/RUST_PLAN.md section 8). Also prints the speed of both.
 */
class TerrainParityTest {
    static NoiseGeneratorSettings settings;
    static net.minecraft.core.HolderGetter<net.minecraft.world.level.levelgen.synth.NormalNoise.NoiseParameters> noises;

    @BeforeAll
    static void boot() {
        assumeTrue(LodNativeLoader.hasSeed(), "native seed backend not built (public build or private natives missing)");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        noises = lookup.lookupOrThrow(Registries.NOISE);
    }

    private static Terrain terrain(RandomState rs, boolean nat) {
        String old = System.getProperty("iroh.lod.nativeSeed");
        System.setProperty("iroh.lod.nativeSeed", Boolean.toString(nat));
        try {
            Terrain t = new Terrain(settings, rs);
            assertEquals(nat, t.isNative(), "native: " + t.nativeWhyNot);
            return t;
        } finally {
            if (old == null) System.clearProperty("iroh.lod.nativeSeed");
            else System.setProperty("iroh.lod.nativeSeed", old);
        }
    }

    /** SeedGen.column's search, Java side. */
    private static boolean javaColumn(Terrain t, int level, int sx, int sz, Terrain.Grid grid) {
        int s = 1 << level, n = 32, span = n * s, x0 = sx * span, z0 = sz * span;
        NoiseSettings base = settings.noiseSettings();
        int hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base), ch = vSize * 4;
        int[] band = t.band(x0, z0, span, ch, base);
        if (!t.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], false, grid, true)) {
            t.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), false, grid, false);
            return true;
        }
        return false;
    }

    private static boolean nativeColumn(Terrain t, int level, int sx, int sz, Terrain.Grid grid) {
        int s = 1 << level, n = 32, span = n * s;
        NoiseSettings base = settings.noiseSettings();
        assertTrue(t.nativeColumn(s, sx * span, sz * span, n, base, Terrain.hSize(level, base), Terrain.vSize(level, base), grid));
        return grid.fullHeight;
    }

    /** Densities point by point, straight from the router: noises, splines and arithmetic bit for bit. */
    @Test
    void densitiesMatchJava() {
        Random r = new Random(5);
        for (long seed : new long[]{12345L, -7L}) {
            RandomState rs = RandomState.create(settings, noises, seed);
            Terrain nat = terrain(rs, true);
            var fin = rs.router().finalDensity();
            var ini = rs.router().initialDensityWithoutJaggedness();
            for (int i = 0; i < 3000; i++) {
                int x = r.nextInt(20000) - 10000, y = r.nextInt(384) - 64, z = r.nextInt(20000) - 10000;
                var ctx = new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(x, y, z);
                double a = fin.compute(ctx), b = LodSeedNative.graphEval(nat.graphHandle(), 0, x, y, z);
                assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), "final at " + x + "," + y + "," + z + ": " + a + " vs " + b);
                a = ini.compute(ctx);
                b = LodSeedNative.graphEval(nat.graphHandle(), 1, x, y, z);
                assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), "initial at " + x + "," + y + "," + z + ": " + a + " vs " + b);
            }
            nat.close();
        }
    }

    /**
     * Regression (fixed 2026-11-22, card V-M3w): under water with the ground below y 0, the search's midpoint was
     * {@code (lo + hi) >>> 1}, which overflows to y ~ 2^31 when lo + hi is negative (h[993] was 2147483624 here, and
     * SeedGen.column used it as a ground top: full-height pillars over deep oceans). The midpoint is now
     * {@code (lo + hi) >> 1} in Java and native; every ground top must lie inside the world's height, and both must agree.
     */
    @Test
    void overflowingSearchMatches() {
        RandomState rs = RandomState.create(settings, noises, -7L);
        Terrain java = terrain(rs, false), nat = terrain(rs, true);
        Terrain.Grid a = new Terrain.Grid(34), b = new Terrain.Grid(34);
        assertEquals(javaColumn(java, 3, -21, -19, a), nativeColumn(nat, 3, -21, -19, b));
        NoiseSettings base = settings.noiseSettings();
        for (int i = 0; i < a.h.length; i++)
            assertTrue(a.h[i] >= base.minY() && a.h[i] <= base.minY() + base.height(), "ground top " + a.h[i] + " at grid point " + i + " outside the world");
        assertTrue(a.h[993] < 0, "the deep-water point this test is about: ground below y 0 (" + a.h[993] + ")");
        assertArrayEquals(a.h, b.h);
        assertArrayEquals(a.fluidTop, b.fluidTop);
        nat.close();
    }

    /** A router C2ME compiled exports as the original it keeps. */
    @Test
    void c2meCompiledFunctionsUnwrap() throws Exception {
        RandomState rs = RandomState.create(settings, noises, 3L);
        var fin = rs.router().finalDensity();
        var ini = rs.router().initialDensityWithoutJaggedness();
        byte[] plain = GraphExport.export(new net.minecraft.world.level.levelgen.DensityFunction[]{fin, ini}, new int[]{1, 0});
        byte[] wrapped = GraphExport.export(new net.minecraft.world.level.levelgen.DensityFunction[]{
                new com.ishland.c2me.fake.FakeCompiled(fin), new com.ishland.c2me.fake.FakeCompiled(new com.ishland.c2me.fake.FakeCompiled(ini))}, new int[]{1, 0});
        assertArrayEquals(plain, wrapped);
    }

    /** Regression (crash 2026-11-17): closing while another thread is inside a native column must not free the graph under it. */
    @Test
    void closeWhileRunningIsSafe() throws Exception {
        RandomState rs = RandomState.create(settings, noises, 11L);
        Terrain nat = terrain(rs, true);
        NoiseSettings base = settings.noiseSettings();
        java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        Thread t = new Thread(() -> {
            for (int i = 0; i < 200; i++) {
                Terrain.Grid g = new Terrain.Grid(34);
                if (!nat.nativeColumn(1 << 4, i * 512, 0, 32, base, Terrain.hSize(4, base), Terrain.vSize(4, base), g)) return;
                ran.incrementAndGet();
                started.countDown();
            }
        });
        t.start();
        started.await();
        nat.close();
        t.join(60_000);
        assertFalse(t.isAlive());
        assertFalse(nat.isNative(), "freed once the running column ended");
        assertTrue(ran.get() < 200, "stopped after the close");
    }

    @Test
    void gridsMatchJava() {
        long[] seeds = {12345L, -7L, 0x5EEDCAFEL};
        Random r = new Random(99);
        long javaNs = 0, nativeNs = 0;
        int columns = 0, points = 0, fluids = 0;
        for (long seed : seeds) {
            RandomState rs = RandomState.create(settings, noises, seed);
            Terrain java = terrain(rs, false), nat = terrain(rs, true);
            for (int level = 2; level <= 4; level++) {
                int spread = 6000 >> level >> 5; // columns out to about 6000 blocks
                for (int i = 0; i < 4; i++) {
                    int sx = i == 0 ? 0 : r.nextInt(2 * spread + 1) - spread, sz = i == 0 ? -1 : r.nextInt(2 * spread + 1) - spread;
                    Terrain.Grid a = new Terrain.Grid(34), b = new Terrain.Grid(34);
                    long t0 = System.nanoTime();
                    boolean fa = javaColumn(java, level, sx, sz, a);
                    long t1 = System.nanoTime();
                    boolean fb = nativeColumn(nat, level, sx, sz, b);
                    long t2 = System.nanoTime();
                    javaNs += t1 - t0;
                    nativeNs += t2 - t1;
                    String at = "seed " + seed + " L" + level + " column " + sx + "," + sz;
                    assertEquals(fa, fb, at + ": full-height fallback");
                    for (int gi = 0; gi < 34 * 34; gi++) {
                        assertEquals(a.h[gi], b.h[gi], at + " point " + gi + ": ground");
                        assertEquals(a.fluidTop[gi], b.fluidTop[gi], at + " point " + gi + ": fluid top");
                        assertSame(a.fluidState[gi], b.fluidState[gi], at + " point " + gi + ": fluid");
                        if (a.fluidState[gi] != null) fluids++;
                    }
                    columns++;
                    points += 34 * 34;
                }
            }
            nat.close();
        }
        assertTrue(fluids > 0, "some water was compared");
        System.out.printf("[terrain] %d columns, %d points (%d under fluid) identical; Java %.1f ms/column, native %.1f ms/column (x%.1f)%n",
                columns, points, fluids, javaNs / 1e6 / columns, nativeNs / 1e6 / columns, (double) javaNs / Math.max(1, nativeNs));
    }
}
