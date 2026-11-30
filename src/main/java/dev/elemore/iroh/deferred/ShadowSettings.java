package dev.elemore.iroh.deferred;

/**
 * NR-2: the two No-RT shadow rows (iroh.json {@code noRtShadows}, {@code noRtShadowDistance}; Quality section, shown and
 * used only with the No-RT tier). Minecraft-free.
 */
public final class ShadowSettings {
    private ShadowSettings() {}

    public enum Quality {
        OFF(0, 0, false), LOW(1024, 4, false), MEDIUM(2048, 8, false), HIGH(2048, 12, true);

        /** cascade size in texels, PCF taps (each a 2x2 gather), PCSS blocker search + variable kernel */
        public final int size, taps;
        public final boolean pcss;

        Quality(int size, int taps, boolean pcss) {
            this.size = size;
            this.taps = taps;
            this.pcss = pcss;
        }

        public static Quality parse(String s) {
            if (s != null)
                for (Quality q : values()) if (q.name().equalsIgnoreCase(s.trim())) return q;
            return MEDIUM;
        }
    }

    public static final int DISTANCE_MIN = 64, DISTANCE_MAX = 256, DISTANCE_STEP = 32, DISTANCE_DEFAULT = 128;
    /** the fourth cascade with Distant Terrain on / off (blocks) */
    public static final int LOD_CASCADE_FAR = 512, LAST_CASCADE_FAR_NO_LOD = 256;

    public static int distance(int v) {
        int c = Math.max(DISTANCE_MIN, Math.min(DISTANCE_MAX, v));
        return DISTANCE_MIN + (c - DISTANCE_MIN + DISTANCE_STEP / 2) / DISTANCE_STEP * DISTANCE_STEP;
    }

    /** far end of cascade 3: Distant Terrain's cascade, else twice the near distance (at least the render distance) */
    public static double lastFar(int nearDistance, boolean lod, int renderDistanceBlocks) {
        if (lod) return Math.max(LOD_CASCADE_FAR, nearDistance * 2);
        return Math.max(nearDistance * 1.5, Math.min(Math.max(renderDistanceBlocks, nearDistance * 2), LAST_CASCADE_FAR_NO_LOD * 2));
    }

    /** bytes of the four cascades at a quality and texel size */
    public static long bytes(Quality q, int bytesPerTexel) {
        return 4L * q.size * q.size * bytesPerTexel;
    }

    /** sky light share the sun / the moon removes in full shadow (ShadowMath.strength fades and cuts it) */
    public static final float SUN_SHARE = 0.55f, MOON_SHARE = 0.35f;
}
