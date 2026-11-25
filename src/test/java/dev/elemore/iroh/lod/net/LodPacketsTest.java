// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.lod.net;

import dev.elemore.iroh.lod.store.PackFile;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Protocol 5 round trips (VL-3): every packet encodes and decodes to an equal value, and the ids live under iroh_lod. */
class LodPacketsTest {
    static <T> T trip(StreamCodec<FriendlyByteBuf, T> codec, T value) {
        FriendlyByteBuf out = new FriendlyByteBuf(Unpooled.buffer());
        codec.encode(out, value);
        FriendlyByteBuf in = new FriendlyByteBuf(Unpooled.wrappedBuffer(out.array(), 0, out.readableBytes()));
        T back = codec.decode(in);
        assertEquals(0, in.readableBytes(), "decode consumed the whole packet");
        return back;
    }

    @Test
    void protocolIsFive() {
        assertEquals(5, LodPackets.PROTOCOL);
    }

    @Test
    void helloAndClientHello() {
        assertEquals(new LodPackets.Hello(5, "0b7c4e4c-1111-2222-3333-444455556666"), trip(LodPackets.Hello.CODEC, new LodPackets.Hello(5, "0b7c4e4c-1111-2222-3333-444455556666")));
        assertEquals(new LodPackets.ClientHello(5, 12288), trip(LodPackets.ClientHello.CODEC, new LodPackets.ClientHello(5, 12288)));
        assertEquals("iroh_lod:hello", LodPackets.Hello.TYPE.id().toString());
    }

    @Test
    void idsOfferWant() {
        var ids = new LodPackets.Ids("minecraft:overworld", 1, 40, List.of("minecraft:stone", "minecraft:water[level=0]"), new byte[]{3, 2});
        var back = trip(LodPackets.Ids.CODEC, ids);
        assertEquals(ids.dim(), back.dim());
        assertEquals(ids.names(), back.names());
        assertArrayEquals(ids.classes(), back.classes());
        assertEquals(40, back.first());
        var offer = new LodPackets.Offer("minecraft:the_nether", new long[]{1, -2, Long.MAX_VALUE}, new long[]{9, 8, 7});
        var ob = trip(LodPackets.Offer.CODEC, offer);
        assertArrayEquals(offer.keys(), ob.keys());
        assertArrayEquals(offer.hashes(), ob.hashes());
        var want = new LodPackets.Want("minecraft:overworld", new long[]{5, 6, 7});
        assertArrayEquals(want.keys(), trip(LodPackets.Want.CODEC, want).keys());
    }

    @Test
    void sectionsKeepStoredBytes() {
        var s = new LodPackets.Sections("minecraft:overworld", new long[]{11, 12},
                List.of(new PackFile.Stored(0x1234L, true, 0xABCDEF, null), new PackFile.Stored(0x5678L, false, 0, new byte[]{1, 2, 3, 4, 5})));
        var b = trip(LodPackets.Sections.CODEC, s);
        assertArrayEquals(s.keys(), b.keys());
        assertTrue(b.stored().get(0).uniform());
        assertEquals(0xABCDEF, b.stored().get(0).cell());
        assertEquals(0x5678L, b.stored().get(1).hash());
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, b.stored().get(1).payload());
    }

    @Test
    void viewFarPlayersLandmarks() {
        var v = new LodPackets.View(800, 4, 0.25f, -0.5f, 0.75f, 0.3f);
        assertEquals(v, trip(LodPackets.View.CODEC, v));
        UUID u = UUID.randomUUID();
        var fp = new LodPackets.FarPlayers(List.of(new LodPackets.FarPlayer(u, 1234.5, 70.25, -9876.5, 90f, 4)));
        var f = trip(LodPackets.FarPlayers.CODEC, fp).players().get(0);
        assertEquals(u, f.id());
        assertEquals(1234.5, f.x());
        assertEquals(-9876.5, f.z());
        assertEquals(4, f.state());
        assertEquals(90f, f.yaw(), 1.5f, "yaw is one byte, 1.4 degrees");
        assertEquals(0, trip(LodPackets.FarPlayers.CODEC, new LodPackets.FarPlayers(List.of())).players().size(), "empty list clears the figures");
        var lm = new LodPackets.Landmarks(List.of(new LodPackets.Landmark("citadel/water", -400, 800, 256)));
        assertEquals(lm.landmarks(), trip(LodPackets.Landmarks.CODEC, lm).landmarks());
    }

    @Test
    void mapsPresenceSeed() {
        assertArrayEquals(new long[]{1, 2}, trip(LodPackets.MapWant.CODEC, new LodPackets.MapWant("d", new long[]{1, 2})).chunks());
        assertArrayEquals(new int[]{3, -4, 5, 6}, trip(LodPackets.MapIndex.CODEC, new LodPackets.MapIndex("d", new int[]{3, -4, 5, 6})).regions());
        var md = trip(LodPackets.MapData.CODEC, new LodPackets.MapData("d", new long[]{9, 10}, List.of(new byte[]{7}, new byte[0])));
        assertEquals(2, md.data().size());
        assertEquals(0, md.data().get(1).length);
        long[] bits = new long[16];
        bits[3] = 0xF00FL;
        assertArrayEquals(bits, trip(LodPackets.Presence.CODEC, new LodPackets.Presence("d", -2, 7, bits)).bits());
        assertEquals(new LodPackets.Prefs("d", 1), trip(LodPackets.Prefs.CODEC, new LodPackets.Prefs("d", 1)));
        var sb = trip(LodPackets.SeedBundle.CODEC, new LodPackets.SeedBundle("d", 1, 3, new byte[]{9, 8, 7}));
        assertEquals(3, sb.parts());
        assertArrayEquals(new byte[]{9, 8, 7}, sb.data());
        assertArrayEquals(new long[]{4, 5}, trip(LodPackets.BiomeWant.CODEC, new LodPackets.BiomeWant("d", new long[]{4, 5})).regions());
        var bg = trip(LodPackets.BiomeGrid.CODEC, new LodPackets.BiomeGrid("d", 1, -1, List.of("minecraft:plains"), new byte[256]));
        assertEquals(List.of("minecraft:plains"), bg.palette());
    }

    @Test
    void everyPayloadIsUnderTheIrohNamespace() throws Exception {
        for (Class<?> c : LodPackets.class.getDeclaredClasses()) {
            try {
                Object type = c.getField("TYPE").get(null);
                String id = ((net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<?>) type).id().toString();
                assertTrue(id.startsWith("iroh_lod:"), id);
            } catch (NoSuchFieldException none) {
                // records without a type (FarPlayer, Landmark) are plain data
            }
        }
    }
}
