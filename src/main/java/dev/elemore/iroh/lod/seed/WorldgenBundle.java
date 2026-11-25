package dev.elemore.iroh.lod.seed;

import com.mojang.serialization.Lifecycle;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * A dimension's worldgen for Vista clients of a dedicated server (DESIGN.md section 18, phase S5): the noise settings
 * (router and surface rules inline), every noise's parameters by name, the biome parameter list by biome id, and the
 * noise random state derived from the seed, never the seed itself. The client builds the same generator from it with its
 * own copy of the pack's mods and generates unvisited terrain locally.
 *
 * <p>What travels instead of the seed: the positional random factory (two longs the game derives from the seed, from
 * which every noise and surface random is forked by name) and the biome zoom seed (a SHA-256 hash of the seed, which
 * vanilla already sends to every client). Sent encrypted with a key made for each sending, and never logged. This keeps
 * the seed from being read off the wire or the cache; it is a deterrent, not a guarantee: whatever runs on a player's
 * machine can be inspected there.</p>
 */
public final class WorldgenBundle {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    private static final int VERSION = 2;

    private WorldgenBundle() {}

    /** The decoded parts a client generator is built from. */
    /** {@code biomeSource} is null when biomes come from the server's grid. */
    public record Parts(NoiseGeneratorSettings settings, HolderLookup.RegistryLookup<NormalNoise.NoiseParameters> noises,
                        MultiNoiseBiomeSource biomeSource, long seedLo, long seedHi, long zoomSeed, String fingerprint) {}

    // ------------------------------------------------------------------------------------------------ server

