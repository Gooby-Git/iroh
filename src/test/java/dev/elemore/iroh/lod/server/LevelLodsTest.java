// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.nat.LodNativeLoader;
import dev.elemore.iroh.lod.store.LodStore;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Per-dimension ingest + cascade (VL-3) without a Minecraft server: far more chunks than the store's write-back limit go
 * in, and every level-0 section that was written must have its whole parent chain up to level 4 afterwards (the store's own
 * limit flush remembers its keys and the next flushHeld returns them: RQ-VL3-a, no workaround in LevelLods any more).
 */
class LevelLodsTest {
    @TempDir
    Path dir;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockIds.reset();
    }

    @SuppressWarnings("unchecked")
    private void run(boolean nativeStore) throws Exception {
        if (nativeStore) assumeTrue(LodNativeLoader.load(), "native backend not built");
        PalettedContainer<BlockState> stone = ChunkCaptureParityTest.container();
        for (int i = 0; i < 4096; i++) stone.set(i & 15, i >> 8, i >> 4 & 15, Blocks.STONE.defaultBlockState());
        BlockIds.classifyPalette(stone);
        byte[] sky = new byte[2048];
        java.util.Arrays.fill(sky, (byte) 0xFF);
        int side = 44; // 1936 chunks -> 484 level-0 sections of one 32-block column each
        try (LodStore store = ChunkCaptureParityTest.store(dir.resolve(nativeStore ? "n" : "j"), nativeStore)) {
            LevelLods lods = new LevelLods(store);
            for (int cx = 0; cx < side; cx++)
                for (int cz = 0; cz < side; cz++) {
                    PalettedContainer<BlockState>[] st = new PalettedContainer[2];
                    st[0] = stone;
                    lods.ingest(new ChunkSnapshot(cx, cz, st, new int[2][], new byte[][]{sky, sky}, new byte[2][], true));
                }
            lods.cascade(true);
            assertEquals(0, store.heldCount());
            int sections = 0;
            for (int x = 0; x < side / 2; x++)
                for (int z = 0; z < side / 2; z++) {
                    SectionKey k = new SectionKey(0, x, 0, z);
                    assertTrue(store.has(k), "level 0 " + k);
                    sections++;
                    for (int l = 0; l < Section.MAX_LEVEL; l++) {
                        k = k.parent();
                        assertTrue(store.has(k), "parent chain reaches level " + (l + 1) + " from (" + x + "," + z + ")");
                    }
                }
            assertEquals((side / 2) * (side / 2), sections);
            assertTrue(lods.rebuilt >= 1);
            assertEquals(side * side, lods.ingested);
        }
    }

    @Test
    void nativeStoreKeepsEveryParent() throws Exception {
        run(true);
    }

    @Test
    void javaStoreKeepsEveryParent() throws Exception {
        run(false);
    }
}
