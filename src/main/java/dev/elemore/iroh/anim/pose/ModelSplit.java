package dev.elemore.iroh.anim.pose;

/**
 * FWA-2: slices the quads of a gate or lever model into the parts that move separately, by quad position only (the caller
 * passes each quad's four corners as 12 floats, block-local 0..1). Written fresh from the geometry; UNVERIFIED against the
 * real baked quads until FWA-3 runs it over the live model.
 */
public final class ModelSplit {
    private ModelSplit() {}

    public enum GatePart { POST, LEFT, RIGHT }

    public enum LeverPart { BASE, HANDLE }

    private static final double EPS = 1e-4;

    /**
     * A quad belongs to a leaf when it lies between the posts (width 2/16..14/16) and is not the flat face of a post at that
     * boundary; leaf quads go left or right by the side their centre is on, everything else stays with the posts.
     */
    public static GatePart gate(Facing facing, float[] q) {
        int w = facing.axisZ() ? 0 : 2;
        double lo = 1, hi = 0, sum = 0;
        for (int i = 0; i < 4; i++) {
            double u = q[i * 3 + w];
            lo = Math.min(lo, u);
            hi = Math.max(hi, u);
            sum += u;
        }
        double a = 2.0 / 16, b = 14.0 / 16;
        if (lo < a - EPS || hi > b + EPS) return GatePart.POST;
        if (hi - lo < EPS && (Math.abs(lo - a) < EPS || Math.abs(lo - b) < EPS)) return GatePart.POST;
        return sum / 4 < 0.5 ? GatePart.LEFT : GatePart.RIGHT;
    }

    /** Handle = anything that rises above the lever's base block (3.5/16 above the surface it sits on). */
    public static LeverPart lever(Mount mount, Facing facing, float[] q) {
        double[] u = mount.up(facing);
        double max = -1;
        for (int i = 0; i < 4; i++) {
            double h = (q[i * 3] - 0.5) * u[0] + (q[i * 3 + 1] - 0.5) * u[1] + (q[i * 3 + 2] - 0.5) * u[2] + 0.5;
            max = Math.max(max, h);
        }
        return max > 3.5 / 16 + EPS ? LeverPart.HANDLE : LeverPart.BASE;
    }
}
