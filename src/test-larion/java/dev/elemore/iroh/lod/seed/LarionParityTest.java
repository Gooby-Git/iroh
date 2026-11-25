package dev.elemore.iroh.lod.seed;

import dev.elemore.iroh.lod.nat.LodNativeLoader;
import dev.elemore.iroh.lod.nat.LodSeedNative;
import com.badgerson.larion.density_function_types.Division;
import com.badgerson.larion.density_function_types.FlatDomainWarp;
import com.badgerson.larion.density_function_types.Signum;
import com.badgerson.larion.density_function_types.Sine;
import com.badgerson.larion.density_function_types.Sqrt;
import com.badgerson.larion.density_function_types.XCoord;
import com.badgerson.larion.density_function_types.ZCoord;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Larion's density types (the pack's overworld) natively against Larion's own classes: point values bit for bit, a
 * {@code Math.sin} sweep (the JVM's intrinsic against Rust's), and whole terrain grids through a noise chunk with
 * Larion nodes outside, inside and under a domain warp of interpolation.
 */
class LarionParityTest {
    static NoiseGeneratorSettings vanilla;
    static net.minecraft.core.HolderGetter<net.minecraft.world.level.levelgen.synth.NormalNoise.NoiseParameters> noises;

    @BeforeAll
    static void boot() {
        assumeTrue(LodNativeLoader.hasSeed(), "native seed backend not built (public build or private natives missing)");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        vanilla = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        noises = lookup.lookupOrThrow(Registries.NOISE);
    }

    static DensityFunction c(double v) {
        return DensityFunctions.constant(v);
    }

    /** The vanilla router with Larion nodes woven in (before wiring, so the game wires them as it would Larion's). */
    static NoiseGeneratorSettings larionSettings() {
        NoiseRouter r = vanilla.noiseRouter();
        DensityFunction warp = new FlatDomainWarp(r.continents(),
                DensityFunctions.mul(new Sine(DensityFunctions.mul(new ZCoord(), c(0.011))), c(40)),
                DensityFunctions.mul(new Signum(new XCoord()), c(23)));
        DensityFunction inner = new Division(warp, DensityFunctions.add(c(2), new Sqrt(DensityFunctions.map(r.erosion(), DensityFunctions.Mapped.Type.ABS))));
        DensityFunction fin = DensityFunctions.add(r.finalDensity(),
                DensityFunctions.add(DensityFunctions.mul(c(0.08), DensityFunctions.interpolated(inner)),
                        DensityFunctions.mul(c(0.002), new Sine(DensityFunctions.mul(new XCoord(), c(0.0173))))));
        DensityFunction ini = new Division(r.initialDensityWithoutJaggedness(), DensityFunctions.add(c(1.0), DensityFunctions.mul(c(0.1), new Signum(new ZCoord()))));
        NoiseRouter lr = new NoiseRouter(r.barrierNoise(), r.fluidLevelFloodednessNoise(), r.fluidLevelSpreadNoise(), r.lavaNoise(), r.temperature(),
                r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(), ini, fin, r.veinToggle(), r.veinRidged(), r.veinGap());
        NoiseGeneratorSettings v = vanilla;
        return new NoiseGeneratorSettings(v.noiseSettings(), v.defaultBlock(), v.defaultFluid(), lr, v.surfaceRule(), v.spawnTarget(),
                v.seaLevel(), v.disableMobGeneration(), v.aquifersEnabled(), v.oreVeinsEnabled(), v.useLegacyRandomSource());
    }

