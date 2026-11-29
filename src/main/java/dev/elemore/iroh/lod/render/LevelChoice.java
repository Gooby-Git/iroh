// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.Levels;

/**
 * LOD-GAPS: which level draws a point, the CPU twin of coverage.glsl {@code lodIdeal} / {@code lodChoose} and of the
 * fallback part of cull.comp. Keep the two in step line by line (LodGapsTest checks this twin; the GPU harnesses run the
 * shaders). The windows pick an ideal level per point (with the crossfade dither {@code n}); when that level's column is
 * not complete ({@link LodColumns}), the nearest level whose column is complete draws there instead, then the nearest
 * partial one, so a missing or still-loading column never leaves a hole while any level has terrain there. Exactly one
 * level keeps each fragment, so nothing is drawn twice.
 */
public final class LevelChoice {
    /** Column state lookup (level, column x, column z) -> {@link LodColumns#NONE} / PARTIAL / COMPLETE. */
    public interface States {
        int state(int level, int x, int z);
    }

    private LevelChoice() {}

    /** lod.fsh before LOD-GAPS, as one number: the level the windows (and landmark squares) give point distance d. */
    public static int ideal(Levels lv, double d, float n, boolean pin) {
        int ideal = 0;
        float band = lv.band();
        for (int i = 0; i + 1 < lv.count(); i++) {
            float f = (float) Math.max(0, Math.min(1, (d - (lv.end()[i] - band * 0.5f)) / band));
            if (n < f) ideal = i + 1;
        }
        return pin && ideal > 2 ? 2 : ideal;
    }

    /** The level that draws block column (wx, wz) at distance d (lodChoose). */
    public static int choose(Levels lv, double d, float n, boolean pin, int wx, int wz, States st, boolean fallback) {
        int ideal = ideal(lv, d, n, pin);
        if (!fallback) return ideal;
        int s0 = st.state(ideal, wx >> (5 + ideal), wz >> (5 + ideal));
        if (s0 == LodColumns.COMPLETE) return ideal;
        int part = s0 == LodColumns.PARTIAL ? ideal : -1;
        for (int s = 1; s < 5; s++)
            for (int k = 0; k < 2; k++) {
                int m = k == 0 ? ideal - s : ideal + s;
                if (m < 0 || m >= LodColumns.LEVELS) continue; // a level past the windows' count may still hold old terrain
                int sm = st.state(m, wx >> (5 + m), wz >> (5 + m));
                if (sm == LodColumns.COMPLETE) return m;
                if (sm == LodColumns.PARTIAL && part < 0) part = m;
            }
        return part >= 0 ? part : ideal;
    }

    /**
     * Every column of level {@code m} over the footprint of section column (sx, sz) of level {@code level} is complete
     * (more than {@code maxFiner} levels finer: not checked, false). The cull uses 2 (lodFootprintComplete).
     */
    public static boolean footprintComplete(States st, int m, int level, int sx, int sz, int maxFiner) {
        if (m >= level) return st.state(m, sx >> (m - level), sz >> (m - level)) == LodColumns.COMPLETE;
        int k = level - m;
        if (k > maxFiner) return false;
        int n = 1 << k;
        for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++)
                if (st.state(m, (sx << k) + i, (sz << k) + j) != LodColumns.COMPLETE) return false;
        return true;
    }

    /**
     * cull.comp's level test for a resident section of {@code level} at section column (sx, sz), horizontal distance range
     * [dmin, dmax]: {inWindow, fallbackDraw, unsure}. A section is a candidate when in its window or when some other level
     * the windows want over its footprint is not complete there (it may be drawn instead); unsure = some fragments may
     * belong to another level (it goes to the discard list). A level past the windows' count (old terrain after the
     * distance or detail dropped a level) is only ever a fallback.
     */
    public static boolean[] cull(Levels lv, int level, int sx, int sz, double dmin, double dmax, boolean pinTouch, States st, boolean fallback) {
        boolean inWindow = false, fallbackDraw = false, unsure = false;
        if (level < lv.count() || fallback) {
            float band = lv.band();
            for (int m = 0; m < lv.count(); m++) {
                float from = m == 0 ? 0 : lv.start()[m] - band * 0.5f;
                float to = m == lv.count() - 1 ? lv.end()[m] : lv.end()[m] + band * 0.5f;
                if (m == 2 && lv.count() > 3 && pinTouch) to = lv.end()[lv.count() - 1];
                if (dmax < from || dmin > to) continue;
                if (m == level) inWindow = true;
                if (fallback && !footprintComplete(st, m, level, sx, sz, 2)) {
                    unsure = true;
                    if (m != level) fallbackDraw = true;
                }
            }
            if (fallback && st.state(level, sx, sz) != LodColumns.COMPLETE) unsure = true;
        }
        return new boolean[]{inWindow, fallbackDraw, unsure};
    }
}