    /** The plain bundle for a dimension, or null where clients can't rebuild its generator (not noise based, legacy random, ...). */
    public static byte[] build(ServerLevel level) {
        try {
            String why = null;
            NoiseBasedChunkGenerator gen = level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator g ? g : null;
            MultiNoiseBiomeSource biomes = gen != null && gen.getBiomeSource() instanceof MultiNoiseBiomeSource b ? b : null;
            if (gen == null) why = "generator " + level.getChunkSource().getGenerator().getClass().getName();
            else if (gen.generatorSettings().value().useLegacyRandomSource()) why = "legacy random source";
            if (why != null) {
                LOG.info("Distant Terrain: {} terrain stays server-side ({})", level.dimension().location(), why);
                return null;
            }
            NoiseGeneratorSettings settings = gen.generatorSettings().value();
            long seed = level.getSeed();
            PositionalRandomFactory f = settings.getRandomSource().newInstance(seed).forkPositional();
            if (!(f instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory x)) return null;

            RegistryAccess access = level.registryAccess();
            // Every worldgen registry the settings reach (noises: their randoms are forked from their names; named
            // density functions: inline they'd be copied at every use; mods' own, like Lithostitched's noise configs)
            // travels by name, each entry once, until nothing new is reached. Registries the client already has
            // (biomes...) are left to it.
            java.util.LinkedHashSet<ResourceKey<? extends Registry<?>>> used = new java.util.LinkedHashSet<>();
            RegistryOps.RegistryInfoLookup recording = new RegistryOps.RegistryInfoLookup() {
                @Override
                @SuppressWarnings({"unchecked", "rawtypes"})
                public <T> java.util.Optional<RegistryOps.RegistryInfo<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                    if (!clientHas(key)) used.add((ResourceKey) key);
                    return access.lookup(key).map(l -> RegistryOps.RegistryInfo.fromRegistryLookup((HolderLookup.RegistryLookup<T>) l));
                }
            };
            RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, recording);
            CompoundTag root = new CompoundTag();
            root.putInt("v", VERSION);
            root.put("settings", NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, settings).getOrThrow());
            CompoundTag regs = new CompoundTag();
            java.util.Set<ResourceKey<? extends Registry<?>>> shipped = new java.util.HashSet<>();
            for (boolean more = true; more; ) {
                more = false;
                for (ResourceKey<? extends Registry<?>> key : new ArrayList<>(used)) {
                    if (!shipped.add(key)) continue;
                    more = true;
                    regs.put(key.location().toString(), encodeRegistry(access, key, ops));
                }
            }
            root.put("regs", regs);
            ListTag params = new ListTag();
            // A biome source other than the plain one (Lithostitched's injector...) is placed from server data: the
            // client asks the server for surface biomes instead (BiomeGrid).
            root.putBoolean("grid", biomes == null);
            if (biomes != null) for (com.mojang.datafixers.util.Pair<Climate.ParameterPoint, Holder<Biome>> p : biomes.parameters().values()) {
                var key = p.getSecond().unwrapKey();
                if (key.isEmpty()) continue;
                CompoundTag t = new CompoundTag();
                t.putString("b", key.get().location().toString());
                t.put("p", Climate.ParameterPoint.CODEC.encodeStart(NbtOps.INSTANCE, p.getFirst()).getOrThrow());
                params.add(t);
            }
            root.put("biomes", params);
            root.putLong("lo", x.seedLo);
            root.putLong("hi", x.seedHi);
            root.putLong("zoom", net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(seed));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(root, bytes);
            LOG.info("Distant Terrain: {} terrain generator shared with Vista clients ({} KiB)", level.dimension().location(), bytes.size() >> 10);
            return bytes.toByteArray();
        } catch (Exception | LinkageError e) {
            LOG.warn("Distant Terrain: {} can't be shared for client-side terrain ({})", level.dimension().location(), e.toString());
            return null;
        }
    }

    /** Registries every client receives from the server anyway (biomes, dimension types...). */
    private static boolean clientHas(ResourceKey<?> key) {
        for (var d : net.minecraft.resources.RegistryDataLoader.SYNCHRONIZED_REGISTRIES) if (d.key().equals(key)) return true;
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static com.mojang.serialization.Codec<Object> codecOf(ResourceKey<?> key) {
        for (var d : net.minecraft.resources.RegistryDataLoader.WORLDGEN_REGISTRIES)
            if (d.key().equals(key)) return (com.mojang.serialization.Codec) d.elementCodec();
        // mods' registries (Fabric keeps those apart from the vanilla list)
        for (var d : net.fabricmc.fabric.api.event.registry.DynamicRegistries.getDynamicRegistries())
            if (d.key().equals(key)) return (com.mojang.serialization.Codec) d.elementCodec();
        throw new IllegalStateException("no codec for registry " + key.location());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static CompoundTag encodeRegistry(RegistryAccess access, ResourceKey<? extends Registry<?>> key, RegistryOps<Tag> ops) {
        Registry<Object> reg = (Registry<Object>) access.registryOrThrow((ResourceKey) key);
        com.mojang.serialization.Codec<Object> codec = codecOf(key);
        CompoundTag out = new CompoundTag();
        for (Map.Entry<ResourceKey<Object>, Object> e : reg.entrySet())
            out.put(e.getKey().location().toString(), codec.encodeStart(ops, e.getValue()).getOrThrow());
        return out;
    }

    /** Fresh key and IV, then the AES-CTR ciphertext. */
    public static byte[] seal(byte[] plain) {
        try {
            byte[] key = new byte[16], iv = new byte[16];
            SecureRandom r = new SecureRandom();
            r.nextBytes(key);
            r.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] body = c.doFinal(plain);
            byte[] out = new byte[32 + body.length];
            System.arraycopy(key, 0, out, 0, 16);
            System.arraycopy(iv, 0, out, 16, 16);
            System.arraycopy(body, 0, out, 32, body.length);
            return out;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------------ client

    public static Parts open(byte[] sealed, RegistryAccess clientAccess) throws IOException {
        byte[] plain;
        try {
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(sealed, 0, 16, "AES"), new IvParameterSpec(sealed, 16, 16));
            plain = c.doFinal(sealed, 32, sealed.length - 32);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
        String fingerprint;
        try {
            fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plain), 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        CompoundTag root = NbtIo.readCompressed(new ByteArrayInputStream(plain), NbtAccounter.create(64L << 20));
        if (root.getInt("v") != VERSION) throw new IOException("bundle version " + root.getInt("v"));

        // The shipped registries, each entry registered under its name; references between them bind as they register.
        CompoundTag regs = root.getCompound("regs");
        Map<ResourceLocation, MappedRegistry<Object>> built = new java.util.HashMap<>();
        Map<ResourceLocation, net.minecraft.core.HolderGetter<Object>> getters = new java.util.HashMap<>();
        for (String id : regs.getAllKeys()) {
            ResourceKey<Registry<Object>> rk = ResourceKey.createRegistryKey(ResourceLocation.parse(id));
            MappedRegistry<Object> r = new MappedRegistry<>(rk, Lifecycle.stable());
            built.put(rk.location(), r);
            getters.put(rk.location(), r.createRegistrationLookup());
        }
        RegistryOps.RegistryInfoLookup info = new RegistryOps.RegistryInfoLookup() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public <T> java.util.Optional<RegistryOps.RegistryInfo<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                MappedRegistry<Object> r = built.get(key.location());
                if (r != null) return java.util.Optional.of((RegistryOps.RegistryInfo<T>) (Object) new RegistryOps.RegistryInfo<>(r.holderOwner(), getters.get(key.location()), Lifecycle.stable()));
                return clientAccess.lookup(key).map(l -> RegistryOps.RegistryInfo.fromRegistryLookup((HolderLookup.RegistryLookup<T>) l));
            }
        };
        RegistryOps<Tag> ops = RegistryOps.create(NbtOps.INSTANCE, info);
        for (String id : regs.getAllKeys()) {
            MappedRegistry<Object> r = built.get(ResourceLocation.parse(id));
            com.mojang.serialization.Codec<Object> codec = codecOf(r.key());
            CompoundTag entries = regs.getCompound(id);
            for (String e : entries.getAllKeys())
                r.register(ResourceKey.create(r.key(), ResourceLocation.parse(e)), codec.parse(ops, entries.get(e)).getOrThrow(), RegistrationInfo.BUILT_IN);
        }
        for (MappedRegistry<Object> r : built.values()) r.freeze();
        @SuppressWarnings("unchecked")
        MappedRegistry<NormalNoise.NoiseParameters> noiseReg = (MappedRegistry<NormalNoise.NoiseParameters>) (Object)
                built.computeIfAbsent(Registries.NOISE.location(), k -> {
                    MappedRegistry<Object> empty = new MappedRegistry<>(ResourceKey.createRegistryKey(k), Lifecycle.stable());
                    empty.freeze();
                    return empty;
                });
        NoiseGeneratorSettings settings = NoiseGeneratorSettings.DIRECT_CODEC.parse(ops, root.get("settings")).getOrThrow();

        Registry<Biome> biomeReg = clientAccess.registryOrThrow(Registries.BIOME);
        List<com.mojang.datafixers.util.Pair<Climate.ParameterPoint, Holder<Biome>>> list = new ArrayList<>();
        int missing = 0;
        for (Tag t : root.getList("biomes", Tag.TAG_COMPOUND)) {
            CompoundTag c = (CompoundTag) t;
            var holder = biomeReg.getHolder(ResourceKey.create(Registries.BIOME, ResourceLocation.parse(c.getString("b"))));
            if (holder.isEmpty()) {
                missing++;
                continue;
            }
            list.add(com.mojang.datafixers.util.Pair.of(Climate.ParameterPoint.CODEC.parse(NbtOps.INSTANCE, c.get("p")).getOrThrow(), holder.get()));
        }
        if (missing > 0) LOG.warn("Distant Terrain: {} biomes of the server's are unknown here; those areas take the nearest known biome", missing);
        MultiNoiseBiomeSource source = root.getBoolean("grid") ? null : MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(list));
        return new Parts(settings, noiseReg.asLookup(), source, root.getLong("lo"), root.getLong("hi"), root.getLong("zoom"), fingerprint);
    }

    /** The client's random state: as the server's, from the shared factory instead of a seed. */
    public static RandomState randomState(Parts p) {
        dev.elemore.iroh.lod.server.SharedWorldgen.FACTORY.set(new XoroshiroRandomSource.XoroshiroPositionalRandomFactory(p.seedLo(), p.seedHi()));
        try {
            return RandomState.create(p.settings(), p.noises(), 0L);
        } finally {
            dev.elemore.iroh.lod.server.SharedWorldgen.FACTORY.remove();
        }
    }

    // ------------------------------------------------------------------------------------------------ parts for the wire

    /** Splits sealed bytes into packets of at most {@code size}. */
    public static List<byte[]> split(byte[] data, int size) {
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < data.length; i += size) out.add(java.util.Arrays.copyOfRange(data, i, Math.min(data.length, i + size)));
        if (out.isEmpty()) out.add(new byte[0]);
        return out;
    }
}
