// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.nat.LodNativeLoader;
import dev.elemore.iroh.lod.store.ChunkBuffer;
import dev.elemore.iroh.lod.store.LodStore;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Card VL-3 ingest parity: Vista's Java ingest (per-cell {@code BlockIds.block}, {@code Ingest.fill} into 32-wide level-0
 * sections, reproduced here as the oracle) against the new path, {@code ChunkSnapshot.fill} -> {@code ChunkBuffer} ->
 * {@code LodStore.ingestChunk} -> {@code flushHeld}, on the native store and on the Java fallback store. Real
 * {@code PalettedContainer<BlockState>} fixtures (Minecraft bootstrapped, no world): identical cells and hashes for every section.
 */
class ChunkCaptureParityTest {
    @TempDir
    Path dir;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockIds.reset();
        COMMON = new BlockState[]{
                Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), Blocks.SHORT_GRASS.defaultBlockState(), Blocks.OAK_LOG.defaultBlockState(),
                Blocks.GLOWSTONE.defaultBlockState(), Blocks.LAVA.defaultBlockState(), Blocks.SAND.defaultBlockState(),
                Blocks.OAK_LEAVES.defaultBlockState(), Blocks.GLASS.defaultBlockState(), Blocks.TORCH.defaultBlockState(),
                Blocks.BARRIER.defaultBlockState(), Blocks.SNOW.defaultBlockState()};
    }

    static LodStore store(Path root, boolean nativeStore) throws Exception {
        String old = System.getProperty("iroh.lod.nativeStore");
        System.setProperty("iroh.lod.nativeStore", Boolean.toString(nativeStore));
        try {
            LodStore st = new LodStore(root);
            assertEquals(nativeStore, st.isNative());
            return st;
        } finally {
            if (old == null) System.clearProperty("iroh.lod.nativeStore");
            else System.setProperty("iroh.lod.nativeStore", old);
        }
    }

    static PalettedContainer<BlockState> container() {
        return new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
    }

    /** Set after the bootstrap (touching a Block before it fails the registry check). */
    static BlockState[] COMMON;

    /** 8 sections (128 blocks): terrain, a 4096-distinct-state stress section, air with light, open sky, and null light arrays. */
    static ChunkSnapshot chunk(Random r, int cx, int cz, boolean hasSky) {
        int n = 8;
        @SuppressWarnings("unchecked")
        PalettedContainer<BlockState>[] states = new PalettedContainer[n];
        int[][] biomes = new int[n][];
        byte[][] sky = new byte[n][], light = new byte[n][];
        for (int s = 0; s < n; s++) {
            if (s <= 2) {
                PalettedContainer<BlockState> c = container();
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++) {
                            int h = 6 + (int) (4 * Math.sin(x * 0.4 + cx) + 3 * Math.cos(z * 0.3 + cz));
                            int yy = s * 16 + y;
                            BlockState st = yy > 28 ? Blocks.AIR.defaultBlockState() : yy > h + 3 ? (r.nextInt(4) == 0 ? COMMON[3] : Blocks.AIR.defaultBlockState())
                                    : COMMON[Math.min(COMMON.length - 1, yy < h - 3 ? 0 : yy < h ? 1 : yy == h ? 2 : r.nextInt(COMMON.length))];
                            c.set(x, y, z, st);
                        }
                states[s] = c;
                biomes[s] = new int[64];
                for (int i = 0; i < 64; i++) biomes[s][i] = r.nextInt(5);
                if (s != 2) { // section 2 keeps null light arrays (sky/light missing)
                    sky[s] = new byte[2048];
                    light[s] = new byte[2048];
                    r.nextBytes(sky[s]);
                    r.nextBytes(light[s]);
                }
            } else if (s == 3) { // every cell a different state: a 4096-entry palette
                PalettedContainer<BlockState> c = container();
                for (int i = 0; i < 4096; i++) c.set(i & 15, i >> 8, i >> 4 & 15, Block.BLOCK_STATE_REGISTRY.byId(1 + i));
                states[s] = c;
                sky[s] = new byte[2048];
                java.util.Arrays.fill(sky[s], (byte) 0x77);
            } else if (s == 4) { // air holding a lit torch's light: not empty
                sky[s] = new byte[2048];
                light[s] = new byte[2048];
                java.util.Arrays.fill(sky[s], (byte) 0xFF);
                light[s][r.nextInt(2048)] = 0x4C;
            } else { // open sky
                sky[s] = new byte[2048];
                java.util.Arrays.fill(sky[s], (byte) 0xFF);
                if (s == 7) biomes[s] = new int[64];
            }
        }
        return new ChunkSnapshot(cx, cz, states, biomes, sky, light, hasSky);
    }

    /** Vista's Ingest.apply + WriteBack.edit, as it was in the Vista mod (the oracle). */
    static void referenceIngest(ChunkSnapshot snap, BlockIds ids, Map<SectionKey, int[]> out) {
        int openSky = snap.hasSky() ? 15 : 0;
        int sx = snap.cx() >> 1, sz = snap.cz() >> 1, qx = (snap.cx() & 1) * 16, qz = (snap.cz() & 1) * 16;
        int n = snap.states().length;
        IdentityHashMap<BlockState, Integer> local = new IdentityHashMap<>();
        for (int sy = 0; sy * 2 < n && sy < 32; sy++) {
            int lo = sy * 2, hi = Math.min(lo + 1, n - 1);
            boolean empty = allOpenAir(snap, lo, openSky) && (hi == lo || allOpenAir(snap, hi, openSky));
            SectionKey key = new SectionKey(0, sx, sy, sz);
            int[] cells = out.get(key);
            if (cells == null) {
                if (empty) continue;
                cells = Section.filled(Cell.of(0, openSky, 0, 0));
                out.put(key, cells);
            }
            fill(snap, lo, 0, cells, qx, qz, ids, local, openSky);
            if (hi != lo) fill(snap, hi, 16, cells, qx, qz, ids, local, openSky);
        }
    }

    static boolean allOpenAir(ChunkSnapshot snap, int i, int openSky) {
        if (snap.states()[i] != null) return false;
        byte[] sky = snap.sky()[i], light = snap.light()[i];
        if (light != null) for (byte b : light) if (b != 0) return false;
        if (sky == null) return openSky == 15;
        for (byte b : sky) if (b != (byte) 0xFF) return false;
        return true;
    }

    static void fill(ChunkSnapshot snap, int i, int yOff, int[] cells, int qx, int qz, BlockIds ids, IdentityHashMap<BlockState, Integer> local, int openSky) {
        PalettedContainer<BlockState> states = snap.states()[i];
        int[] biomes = snap.biomes()[i];
        byte[] sky = snap.sky()[i], light = snap.light()[i];
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++) {
                    int n = y << 8 | z << 4 | x;
                    int s = sky == null ? openSky : sky[n >> 1] >> ((n & 1) << 2) & 15;
                    int b = light == null ? 0 : light[n >> 1] >> ((n & 1) << 2) & 15;
                    int block = 0;
                    int biome = biomes == null ? 0 : biomes[(y >> 2) << 4 | (z >> 2) << 2 | (x >> 2)];
                    if (states != null) {
                        BlockState state = states.get(x, y, z);
                        Integer id = local.get(state);
                        if (id == null) local.put(state, id = ids.block(state));
                        block = id;
                    }
                    cells[Section.index(qx + x, yOff + y, qz + z)] = Cell.of(block, s, b, biome);
                }
    }

    /** Registers every fixture state in the same order in a store's table, so block ids agree across stores. */
    static BlockIds primed(LodStore st, List<ChunkSnapshot> chunks) {
        BlockIds ids = new BlockIds(st.blocks, st.biomes);
        IdentityHashMap<BlockState, Boolean> seen = new IdentityHashMap<>();
        for (ChunkSnapshot c : chunks)
            for (PalettedContainer<BlockState> pc : c.states())
                if (pc != null) {
                    List<BlockState> all = new ArrayList<>();
                    pc.getAll(all::add);
                    for (BlockState s : all) if (seen.put(s, true) == null) { BlockIds.classifyState(s); ids.block(s); }
                }
        return ids;
    }

    private void parity(boolean nativeStore, boolean hasSky) throws Exception {
        Random r = new Random(42);
        int[][] at = {{0, 0}, {1, 0}, {0, 1}, {1, 1}, {-1, -1}, {-2, 5}, {7, -3}};
        List<ChunkSnapshot> chunks = new ArrayList<>();
        for (int[] p : at) chunks.add(chunk(r, p[0], p[1], hasSky));
        // the same chunk again, edited: a re-capture must overwrite its quadrant only
        chunks.add(chunk(r, 1, 0, hasSky));
        String tag = (nativeStore ? "n" : "j") + (hasSky ? "s" : "d");
        try (LodStore ref = store(dir.resolve("ref" + tag), false); LodStore test = store(dir.resolve("new" + tag), nativeStore)) {
            BlockIds refIds = primed(ref, chunks), newIds = primed(test, chunks);
            Map<SectionKey, int[]> expected = new HashMap<>();
            for (ChunkSnapshot c : chunks) referenceIngest(c, refIds, expected);
            for (var e : expected.entrySet()) ref.put(e.getKey(), e.getValue());
            ChunkBuffer buf = new ChunkBuffer(8);
            for (ChunkSnapshot c : chunks) {
                c.fill(buf, newIds);
                test.ingestChunk(c.cx(), c.cz(), c.hasSky(), buf);
            }
            List<SectionKey> changed = test.flushHeld(true);
            assertEquals(expected.size(), changed.size(), "every written level-0 section is reported changed (the cascade marks parents from this)");
            assertEquals(0, test.heldCount());
            for (ChunkSnapshot c : chunks) {
                assertTrue(test.hasChunk(c.cx(), c.cz()), "chunk marked ingested " + c.cx() + "," + c.cz());
            }
            int compared = 0;
            for (var e : expected.entrySet()) {
                SectionKey k = e.getKey();
                int[] got = test.get(k), want = ref.get(k);
                assertNotNull(got, "section present " + k);
                assertArrayEquals(want, got, "cells of " + k + " (" + tag + ")");
                assertEquals(ref.hash(k), test.hash(k), "hash of " + k);
                compared++;
            }
            for (int x = -2; x <= 4; x++)
                for (int z = -3; z <= 4; z++)
                    for (int y = 0; y < 8; y++) {
                        SectionKey k = new SectionKey(0, x, y, z);
                        assertEquals(expected.containsKey(k), test.has(k), "presence of " + k);
                    }
            assertTrue(compared >= 7, "fixtures produced sections: " + compared);
        }
    }

    @Test
    void nativeStoreMatchesVistaIngest() throws Exception {
        boolean ok = LodNativeLoader.load();
        if (!ok && Boolean.getBoolean("iroh.lod.nativeRequired")) fail("native backend required: " + LodNativeLoader.unavailableReason());
        assumeTrue(ok, "native backend not built: " + LodNativeLoader.unavailableReason());
        parity(true, true);
        parity(true, false);
    }

    @Test
    void javaStoreMatchesVistaIngest() throws Exception {
        parity(false, true);
        parity(false, false);
    }

    @Test
    void blockClassification() {
        assertEquals(BlockClass.AIR, BlockIds.classify(Blocks.AIR.defaultBlockState()));
        assertEquals(BlockClass.AIR, BlockIds.classify(Blocks.BARRIER.defaultBlockState())); // invisible, no fluid
        assertEquals(BlockClass.FLUID, BlockIds.classify(Blocks.WATER.defaultBlockState()));
        assertEquals(BlockClass.FLUID, BlockIds.classify(Blocks.LAVA.defaultBlockState()));
        assertEquals(BlockClass.SOLID, BlockIds.classify(Blocks.STONE.defaultBlockState()));
        assertEquals(BlockClass.DECOR, BlockIds.classify(Blocks.SHORT_GRASS.defaultBlockState()));
        assertEquals(BlockClass.DECOR, BlockIds.classify(Blocks.TORCH.defaultBlockState()));
        assertEquals(BlockClass.SOLID, BlockIds.classify(Blocks.SNOW.defaultBlockState()));
    }
}
