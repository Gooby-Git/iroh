// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.client;

/**
 * Where each level draws (Vista DESIGN.md section 6): level 0 from the real chunks out to 800 blocks (or just past the
 * render distance when that is farther), then each level twice as far as the last, the last one ending at the
 * Vista distance. Immutable; the render thread swaps in a new one when settings change.
 */
public record Levels(float[] start, float[] end, int count, float band, int distance, int rd, int detail, int blend) {
    public static final int MARGIN = 64, KEEP = 256;

    /** @param detail full-detail distance; @param blend crossfade width in blocks, 0 for a clean switch */
    public static Levels of(int distance, int renderDistanceBlocks, int detail, int blend) {
        int max = dev.elemore.iroh.lod.data.Section.MAX_LEVEL + 1;
        float[] s = new float[max], e = new float[max];
        float edge = Math.max(detail, renderDistanceBlocks + 64f);
        int n = 0;
        float from = 0;
        while (n < max) {
            s[n] = from;
            e[n] = n == max - 1 ? distance : Math.min(distance, edge);
            n++;
            if (e[n - 1] >= distance) break;
            from = edge;
            edge *= 2;
        }
        for (int i = n; i < max; i++) s[i] = e[i] = distance;
        return new Levels(s, e, n, Math.max(0.001f, blend), distance, renderDistanceBlocks, detail, blend); // band a hair over 0: shaders divide by it
    }

    /**
     * The windows for a view magnified {@code zoom} times (a spyglass): every level reaches {@code zoom} times as far,
     * so a block covers as many pixels as it would unzoomed at its distance divided by {@code zoom}.
     */
    public Levels zoomed(double zoom) {
        if (zoom <= 1) return this;
        return of(distance, rd, (int) Math.min(1 << 20, detail * zoom), (int) Math.round(blend * zoom));
    }

    /**
     * RQ-VL5-a: the same view with the full-detail window divided by {@code div} (never under the render distance + 64):
     * level 0 shrinks, every ring moves in and the coarser levels cover the gap; the horizon distance is unchanged.
     */
    public Levels withDetailDiv(int div) {
        if (div <= 1) return this;
        return of(distance, rd, Math.max(rd + 64, detail / div), blend);
    }

    /**
     * LOD-GAPS: THE drawn windows. Every consumer of level boundaries calls this one function with the same inputs: the
     * renderer's draw and cull ({@code LodRenderer.effective}), the residency planner (it gets the renderer's result), the
     * seed generator ({@code SeedLods.aim} gets the same instance) and the offline checks. A rung's full-detail divisor
     * first, then the memory-pressure step ({@link #withDetailDiv}), then the rung's level count (the horizon ends where the
     * last allowed level ends). The Rust crate has no level maths (store, codec, cascade only), so nothing to keep in step.
     */
    public static Levels drawn(Levels base, int rungDetailDiv, int rungLevels, int pressureDiv) {
        Levels l = base;
        if (l == null) return null;
        if (rungDetailDiv > 1) l = of(l.distance, l.rd, Math.max(l.rd + 64, l.detail / rungDetailDiv), l.blend);
        if (pressureDiv > 1) l = l.withDetailDiv(pressureDiv);
        if (l.count > rungLevels) l = of((int) l.end[Math.max(1, rungLevels) - 1], l.rd, l.detail, l.blend);
        return l;
    }

    /** The same windows with a crossfade of at least {@code minBlend} blocks (load windows that reach a little further). */
    public Levels widened(int minBlend) {
        return blend >= minBlend ? this : of(distance, rd, detail, minBlend);
    }

    /** Whether level {@code level}'s drawn window, crossfade included, overlaps the horizontal distance range [dmin, dmax]. */
    public boolean drawnIn(int level, double dmin, double dmax) {
        if (level < 0 || level >= count) return false;
        double from = level == 0 ? 0 : start[level] - band * 0.5, to = level == count - 1 ? end[level] : end[level] + band * 0.5;
        return dmax >= from && dmin <= to;
    }

    /** Same windows (records compare arrays by reference, so equals() would always say no). */
    public boolean same(Levels o) {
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
