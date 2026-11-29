// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors (card VL-8).

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** VL-8: the spyglass zoom stages (Residency's cone plan + Zoom's stage pick) and landmark squares. No GPU, no world. */
class ZoomTest {
    static final float HALF = 0.35f;

    @Test
    void stagesAndZoomFactor() {
        assertArrayEquals(new int[0], Residency.stagesFor(1.0));
        assertArrayEquals(new int[0], Residency.stagesFor(1.9));
        assertArrayEquals(new int[]{2}, Residency.stagesFor(2.0));
        assertArrayEquals(new int[]{2, 4}, Residency.stagesFor(5));
        assertArrayEquals(new int[]{2, 4, 8, 16}, Residency.stagesFor(100));
        double base = Math.toRadians(70);
        float m11 = (float) (1 / Math.tan(Math.toRadians(70) / 2));
        assertEquals(1.0, Zoom.zoomOf(m11, base), 1e-4, "no zoom at the FOV setting");
        float spy = (float) (1 / Math.tan(Math.toRadians(30) / 2));
        double z = Zoom.zoomOf(spy, base);
        assertEquals(Math.tan(Math.toRadians(35)) / Math.tan(Math.toRadians(15)), z, 1e-3);
        assertTrue(z >= Residency.ZOOM_MIN);
        assertEquals(1.0, Zoom.zoomOf(m11 * 0.5f, base), 0, "a wider view than the setting never counts as zoom");
    }

    private static Residency.ZoomPlan plan(boolean[] missing, List<List<SectionKey>> keys) {
        return new Residency.ZoomPlan(1, 0, 0, HALF, new int[]{2, 4}, keys, missing);
    }

    @Test
    void stagePickFollowsMeshedSectionsAndTheCone(@TempDir Path dir) throws Exception {
        try (LodStore store = new LodStore(dir)) {
            Residency res = new Residency(store, new ResidencySlices(ByteBuffer.allocateDirect(1 << 20)), java.util.concurrent.ConcurrentHashMap.newKeySet());
            Levels lv = Levels.of(4096, 192, 128, 0);
            SectionKey a = new SectionKey(0, 8, 4, 0), b = new SectionKey(0, 12, 4, 0);
            Set<SectionKey> meshed = new HashSet<>();
            res.zoomPlan = plan(new boolean[2], List.of(List.of(a), List.of(a, b)));
            Zoom z = new Zoom();
            float diag = 0.1f;
            // not zoomed enough: the ordinary windows, whatever the plan says
            assertSame(lv, z.levels(lv, res, 1.2, diag, 1, 0, 0, 70, -64, meshed::contains));
            assertEquals(1, z.stage());
            // zoom 5, nothing meshed yet: ordinary windows (never a hole)
            Levels got = z.levels(lv, res, 5, diag, 1, 0, 0, 70, -64, meshed::contains);
            assertSame(lv, got);
            meshed.add(a);
            for (int i = 0; i < 3; i++) z.levels(lv, res, 5, diag, 1, 0, 0, 70, -64, meshed::contains); // the pick re-runs every third frame
            assertEquals(2, z.stage(), "stage 2 once its sections are in");
            meshed.add(b);
            for (int i = 0; i < 3; i++) got = z.levels(lv, res, 5, diag, 1, 0, 0, 70, -64, meshed::contains);
            assertEquals(4, z.stage());
            assertTrue(got.same(lv.zoomed(4)));
            assertTrue(got.loadTo(0) > lv.loadTo(0) * 1.5, "level 0 reaches farther");
            // zoom 3: stage 4 is not asked for even though its sections are in
            for (int i = 0; i < 3; i++) z.levels(lv, res, 3, diag, 1, 0, 0, 70, -64, meshed::contains);
            assertEquals(2, z.stage());
            // turned out of the loaded cone: ordinary windows at once
            Levels turned = z.levels(lv, res, 5, diag, 0, 0, 1, 70, -64, meshed::contains);
            assertSame(lv, turned);
            assertEquals(1, z.stage());
            // a stage that "misses" finer data stops the climb there
            res.zoomPlan = plan(new boolean[]{false, true}, List.of(List.of(a), List.of(a, b)));
            for (int i = 0; i < 3; i++) z.levels(lv, res, 5, diag, 1, 0, 0, 70, -64, meshed::contains);
            assertEquals(2, z.stage());
            // the planner is told the view
            assertEquals(5, res.zoom, 0);
            assertEquals(HALF * 0 + diag * 2 + 0.01f, res.coneHalf, 1e-6);
            res.stop();
        }
    }

