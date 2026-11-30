package dev.elemore.iroh.material.game;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * NR-1: the byte layouts of the material textures the terrain shader samples. Minecraft-free and Vulkan-free (the upload
 * is {@code deferred.MaterialGpu}); every method allocates and runs at resource reload only, never per frame.
 * <ul>
 *   <li>cell map: R16_UINT, {@code gridW x gridH}, little endian, one material id per atlas cell;</li>
 *   <li>table: R32G32B32A32_UINT, 256 wide, texel {@code (i & 255, i >> 8)} = the 4 words of record {@code i}
 *       ({@code MaterialRecord.pack} order), little endian, unused tail texels zero;</li>
 *   <li>planes: R8G8B8A8_UNORM bytes R,G,B,A of the LabPBR texel (the snapshot packs {@code a<<24|r<<16|g<<8|b}), so GLSL
 *       {@code texture().rgba} is the LabPBR R,G,B,A. Mips: {@link #nextSpec} / {@link #nextNormal}.</li>
 * </ul>
 */
public final class MaterialPacking {
    private MaterialPacking() {}

    public static final int TABLE_W = 256;
    /** 1x1 stand-in {@code _s}: smoothness 0 (rough), F0 0.04 (code 10), no porosity/SSS, no emission (255). */
    public static final int[] STAND_IN_SPEC = {0, 10, 0, 255};
    /** 1x1 stand-in {@code _n}: flat normal, AO 1, height 1. */
    public static final int[] STAND_IN_NORMAL = {128, 128, 255, 255};

    private static ByteBuffer alloc(long bytes) {
        if (bytes > Integer.MAX_VALUE) throw new IllegalArgumentException("buffer " + bytes);
        return ByteBuffer.allocateDirect((int) bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    public static ByteBuffer cellMap(short[] map, int gridW, int gridH) {
        int n = gridW * gridH;
        if (map.length < n) throw new IllegalArgumentException("cell map too short");
        ByteBuffer b = alloc(n * 2L);
        for (int i = 0; i < n; i++) b.putShort(map[i]);
        return b.flip();
    }

    public static int tableHeight(int materialCount) {
        return Math.max(1, (materialCount + TABLE_W - 1) / TABLE_W);
    }

    public static ByteBuffer table(int[] words, int materialCount) {
        if (words.length < materialCount * 4) throw new IllegalArgumentException("table too short");
        ByteBuffer b = alloc((long) TABLE_W * tableHeight(materialCount) * 16);
        for (int i = 0; i < materialCount * 4; i++) b.putInt(words[i]);
        b.position(b.capacity());
        return b.flip();
    }

    public static ByteBuffer planeLevel0(int[] argb, int w, int h) {
        if (argb.length < w * h) throw new IllegalArgumentException("plane too short");
        ByteBuffer b = alloc((long) w * h * 4);
        for (int i = 0, n = w * h; i < n; i++) {
            int v = argb[i];
            b.put((byte) (v >> 16)).put((byte) (v >> 8)).put((byte) v).put((byte) (v >>> 24));
        }
        return b.flip();
    }

    public static ByteBuffer solid(int[] rgba) {
        ByteBuffer b = alloc(4);
        for (int c : rgba) b.put((byte) c);
        return b.flip();
    }

    /** Mip levels to build: the requested count, never more than the image has (down to 1x1). */
    public static int mipLevels(int w, int h, int requested) {
        int full = 32 - Integer.numberOfLeadingZeros(Math.max(w, h));
        return Math.max(1, Math.min(requested, full));
    }

    public static int levelSize(int dim, int level) {
        return Math.max(1, dim >> level);
    }

    /** Bytes of an RGBA8 chain. */
    public static long chainBytes(int w, int h, int levels) {
        long t = 0;
        for (int l = 0; l < levels; l++) t += (long) levelSize(w, l) * levelSize(h, l) * 4;
        return t;
    }

    private static int u(ByteBuffer b, int i) {
        return b.get(i) & 255;
    }

    /**
     * Next {@code _s} level: 2x2 box on the data bytes (linear, no sRGB: they are codes, not colours) with the LabPBR special
     * cases so a mixed texel does not decode to nonsense. R, B: mean. G: if half or more of the texels are metal (code 230+)
     * the largest metal code wins, else the mean of the dielectric codes. A: emission, 255 = none counts as 0, mean, back to
     * 255 when 0 and at most 254.
     */
    public static ByteBuffer nextSpec(ByteBuffer src, int w, int h) {
        int nw = levelSize(w, 1), nh = levelSize(h, 1);
        ByteBuffer o = alloc((long) nw * nh * 4);
        int[] px = new int[4];
        for (int y = 0; y < nh; y++) {
            int y0 = Math.min(y * 2, h - 1), y1 = Math.min(y * 2 + 1, h - 1);
            for (int x = 0; x < nw; x++) {
                int x0 = Math.min(x * 2, w - 1), x1 = Math.min(x * 2 + 1, w - 1);
                px[0] = (y0 * w + x0) * 4; px[1] = (y0 * w + x1) * 4; px[2] = (y1 * w + x0) * 4; px[3] = (y1 * w + x1) * 4;
                int r = 0, bl = 0, em = 0, metals = 0, metalMax = 0, dielSum = 0, diel = 0;
                for (int p : px) {
                    r += u(src, p); bl += u(src, p + 2);
                    int a = u(src, p + 3); em += a == 255 ? 0 : a;
                    int g = u(src, p + 1);
                    if (g >= 230) { metals++; metalMax = Math.max(metalMax, g); } else { dielSum += g; diel++; }
                }
                int g = metals * 2 >= 4 ? metalMax : (dielSum + diel / 2) / Math.max(1, diel);
                int e = (em + 2) / 4;
                o.put((byte) ((r + 2) / 4)).put((byte) g).put((byte) ((bl + 2) / 4)).put((byte) (e == 0 ? 255 : Math.min(254, e)));
            }
        }
        return o.flip();
    }

    /** Next {@code _n} level: xy decoded, z rebuilt, vectors summed and renormalised, xy re-encoded; B (AO) and A (height): mean. */
    public static ByteBuffer nextNormal(ByteBuffer src, int w, int h) {
        int nw = levelSize(w, 1), nh = levelSize(h, 1);
        ByteBuffer o = alloc((long) nw * nh * 4);
        for (int y = 0; y < nh; y++) {
            int y0 = Math.min(y * 2, h - 1), y1 = Math.min(y * 2 + 1, h - 1);
            for (int x = 0; x < nw; x++) {
                int x0 = Math.min(x * 2, w - 1), x1 = Math.min(x * 2 + 1, w - 1);
                double sx = 0, sy = 0, sz = 0;
                int ao = 0, ht = 0;
                for (int k = 0; k < 4; k++) {
                    int p = ((k < 2 ? y0 : y1) * w + ((k & 1) == 0 ? x0 : x1)) * 4;
                    double nx = u(src, p) / 255.0 * 2 - 1, ny = u(src, p + 1) / 255.0 * 2 - 1;
                    double l2 = nx * nx + ny * ny;
                    if (l2 > 1) { double s = 1 / Math.sqrt(l2); nx *= s; ny *= s; l2 = 1; }
                    sx += nx; sy += ny; sz += Math.sqrt(1 - l2);
                    ao += u(src, p + 2); ht += u(src, p + 3);
                }
                double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
                if (len < 1e-6) { sx = 0; sy = 0; } else { sx /= len; sy /= len; }
                o.put((byte) Math.round((sx * 0.5 + 0.5) * 255)).put((byte) Math.round((sy * 0.5 + 0.5) * 255))
                        .put((byte) ((ao + 2) / 4)).put((byte) ((ht + 2) / 4));
            }
        }
        return o.flip();
    }

    /** Vulkan format-feature check: sampled (+ linear filtering when asked) and transfer destination. */
    public static boolean usable(int optimalTilingFeatures, boolean linear) {
        final int sampled = 0x1, filterLinear = 0x1000, transferDst = 0x4000; // VK_FORMAT_FEATURE_*
        int need = sampled | transferDst | (linear ? filterLinear : 0);
        return (optimalTilingFeatures & need) == need;
    }
}
