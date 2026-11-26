package dev.elemore.iroh.anim;

import java.util.concurrent.ConcurrentHashMap;

/**
 * FWA-1: block positions the section mesher must not draw because an animated copy is drawn instead (FWA-3 fills it).
 * One bitset (4096 bits) per section, replaced whole on every change so mesh worker threads read it lock-free. The mesher
 * asks once per SECTION ({@link #bitsFor}); with no entry at all (the case whenever animations are off or idle) that is one
 * volatile read and the mesher takes the same path as before.
 *
 * LOD (Vista / distant terrain) must never read this class: the LOD meshes come from stored samples with no animated state
 * (FWA-PLAN 4.5). animCoreTest scans the source tree and fails when any file outside the allowlist references it.
 */
public final class AnimSectionMask {
    private AnimSectionMask() {}

    private static final ConcurrentHashMap<Long, long[]> SECTIONS = new ConcurrentHashMap<>();
    private static volatile int count;

    public static long sectionKey(int blockX, int blockY, int blockZ) {
        return ((long) (blockX >> 4) & 0x3FFFFF) << 42 | ((long) (blockZ >> 4) & 0x3FFFFF) << 20 | ((long) (blockY >> 4) & 0xFFFFF);
    }

    private static int local(int x, int y, int z) { return (x & 15) | (z & 15) << 4 | (y & 15) << 8; }

    public static boolean isEmpty() { return count == 0; }

    /** Bitset of the hidden blocks of the section containing the given origin, or null when it has none. */
    public static long[] bitsFor(int sectionOriginX, int sectionOriginY, int sectionOriginZ) {
        return count == 0 ? null : SECTIONS.get(sectionKey(sectionOriginX, sectionOriginY, sectionOriginZ));
    }

    public static boolean test(long[] bits, int x, int y, int z) {
        int i = local(x, y, z);
        return (bits[i >> 6] & (1L << (i & 63))) != 0;
    }

    public static boolean contains(int x, int y, int z) {
        long[] b = bitsFor(x, y, z);
        return b != null && test(b, x, y, z);
    }

    /** Returns true when the position was not hidden before (the caller then remeshes the section). */
    public static boolean hide(int x, int y, int z) {
        boolean[] changed = {false};
        SECTIONS.compute(sectionKey(x, y, z), (k, old) -> {
            int i = local(x, y, z);
            if (old != null && (old[i >> 6] & (1L << (i & 63))) != 0) return old;
            long[] n = old == null ? new long[64] : old.clone();
            n[i >> 6] |= 1L << (i & 63);
            changed[0] = true;
            return n;
        });
        count = SECTIONS.size();
        return changed[0];
    }

    /** Returns true when the position was hidden (the caller then remeshes the section). */
    public static boolean show(int x, int y, int z) {
        boolean[] changed = {false};
        SECTIONS.computeIfPresent(sectionKey(x, y, z), (k, old) -> {
            int i = local(x, y, z);
            if ((old[i >> 6] & (1L << (i & 63))) == 0) return old;
            long[] n = old.clone();
            n[i >> 6] &= ~(1L << (i & 63));
            changed[0] = true;
            for (long w : n) if (w != 0) return n;
            return null;
        });
        count = SECTIONS.size();
        return changed[0];
    }

    /**
     * FWA-6: one replacement of a section's bitset: bits of {@code set} are hidden, bits of {@code clear} shown (either may
     * be null). Returns true when the bitset changed. One compute (one array) per call instead of one per position.
     */
    public static boolean update(int x, int y, int z, long[] set, long[] clear) {
        boolean[] changed = {false};
        SECTIONS.compute(sectionKey(x, y, z), (k, old) -> {
            long[] n = old == null ? new long[64] : old.clone();
            boolean any = false;
            for (int i = 0; i < 64; i++) {
                long w = n[i];
                if (set != null) w |= set[i];
                if (clear != null) w &= ~clear[i];
                if (w != n[i]) changed[0] = true;
                n[i] = w;
                any |= w != 0;
            }
            if (!changed[0]) return old;
            return any ? n : null;
        });
        count = SECTIONS.size();
        return changed[0];
    }

    public static void clear() {
        SECTIONS.clear();
        count = 0;
    }
}
