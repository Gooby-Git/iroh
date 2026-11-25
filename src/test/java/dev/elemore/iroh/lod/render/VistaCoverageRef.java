// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Vista's Coverage (owner code) copied UNCHANGED but for names as a TEST reference for
// the frame check; the production hand-off is card VL-7's lod/render/Coverage.

package dev.elemore.iroh.lod.render;

import it.unimi.dsi.fastutil.ints.Int2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

import java.util.function.IntPredicate;

/**
 * Which real 16^3 sections the game draws, for a LOD back end without GL (Iroh port M3w): the CPU twin of
 * {@code LoadedChunks}' Sodium mode, fed by Iroh's section listener ({@code IrohApi.addSectionListener}) instead of
 * Vista's Sodium mixin. Same semantics:
 * <ul>
 *   <li>a section's bit is set the moment the renderer has built it (empty sections count) and cleared the moment it is
 *       reset, so there is never a frame where neither the LOD nor the real section draws;</li>
 *   <li>a chunk unload clears its column; a chunk load re-reads the built state of its sections (sections built before
 *       this back end existed: dimension change, renderer restart);</li>
 *   <li>a newly built section gets a fade stamp (ms & 0xFFFF, never 0): for {@code transitionMs} the LOD stays on top and
 *       dissolves, then the stamp is cleared; a reset clears it at once.</li>
 * </ul>
 * GPU layout as {@code shaders/vk/coverage_buffers.glsl}: mask = 256 x 256 uvec2 by chunk (x & 255, z & 255), bit = section
 * y - lowest section; fade = 256 x 256 x 64 u16 at ((y * 256 + z) * 256 + x), two per uint word, low half first. Changes
 * leave as (word, value) pairs for a compute scatter in the GPU stream (Iroh's upload-order rule: never rewrite a buffer an
 * in-flight frame reads), the last value per word winning. Render thread only (the listener and chunk events are too).
 */
final class VistaCoverageRef implements LodDriver.CoverageFeed {
    public static final int SIZE = 256, MASK_WORDS = SIZE * SIZE * 2, FADE_WORDS = SIZE * SIZE * 64 / 2;

    private final int minSection;
    private final long[] bits = new long[SIZE * SIZE];
    private final short[] fade = new short[SIZE * SIZE * 64];
    private final Long2LongOpenHashMap fading = new Long2LongOpenHashMap(); // fade texel -> end time
    private final Int2IntLinkedOpenHashMap maskWrites = new Int2IntLinkedOpenHashMap(), fadeWrites = new Int2IntLinkedOpenHashMap();
    public int transitionMs;

    @Override
    public int transitionMs() {
        return transitionMs;
    }
    public long built, reset, unloaded;

    VistaCoverageRef(int minSection, int transitionMs) {
        this.minSection = minSection;
        this.transitionMs = transitionMs;
    }

    public int minSection() { return minSection; }

    /** The clock the fade stamps use (the shaders' {@code fadeNow}). */
    public static int clock(long nowMs) {
        return (int) (nowMs & 0xFFFF);
    }

    /** The renderer built (true) or reset (false) a section. */
    public void section(int cx, int cy, int cz, boolean isBuilt, long nowMs) {
        int y = cy - minSection;
        if (y < 0 || y > 63) return;
        int at = (cz & 255) * SIZE + (cx & 255);
        boolean was = (bits[at] >>> y & 1L) != 0;
        put(at, isBuilt ? bits[at] | 1L << y : bits[at] & ~(1L << y));
        if (isBuilt) built++;
        else reset++;
        int texel = fadeTexel(at, y);
        if (isBuilt && !was) {
            if (transitionMs <= 0) return;
            fading.put(texel, nowMs + transitionMs);
            setFade(texel, (short) Math.max(1, clock(nowMs)));
        } else if (!isBuilt && fading.remove(texel) != fading.defaultReturnValue()) setFade(texel, (short) 0);
    }

    /** Client chunk events: an unload clears the column; a load re-reads which of its sections are built. */
    public void column(int cx, int cz, boolean loaded, IntPredicate builtAtSectionY) {
        int at = (cz & 255) * SIZE + (cx & 255);
        if (!loaded) {
            unloaded++;
            for (int y = 0; y < 64; y++) {
                int texel = fadeTexel(at, y);
                if (fading.remove(texel) != fading.defaultReturnValue()) setFade(texel, (short) 0);
            }
            put(at, 0L);
            return;
        }
        long v = 0;
        for (int y = 0; y < 64; y++) if (builtAtSectionY.test(minSection + y)) v |= 1L << y;
        put(at, v);
    }

    /** Once a frame: fades that are over are cleared. */
    public void promote(long nowMs) {
        if (fading.isEmpty()) return;
        for (var it = fading.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            if (nowMs < e.getLongValue()) continue;
            setFade((int) e.getLongKey(), (short) 0);
            it.remove();
        }
    }

    public boolean isBuilt(int cx, int cy, int cz) {
        int y = cy - minSection;
        return y >= 0 && y <= 63 && (bits[(cz & 255) * SIZE + (cx & 255)] >>> y & 1L) != 0;
    }

    public int fading() { return fading.size(); }

    public int pendingWrites() { return maskWrites.size() + fadeWrites.size(); }

    /** Up to {@code max} pending mask writes as (word, value) pairs; the rest stay for the next frame. */
    public int[] takeMaskPairs(int max) {
        return take(maskWrites, max);
    }

    /** Up to {@code max} pending fade writes as (word, value) pairs. */
    public int[] takeFadePairs(int max) {
        return take(fadeWrites, max);
    }

    /** The whole mask as coverage_buffers.glsl reads it (tests / a full re-upload). */
    public int[] maskWords() {
        int[] m = new int[MASK_WORDS];
        for (int i = 0; i < bits.length; i++) {
            m[2 * i] = (int) bits[i];
            m[2 * i + 1] = (int) (bits[i] >>> 32);
        }
        return m;
    }

    public short fadeAt(int cx, int cy, int cz) {
        int y = cy - minSection;
        return y < 0 || y > 63 ? 0 : fade[fadeTexel((cz & 255) * SIZE + (cx & 255), y)];
    }

    private static int[] take(Int2IntLinkedOpenHashMap writes, int max) {
        int n = Math.min(max, writes.size());
        int[] p = new int[n * 2];
        for (int i = 0; i < n; i++) {
            int word = writes.firstIntKey();
            p[2 * i] = word;
            p[2 * i + 1] = writes.removeFirstInt();
        }
        return p;
    }

    private static int fadeTexel(int at, int y) {
        return y * SIZE * SIZE + at; // ((y * 256 + z) * 256 + x)
    }

    private void put(int at, long v) {
        if (bits[at] == v) return;
        bits[at] = v;
        maskWrites.put(2 * at, (int) v);
        maskWrites.put(2 * at + 1, (int) (v >>> 32));
    }

    private void setFade(int texel, short value) {
        if (fade[texel] == value && !fadeWrites.containsKey(texel >> 1)) return;
        fade[texel] = value;
        int w = texel & ~1;
        fadeWrites.put(texel >> 1, (fade[w] & 0xFFFF) | (fade[w + 1] & 0xFFFF) << 16);
    }
}
