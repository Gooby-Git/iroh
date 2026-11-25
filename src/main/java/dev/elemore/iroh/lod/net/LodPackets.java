// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.net;

import dev.elemore.iroh.lod.store.PackFile;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Distant Terrain network protocol 5 on {@code iroh_lod:*} channels (docs/VISTA-IN-IROH.md section 2.9). The message set is
 * Vista protocol 4's: the server offers (key, hash) for every stored section in a player's range, nearest first; the client
 * asks for those its cache lacks or has stale; the server sends them exactly as stored (LZ4 or Deflate), within a per-player
 * bandwidth cap. Block and biome ids are the server's, so the client's cache gets the server's id tables first. A clean
 * break: Vista servers and clients (channel namespace {@code vista}) are not spoken to, and a client of another protocol
 * number is ignored with one log line. Pure data and codecs: no server or client state, safe to load anywhere.
 */
public final class LodPackets {
    // 5 (2026-11-25): Iroh Distant Terrain; Vista 4's messages renamed to iroh_lod:*, section keys carry 3 level bits.
    public static final int PROTOCOL = 5;

    private LodPackets() {}

    private static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath("iroh_lod", path);
    }

    /** S2C on join: this server runs Distant Terrain. {@code serverId} names the client's cache folder. */
    public record Hello(int protocol, String serverId) implements CustomPacketPayload {
        public static final Type<Hello> TYPE = new Type<>(id("hello"));
        public static final StreamCodec<FriendlyByteBuf, Hello> CODEC = StreamCodec.of(
                (b, p) -> { b.writeVarInt(p.protocol); b.writeUtf(p.serverId, 64); },
                b -> new Hello(b.readVarInt(), b.readUtf(64)));
        public Type<Hello> type() { return TYPE; }
    }

    /** C2S answer: the client's protocol and how far it draws. */
    public record ClientHello(int protocol, int distance) implements CustomPacketPayload {
        public static final Type<ClientHello> TYPE = new Type<>(id("client_hello"));
        public static final StreamCodec<FriendlyByteBuf, ClientHello> CODEC = StreamCodec.of(
                (b, p) -> { b.writeVarInt(p.protocol); b.writeVarInt(p.distance); },
                b -> new ClientHello(b.readVarInt(), b.readVarInt()));
        public Type<ClientHello> type() { return TYPE; }
    }

    /** S2C: id table entries {@code first..first+names.size()} of one dimension's block (kind 0) or biome (kind 1) table. */
    public record Ids(String dim, int kind, int first, List<String> names, byte[] classes) implements CustomPacketPayload {
        public static final Type<Ids> TYPE = new Type<>(id("ids"));
        public static final StreamCodec<FriendlyByteBuf, Ids> CODEC = StreamCodec.of(Ids::write, Ids::read);
        public Type<Ids> type() { return TYPE; }

        private static void write(FriendlyByteBuf b, Ids p) {
            b.writeUtf(p.dim, 128);
            b.writeByte(p.kind);
            b.writeVarInt(p.first);
            b.writeVarInt(p.names.size());
            for (String n : p.names) b.writeUtf(n, 1024);
            b.writeByteArray(p.classes);
        }

        private static Ids read(FriendlyByteBuf b) {
            String dim = b.readUtf(128);
            int kind = b.readByte(), first = b.readVarInt(), n = b.readVarInt();
            List<String> names = new ArrayList<>(n);
            for (int i = 0; i < n; i++) names.add(b.readUtf(1024));
            return new Ids(dim, kind, first, names, b.readByteArray(65536));
        }
    }

    /** S2C: sections the server has, with their hashes. */
    public record Offer(String dim, long[] keys, long[] hashes) implements CustomPacketPayload {
        public static final Type<Offer> TYPE = new Type<>(id("offer"));
        public static final StreamCodec<FriendlyByteBuf, Offer> CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeUtf(p.dim, 128);
                    b.writeVarInt(p.keys.length);
                    for (int i = 0; i < p.keys.length; i++) { b.writeLong(p.keys[i]); b.writeLong(p.hashes[i]); }
                },
                b -> {
                    String dim = b.readUtf(128);
                    int n = b.readVarInt();
                    long[] k = new long[n], h = new long[n];
                    for (int i = 0; i < n; i++) { k[i] = b.readLong(); h[i] = b.readLong(); }
                    return new Offer(dim, k, h);
                });
        public Type<Offer> type() { return TYPE; }
    }

    /** C2S: the offered sections the client wants sent. */
    public record Want(String dim, long[] keys) implements CustomPacketPayload {
        public static final Type<Want> TYPE = new Type<>(id("want"));
        public static final StreamCodec<FriendlyByteBuf, Want> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeLongArray(p.keys); },
                b -> new Want(b.readUtf(128), b.readLongArray(null, 1 << 16)));
        public Type<Want> type() { return TYPE; }
    }

    /**
     * C2S, optional (sent only to servers that register it): the client's full-detail distance, and while a spyglass or
     * zoom magnifies the view, its look direction, cone half-angle and zoom stage (1 = not zoomed). The server offers
     * level 0 out to that distance and, ahead of everything else, the magnified windows' sections inside the cone.
     */
    public record View(int detail, int stage, float fx, float fy, float fz, float coneHalf) implements CustomPacketPayload {
        public static final Type<View> TYPE = new Type<>(id("view"));
        public static final StreamCodec<FriendlyByteBuf, View> CODEC = StreamCodec.of(
                (b, p) -> { b.writeVarInt(p.detail); b.writeVarInt(p.stage); b.writeFloat(p.fx); b.writeFloat(p.fy); b.writeFloat(p.fz); b.writeFloat(p.coneHalf); },
                b -> new View(b.readVarInt(), b.readVarInt(), b.readFloat(), b.readFloat(), b.readFloat(), b.readFloat()));
        public Type<View> type() { return TYPE; }
    }

    /** S2C: sections as stored. */
    public record Sections(String dim, long[] keys, List<PackFile.Stored> stored) implements CustomPacketPayload {
        public static final Type<Sections> TYPE = new Type<>(id("sections"));
        public static final StreamCodec<FriendlyByteBuf, Sections> CODEC = StreamCodec.of(Sections::write, Sections::read);
        public Type<Sections> type() { return TYPE; }

        private static void write(FriendlyByteBuf b, Sections p) {
            b.writeUtf(p.dim, 128);
            b.writeVarInt(p.keys.length);
            for (int i = 0; i < p.keys.length; i++) {
                PackFile.Stored s = p.stored.get(i);
                b.writeLong(p.keys[i]);
                b.writeLong(s.hash());
                b.writeBoolean(s.uniform());
                if (s.uniform()) b.writeInt(s.cell());
                else b.writeByteArray(s.payload());
            }
        }

        private static Sections read(FriendlyByteBuf b) {
            String dim = b.readUtf(128);
            int n = b.readVarInt();
            long[] keys = new long[n];
            List<PackFile.Stored> stored = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                keys[i] = b.readLong();
                long hash = b.readLong();
                boolean uniform = b.readBoolean();
                stored.add(uniform ? new PackFile.Stored(hash, true, b.readInt(), null)
                        : new PackFile.Stored(hash, false, 0, b.readByteArray(1 << 20)));
            }
            return new Sections(dim, keys, stored);
        }
    }

    /** S2C, every 250 ms: other players beyond entity range but within this player's Distant Terrain distance (docs/VISTA-IN-IROH.md (Vista DESIGN.md) section 13). */
    public record FarPlayers(List<FarPlayer> players) implements CustomPacketPayload {
        public static final Type<FarPlayers> TYPE = new Type<>(id("far_players"));
        public static final StreamCodec<FriendlyByteBuf, FarPlayers> CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeVarInt(p.players.size());
                    for (FarPlayer f : p.players) {
                        b.writeUUID(f.id);
                        b.writeDouble(f.x);
                        b.writeFloat((float) f.y);
                        b.writeDouble(f.z);
                        b.writeByte((int) (f.yaw / 360f * 256f));
                        b.writeByte(f.state);
                    }
                },
                b -> {
                    int n = b.readVarInt();
                    List<FarPlayer> out = new ArrayList<>(n);
                    for (int i = 0; i < n; i++)
                        out.add(new FarPlayer(b.readUUID(), b.readDouble(), b.readFloat(), b.readDouble(), b.readByte() * 360f / 256f, b.readByte()));
                    return new FarPlayers(out);
                });
        public Type<FarPlayers> type() { return TYPE; }
    }

    /** State: 0 standing/walking, 1 sprinting, 2 sneaking, 3 swimming, 4 elytra, 5 riding, 6 sleeping. */
    public record FarPlayer(java.util.UUID id, double x, double y, double z, float yaw, int state) {}

    /** S2C on join: Overworld landmarks kept at level 2 or finer (docs/VISTA-IN-IROH.md (Vista DESIGN.md) section 14). */
    public record Landmarks(List<Landmark> landmarks) implements CustomPacketPayload {
        public static final Type<Landmarks> TYPE = new Type<>(id("landmarks"));
        public static final StreamCodec<FriendlyByteBuf, Landmarks> CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeVarInt(p.landmarks.size());
                    for (Landmark l : p.landmarks) { b.writeUtf(l.name, 64); b.writeInt(l.x); b.writeInt(l.z); b.writeVarInt(l.radius); }
                },
                b -> {
                    int n = Math.min(b.readVarInt(), 256);
                    List<Landmark> out = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) out.add(new Landmark(b.readUtf(64), b.readInt(), b.readInt(), b.readVarInt()));
                    return new Landmarks(out);
                });
        public Type<Landmarks> type() { return TYPE; }
    }

    public record Landmark(String name, int x, int z, int radius) {}

    /** C2S: map columns wanted for these chunks (docs/VISTA-IN-IROH.md (Vista DESIGN.md) section 12); an empty list asks for the {@link MapIndex}. */
    public record MapWant(String dim, long[] chunks) implements CustomPacketPayload {
        public static final Type<MapWant> TYPE = new Type<>(id("map_want"));
        public static final StreamCodec<FriendlyByteBuf, MapWant> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeLongArray(p.chunks); },
                b -> new MapWant(b.readUtf(128), b.readLongArray(null, 4096)));
        public Type<MapWant> type() { return TYPE; }
    }

    /** S2C: the level-0 files the server has for a dimension, as {rx, rz} pairs (512 x 512 blocks each). */
    public record MapIndex(String dim, int[] regions) implements CustomPacketPayload {
        public static final Type<MapIndex> TYPE = new Type<>(id("map_index"));
        public static final StreamCodec<FriendlyByteBuf, MapIndex> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeVarIntArray(p.regions); },
                b -> new MapIndex(b.readUtf(128), b.readVarIntArray(1 << 20)));
        public Type<MapIndex> type() { return TYPE; }
    }

    /** S2C: map columns ({@link dev.elemore.iroh.lod.data.MapColumns}); an empty array means the server has none for that chunk. */
    public record MapData(String dim, long[] chunks, List<byte[]> data) implements CustomPacketPayload {
        public static final Type<MapData> TYPE = new Type<>(id("map_data"));
        public static final StreamCodec<FriendlyByteBuf, MapData> CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeUtf(p.dim, 128);
                    b.writeLongArray(p.chunks);
                    for (byte[] d : p.data) b.writeByteArray(d);
                },
                b -> {
                    String dim = b.readUtf(128);
                    long[] c = b.readLongArray(null, 4096);
                    List<byte[]> d = new ArrayList<>(c.length);
                    for (int i = 0; i < c.length; i++) d.add(b.readByteArray(1 << 16));
                    return new MapData(dim, c, d);
                });
        public Type<MapData> type() { return TYPE; }
    }

    /**
     * S2C: one part of a dimension's sealed worldgen bundle (the worldgen bundle (seed card)); {@code parts} parts
     * in order make the whole.
     */
    public record SeedBundle(String dim, int part, int parts, byte[] data) implements CustomPacketPayload {
        public static final Type<SeedBundle> TYPE = new Type<>(id("seed_bundle"));
        public static final StreamCodec<FriendlyByteBuf, SeedBundle> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeVarInt(p.part); b.writeVarInt(p.parts); b.writeByteArray(p.data); },
                b -> new SeedBundle(b.readUtf(128), b.readVarInt(), b.readVarInt(), b.readByteArray(1 << 20)));
        public Type<SeedBundle> type() { return TYPE; }
    }

    /**
     * S2C: which chunks of a 32 x 32 chunk region hold real data the client should draw over its seed terrain (16 longs,
     * bit (z & 31) * 32 + (x & 31)). Only ever adds chunks.
     */
    public record Presence(String dim, int rx, int rz, long[] bits) implements CustomPacketPayload {
        public static final Type<Presence> TYPE = new Type<>(id("presence"));
        public static final StreamCodec<FriendlyByteBuf, Presence> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeInt(p.rx); b.writeInt(p.rz); b.writeLongArray(p.bits); },
                b -> new Presence(b.readUtf(128), b.readInt(), b.readInt(), b.readLongArray(null, 16)));
        public Type<Presence> type() { return TYPE; }
    }

    /** C2S: flag 1 = this client draws seed terrain for {@code dim}, so send only visited chunks (and their presence). */
    public record Prefs(String dim, int flags) implements CustomPacketPayload {
        public static final Type<Prefs> TYPE = new Type<>(id("prefs"));
        public static final StreamCodec<FriendlyByteBuf, Prefs> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeVarInt(p.flags); },
                b -> new Prefs(b.readUtf(128), b.readVarInt()));
        public Type<Prefs> type() { return TYPE; }
    }

    /** C2S: the biome grid regions (biome grid (seed card)) a seed client needs, as ChunkPos-packed rx, rz. */
    public record BiomeWant(String dim, long[] regions) implements CustomPacketPayload {
        public static final Type<BiomeWant> TYPE = new Type<>(id("biome_want"));
        public static final StreamCodec<FriendlyByteBuf, BiomeWant> CODEC = StreamCodec.of(
                (b, p) -> { b.writeUtf(p.dim, 128); b.writeLongArray(p.regions); },
                b -> new BiomeWant(b.readUtf(128), b.readLongArray(null, 4096)));
        public Type<BiomeWant> type() { return TYPE; }
    }

    /** S2C: one region's surface biomes, 16 x 16 indices (x fastest) into its own palette of biome ids. */
    public record BiomeGrid(String dim, int rx, int rz, List<String> palette, byte[] indices) implements CustomPacketPayload {
        public static final Type<BiomeGrid> TYPE = new Type<>(id("biome_grid"));
        public static final StreamCodec<FriendlyByteBuf, BiomeGrid> CODEC = StreamCodec.of(
                (b, p) -> {
                    b.writeUtf(p.dim, 128); b.writeInt(p.rx); b.writeInt(p.rz);
                    b.writeVarInt(p.palette.size());
                    for (String n : p.palette) b.writeUtf(n, 256);
                    b.writeByteArray(p.indices);
                },
                b -> {
                    String dim = b.readUtf(128);
                    int rx = b.readInt(), rz = b.readInt(), n = Math.min(b.readVarInt(), 256);
                    List<String> pal = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) pal.add(b.readUtf(256));
                    return new BiomeGrid(dim, rx, rz, pal, b.readByteArray(256));
                });
        public Type<BiomeGrid> type() { return TYPE; }
    }

    public static void register() {
        PayloadTypeRegistry.playC2S().register(BiomeWant.TYPE, BiomeWant.CODEC);
        PayloadTypeRegistry.playS2C().register(BiomeGrid.TYPE, BiomeGrid.CODEC);
        PayloadTypeRegistry.playS2C().register(SeedBundle.TYPE, SeedBundle.CODEC);
        PayloadTypeRegistry.playS2C().register(Presence.TYPE, Presence.CODEC);
        PayloadTypeRegistry.playC2S().register(Prefs.TYPE, Prefs.CODEC);
        PayloadTypeRegistry.playC2S().register(MapWant.TYPE, MapWant.CODEC);
        PayloadTypeRegistry.playS2C().register(MapIndex.TYPE, MapIndex.CODEC);
        PayloadTypeRegistry.playS2C().register(MapData.TYPE, MapData.CODEC);
        PayloadTypeRegistry.playS2C().register(FarPlayers.TYPE, FarPlayers.CODEC);
        PayloadTypeRegistry.playS2C().register(Landmarks.TYPE, Landmarks.CODEC);
        PayloadTypeRegistry.playS2C().register(Hello.TYPE, Hello.CODEC);
        PayloadTypeRegistry.playS2C().register(Ids.TYPE, Ids.CODEC);
        PayloadTypeRegistry.playS2C().register(Offer.TYPE, Offer.CODEC);
        PayloadTypeRegistry.playS2C().register(Sections.TYPE, Sections.CODEC);
        PayloadTypeRegistry.playC2S().register(ClientHello.TYPE, ClientHello.CODEC);
        PayloadTypeRegistry.playC2S().register(Want.TYPE, Want.CODEC);
        PayloadTypeRegistry.playC2S().register(View.TYPE, View.CODEC);
    }
}