    @Test
    void sineMatchesTheJvm() throws Exception {
        double[] scales = {0.0123, 1.7, 1e-5, 31.4159, 0.5, 977.0};
        DensityFunction[] roots = new DensityFunction[scales.length];
        int[] ctx = new int[scales.length];
        for (int i = 0; i < scales.length; i++) roots[i] = new Sine(DensityFunctions.mul(new XCoord(), c(scales[i])));
        long h = LodSeedNative.graphOpen(GraphExport.export(roots, ctx));
        Random r = new Random(1);
        int n = 0;
        try {
            for (int i = 0; i < scales.length; i++)
                for (int k = 0; k < 200_000; k++) {
                    int x = k < 1000 ? k - 500 : r.nextInt(60_000_000) - 30_000_000;
                    double a = roots[i].compute(new DensityFunction.SinglePointContext(x, 0, 0));
                    double b = LodSeedNative.graphEval(h, i, x, 0, 0);
                    assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), "sin(" + x + " * " + scales[i] + "): " + a + " vs " + b);
                    n++;
                }
        } finally {
            LodSeedNative.graphClose(h);
        }
        System.out.println("[larion] Math.sin matched on " + n + " inputs");
    }

    @Test
    void pointsMatch() {
        NoiseGeneratorSettings st = larionSettings();
        RandomState rs = RandomState.create(st, noises, 4242L);
        Terrain nat = new Terrain(st, rs);
        assertTrue(nat.isNative(), "native: " + nat.nativeWhyNot);
        Random r = new Random(8);
        for (int i = 0; i < 4000; i++) {
            int x = r.nextInt(40000) - 20000, y = r.nextInt(384) - 64, z = r.nextInt(40000) - 20000;
            var p = new DensityFunction.SinglePointContext(x, y, z);
            double a = rs.router().finalDensity().compute(p), b = LodSeedNative.graphEval(nat.graphHandle(), 0, x, y, z);
            assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), "final at " + x + "," + y + "," + z);
            a = rs.router().initialDensityWithoutJaggedness().compute(p);
            b = LodSeedNative.graphEval(nat.graphHandle(), 1, x, y, z);
            assertEquals(Double.doubleToRawLongBits(a), Double.doubleToRawLongBits(b), "initial at " + x + "," + y + "," + z);
        }
        nat.close();
    }

    @Test
    void gridsMatch() {
        NoiseGeneratorSettings st = larionSettings();
        RandomState rs = RandomState.create(st, noises, 77L);
        String old = System.getProperty("iroh.lod.nativeSeed");
        System.setProperty("iroh.lod.nativeSeed", "false");
        Terrain java = new Terrain(st, rs);
        if (old == null) System.clearProperty("iroh.lod.nativeSeed");
        else System.setProperty("iroh.lod.nativeSeed", old);
        Terrain nat = new Terrain(st, rs);
        assertTrue(nat.isNative(), "native: " + nat.nativeWhyNot);
        Random r = new Random(3);
        NoiseSettings base = st.noiseSettings();
        for (int level = 2; level <= 4; level++)
            for (int i = 0; i < 4; i++) {
                int s = 1 << level, n = 32, span = n * s, spread = 5000 / span;
                int sx = r.nextInt(2 * spread + 1) - spread, sz = r.nextInt(2 * spread + 1) - spread, x0 = sx * span, z0 = sz * span;
                int hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base), ch = vSize * 4;
                Terrain.Grid a = new Terrain.Grid(34), b = new Terrain.Grid(34);
                int[] band = java.band(x0, z0, span, ch, base);
                boolean full = false;
                if (!java.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], false, a, true)) {
                    full = true;
                    java.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), false, a, false);
                }
                assertTrue(nat.nativeColumn(s, x0, z0, n, base, hSize, vSize, b));
                String at = "L" + level + " column " + sx + "," + sz;
                assertEquals(full, b.fullHeight, at);
                for (int gi = 0; gi < 34 * 34; gi++) {
                    assertEquals(a.h[gi], b.h[gi], at + " point " + gi);
                    assertEquals(a.fluidTop[gi], b.fluidTop[gi], at + " point " + gi);
                    assertSame(a.fluidState[gi], b.fluidState[gi], at + " point " + gi);
                }
            }
        nat.close();
        System.out.println("[larion] 12 Larion terrain columns identical");
    }
}
