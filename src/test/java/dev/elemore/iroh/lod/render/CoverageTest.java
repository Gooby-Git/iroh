// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Card VL-7.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.apiimpl.Sections;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VL-7: the hand-off. {@link Coverage} against Vista's own Coverage ({@link VistaCoverageRef}, the oracle) on long random event
 * streams, the fade timing (start, end, reset, no fade at 0 ms, clock wrap), the GPU mirror a frame-limited drain leaves
 * (no section is ever uncovered while built), and the direct call from Iroh's section intake ({@link Sections}). The pixel
 * replay (0 sky where terrain must show) is lodFrameTest.
 */
class CoverageTest {
    static final int MIN = -4;

    /** What the GPU holds: the mask words and fade words after the scatter of the pairs the driver took. */
    static final class Mirror {
        final int[] mask = new int[Coverage.MASK_WORDS];
        final short[] fade = new short[Coverage.SIZE * Coverage.SIZE * 64];

        void drain(Coverage c, int perFrame) {
            int[] m = c.takeMaskPairs(perFrame);
            for (int i = 0; i < m.length; i += 2) mask[m[i]] = m[i + 1];
            int[] f = c.takeFadePairs(perFrame);
            for (int i = 0; i < f.length; i += 2) {
                fade[2 * f[i]] = (short) f[i + 1];
                fade[2 * f[i] + 1] = (short) (f[i + 1] >>> 16);
            }
        }
    }

    @Test
    void randomStreamsEqualVistasCoverage() {
        for (int seed = 0; seed < 6; seed++) {
            Random rnd = new Random(seed);
            int tm = new int[]{0, 100, 400, 1500, 400, 50}[seed];
            Coverage c = new Coverage(MIN, tm);
            VistaCoverageRef r = new VistaCoverageRef(MIN, tm);
            long now = 70_000 + seed * 9_000;
            for (int i = 0; i < 40_000; i++) {
                int cx = rnd.nextInt(40) - 20 + (i > 20_000 ? 300 : 0), cz = rnd.nextInt(40) - 20, sy = MIN + rnd.nextInt(26) - 1;
                switch (rnd.nextInt(10)) {
                    case 0, 1, 2, 3, 4 -> { c.section(cx, sy, cz, true, now); r.section(cx, sy, cz, true, now); }
                    case 5, 6 -> { c.section(cx, sy, cz, false, now); r.section(cx, sy, cz, false, now); }
                    case 7 -> { c.column(cx, cz, false, y -> false); r.column(cx, cz, false, y -> false); }
                    case 8 -> { int k = rnd.nextInt(5); c.column(cx, cz, true, y -> y % 5 == k); r.column(cx, cz, true, y -> y % 5 == k); }
                    default -> { now += rnd.nextInt(80); c.promote(now); r.promote(now); }
                }
                if (i % 997 == 0) {
                    assertArrayEquals(r.maskWords(), c.maskWords(), "mask, seed " + seed + " step " + i);
                    assertEquals(r.fading(), c.fading());
                    assertEquals(r.pendingWrites(), c.pendingWrites());
                    assertArrayEquals(r.takeMaskPairs(500), c.takeMaskPairs(500));
                    assertArrayEquals(r.takeFadePairs(500), c.takeFadePairs(500));
                }
            }
            for (int cz = -20; cz < 20; cz++)
                for (int cx = -20; cx < 340; cx++)
                    for (int sy = MIN - 1; sy < MIN + 25; sy++) {
                        assertEquals(r.isBuilt(cx, sy, cz), c.isBuilt(cx, sy, cz));
                        assertEquals(r.fadeAt(cx, sy, cz), c.fadeAt(cx, sy, cz));
                    }
        }
    }

    @Test
    void fadeStartsAtBuildEndsAtTransitionAndResetClearsAtOnce() {
        Coverage c = new Coverage(MIN, 400);
        long t = 123_456;
        c.section(3, 0, -2, true, t);
        assertTrue(c.isBuilt(3, 0, -2));
        assertEquals((short) (t & 0xFFFF), c.fadeAt(3, 0, -2));
        assertEquals(1, c.fading());
        c.promote(t + 399);
        assertEquals((short) (t & 0xFFFF), c.fadeAt(3, 0, -2), "still fading 1 ms before the end");
        c.promote(t + 400);
        assertEquals(0, c.fadeAt(3, 0, -2));
        assertEquals(0, c.fading());
        assertTrue(c.isBuilt(3, 0, -2), "the mask stays set after the fade");
        // a rebuild of a built section is not a new hand-over
        c.section(3, 0, -2, true, t + 1000);
        assertEquals(0, c.fadeAt(3, 0, -2));
        // reset mid-fade: the LOD is back at once, the stamp gone
        c.section(5, 1, 5, true, t + 2000);
        c.section(5, 1, 5, false, t + 2100);
        assertFalse(c.isBuilt(5, 1, 5));
        assertEquals(0, c.fadeAt(5, 1, 5));
        assertEquals(0, c.fading());
    }

    @Test
    void noFadeWithoutTransitionAndTheStampIsNeverZero() {
        Coverage c = new Coverage(MIN, 0);
        c.section(0, 0, 0, true, 5000);
        assertTrue(c.isBuilt(0, 0, 0));
        assertEquals(0, c.fadeAt(0, 0, 0));
        assertEquals(0, c.fading());
        Coverage d = new Coverage(MIN, 400);
        d.section(0, 0, 0, true, 65_536 * 3); // clock 0 on the wrap
        assertEquals(1, d.fadeAt(0, 0, 0));
        assertEquals(1, Coverage.clock(1) & 0xFFFF);
        // transitionMs follows the config live: a longer fade for the next section only
        d.transitionMs = 1500;
        d.section(1, 0, 0, true, 1000);
        d.promote(1400);
        assertNotEquals(0, d.fadeAt(1, 0, 0));
        d.promote(2500);
        assertEquals(0, d.fadeAt(1, 0, 0));
    }

