package dev.elemore.iroh.anim.render;

import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.pose.AnimPose;
import dev.elemore.iroh.anim.pose.Facing;
import dev.elemore.iroh.anim.pose.ModelSplit;
import dev.elemore.iroh.anim.pose.Mount;
import dev.elemore.iroh.anim.pose.Poses;

/**
 * FWA-3: how the quads of one animated block move. Every FWA-2 pose of the kinds drawn here is linear in {@code f}: a
 * rotation by {@code f * deg1} about a fixed pivot and axis, or a translation by {@code f * t1}. So the pose at f = 1 is
 * read once at animation start and every frame is a few multiplications (no allocation).
 *
 * <p>The overlay draws the model of the NEW state (the one the section mesh will show when the animation ends). A vertex
 * of part {@code j} at frame value {@code f} goes to {@code P_j(f) . P_j(fNew)^-1}: at {@code f == fNew} that is the identity,
 * so the last overlay frame is bit for bit the static mesh (no pop at the hand-over), and at {@code f == fOld} it lands on
 * the old state's model (animReplayTest checks this against the vanilla block models).
 *
 * <p>Part 0 is the static part of split models (gate posts, lever base) or the only part.
 */
public final class AnimParts {
    public static final int MAX = 3;

    public int count;
    public final double[] pivot = new double[MAX * 3], axis = new double[MAX * 3], t1 = new double[MAX * 3], deg1 = new double[MAX];
    /** f of the drawn (new) state: 0 = default model (closed / unpowered), 1 = toggled */
    public double fNew, fOld;
    public AnimKind kind;
    /** gate: facing the leaf poses use; lever: facing + mount (classification of quads into parts) */
    Facing facing;
    Mount mount;

    /**
     * Button (all parts): vanilla's pressed button is a THINNER model (1/16 against 2/16, same base on the surface), not the
     * unpressed one moved in, so the button is scaled along the mount's up vector about its surface plane: thickness
     * {@code (2 - f) / 16}. FWA-2's Poses.button translation would float the released button 1/16 off its wall for the
     * first frames (animReplayTest against the vanilla models; retro-queue RQ-FWA3-a).
     */
    public boolean scaleUp;
    public final double[] up = new double[3], plane = new double[3];

    /** button thickness at f, in blocks */
    static double buttonThickness(double f) {
        return (2 - 0.98 * f) / 16.0; // button.json 2/16, button_pressed.json 1.02/16
    }

    /** The kinds FWA-3 draws. Others (repeater, state kinds of FWA-4) are left to the static mesh. */
    public static boolean drawable(AnimKind k) {
        return switch (k) {
            case DOOR, TRAPDOOR, FENCE_GATE, LEVER, BUTTON -> true;
            default -> false;
        };
    }

    public static double fOf(AnimKind k, AnimState s) {
        return switch (k) {
            case DOOR, TRAPDOOR, FENCE_GATE -> s.bool("open") ? 1 : 0;
            case LEVER, BUTTON -> s.bool("powered") ? 1 : 0;
            default -> 0;
        };
    }

