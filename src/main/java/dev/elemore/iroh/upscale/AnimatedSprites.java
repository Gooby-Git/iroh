package dev.elemore.iroh.upscale;

import java.util.ArrayList;
import java.util.List;

/**
 * FSR-Q7b: which block-atlas texels belong to an ANIMATED sprite (two or more unique frames: lava, fire, magma, sea lantern,
 * prismarine, water, portal, kelp ... and every modded animated block texture). Built at block-atlas upload
 * ({@code TextureAtlasAnimatedM}), read by the chunk meshers once per quad (UV centre) to set the sprite bit of the compressed
 * terrain vertex (knowledge/fsr.md G.10). Exact: a 32-texel cell grid holds the one animated rect overlapping the cell, or a
 * "several" mark that falls back to a scan of the rects. Immutable once built; published through a volatile field, so chunk
 * build threads read it without locks. No atlas yet (or no animated sprite): every lookup is false.
 */
public final class AnimatedSprites {
    static final int CELL_SHIFT = 5;                       // 32 x 32 atlas texels per cell
    private static final char NONE = 0, SEVERAL = 0xFFFF;

    private static volatile AnimatedSprites current = new AnimatedSprites(1, 1, new int[0]);

    private final int width, height, cols, rows;
    private final int[] rects;                              // x, y, w, h per animated sprite (atlas texels)
    private final char[] cells;                             // index + 1 of the single overlapping rect, NONE or SEVERAL

    private AnimatedSprites(int width, int height, int[] rects) {
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.rects = rects;
        this.cols = (this.width + (1 << CELL_SHIFT) - 1) >> CELL_SHIFT;
        this.rows = (this.height + (1 << CELL_SHIFT) - 1) >> CELL_SHIFT;
        this.cells = new char[rects.length == 0 ? 0 : cols * rows];
        int n = rects.length / 4;
        for (int i = 0; i < n; i++) {
            int x0 = rects[i * 4], y0 = rects[i * 4 + 1], x1 = x0 + rects[i * 4 + 2], y1 = y0 + rects[i * 4 + 3];
            for (int cy = Math.max(0, y0 >> CELL_SHIFT); cy <= Math.min(rows - 1, (y1 - 1) >> CELL_SHIFT); cy++)
                for (int cx = Math.max(0, x0 >> CELL_SHIFT); cx <= Math.min(cols - 1, (x1 - 1) >> CELL_SHIFT); cx++) {
                    int c = cy * cols + cx;
                    cells[c] = cells[c] == NONE && i + 1 < SEVERAL ? (char) (i + 1) : SEVERAL;
                }
        }
    }

    /**
     * Replace the grid (block atlas upload). {@code animatedRects}: x, y, w, h of every animated sprite in atlas texels.
     */
    public static void rebuild(int atlasWidth, int atlasHeight, int[] animatedRects) {
        current = new AnimatedSprites(atlasWidth, atlasHeight, animatedRects.clone());
    }

    /** builder input helper: collects x, y, w, h quadruples */
    public static final class Rects {
        private final List<int[]> list = new ArrayList<>();

        public void add(int x, int y, int w, int h) {
            if (w > 0 && h > 0)
                list.add(new int[]{x, y, w, h});
        }

        public int[] toArray() {
            int[] a = new int[list.size() * 4];
            for (int i = 0; i < list.size(); i++)
                System.arraycopy(list.get(i), 0, a, i * 4, 4);
            return a;
        }
    }

    /** the animated sprite count of the current grid (log line, tests) */
    public static int count() {
        return current.rects.length / 4;
    }

    /** true if atlas uv (0..1) lies inside an animated sprite of the current block atlas */
    public static boolean animated(float u, float v) {
        return current.contains(u, v);
    }

    boolean contains(float u, float v) {
        if (cells.length == 0 || !(u >= 0f && u < 1f && v >= 0f && v < 1f))
            return false;
        int px = (int) (u * width), py = (int) (v * height);
        char c = cells[(py >> CELL_SHIFT) * cols + (px >> CELL_SHIFT)];
        if (c == NONE)
            return false;
        if (c != SEVERAL)
            return inRect(c - 1, px, py);
        for (int i = 0; i < rects.length / 4; i++)
            if (inRect(i, px, py))
                return true;
        return false;
    }

    private boolean inRect(int i, int px, int py) {
        int x = rects[i * 4], y = rects[i * 4 + 1];
        return px >= x && py >= y && px < x + rects[i * 4 + 2] && py < y + rects[i * 4 + 3];
    }

    /** the centre of a quad's four uvs (u0..u3, v0..v3) lies in an animated sprite */
    public static boolean quadAnimated(float u0, float u1, float u2, float u3, float v0, float v1, float v2, float v3) {
        return animated((Math.min(Math.min(u0, u1), Math.min(u2, u3)) + Math.max(Math.max(u0, u1), Math.max(u2, u3))) * 0.5f,
                (Math.min(Math.min(v0, v1), Math.min(v2, v3)) + Math.max(Math.max(v0, v1), Math.max(v2, v3))) * 0.5f);
    }

    @Override
    public String toString() {
        return "AnimatedSprites{" + width + "x" + height + ", " + rects.length / 4 + " animated, cells " + cells.length
                + ", shared cells " + countSeveral() + "}";
    }

    private int countSeveral() {
        int n = 0;
        for (char c : cells)
            if (c == SEVERAL)
                n++;
        return n;
    }
}
