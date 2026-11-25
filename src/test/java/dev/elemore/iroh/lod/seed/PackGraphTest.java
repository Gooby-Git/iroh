package dev.elemore.iroh.lod.seed;

import dev.elemore.iroh.lod.nat.LodNativeLoader;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The pack's own overworld (vanilla data with the worldgen mods' jars layered on top, Larion's types registered as Larion
 * does), searched by the Java code and natively: identical grids, and the speed of both on the real graph. Skipped
 * when the test instance isn't on this machine. Layers: {@code -Diroh.lod.packLayers=larion-fabric,Larion-disc-world}
 * (jar name prefixes in mods/, in priority order, last wins).
 */
class PackGraphTest {
    static final Path MODS = Path.of(System.getProperty("user.home"), ".local/share/atlauncher/instances/test/mods");
    static NoiseGeneratorSettings settings;
    static HolderGetter<NormalNoise.NoiseParameters> noises;

    @BeforeAll
    static void boot() throws Exception {
        assumeTrue(LodNativeLoader.hasSeed(), "native seed backend not built (public build)");
        assumeTrue(Files.isDirectory(MODS), "no test instance here");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        registerLarion();
        Map<String, JsonElement> noiseJson = new LinkedHashMap<>(), dfJson = new LinkedHashMap<>(), settingsJson = new LinkedHashMap<>();
        Path mc = Path.of(NoiseGeneratorSettings.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        layer(mc, noiseJson, dfJson, settingsJson);
        for (String prefix : System.getProperty("iroh.lod.packLayers", "larion-fabric").split(",")) {
            try (var files = Files.list(MODS)) {
                Path jar = files.filter(p -> p.getFileName().toString().startsWith(prefix)).findFirst()
                        .orElseThrow(() -> new IllegalStateException("no jar " + prefix + "* in " + MODS));
                layer(jar, noiseJson, dfJson, settingsJson);
            }
        }
        HolderLookup.Provider vanilla = VanillaRegistries.createLookup();
        MappedRegistry<NormalNoise.NoiseParameters> noiseReg = new MappedRegistry<>(Registries.NOISE, Lifecycle.stable());
        for (var e : noiseJson.entrySet())
            noiseReg.register(ResourceKey.create(Registries.NOISE, ResourceLocation.parse(e.getKey())),
                    NormalNoise.NoiseParameters.DIRECT_CODEC.parse(JsonOps.INSTANCE, e.getValue()).getOrThrow(), RegistrationInfo.BUILT_IN);
        noiseReg.freeze();
        MappedRegistry<DensityFunction> dfReg = new MappedRegistry<>(Registries.DENSITY_FUNCTION, Lifecycle.stable());
        HolderGetter<DensityFunction> dfGetter = dfReg.createRegistrationLookup();
        RegistryOps.RegistryInfoLookup info = new RegistryOps.RegistryInfoLookup() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public <T> Optional<RegistryOps.RegistryInfo<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                if (key.equals(Registries.NOISE)) return Optional.of((RegistryOps.RegistryInfo<T>) (Object) new RegistryOps.RegistryInfo<>(noiseReg.holderOwner(), noiseReg.asLookup(), Lifecycle.stable()));
                if (key.equals(Registries.DENSITY_FUNCTION)) return Optional.of((RegistryOps.RegistryInfo<T>) (Object) new RegistryOps.RegistryInfo<>(dfReg.holderOwner(), dfGetter, Lifecycle.stable()));
                return vanilla.lookup(key).map(l -> RegistryOps.RegistryInfo.fromRegistryLookup((HolderLookup.RegistryLookup<T>) l));
            }
        };
        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, info);
        for (var e : dfJson.entrySet())
            dfReg.register(ResourceKey.create(Registries.DENSITY_FUNCTION, ResourceLocation.parse(e.getKey())),
                    DensityFunction.DIRECT_CODEC.parse(ops, e.getValue()).getOrThrow(m -> new IllegalStateException(e.getKey() + ": " + m)), RegistrationInfo.BUILT_IN);
        dfReg.freeze();
        JsonObject st = settingsJson.get("minecraft:overworld").getAsJsonObject().deepCopy();
        // surface rules aren't part of the terrain search (and Larion's add a condition type of its own)
        st.add("surface_rule", JsonParser.parseString("{\"type\":\"minecraft:block\",\"result_state\":{\"Name\":\"minecraft:stone\"}}"));
        settings = NoiseGeneratorSettings.DIRECT_CODEC.parse(ops, st).getOrThrow(m -> new IllegalStateException("settings: " + m));
        noises = noiseReg.asLookup();
    }

    /** Larion's density types under Larion's names (LarionMod does this at startup). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void registerLarion() throws Exception {
        Registry<com.mojang.serialization.MapCodec<? extends DensityFunction>> reg = BuiltInRegistries.DENSITY_FUNCTION_TYPE;
        if (reg.containsKey(ResourceLocation.parse("larion:div"))) return;
        var frozen = MappedRegistry.class.getDeclaredField("frozen");
        frozen.setAccessible(true);
        frozen.setBoolean(reg, false);
        String pkg = "com.badgerson.larion.density_function_types.";
        String[][] types = {{"div", "Division"}, {"flat_domain_warp", "FlatDomainWarp"}, {"sine", "Sine"}, {"signum", "Signum"},
                {"sqrt", "Sqrt"}, {"x", "XCoord"}, {"z", "ZCoord"}};
        for (String[] t : types) {
            Class<?> c = Class.forName(pkg + t[1]);
            net.minecraft.util.KeyDispatchDataCodec<?> kdc = null;
            for (var f : c.getDeclaredFields())
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType() == net.minecraft.util.KeyDispatchDataCodec.class) {
                    f.setAccessible(true);
                    kdc = (net.minecraft.util.KeyDispatchDataCodec<?>) f.get(null);
                }
            assertNotNull(kdc, t[1]);
            Registry.register((Registry) reg, ResourceLocation.parse("larion:" + t[0]), kdc.codec());
        }
        ((MappedRegistry<?>) reg).freeze(); // binds the new holders' values
    }

    static void layer(Path jar, Map<String, JsonElement> noise, Map<String, JsonElement> df, Map<String, JsonElement> st) throws Exception {
        try (ZipFile z = new ZipFile(jar.toFile())) {
            var en = z.entries();
            while (en.hasMoreElements()) {
                var e = en.nextElement();
                String n = e.getName();
                if (!n.startsWith("data/") || !n.endsWith(".json")) continue;
                String[] p = n.split("/", 5); // data, ns, worldgen, kind, rest
                if (p.length < 5 || !p[2].equals("worldgen")) continue;
                String key = p[1] + ":" + p[4].substring(0, p[4].length() - 5);
                Map<String, JsonElement> into = switch (p[3]) {
                    case "noise" -> noise;
                    case "density_function" -> df;
                    case "noise_settings" -> st;
                    default -> null;
                };
                if (into == null) continue;
                try (var r = new InputStreamReader(z.getInputStream(e), StandardCharsets.UTF_8)) {
                    into.put(key, JsonParser.parseReader(r));
                }
            }
        }
    }

    @Test
    void packOverworldMatchesAndIsFaster() {
        RandomState rs = RandomState.create(settings, noises, 20261117L);
        String dump = System.getProperty("iroh.lod.dumpGraph");
        if (dump != null) {
            try {
                Files.write(Path.of(dump), GraphExport.export(rs));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        String old = System.getProperty("iroh.lod.nativeSeed");
        System.setProperty("iroh.lod.nativeSeed", "false");
        Terrain java = new Terrain(settings, rs);
        if (old == null) System.clearProperty("iroh.lod.nativeSeed");
        else System.setProperty("iroh.lod.nativeSeed", old);
        Terrain nat = new Terrain(settings, rs);
        assertTrue(nat.isNative(), "native: " + nat.nativeWhyNot);
        NoiseSettings base = settings.noiseSettings();
        Random r = new Random(4);
        long[] jt = new long[5], nt = new long[5];
        int[] count = new int[5];
        int columns = Integer.getInteger("iroh.lod.packColumns", 4);
        for (int level = 2; level <= 4; level++)
            for (int i = 0; i < columns; i++) {
                int s = 1 << level, n = 32, span = n * s, spread = 6000 / span;
                int sx = r.nextInt(2 * spread + 1) - spread, sz = r.nextInt(2 * spread + 1) - spread, x0 = sx * span, z0 = sz * span;
                int hSize = Terrain.hSize(level, base), vSize = Terrain.vSize(level, base), ch = vSize * 4;
                Terrain.Grid a = new Terrain.Grid(34), b = new Terrain.Grid(34);
                long t0 = System.nanoTime();
                int[] band = java.band(x0, z0, span, ch, base);
                boolean full = false;
                if (!java.sample(s, x0, z0, n, hSize, vSize, band[0], band[1], false, a, true)) {
                    full = true;
                    java.sample(s, x0, z0, n, hSize, vSize, base.minY(), base.minY() + base.height(), false, a, false);
                }
                long t1 = System.nanoTime();
                assertTrue(nat.nativeColumn(s, x0, z0, n, base, hSize, vSize, b));
                long t2 = System.nanoTime();
                jt[level] += t1 - t0;
                nt[level] += t2 - t1;
                count[level]++;
                String at = "L" + level + " column " + sx + "," + sz;
                assertEquals(full, b.fullHeight, at);
                assertArrayEquals(a.h, b.h, at + " ground");
                assertArrayEquals(a.fluidTop, b.fluidTop, at + " fluid top");
                for (int gi = 0; gi < a.fluidState.length; gi++) assertSame(a.fluidState[gi], b.fluidState[gi], at + " fluid " + gi);
            }
        StringBuilder sb = new StringBuilder("[pack] identical;");
        for (int l = 2; l <= 4; l++)
            sb.append(String.format(" L%d Java %.0f ms native %.1f ms (x%.1f);", l, jt[l] / 1e6 / count[l], nt[l] / 1e6 / count[l], (double) jt[l] / nt[l]));
        System.out.println(sb);
        nat.close();
    }
}
