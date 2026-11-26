package dev.elemore.iroh.anim.pose;

/**
 * FWA-2: pose maths of the one-shot kinds. Every function takes {@code f} in [0,1], the fraction from the drawn default
 * model (closed / unpowered / unpressed) to the toggled state, and returns the transform of that model. At f = 1 the model
 * lands exactly on the static model of the toggled state (animPoseTest checks the vanilla slab positions to 1e-5).
 * Geometry constants are the vanilla slab thicknesses (door and trapdoor 3/16, button 2/16 -> 1.02/16, repeater torch step 2/16).
 * Checked against the vanilla block models by animReplayTest (FWA-3, FWA-4).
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

    /**
     * Lever handle: tilts 90 degrees (-45 to +45) in the swing plane about the base. The swing tangent {@code t} is the facing
     * for floor and ceiling levers and DOWN for wall levers (the floor model's tangent carried through the blockstate's x
     * rotation): FWA-2 had +Y for the wall, which tilted the handle into the wall (animReplayTest against the vanilla lever
     * models, RQ-FWA3-a). Checked for all 12 mount / facing pairs and both directions.
     */
    public static AnimPose lever(Mount mount, Facing facing, double f) {
        double[] u = mount.up(facing);
        double[] t = mount == Mount.WALL ? new double[]{0, -1, 0} : new double[]{facing.dx, 0, facing.dz};
        double[] k = {u[1] * t[2] - u[2] * t[1], u[2] * t[0] - u[0] * t[2], u[0] * t[1] - u[1] * t[0]}; // U x T
        double d = 0.5 - 1.0 / 16;
        double[] pivot = {0.5 - u[0] * d, 0.5 - u[1] * d, 0.5 - u[2] * d};
        return AnimPose.rotation(pivot, k, 90 * f);
    }

    /**
     * Button: vanilla's pressed button is a THINNER model (button.json 2/16 thick, button_pressed.json 1.02/16, both from the
     * same surface), not the unpressed one moved in. So the pose is a scale along the mount's up vector about the surface
     * plane (RQ-FWA3-a: the FWA-2 translation by 1/16 floated the released button 1/16 off its wall).
     */
    public record Scale(double[] up, double[] plane, double thickness0, double thickness1) {
        /** thickness in blocks at {@code f} (0 = released, 1 = pressed) */
        public double thickness(double f) { return thickness0 + (thickness1 - thickness0) * f; }

        /** factor that maps the model drawn at {@code from} to the model at {@code to} */
        public double factor(double from, double to) { return thickness(to) / thickness(from); }

        /** (x, y, z) of the model drawn at {@code from}, moved to {@code to}, into out[0..2] */
        public void apply(double x, double y, double z, double from, double to, double[] out) {
            double d = (x - plane[0]) * up[0] + (y - plane[1]) * up[1] + (z - plane[2]) * up[2];
            double k = (factor(from, to) - 1) * d;
            out[0] = x + k * up[0];
            out[1] = y + k * up[1];
            out[2] = z + k * up[2];
        }
    }

    public static final double BUTTON_THICKNESS = 2.0 / 16, BUTTON_PRESSED_THICKNESS = 1.02 / 16;

    public static Scale button(Mount mount, Facing facing) {
        double[] u = mount.up(facing);
        return new Scale(u, new double[]{0.5 - 0.5 * u[0], 0.5 - 0.5 * u[1], 0.5 - 0.5 * u[2]}, BUTTON_THICKNESS, BUTTON_PRESSED_THICKNESS);
    }

    /** Repeater torch: slides 2/16 per delay step along the facing axis (delay 1 is the drawn default). {@code delay} may be fractional. */
    public static AnimPose repeaterTorch(Facing facing, double delay) {
        double d = (delay - 1) * 2.0 / 16.0;
        int step = facing.dx + facing.dz; // +1 for east/south, -1 for west/north
        return AnimPose.translation(facing.dx != 0 ? d * step : 0, 0, facing.dz != 0 ? d * step : 0);
    }
}
