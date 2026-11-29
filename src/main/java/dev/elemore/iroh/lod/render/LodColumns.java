// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.client.Residency;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import it.unimi.dsi.fastutil.ints.Int2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

/**
 * LOD-GAPS: how complete each LOD column is on the GPU, so a level whose column is missing or still loading hands that
 * column to another level ({@link LevelChoice}, the cull and lod.fsh) instead of leaving a hole. A column (level, x, z)
 * is COMPLETE when every section the residency planner counts as drawable there ({@link Residency#expectedOf}) has a
 * mesh, PARTIAL when some have, NONE otherwise. Fed by {@link LodSlots}' mesh events and the planner's count changes;
 * written to the GPU as (word, value) pairs after the coverage mask in the {@code loaded} buffer:
 * {@link #WORD_BASE} + level * 65536 + (z &amp; 255) * 256 + (x &amp; 255), value = state | (x &gt;&gt; 8 &amp; 0x7FFF) &lt;&lt; 2
 * | (z &gt;&gt; 8 &amp; 0x7FFF) &lt;&lt; 17 (the tag makes a column that shares a table entry with another read as NONE).
 * Downgrades leave before upgrades, so the GPU never thinks a column is whole after one of its sections left. Render thread.
 */
public final class LodColumns implements LodSlots.MeshListener {
    public static final int SIZE = 256, LEVELS = Section.MAX_LEVEL + 1, WORDS = LEVELS * SIZE * SIZE;
    /** u32 word of the {@code loaded} buffer where the column table starts (after the 256 x 256 uvec2 coverage mask). */
    public static final int WORD_BASE = Coverage.MASK_WORDS;
    public static final int NONE = 0, PARTIAL = 1, COMPLETE = 2;

    /** Where the drawable counts come from (game: the residency planner); unknown (-1) never makes a column complete. */
    public volatile Residency.Expect expect = (l, x, z) -> -1;
    private final Long2IntOpenHashMap meshed = new Long2IntOpenHashMap();
    /** target words (what update() decided) and the words handed to the GPU so far ({@link #takePairs}) */
    private final int[] words = new int[WORDS], gpu = new int[WORDS];
    private final LongLinkedOpenHashSet dirty = new LongLinkedOpenHashSet();
    private final Int2IntLinkedOpenHashMap down = new Int2IntLinkedOpenHashMap(), up = new Int2IntLinkedOpenHashMap();
    public long changes;

    private static long key(int level, int x, int z) {
        return new SectionKey(level, x, 0, z).pack();
    }

    public static int index(int level, int x, int z) {
        return level * SIZE * SIZE + (z & 255) * SIZE + (x & 255);
    }

    public static int tag(int x, int z) {
        return (x >> 8 & 0x7FFF) << 2 | (z >> 8 & 0x7FFF) << 17;
    }

    @Override
    public void meshed(SectionKey k, boolean on) {
        long c = key(k.level(), k.x(), k.z());
        int n = meshed.addTo(c, on ? 1 : -1) + (on ? 1 : -1);
        if (n <= 0) meshed.remove(c);
        dirty.add(c);
    }

    /** The planner's drawable count of a column changed (or became unknown). */
    public void expectChanged(long column) {
        dirty.add(column); // same key as ours: new SectionKey(level, x, 0, z).pack()
    }

    public int meshedIn(int level, int x, int z) {
        return meshed.get(key(level, x, z));
    }

    /** Recomputes the dirty columns; their GPU words wait in {@link #takePairs}. */
    public void update() {
        if (dirty.isEmpty()) return;
        Residency.Expect e = expect;
        for (long c; !dirty.isEmpty(); ) {
            c = dirty.removeFirstLong();
            SectionKey k = SectionKey.unpack(c);
            int m = meshed.get(c), want = m <= 0 ? -1 : e.expected(k.level(), k.x(), k.z());
            int st = m <= 0 ? NONE : want > 0 && m >= want ? COMPLETE : PARTIAL;
            int i = index(k.level(), k.x(), k.z()), t = tag(k.x(), k.z()), old = words[i];
            int v = st == NONE ? 0 : st | t;
            if (st == NONE && (old & ~3) != t) continue; // the entry belongs to another column now: leave it
            if (old == v) continue;
            words[i] = v;
            changes++;
            boolean lower = (old & ~3) != t || (v & 3) < (old & 3);
            if (lower) {
                up.remove(i);
                down.put(i, v);
            } else {
                down.remove(i);
                up.put(i, v);
            }
        }
    }

    /** CPU twin of coverage.glsl lodColumnState: the state the GPU reads for column (x, z) of {@code level} (pairs taken so far). */
    public int state(int level, int x, int z) {
        if (level < 0 || level >= LEVELS) return NONE;
        int w = gpu[index(level, x, z)];
        return (w & ~3) == tag(x, z) ? w & 3 : NONE;
    }

    /** Writes not handed to the GPU yet. */
    public int pending() {
        return down.size() + up.size();
    }

    /** Up to {@code max} pending writes as (u32 word of the loaded buffer, value) pairs, downgrades first. */
    public int[] takePairs(int max) {
        int n = Math.min(max, down.size() + up.size());
        int[] p = new int[n * 2];
        for (int i = 0; i < n; i++) {
            Int2IntLinkedOpenHashMap from = !down.isEmpty() ? down : up;
            int w = from.firstIntKey();
            p[2 * i] = WORD_BASE + w;
            p[2 * i + 1] = gpu[w] = from.removeFirstInt();
        }
        return p;
    }

    /**
     * Whether section {@code k} may leave without opening a hole: wherever it could be drawn, the level the windows want
     * there is complete (every column of that level over k's footprint). Conservative: false keeps it a while longer.
     */
    public boolean replaced(SectionKey k, Levels lv, double camX, double camZ) {
        if (lv == null) return true;
        double[] r = Residency.range(k, camX, camZ);
        int l = k.level();
        if (l < lv.count() && lv.drawnIn(l, r[0], r[1])) return false; // still inside its own window
        for (int m = 0; m < lv.count(); m++) {
            if (m == l || !lv.drawnIn(m, r[0], r[1])) continue;
            if (!LevelChoice.footprintComplete(this::state, m, l, k.x(), k.z(), Section.MAX_LEVEL)) return false;
        }
        return true;
    }
}