    @Test
    void sectionsOutsideTheMaskHeightAreIgnored() {
        Coverage c = new Coverage(MIN, 400);
        c.section(0, MIN - 1, 0, true, 1);
        c.section(0, MIN + 64, 0, true, 1);
        assertEquals(0, c.pendingWrites());
        assertFalse(c.isBuilt(0, MIN - 1, 0));
    }

    /**
     * The hand-off does not depend on WHEN a frame draws a built section, only on built/reset events and the per-frame drain:
     * events delivered as they happen, batched to frame ends, or with the intake lagging a frame (what the async visibility
     * graph / the arena / indirect drawing change) end in the same mask, and a section built stays covered through a
     * reset-and-rebuild in one frame. The drain limit only delays, never loses, a write.
     */
    @Test
    void deliveryTimingVariantsConverge() {
        for (int lag = 0; lag <= 2; lag++) {
            for (int perFrame : new int[]{16384, 40}) {
                Random rnd = new Random(7);
                Coverage c = new Coverage(MIN, 100);
                Mirror m = new Mirror();
                java.util.ArrayDeque<int[][]> pipe = new java.util.ArrayDeque<>();
                long now = 10_000;
                for (int f = 0; f < 300; f++) {
                    now += 16;
                    int[][] ev = new int[6][];
                    for (int i = 0; i < ev.length; i++) ev[i] = new int[]{rnd.nextInt(30), MIN + rnd.nextInt(10), rnd.nextInt(30), rnd.nextInt(4) == 0 ? 0 : 1};
                    pipe.addLast(ev);
                    if (pipe.size() > lag) for (int[] e : pipe.removeFirst()) c.section(e[0], e[1], e[2], e[3] == 1, now);
                    c.promote(now);
                    m.drain(c, perFrame);
                }
                while (!pipe.isEmpty()) for (int[] e : pipe.removeFirst()) c.section(e[0], e[1], e[2], e[3] == 1, now);
                for (int i = 0; i < 100_000 && c.pendingWrites() > 0; i++) m.drain(c, perFrame);
                c.promote(now + 1000);
                for (int i = 0; i < 100_000 && c.pendingWrites() > 0; i++) m.drain(c, perFrame);
                assertArrayEquals(c.maskWords(), m.mask, "GPU mask == CPU mask, lag " + lag + " drain " + perFrame);
                for (int cz = 0; cz < 30; cz++)
                    for (int cx = 0; cx < 30; cx++)
                        for (int sy = MIN; sy < MIN + 10; sy++)
                            assertEquals(c.fadeAt(cx, sy, cz), m.fade[((sy - MIN) * 256 + cz) * 256 + cx], "GPU fade, lag " + lag);
                assertEquals(0, c.fading());
            }
        }
        // the final state of the same event list does not depend on the lag at all
        long[] ends = new long[3];
        for (int lag = 0; lag <= 2; lag++) {
            Random rnd = new Random(11);
            Coverage c = new Coverage(MIN, 0);
            java.util.ArrayDeque<int[]> q = new java.util.ArrayDeque<>();
            for (int i = 0; i < 5000; i++) {
                q.addLast(new int[]{rnd.nextInt(20), MIN + rnd.nextInt(8), rnd.nextInt(20), rnd.nextInt(3) == 0 ? 0 : 1});
                if (q.size() > lag * 7) { int[] e = q.removeFirst(); c.section(e[0], e[1], e[2], e[3] == 1, 0); }
            }
            for (int[] e : q) c.section(e[0], e[1], e[2], e[3] == 1, 0);
            ends[lag] = Arrays.hashCode(c.maskWords());
        }
        assertEquals(ends[0], ends[1]);
        assertEquals(ends[0], ends[2]);
    }

    @Test
    void resetAndRebuildInOneFrameNeverUncovers() {
        Coverage c = new Coverage(MIN, 0);
        Mirror m = new Mirror();
        c.section(2, 0, 2, true, 1);
        m.drain(c, 100);
        c.section(2, 0, 2, false, 2);
        c.section(2, 0, 2, true, 2); // same frame: the intake saw reset then built
        m.drain(c, 100);
        assertTrue((m.mask[2 * (2 * 256 + 2)] >>> (0 - MIN) & 1) != 0);
    }

    /** Iroh's section intake calls the hand-off directly; with it set the listener gate is open, unset it is closed again. */
    @Test
    void sectionIntakeCallIsDirectAndGated() {
        assertNull(Sections.lodCoverage);
        assertFalse(Sections.any());
        Coverage c = new Coverage(MIN, 400);
        Sections.lodCoverage = c;
        try {
            assertTrue(Sections.any());
            Sections.built(4, 1, 7, false);
            assertTrue(c.isBuilt(4, 1, 7));
            assertEquals(1, c.fading());
            Sections.built(4, 2, 7, true); // an empty section counts
            assertTrue(c.isBuilt(4, 2, 7));
            Sections.reset(4, 1, 7);
            assertFalse(c.isBuilt(4, 1, 7));
            assertTrue(c.isBuilt(4, 2, 7));
        } finally {
            Sections.lodCoverage = null;
        }
        assertFalse(Sections.any());
    }
}
