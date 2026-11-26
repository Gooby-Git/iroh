package dev.elemore.iroh.anim.render;

import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.anim.kinds.KindPlan;
import dev.elemore.iroh.anim.kinds.RedstoneTint;
import dev.elemore.iroh.anim.kinds.StateKinds;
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
 *
 * <p>FWA-4 adds per-part kinds on the same footing: a part may SCALE along an axis about a plane (button thickness,
 * campfire flames, the end portal eye), TINT (redstone dust colour), be hidden by its value g(f) (content that is absent at
 * f = 0, a book that is not on the shelf yet), and take its quads from the OLD state's model ({@link #fRef}); see
 * {@link KindPlan} and {@link #assemble}. Every part's pose is relative to {@code fRef[j]}: the f of the model whose quads it
 * draws (the new state's f for all FWA-3 kinds).
 */
public final class AnimParts {
    public static final int MAX = KindPlan.MAX;
    public static final int RIGID = KindPlan.RIGID, SCALE = KindPlan.SCALE, TINT = KindPlan.TINT;

    public int count;
    public final double[] pivot = new double[MAX * 3], axis = new double[MAX * 3], t1 = new double[MAX * 3], deg1 = new double[MAX];
    /** f of the drawn (new) state: 0 = default model (closed / unpowered), 1 = toggled */
    public double fNew, fOld;
    public AnimKind kind;
    /** gate: facing the leaf poses use; lever: facing + mount (classification of quads into parts) */
    Facing facing;
    Mount mount;

    /** per part: transform type, size model of a SCALE part, f of the model the quads come from, visibility g = ga + gb f */
    public final int[] type = new int[MAX], sizeKind = new int[MAX];
    public final double[] fRef = new double[MAX], ga = new double[MAX], gb = new double[MAX];
    public final boolean[] hideLow = new boolean[MAX], hideHigh = new boolean[MAX];
    /** SCALE parts: unit vector the part grows along, and a point of the plane it grows from */
    public final double[] up = new double[MAX * 3], plane = new double[MAX * 3];
    /** f is an absolute coordinate of the state (a retarget keeps the current value) */
    public boolean absolute = true;
    private KindPlan plan;

    /** the animation value to start a retargeted track from: the current one, or this plan's own start when f is relative */
    public double startValue(double current) {
        return absolute ? current : fOld;
    }

    /** any part draws its quads from the old model: {@link #assemble} needs the old state's capture */
    public boolean usesOld() {
        return plan != null && plan.usesOld;
    }

    /** the state-animated kinds of FWA-4 draw through {@link KindPlan} */
    public boolean isState() {
        return plan != null;
    }

    /** SCALE part j: size(f) / size(fRef) */
    public double scaleAt(int j, double f) {
        return size(j, f) / size(j, fRef[j]);
    }

    private double size(int j, double f) {
        return sizeKind[j] == KindPlan.SIZE_BUTTON ? Poses.BUTTON_THICKNESS + (Poses.BUTTON_PRESSED_THICKNESS - Poses.BUTTON_THICKNESS) * f : f;
    }

    /** part j is hidden at f (g outside the open interval) */
    public boolean hidden(int j, double f) {
        double g = ga[j] + gb[j] * f;
        return hideLow[j] && g <= 1e-3 || hideHigh[j] && g >= 1 - 1e-3;
    }

    /** TINT: the dust colour at f (rgb 0..1) */
    public static void tintAt(double f, double[] out) {
        RedstoneTint.rgb(RedstoneTint.powerOf(f), out);
    }

    /** SCALE part j: (x, y, z) scaled by {@code s} along its up vector about its plane, into out[o..o+2] */
    void scale(int j, double s, double x, double y, double z, float[] out, int o) {
        double ux = up[j * 3], uy = up[j * 3 + 1], uz = up[j * 3 + 2];
        double d = (x - plane[j * 3]) * ux + (y - plane[j * 3 + 1]) * uy + (z - plane[j * 3 + 2]) * uz;
        double k = (s - 1) * d;
        out[o] = (float) (x + k * ux);
        out[o + 1] = (float) (y + k * uy);
        out[o + 2] = (float) (z + k * uz);
    }

    /** The kinds the overlay draws (FWA-3 and FWA-4). Others (vault, jukebox: no geometry to move) are left to the static mesh. */
    public static boolean drawable(AnimKind k) {
        return switch (k) {
            case DOOR, TRAPDOOR, FENCE_GATE, LEVER, BUTTON -> true;
            default -> StateKinds.handles(k);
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
        plan = null;
        absolute = true;
        fOld = fOf(k, oldS);
        fNew = fOf(k, newS);
        if (StateKinds.handles(k))
            return setState(StateKinds.plan(k, oldS, newS));
        try {
            switch (k) {
                case DOOR -> {
                    facing = facing(newS);
                    add(Poses.door(facing, "right".equals(newS.get("hinge")), 1));
                }
                case TRAPDOOR -> {
                    facing = facing(newS);
                    add(Poses.trapdoor(facing, "top".equals(newS.get("half")), 1));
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
                }
                case BUTTON -> {
                    facing = facing(newS);
                    mount = mount(newS);
                    int j = count++; // one part, a scale along the mount's up vector about its surface (Poses.button)
                    Poses.Scale sc = Poses.button(mount, facing);
                    type[j] = SCALE;
                    sizeKind[j] = KindPlan.SIZE_BUTTON;
                    fRef[j] = fNew;
                    for (int a = 0; a < 3; a++) {
                        up[a] = sc.up()[a];
                        plane[a] = sc.plane()[a];
                    }
                }
                default -> { return false; }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return true;
    }


    /** FWA-4: take the parts from a state kind's plan; false when there is nothing to move */
    private boolean setState(KindPlan p) {
        if (p == null)
            return false;
        plan = p;
        fOld = p.fOld;
        fNew = p.fNew;
        absolute = p.absolute;
        count = p.count;
        for (int j = 0; j < count; j++) {
            type[j] = p.type[j];
            sizeKind[j] = p.sizeKind[j];
            fRef[j] = p.fRef[j];
            ga[j] = p.ga[j];
            gb[j] = p.gb[j];
            hideLow[j] = p.hideLow[j];
            hideHigh[j] = p.hideHigh[j];
            deg1[j] = p.deg1[j];
            for (int a = 0; a < 3; a++) {
                pivot[j * 3 + a] = p.pivot[j * 3 + a];
                axis[j * 3 + a] = p.axis[j * 3 + a];
                t1[j * 3 + a] = p.t1[j * 3 + a];
                up[j * 3 + a] = p.up[j * 3 + a];
                plane[j * 3 + a] = p.plane[j * 3 + a];
            }
        }
        return true;
    }

    /**
     * The quads the overlay draws, with their parts set. FWA-3 kinds: the new model's quads classified by {@link #classify}.
     * State kinds: the new model's quads plus, for parts that only the old model has, the old model's quads ({@code old} may
     * be null when {@link #usesOld} is false); the plan's classifier picks the part of each quad of each model (-1 = dropped).
     * Null when the old capture is needed and missing. The new capture is reused when nothing is added to it.
     */
    public AnimQuads assemble(AnimQuads nq, AnimQuads old) {
        float[] c = new float[12];
        if (plan == null) {
            for (int k = 0; k < nq.count; k++) {
                System.arraycopy(nq.pos, k * 12, c, 0, 12);
                nq.part[k] = (byte) classify(c);
            }
            return nq;
        }
        if (plan.usesOld && old == null)
            return null;
        AnimQuads out = nq.emptyLike(nq.count + (old == null ? 0 : old.count));
        for (int m = 0; m < 2; m++) {
            AnimQuads src = m == 0 ? nq : old;
            if (src == null)
                continue;
            for (int k = 0; k < src.count; k++) {
                System.arraycopy(src.pos, k * 12, c, 0, 12);
                int part = plan.classifier.part(c, m == 0);
                if (part >= 0)
                    out.copyQuad(src, k, part);
            }
        }
        return out;
    }

    private void add(AnimPose p) {
        int j = count++;
        type[j] = RIGID;
        fRef[j] = fNew;
        gb[j] = 1;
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

    /** the quad (already mapped back to the default model's frame) belongs to the left / right leaf: ModelSplit's rule, tie included */
    private boolean gateLeaf(float[] q, boolean left) {
        return ModelSplit.gate(facing, q) == (left ? ModelSplit.GatePart.LEFT : ModelSplit.GatePart.RIGHT);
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
