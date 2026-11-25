// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.store.ChunkBuffer;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.IdentityHashMap;

/**
 * What ingest needs from one chunk, copied on the server thread so the worker never touches live chunk data.
 * Per 16-block section: the block palette container (copied, cheap), biome ids (64 per section, resolved now),
 * and copies of the sky and block light nibble arrays ({@code null} when the light engine has none).
 * {@link #fill} turns that into the one-chunk hand-over buffer of the native store (palette ids + indices, nibbles,
 * biomes); the cell packing, hashing, normalising, Deflate and write run in Rust from there.
 */
public record ChunkSnapshot(int cx, int cz, PalettedContainer<BlockState>[] states, int[][] biomes, byte[][] sky, byte[][] light,
                            boolean hasSky) {

    /** Server thread only (classifies unseen block states, which can run a mod's collision code). */
    @SuppressWarnings("unchecked")
    public static ChunkSnapshot capture(net.minecraft.world.level.Level level, net.minecraft.world.level.chunk.ChunkAccess chunk, BlockIds ids) {
        LevelChunkSection[] sections = chunk.getSections();
        int n = sections.length;
        PalettedContainer<BlockState>[] states = new PalettedContainer[n];
        int[][] biomes = new int[n][];
        byte[][] sky = new byte[n][], light = new byte[n][];
        var skyLayer = level.getLightEngine().getLayerListener(LightLayer.SKY);
        var blockLayer = level.getLightEngine().getLayerListener(LightLayer.BLOCK);
        int minSection = chunk.getMinSection();
        for (int i = 0; i < n; i++) {
            LevelChunkSection s = sections[i];
            SectionPos pos = SectionPos.of(chunk.getPos().x, minSection + i, chunk.getPos().z);
            sky[i] = copy(skyLayer.getDataLayerData(pos));
            light[i] = copy(blockLayer.getDataLayerData(pos));
            if (s == null) continue;
            biomes[i] = biomeIds(s, ids);
            if (!s.hasOnlyAir()) {
                states[i] = s.getStates().copy();
                BlockIds.classifyPalette(states[i]);
            }
        }
        return new ChunkSnapshot(chunk.getPos().x, chunk.getPos().z, states, biomes, sky, light, level.dimensionType().hasSkyLight());
    }

    static int[] biomeIds(LevelChunkSection s, BlockIds ids) {
        int[] out = new int[64];
        for (int y = 0; y < 4; y++)
            for (int z = 0; z < 4; z++)
                for (int x = 0; x < 4; x++) {
                    Holder<Biome> b = s.getNoiseBiome(x, y, z);
                    out[y << 4 | z << 2 | x] = ids.biome(b);
                }
        return out;
    }

    private static byte[] copy(DataLayer layer) {
        return layer == null ? null : layer.copy().getData();
    }

    /**
     * Worker thread: this snapshot as the native hand-over buffer, one block per 16-tall section from the dimension's
     * bottom. A section without blocks part is air; palette entries are LOD block ids (several states may share one id,
     * which the format allows).
     */
    public ChunkBuffer fill(ChunkBuffer out, BlockIds ids) {
        out.clear();
        IdentityHashMap<BlockState, Short> local = new IdentityHashMap<>();
        byte[] biomeBytes = new byte[64];
        int[] palette = new int[4096];
        short[] index = new short[4096];
        for (int i = 0; i < states.length; i++) {
            PalettedContainer<BlockState> st = states[i];
            int[] pal = null;
            short[] idx = null;
            if (st != null) {
                local.clear();
                int n = 0;
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++) {
                            BlockState state = st.get(x, y, z);
                            Short at = local.get(state);
                            if (at == null) {
                                at = (short) n;
                                palette[n++] = ids.block(state);
                                local.put(state, at);
                            }
                            index[y << 8 | z << 4 | x] = at;
                        }
                pal = java.util.Arrays.copyOf(palette, n);
                idx = index;
            }
            byte[] bio = null;
            if (biomes[i] != null) {
                for (int b = 0; b < 64; b++) biomeBytes[b] = (byte) biomes[i][b];
                bio = biomeBytes;
            }
            out.addSection(pal, idx, sky[i], light[i], bio);
        }
        return out;
    }
}
