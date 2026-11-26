package dev.elemore.iroh.anim.inst;

/**
 * FWA-6: which hanging blocks swing together, and about which point. Pure (no Minecraft types), written fresh from the
 * observed behaviour of hanging chains and lanterns (FWA-PLAN 4.4); no FWA code.
 *
 * <p>The world is read through {@link View#code}: {@link #CHAIN} = an upright chain (axis y), {@link #LANTERN} = a
 * hanging lantern, {@link #AIR} = nothing that holds a chain still (air, plants, anything without collision),
 * {@link #SOLID} = everything else (blocks, standing lanterns, sideways chains).
 *
 * <p>Rules:
 * <ol>
 * <li>A column is the run of upright chains at one x/z. Its pivot is the top face of its highest chain (the anchor
 *     above does not matter: a chain under nothing still hangs from its top).</li>
 * <li>A hanging lantern directly under a column is the column's last member; any other hanging lantern swings alone
 *     about the top face of its own block (where its hook is).</li>
 * <li>A column whose lowest chain rests on a {@link #SOLID} block is held at both ends and does not swing. A lantern
 *     at the bottom always swings (it hangs 1/16 above whatever is below).</li>
 * <li>A column longer than {@link #MAX_LENGTH} blocks does not swing (bounded walks; a very long pendulum would sweep
 *     whole blocks at the bottom).</li>
 * </ol>
 * Every member of a group gets the same pivot, phase and motion, so the group moves rigidly.
 */
public final class InstRules {
    private InstRules() {}

    public static final int AIR = 0, SOLID = 1, CHAIN = 2, LANTERN = 3;
    /** members of one swinging group at most (chains + lantern) */
    public static final int MAX_LENGTH = 32;

    /** the world as the rules see it */
    public interface View {
        int code(int x, int y, int z);
    }

    /** the group of a candidate: where it hangs from and whether it moves */
    public static final class Group {
        /** y of the pivot plane (block units, world) */
        public int pivotY;
        /** y of the group's top member (phase seed with x/z) */
        public int topY;
        /** members (chains + lantern) */
        public int length;
        public boolean swings;

        void set(int pivotY, int topY, int length, boolean swings) {
            this.pivotY = pivotY;
            this.topY = topY;
            this.length = length;
            this.swings = swings;
        }
    }

    /**
     * The group of the candidate at (x, y, z), whose own code is {@code self} (CHAIN or LANTERN), into {@code out}.
     * Returns false when the block is not a candidate. No allocation.
     */
    public static boolean group(View v, int x, int y, int z, int self, Group out) {
        if (self == LANTERN) {
            if (v.code(x, y + 1, z) != CHAIN) {
                out.set(y + 1, y, 1, true);
                return true;
            }
            return column(v, x, y + 1, z, out);
        }
        if (self == CHAIN)
            return column(v, x, y, z, out);
        return false;
    }

    /** the column through the chain at (x, y, z) */
    private static boolean column(View v, int x, int y, int z, Group out) {
        int top = y, bottom = y, n = 1;
        while (n <= MAX_LENGTH && v.code(x, top + 1, z) == CHAIN) {
            top++;
            n++;
        }
        while (n <= MAX_LENGTH && v.code(x, bottom - 1, z) == CHAIN) {
            bottom--;
            n++;
        }
        int below = v.code(x, bottom - 1, z);
        boolean lantern = below == LANTERN;
        int length = n + (lantern ? 1 : 0);
        boolean swings = length <= MAX_LENGTH && (lantern || below == AIR);
        out.set(top + 1, top, length, swings);
        return true;
    }

    // ------------------------------------------------------------------------------------------- motion of a group

    /** largest swing of a lone lantern, radians (about 3.4 degrees) */
    public static final double BASE_AMPLITUDE = 0.06;
    /** period of a lone lantern, seconds */
    public static final double BASE_PERIOD = 2.4;
    /** the shader's time wraps after this many seconds; frequencies are whole cycles of it, so the wrap is seamless */
    public static final int TIME_WRAP = 2048;

    /** swing amplitude of a group, radians: longer groups swing through a smaller angle (bottom travel grows ~ sqrt(L)) */
    public static double amplitude(Group g) {
        return g.swings ? BASE_AMPLITUDE / Math.sqrt(Math.max(1, g.length)) : 0;
    }

    /** cycles per {@link #TIME_WRAP} seconds of the main sway (pendulum: period ~ sqrt(length)) */
    public static int cycles(Group g) {
        double period = BASE_PERIOD * Math.sqrt(Math.max(1, g.length));
        return Math.max(1, (int) Math.round(TIME_WRAP / period));
    }

    /** cycles of the cross sway: a different, faster beat so the motion is a slow wobble, not a straight line */
    public static int crossCycles(int cycles) {
        return (int) Math.round(cycles * 1.37) + 1;
    }

    /** the group's phase in [0, 1) of a full turn, from the top member's position (stable across sessions) */
    public static double phase(int x, int topY, int z) {
        long h = x * 0x9E3779B97F4A7C15L ^ topY * 0xC2B2AE3D27D4EB4FL ^ z * 0x165667B19E3779F9L;
        h ^= h >>> 31;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 29;
        return (h >>> 40) / (double) (1L << 24);
    }
}