    /** Fill from the old and new state; false when the state lacks a property the pose needs. */
    public boolean set(AnimKind k, AnimState oldS, AnimState newS) {
        kind = k;
        count = 0;
        scaleUp = false;
        fOld = fOf(k, oldS);
        fNew = fOf(k, newS);
        try {
            switch (k) {
                case DOOR -> {
                    facing = facing(newS);
                    one(Poses.door(facing, "right".equals(newS.get("hinge")), 1));
                }
                case TRAPDOOR -> {
                    facing = facing(newS);
                    one(Poses.trapdoor(facing, "top".equals(newS.get("half")), 1));
                }
                case FENCE_GATE -> {
                    facing = facing(newS.bool("open") ? newS : oldS); // the open state's facing (FWA-2 Poses.gateLeaf)
                    add(AnimPose.IDENTITY);
                    add(Poses.gateLeaf(facing, true, 1));
                    add(Poses.gateLeaf(facing, false, 1));
                }
                case LEVER -> {
                    facing = facing(newS);
                    mount = mount(newS);
                    add(AnimPose.IDENTITY);
                    add(Poses.lever(mount, facing, 1));
                    // animReplayTest vs vanilla: FWA-2's wall lever tilts the wrong way (floor and ceiling are right).
                    // RQ-FWA3-a: drop this flip in the same commit that fixes Poses.lever for WALL.
                    if (mount == Mount.WALL)
                        deg1[1] = -deg1[1];
                }
                case BUTTON -> {
                    facing = facing(newS);
                    mount = mount(newS);
                    add(AnimPose.IDENTITY);
                    double[] u = mount.up(facing);
                    for (int a = 0; a < 3; a++) {
                        up[a] = u[a];
                        plane[a] = 0.5 - 0.5 * u[a]; // a point of the face the button sits on
                    }
                    scaleUp = true;
                }
                default -> { return false; }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return true;
    }

    private void one(AnimPose p) { add(p); }

    /** button: the factor that maps the new model's thickness to the thickness at {@code f} */
    public double scaleAt(double f) {
        return buttonThickness(f) / buttonThickness(fNew);
    }

    /** button: (x, y, z) scaled by {@code s} along {@link #up} about {@link #plane}, into out[o..o+2] */
    void scale(double s, double x, double y, double z, float[] out, int o) {
        double d = (x - plane[0]) * up[0] + (y - plane[1]) * up[1] + (z - plane[2]) * up[2];
        double k = (s - 1) * d;
        out[o] = (float) (x + k * up[0]);
        out[o + 1] = (float) (y + k * up[1]);
        out[o + 2] = (float) (z + k * up[2]);
    }

    private void add(AnimPose p) {
        int j = count++;
        pivot[j * 3] = p.px(); pivot[j * 3 + 1] = p.py(); pivot[j * 3 + 2] = p.pz();
        axis[j * 3] = p.kx(); axis[j * 3 + 1] = p.ky(); axis[j * 3 + 2] = p.kz();
        t1[j * 3] = p.tx(); t1[j * 3 + 1] = p.ty(); t1[j * 3 + 2] = p.tz();
        deg1[j] = p.degrees();
    }

    static Facing facing(AnimState s) {
        return Facing.valueOf(s.get("facing").toUpperCase(java.util.Locale.ROOT));
    }

    static Mount mount(AnimState s) {
        return Mount.valueOf(s.get("face").toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * Part of quad {@code q} (its four corners, block-local, as drawn by the NEW state's model). Split kinds map the quad
     * back to the default model's frame with each moving part's inverse pose at {@code fNew} and ask FWA-2's ModelSplit
     * there; a quad no moving part claims stays with part 0. The mapped quad must also stay inside the block: ModelSplit
     * reads one coordinate only, and the wrong part's inverse (an open gate leaf turned about the other post, a lever base
     * turned about the handle pivot) lands outside the block while passing that one-axis test (animReplayTest).
     */
    public int classify(float[] corners) {
        if (count <= 1)
            return 0;
        if (kind == AnimKind.LEVER) // the handle rises above the base in every pose: no inverse needed (and none is safe:
            // a base face turned about the handle pivot can rise above 3.5/16 inside the block)
            return ModelSplit.lever(mount, facing, corners) == ModelSplit.LeverPart.HANDLE ? 1 : 0;
        float[] tmp = new float[12];
        for (int j = 1; j < count; j++) {
            for (int v = 0; v < 4; v++)
                transform(j, -fNew, corners[v * 3], corners[v * 3 + 1], corners[v * 3 + 2], tmp, v * 3);
            boolean inside = true;
            for (int i = 0; i < 12 && inside; i++)
                inside = tmp[i] > -0.02f && tmp[i] < 1.02f;
            boolean mine = inside && kind == AnimKind.FENCE_GATE && gateLeaf(tmp, j == 1);
            if (mine)
                return j;
        }
        return 0;
    }

    /**
     * The leaves' tip faces lie exactly on the middle line (x or z = 8/16), where ModelSplit.gate's "centre below 0.5"
     * rule calls both RIGHT; such a face belongs to the leaf whose inverse pose brought it there (tested in order).
     */
    private boolean gateLeaf(float[] q, boolean left) {
        ModelSplit.GatePart p = ModelSplit.gate(facing, q);
        if (p == (left ? ModelSplit.GatePart.LEFT : ModelSplit.GatePart.RIGHT))
            return true;
        if (p == ModelSplit.GatePart.POST)
            return false;
        int w = facing.axisZ() ? 0 : 2;
        double lo = 1, hi = 0;
        for (int i = 0; i < 4; i++) {
            lo = Math.min(lo, q[i * 3 + w]);
            hi = Math.max(hi, q[i * 3 + w]);
        }
        if (hi - lo >= 1e-4 || Math.abs(lo - 0.5) >= 1e-3)
            return false;
        // a tip face: the left leaf's faces +w (towards the right one), the right leaf's -w (winding normal, CCW outside)
        float ax = q[6] - q[0], ay = q[7] - q[1], az = q[8] - q[2], bx = q[9] - q[3], by = q[10] - q[4], bz = q[11] - q[5];
        float nw = w == 0 ? ay * bz - az * by : ax * by - ay * bx;
        return left == nw > 0;
    }

    /**
     * Moves one point of part j by {@code df} of its pose (rotation {@code df * deg1} about the pivot, then translation
     * {@code df * t1}) into out[o..o+2]. The frame transform {@code P(f) P(fNew)^-1} is this with {@code df = f - fNew}
     * because no kind drawn here both rotates and translates (animReplayTest checks every pose for that).
     */
    void transform(int j, double df, double x, double y, double z, float[] out, int o) {
        double tx = t1[j * 3] * df, ty = t1[j * 3 + 1] * df, tz = t1[j * 3 + 2] * df;
        double deg = deg1[j] * df;
        if (deg == 0) {
            out[o] = (float) (x + tx); out[o + 1] = (float) (y + ty); out[o + 2] = (float) (z + tz);
            return;
        }
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        rotate(j, c, s, x, y, z, out, o);
        out[o] += (float) tx; out[o + 1] += (float) ty; out[o + 2] += (float) tz;
    }

    /** Rodrigues rotation of (x,y,z) about part j's pivot and axis by the angle with cosine c and sine s */
    void rotate(int j, double c, double s, double x, double y, double z, float[] out, int o) {
        double px = pivot[j * 3], py = pivot[j * 3 + 1], pz = pivot[j * 3 + 2];
        double kx = axis[j * 3], ky = axis[j * 3 + 1], kz = axis[j * 3 + 2];
        double vx = x - px, vy = y - py, vz = z - pz;
        double d = kx * vx + ky * vy + kz * vz;
        double cx = ky * vz - kz * vy, cy = kz * vx - kx * vz, cz = kx * vy - ky * vx;
        out[o] = (float) (vx * c + cx * s + kx * d * (1 - c) + px);
        out[o + 1] = (float) (vy * c + cy * s + ky * d * (1 - c) + py);
        out[o + 2] = (float) (vz * c + cz * s + kz * d * (1 - c) + pz);
    }
}
