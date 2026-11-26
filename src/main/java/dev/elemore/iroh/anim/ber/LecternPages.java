package dev.elemore.iroh.anim.ber;

/**
 * FWA-5: remembers the page each recently drawn lectern showed, so a changed page starts a short flutter. A fixed ring of
 * 16 slots (render thread only, no allocation). A lectern not drawn for 40 ticks (or after the clock went backwards: new
 * world) counts as seen for the first time and does not animate, so entering a chunk never flutters every book.
 */
public final class LecternPages {
    private LecternPages() {}

    public static final int SLOTS = 16;
    public static final float STALE_TICKS = 40f;
    public static final float DURATION_TICKS = 8f;

    private static final long[] key = new long[SLOTS];
    private static final int[] page = new int[SLOTS];
    private static final double[] start = new double[SLOTS];
    private static final double[] seen = new double[SLOTS];
    private static final boolean[] used = new boolean[SLOTS];
    private static int next;

    /** @return flutter progress in [0,1) while a page change is animating, else -1. */
    public static float progress(long posKey, int curPage, double now, int speedPercent) {
        int s = -1;
        for (int i = 0; i < SLOTS; i++) if (used[i] && key[i] == posKey) { s = i; break; }
        if (s >= 0 && (now - seen[s] > STALE_TICKS || now < seen[s])) s = -1;
        if (s < 0) {
            s = next; next = (next + 1) % SLOTS;
            used[s] = true; key[s] = posKey; page[s] = curPage; start[s] = -1e18;
        } else if (page[s] != curPage) {
            page[s] = curPage; start[s] = now;
        }
        seen[s] = now;
        float dur = DURATION_TICKS * 100f / Math.max(10, speedPercent);
        double p = (now - start[s]) / dur;
        return p >= 0 && p < 1 ? (float) p : -1f;
    }

    public static void reset() { java.util.Arrays.fill(used, false); next = 0; }
}
