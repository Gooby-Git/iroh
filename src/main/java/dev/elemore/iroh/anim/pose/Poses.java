package dev.elemore.iroh.anim.pose;

/**
 * FWA-2: pose maths of the one-shot kinds. Every function takes {@code f} in [0,1], the fraction from the drawn default
 * model (closed / unpowered / unpressed) to the toggled state, and returns the transform of that model. At f = 1 the model
 * lands exactly on the static model of the toggled state (animPoseTest checks the vanilla slab positions to 1e-5).
 * Geometry constants are the vanilla slab thicknesses (door and trapdoor 3/16, button travel 1/16, repeater torch step 2/16).
 * UNVERIFIED against the live baked models until FWA-3 compares them; pivots are derived from the slab shapes.
 */
public final class Poses {
    private Poses() {}

    public static final double T = 3.0 / 16.0;

    /**
     * Door: swings about the vertical axis at the hinge, inset by half the slab thickness on both axes (that is the pivot a
     * 3/16 slab needs to land flush against the hinge wall). Right hinge turns -90, left +90 (about +Y).
     */
    public static AnimPose door(Facing facing, boolean hingeRight, double f) {
        Facing h = hingeRight ? facing.clockwise() : facing.counterClockwise();
        Facing back = facing.opposite();
        double inset = 0.5 - T / 2;
        double[] pivot = {0.5 + h.dx * inset + back.dx * inset, 0, 0.5 + h.dz * inset + back.dz * inset};
        return AnimPose.rotation(pivot, new double[]{0, 1, 0}, (hingeRight ? -90 : 90) * f);
    }

    /**
     * Trapdoor: hinged on the edge opposite its facing, at the slab's half thickness; a bottom slab swings up (+90 about
     * Y x H), a top slab down (-90).
     */
    public static AnimPose trapdoor(Facing facing, boolean top, double f) {
        Facing h = facing.opposite();
        double inset = 0.5 - T / 2;
        double[] pivot = {0.5 + h.dx * inset, top ? 1 - T / 2 : T / 2, 0.5 + h.dz * inset};
        double[] axis = {h.dz, 0, -h.dx}; // Y x H
        return AnimPose.rotation(pivot, axis, (top ? -90 : 90) * f);
    }

    /**
     * Fence gate leaf: each leaf swings 90 degrees about its post centre (1/16 from its end) towards the facing, left
     * (smaller coordinate on the width axis) and right in opposite senses. For a closing animation pass the facing of the
     * OPEN state (vanilla may re-face the gate when it is closed), so the leaves retract the way they came.
     */
    public static AnimPose gateLeaf(Facing facing, boolean leftLeaf, double f) {
        double u = leftLeaf ? 1.0 / 16 : 15.0 / 16;
        double[] pivot = facing.axisZ() ? new double[]{u, 0, 0.5} : new double[]{0.5, 0, u};
        double sign = switch (facing) {
            case SOUTH, WEST -> -1;
            case NORTH, EAST -> 1;
        };
        return AnimPose.rotation(pivot, new double[]{0, 1, 0}, (leftLeaf ? sign : -sign) * 90 * f);
    }

    /** Lever handle: tilts 90 degrees (-45 to +45) in the swing plane about the base. UNVERIFIED which way "powered" tilts per mount. */
    public static AnimPose lever(Mount mount, Facing facing, double f) {
        double[] u = mount.up(facing);
        double[] t = mount == Mount.WALL ? new double[]{0, 1, 0} : new double[]{facing.dx, 0, facing.dz};
        double[] k = {u[1] * t[2] - u[2] * t[1], u[2] * t[0] - u[0] * t[2], u[0] * t[1] - u[1] * t[0]}; // U x T
        double d = 0.5 - 1.0 / 16;
        double[] pivot = {0.5 - u[0] * d, 0.5 - u[1] * d, 0.5 - u[2] * d};
        return AnimPose.rotation(pivot, k, 90 * f);
    }

    /** Button: sinks 1/16 into its surface when pressed. */
    public static AnimPose button(Mount mount, Facing facing, double f) {
        double[] u = mount.up(facing);
        double s = -f / 16.0;
        return AnimPose.translation(u[0] * s, u[1] * s, u[2] * s);
    }

    /** Repeater torch: slides 2/16 per delay step along the facing axis (delay 1 is the drawn default). {@code delay} may be fractional. */
    public static AnimPose repeaterTorch(Facing facing, double delay) {
        double d = (delay - 1) * 2.0 / 16.0;
        int step = facing.dx + facing.dz; // +1 for east/south, -1 for west/north
        return AnimPose.translation(facing.dx != 0 ? d * step : 0, 0, facing.dz != 0 ? d * step : 0);
    }
}