    static int[] solid(int block) {
        return Section.filled(Cell.of(block, 15, 0, 0));
    }

    @Test
    void planLoadsTheMagnifiedWindowsInsideTheConeOnly(@TempDir Path dir) throws Exception {
        try (LodStore store = new LodStore(dir)) {
            int stone = store.blocks.idOf("minecraft:stone", BlockClass.SOLID);
            // level 0 sections along +x at y 64..96 (index 4 with minY -64): 8 and 12 are past the unzoomed detail window (128 + margin)
            SectionKey near = new SectionKey(0, 0, 4, 0), ahead = new SectionKey(0, 12, 4, 0), behind = new SectionKey(0, -12, 4, 0),
                    aside = new SectionKey(0, 0, 4, 12);
            for (SectionKey k : List.of(near, ahead, behind, aside)) store.put(k, solid(stone));
            // LOD-GAPS: level 1 over them too, as a real store has (else the planner's fallback loads the level-0 ones there)
            for (SectionKey k : List.of(ahead, behind, aside)) store.put(k.parent(), solid(stone));
            ResidencySlices sl = new ResidencySlices(ByteBuffer.allocateDirect(64 << 20));
            Residency res = new Residency(store, sl, java.util.concurrent.ConcurrentHashMap.newKeySet());
            res.camX = 16;
            res.camZ = 16;
            Levels lv = Levels.of(4096, 192, 128, 0);
            res.levels = lv;
            res.plan(lv);
            assertTrue(res.known.contains(near));
            assertFalse(res.known.contains(ahead), "unzoomed: past the level-0 window");
            assertNull(res.zoomPlan);

            res.zoom = 4;
            res.camY = 70;
            res.minY = -64;
            res.fwdX = 1;
            res.fwdY = 0;
            res.fwdZ = 0;
            res.coneHalf = 0.4f;
            res.plan(lv);
            assertTrue(res.known.contains(ahead), "zoomed 4x: the section ahead is loaded");
            assertFalse(res.known.contains(behind), "outside the cone: not loaded");
            assertFalse(res.known.contains(aside), "outside the cone: not loaded");
            Residency.ZoomPlan p = res.zoomPlan;
            assertNotNull(p);
            assertArrayEquals(new int[]{2, 4}, p.stages());
            assertTrue(p.keys().get(1).contains(ahead), "stage 4 needs it");
            // a zoom section the budget refused: no more zoom sections, the stage is undrawn
            res.zoomBudgetFull = true;
            res.known.remove(ahead);
            res.plan(lv);
            assertFalse(res.known.contains(ahead));
            assertTrue(res.zoomPlan.missing()[1], "zoomed stage with a section the budget refused");
            // zoom ends: the budget flag resets and the zoom plan goes
            res.zoom = 1;
            res.plan(lv);
            assertFalse(res.zoomBudgetFull);
            assertNull(res.zoomPlan);
            res.stop();
        }
    }

    @Test
    void pinsPassTheSquaresAndTheLimit() {
        List<dev.elemore.iroh.lod.net.LodPackets.Landmark> l = new ArrayList<>();
        for (int i = 0; i < 20; i++) l.add(new dev.elemore.iroh.lod.net.LodPackets.Landmark("L" + i, i * 100, -i * 100, 50));
        List<int[]> sq = LodPins.squares(l);
        assertEquals(LodPins.MAX, sq.size());
        assertArrayEquals(new int[]{50, -150, 150, -50}, sq.get(1));
        LodPins.setRemote(l);
        assertEquals(LodPins.MAX, LodPins.remote().size());
        LodPins.clearRemote();
        assertTrue(LodPins.remote().isEmpty());
    }
}
