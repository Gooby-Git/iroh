package dev.elemore.iroh.anim.kinds;

/**
 * FWA-4: how the quads of one state-animated block move, as plain data (Minecraft-free). Built by {@link StateKinds} from the
 * old and new state, read by the overlay through {@code AnimParts}.
 *
 * <p>Every part has a value {@code g(f) = ga + gb * f} (for visibility), a transform type and the f of the model its quads are
 * taken from ({@link #fRef}): the overlay moves a vertex of part j by the pose at {@code f} relative to the pose at
 * {@code fRef[j]}, so the part is exactly its own model at {@code fRef} and lands on the other model's geometry at the other
 * end. A part that exists only in the OLD model (a book leaving a shelf, the flames of a campfire going out) takes its quads
 * from the old model ({@link #usesOld}); everything static comes from the NEW model, so the last frame of the overlay is the
 * static mesh of the new state byte for byte.
 */
public final class KindPlan {
    public static final int MAX = 8;
    /** rotation by {@code deg1 * df} about pivot / axis, plus translation {@code t1 * df} */
    public static final int RIGID = 0;
    /** scale along {@link #up} about the plane point {@link #plane}, factor = size(f) / size(fRef) */
    public static final int SCALE = 1;
    /** vertex colour of tinted quads follows the redstone power colour at f */
    public static final int TINT = 2;
    public static final int SIZE_LINEAR = 0, SIZE_BUTTON = 1;

    /** part of a quad (4 corners, block-local, 12 floats) of the new (fromNew) or old model; -1 = not drawn */
    public interface Classifier {
        int part(float[] corners, boolean fromNew);
    }

    public int count;
    public double fOld, fNew;
    /** true: f is an absolute coordinate of the state (a retarget keeps the current value); false: 0 old, 1 new of this plan */
    public boolean absolute = true;
    public boolean usesOld;
    public Classifier classifier;
    public final int[] type = new int[MAX], sizeKind = new int[MAX];
    public final double[] fRef = new double[MAX], ga = new double[MAX], gb = new double[MAX], deg1 = new double[MAX];
    public final boolean[] hideLow = new boolean[MAX], hideHigh = new boolean[MAX];
    public final double[] pivot = new double[MAX * 3], axis = new double[MAX * 3], t1 = new double[MAX * 3],
            up = new double[MAX * 3], plane = new double[MAX * 3];

    /** part 0 of every plan: whatever does not move (from the new model) */
    public KindPlan(double fOld, double fNew) {
        this.fOld = fOld;
        this.fNew = fNew;
        add(RIGID, fNew);
        axis[1] = 1;
    }

    /** a new part whose quads come from the model at {@code ref} (fOld or fNew); g(f) = f unless set */
    public int add(int type, double ref) {
        int j = count++;
        this.type[j] = type;
        fRef[j] = ref;
        gb[j] = 1;
        axis[j * 3 + 1] = 1;
        if (ref == fOld && ref != fNew) usesOld = true;
        return j;
    }

    public int translate(double ref, double tx, double ty, double tz) {
        int j = add(RIGID, ref);
        t1[j * 3] = tx;
        t1[j * 3 + 1] = ty;
        t1[j * 3 + 2] = tz;
        return j;
    }

    public int rotate(double ref, double[] pivot, double[] axis, double deg) {
        int j = add(RIGID, ref);
        for (int a = 0; a < 3; a++) {
            this.pivot[j * 3 + a] = pivot[a];
            this.axis[j * 3 + a] = axis[a];
        }
        deg1[j] = deg;
        return j;
    }

    public int scale(double ref, int sizeKind, double[] up, double[] plane) {
        int j = add(SCALE, ref);
        this.sizeKind[j] = sizeKind;
        for (int a = 0; a < 3; a++) {
            this.up[j * 3 + a] = up[a];
            this.plane[j * 3 + a] = plane[a];
        }
        return j;
    }

    /** visibility value of part j: g = ga + gb f; hidden when g <= 0 (hideLow) or g >= 1 (hideHigh) */
    public KindPlan visible(int j, double ga, double gb, boolean low, boolean high) {
        this.ga[j] = ga;
        this.gb[j] = gb;
        hideLow[j] = low;
        hideHigh[j] = high;
        return this;
    }
}
