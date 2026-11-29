// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code, client/Levels), relicensed into Iroh.

package dev.elemore.iroh.lod.net;

import dev.elemore.iroh.lod.client.Levels;

/**
 * Where each level draws (docs/VISTA-IN-IROH.md; Vista DESIGN.md section 6). LOD-GAPS: the windows come from
 * {@link Levels#of} (one function for every consumer); this record stays for the server's offer planner. Pure maths shared by the server's offer planner (NetServer)
 * and the client residency (VL-5 may move or reuse it): level 0 from the real chunks out to 800 blocks (or just past the
 * render distance when that is farther), then each level twice as far as the last, the last one ending at the
 * Vista distance. Immutable; the render thread swaps in a new one when settings change.
 */
public record LevelWindows(float[] start, float[] end, int count, float band, int distance, int rd, int detail, int blend) {
    public static final int MARGIN = 64, KEEP = 256;

    /** @param detail full-detail distance; @param blend crossfade width in blocks, 0 for a clean switch (LOD-GAPS: {@link Levels#of}, one function) */
    public static LevelWindows of(int distance, int renderDistanceBlocks, int detail, int blend) {
        Levels l = Levels.of(distance, renderDistanceBlocks, detail, blend);
        return new LevelWindows(l.start(), l.end(), l.count(), l.band(), distance, renderDistanceBlocks, detail, blend);
    }

    /**
     * The windows for a view magnified {@code zoom} times (a spyglass): every level reaches {@code zoom} times as far,
     * so a block covers as many pixels as it would unzoomed at its distance divided by {@code zoom}.
     */
    public LevelWindows zoomed(double zoom) {
        if (zoom <= 1) return this;
        return of(distance, rd, (int) Math.min(1 << 20, detail * zoom), (int) Math.round(blend * zoom));
    }

    /** Same windows (records compare arrays by reference, so equals() would always say no). */
    public boolean same(LevelWindows o) {
        return o != null && distance == o.distance && count == o.count && band == o.band
                && java.util.Arrays.equals(start, o.start) && java.util.Arrays.equals(end, o.end);
    }

    /** Horizontal range a level's sections must be resident for: drawn window plus a margin for loading ahead. */
    public float loadFrom(int level) {
        return level == 0 ? 0 : start[level] - band * 0.5f - MARGIN;
    }

    public float loadTo(int level) {
        return end[level] + band * 0.5f + MARGIN;
    }

    /** True when a section box (min corner, span) may show inside a cone of half-angle {@code half} along {@code f}. */
    public static boolean inCone(double x0, double y0, double z0, int span, double cx, double cy, double cz,
                                 float fx, float fy, float fz, float half) {
        double h = span * 0.5;
        double rx = x0 + h - cx, ry = y0 + h - cy, rz = z0 + h - cz;
        double d = Math.sqrt(rx * rx + ry * ry + rz * rz), r = h * Math.sqrt(3);
        if (d <= r) return true;
        double cos = (rx * fx + ry * fy + rz * fz) / d;
        double angle = Math.acos(Math.max(-1, Math.min(1, cos)));
        return angle - Math.asin(r / d) <= half;
    }
}
