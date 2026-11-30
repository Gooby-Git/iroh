package dev.elemore.iroh.anim.render;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.pose.AnimTrack;
import dev.elemore.iroh.shaderpack.mesh.WideVertexBuilder;
import net.vulkanmod.render.vertex.VertexBuilder;

/**
 * FWA-3: the transient overlay of one-shot block animations (doors, trapdoors, gates, levers, buttons). Render thread only.
 *
 * <h3>Life of one animated block (FWA-PLAN 4.2)</h3>
 * <ol>
 * <li>{@link #start}: the block is hidden in {@link AnimSectionMask} and its section is remeshed (remesh 1). The overlay
 *     draws from this frame on, holding the OLD pose (= the old static mesh, which the screen still shows): no hole,
 *     and no visible double because both are the same geometry (ARMING).</li>
 * <li>When a section build that used a mask hiding the block is uploaded ({@link #onSectionBuilt}), the clock starts
 *     (RUNNING). So the overlay is on screen one frame before the mask lands and never later. A section that is never
 *     rebuilt (out of view) starts after {@link #ARM_TIMEOUT_TICKS}.</li>
 * <li>At the end of the track the overlay rests at the new state's pose (= identity, the exact static mesh bytes), the
 *     block is shown again and its section remeshed (remesh 2) (ENDING).</li>
 * <li>When a build without the mask lands, the overlay is drawn one more frame (both identical) and dropped.</li>
 * </ol>
 * A new state change of the same block while it animates retargets the track from the current value (FWA-2
 * {@link AnimTrack#retarget} rule) with the newest model; it remeshes again only if the block had already been shown.
 *
 * <p>Cost: idle = nothing here runs (the caller tests {@link #live()} on a plain field once per frame). Active = per
 * animated block a few dozen quads transformed into {@link AnimBatch} native scratch; no allocation per frame (only at
 * start and at the ARMING -> RUNNING switch).
 */
public final class AnimOverlay {
    public static final int MAX_ENTRIES = 64, LAYERS = 5;
    /**
     * a section that is not rebuilt (out of view: the graph only rebuilds what it walks) does not hold the animation longer
     * than this; an important rebuild in view lands in 1-2 frames, far below it
     */
    public static final double ARM_TIMEOUT_TICKS = 10;
    /** the overlay stays at rest until the unmasked mesh lands, at most this long (then the mask is already clear) */
    public static final double UNMASK_TIMEOUT_TICKS = 200;

    public interface Remesher {
        /** remesh the section that contains block (x, y, z), as an important rebuild */
        void remesh(int x, int y, int z);
    }

    static final int ARMING = 0, RUNNING = 1, ENDING = 2, REMOVE = 3;

    static final class Entry {
        int x, y, z;
        AnimQuads quads;
        AnimParts parts;
        AnimTrack track;
        AnimEasing easing;
        double swingTicks, hold, stateTick;
        /** f drawn in the last frame (tests: hand-over invariant) */
        double lastF;
        int state, layerMask;
        boolean landed;
    }

    public final AnimBatch[] batches = new AnimBatch[LAYERS];
    private final Entry[] entries = new Entry[MAX_ENTRIES];
    private int count;
    private final boolean wide;
    private final Remesher remesher;

    /** entries waiting for a section build (ARMING or ENDING); TaskDispatcher skips the callback while 0 */
    public int waiting;
    public long started, remeshRequests, remeshLanded, finished, refused;

    private final double[] cosJ = new double[AnimParts.MAX], sinJ = new double[AnimParts.MAX], dfJ = new double[AnimParts.MAX];
    private final boolean[] identJ = new boolean[AnimParts.MAX], hideJ = new boolean[AnimParts.MAX], tintJ = new boolean[AnimParts.MAX];
    private final double[] tintRef = new double[3 * AnimParts.MAX], tintCur = new double[3 * AnimParts.MAX], rgbTmp = new double[3];
    private final float[] tmp = new float[3];

    public AnimOverlay(VertexBuilder builder, int vertexSize, boolean wide, Remesher remesher) {
        for (int l = 0; l < LAYERS; l++)
            batches[l] = new AnimBatch(l, builder, vertexSize);
        this.wide = wide;
        this.remesher = remesher;
    }

    public boolean live() {
        return count > 0;
    }

    public int count() {
        return count;
    }

    private Entry find(int x, int y, int z) {
        for (int i = 0; i < count; i++) {
            Entry e = entries[i];
            if (e.x == x && e.y == y && e.z == z)
                return e;
        }
        return null;
    }

    /**
     * A drawable one-shot animation of the block at (x, y, z): {@code quads} = the NEW state's model as the mesher writes
     * it, {@code parts} = its poses. {@code swingTicks} = the duration of a full 0 -> 1 swing at the current speed.
     */
    public boolean start(int x, int y, int z, AnimQuads quads, AnimParts parts, double swingTicks, AnimEasing easing, double now) {
        Entry e = find(x, y, z);
        int mask = 0;
        for (int q = 0; q < quads.count; q++)
            mask |= 1 << quads.layer[q];
        if (e == null) {
            if (count == MAX_ENTRIES) {
                refused++;
                return false;
            }
            e = new Entry();
            e.x = x;
            e.y = y;
            e.z = z;
            e.hold = parts.fOld;
            e.state = ARMING;
            e.stateTick = now;
            e.landed = false;
            entries[count++] = e;
            started++;
            hide(e);
        } else {
            double v = value(e, now);
            if (e.state == RUNNING) {
                e.track = AnimTrack.start(parts.startValue(v), parts.fNew, now, swingTicks, easing);
            } else {
                e.hold = parts.startValue(v);
                e.stateTick = now; // each block change re-queues the section build (cancelTasks): the arm window restarts
                if (e.state != ARMING) {
                    e.state = ARMING;
                    e.landed = false;
                    hide(e);
                }
            }
        }
        e.quads = quads;
        e.parts = parts;
        e.easing = easing;
        e.swingTicks = swingTicks;
        e.layerMask = mask;
        recount();
        return true;
    }

    /**
     * A block that cannot be animated now (unsupported model, kind switched off) changed while it animates: show it again
     * at once. The overlay rests at its last target until the unmasked build lands, the same one-build staleness every
     * block change has in the mesher, never a hole.
     */
    public void cancel(int x, int y, int z, double now) {
        Entry e = find(x, y, z);
        if (e == null || e.state >= ENDING)
            return;
        e.track = null;
        toEnding(e, now);
        recount();
    }

    private void hide(Entry e) {
        if (AnimSectionMask.hide(e.x, e.y, e.z)) {
            remeshRequests++;
            remesher.remesh(e.x, e.y, e.z);
        }
    }

    private void toEnding(Entry e, double now) {
        e.state = ENDING;
        e.stateTick = now;
        e.landed = false;
        if (AnimSectionMask.show(e.x, e.y, e.z)) {
            remeshRequests++;
            remesher.remesh(e.x, e.y, e.z);
        }
    }

    private static double value(Entry e, double now) {
        return switch (e.state) {
            case ARMING -> e.hold;
            case RUNNING -> e.track.value(now);
            default -> e.parts.fNew;
        };
    }

    /**
     * A section build was uploaded (TaskDispatcher, render thread). {@code bits} = the mask that build used (null = none).
     */
    public void onSectionBuilt(int originX, int originY, int originZ, long[] bits) {
        for (int i = 0; i < count; i++) {
            Entry e = entries[i];
            if ((e.x & ~15) != originX || (e.y & ~15) != originY || (e.z & ~15) != originZ || e.landed)
                continue;
            boolean hidden = bits != null && AnimSectionMask.test(bits, e.x, e.y, e.z);
            if ((e.state == ARMING && hidden) || (e.state == ENDING && !hidden)) {
                e.landed = true;
                remeshLanded++;
            }
        }
    }

    /** Advance every animation to {@code now} (ticks) and write this frame's overlay vertices. */
    public void frame(double now) {
        for (AnimBatch b : batches)
            b.reset();
        for (int i = 0; i < count; i++) {
            Entry e = entries[i];
            double f;
            switch (e.state) {
                case ARMING -> {
                    f = e.hold;
                    if (e.landed || now - e.stateTick >= ARM_TIMEOUT_TICKS) {
                        e.state = RUNNING;
                        e.track = AnimTrack.start(e.hold, e.parts.fNew, now, e.swingTicks, e.easing);
                    }
                }
                case RUNNING -> {
                    f = e.track.value(now);
                    if (e.track.finished(now)) {
                        f = e.parts.fNew;
                        toEnding(e, now);
                    }
                }
                case ENDING -> {
                    f = e.parts.fNew;
                    if (e.landed || now - e.stateTick >= UNMASK_TIMEOUT_TICKS)
                        e.state = REMOVE; // drawn this frame (the static mesh shows the same bytes), gone the next
                }
                default -> {
                    entries[i] = entries[--count];
                    entries[count] = null;
                    finished++;
                    i--;
                    continue;
                }
            }
            e.lastF = f;
            write(e, f);
        }
        recount();
    }

    private void recount() {
        int w = 0;
        for (int i = 0; i < count; i++)
            if (entries[i].state == ARMING || entries[i].state == ENDING)
                w++;
        waiting = w;
    }

    /** World change: forget everything (the caller clears the mask). */
    public void clear() {
        for (int i = 0; i < count; i++)
            entries[i] = null;
        count = 0;
        waiting = 0;
        for (AnimBatch b : batches)
            b.reset();
    }

    public void free() {
        clear();
        for (AnimBatch b : batches)
            b.free();
    }

    // ------------------------------------------------------------------------------------------------ vertices

    private void write(Entry e, double f) {
        AnimQuads q = e.quads;
        AnimParts p = e.parts;
        for (int j = 0; j < p.count; j++) {
            double df = f - p.fRef[j];
            dfJ[j] = df;
            hideJ[j] = p.hidden(j, f);
            int type = p.type[j];
            boolean moves = type != AnimParts.RIGID || p.deg1[j] != 0 || p.t1[j * 3] != 0 || p.t1[j * 3 + 1] != 0 || p.t1[j * 3 + 2] != 0;
            identJ[j] = df == 0 || !moves;
            tintJ[j] = type == AnimParts.TINT && !identJ[j];
            double r = Math.toRadians(p.deg1[j] * df);
            cosJ[j] = Math.cos(r);
            sinJ[j] = Math.sin(r);
            if (type == AnimParts.SCALE)
                cosJ[j] = p.scaleAt(j, f); // the scale factor rides in the cosine slot (a scaled part has no rotation)
            if (tintJ[j]) {
                AnimParts.tintAt(p.fRef[j], rgbTmp);
                System.arraycopy(rgbTmp, 0, tintRef, j * 3, 3);
                AnimParts.tintAt(f, rgbTmp);
                System.arraycopy(rgbTmp, 0, tintCur, j * 3, 3);
            }
        }
        WideVertexBuilder.QuadContext ctx = wide ? WideVertexBuilder.CONTEXT.get() : null;
        for (int l = 0; l < LAYERS; l++) {
            if ((e.layerMask & 1 << l) == 0)
                continue;
            AnimBatch b = batches[l];
            int first = b.vertices;
            for (int k = 0; k < q.count; k++)
                if (q.layer[k] == l)
                    writeQuad(e, q, p, k, b, ctx);
            int n = b.vertices - first;
            if (n > 0) {
                int r = b.runs++;
                b.runFirst[r] = first;
                b.runVertices[r] = n;
                b.runX[r] = e.x & ~15;
                b.runY[r] = e.y & ~15;
                b.runZ[r] = e.z & ~15;
                b.runBlockId[r] = q.blockId;
            }
        }
    }

    private void writeQuad(Entry e, AnimQuads q, AnimParts p, int k, AnimBatch b, WideVertexBuilder.QuadContext ctx) {
        int j = q.part[k];
        if (hideJ[j])
            return; // not on the model at this f (content that is not there yet, a book not on the shelf)
        boolean ident = identJ[j];
        if (ident && q.cull[k] >= 0 && (q.culledAtRest & 1 << q.cull[k]) != 0)
            return; // the static mesh culls this face at rest
        boolean rot = !ident && p.deg1[j] != 0;
        boolean scl = !ident && p.type[j] == AnimParts.SCALE;
        boolean tint = tintJ[j] && q.tinted[k];
        double c = cosJ[j], s = sinJ[j], df = dfJ[j];
        // rotated face normal (shade ratio, pack vertex normal)
        float nx = q.faceNormal[k * 3], ny = q.faceNormal[k * 3 + 1], nz = q.faceNormal[k * 3 + 2];
        float rnx = nx, rny = ny, rnz = nz;
        if (rot) {
            double kx = p.axis[j * 3], ky = p.axis[j * 3 + 1], kz = p.axis[j * 3 + 2];
            double d = kx * nx + ky * ny + kz * nz;
            rnx = (float) (nx * c + (ky * nz - kz * ny) * s + kx * d * (1 - c));
            rny = (float) (ny * c + (kz * nx - kx * nz) * s + ky * d * (1 - c));
            rnz = (float) (nz * c + (kx * ny - ky * nx) * s + kz * d * (1 - c));
        }
        float ratio = 1f;
        if (rot && q.shaded[k]) {
            float s0 = q.shadeOf(nx, ny, nz);
            ratio = s0 > 1e-6f ? q.shadeOf(rnx, rny, rnz) / s0 : 1f;
        }
        if (ctx != null) {
            ctx.sprite[0] = q.sprite[k * 4];
            ctx.sprite[1] = q.sprite[k * 4 + 1];
            ctx.sprite[2] = q.sprite[k * 4 + 2];
            ctx.sprite[3] = q.sprite[k * 4 + 3];
            ctx.blockOrigin[0] = e.x & 15;
            ctx.blockOrigin[1] = e.y & 15;
            ctx.blockOrigin[2] = e.z & 15;
            ctx.normal[0] = rnx;
            ctx.normal[1] = rny;
            ctx.normal[2] = rnz;
            ctx.emission = q.emission;
            ctx.blockId = q.blockId;
            ctx.renderType = 0; // IRIS-4b: Iris mc_Entity.y is 0 for blocks (was the layer ordinal)
        }
        b.ensure(4 * b.vertexSize);
        long ptr = b.cursor();
        for (int v = 0; v < 4; v++) {
            int i = k * 4 + v;
            float px = q.pos[i * 3], py = q.pos[i * 3 + 1], pz = q.pos[i * 3 + 2];
            if (!ident) {
                if (scl) {
                    p.scale(j, c, px, py, pz, tmp, 0);
                    px = tmp[0]; py = tmp[1]; pz = tmp[2];
                } else if (rot) {
                    p.rotate(j, c, s, px, py, pz, tmp, 0);
                    px = tmp[0]; py = tmp[1]; pz = tmp[2];
                } else {
                    px = (float) (px + p.t1[j * 3] * df);
                    py = (float) (py + p.t1[j * 3 + 1] * df);
                    pz = (float) (pz + p.t1[j * 3 + 2] * df);
                }
            }
            int col = ratio == 1f ? q.color[i] : scale(q.color[i], ratio);
            if (tint)
                col = retint(col, tintRef, tintCur, j * 3);
            b.builder.vertex(ptr, q.baseX + px, q.baseY + py, q.baseZ + pz, col, q.uv[i * 2], q.uv[i * 2 + 1], q.light[i], q.packedNormal[k]);
            ptr += b.vertexSize;
        }
        b.advance(4);
    }

    /**
     * Recolours a tinted vertex: the mesher's colour is {@code shade * tint(fRef)}, and red is never 0 in the dust tint, so
     * the shade is red / tint red; the vertex gets {@code shade * tint(f)}. Alpha kept.
     */
    static int retint(int rgba, double[] ref, double[] cur, int o) {
        double shade = (rgba & 0xFF) / 255.0 / ref[o];
        int r = clamp(shade * cur[o]), g = clamp(shade * cur[o + 1]), b = clamp(shade * cur[o + 2]);
        return rgba & 0xFF000000 | b << 16 | g << 8 | r;
    }

    private static int clamp(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v * 255)));
    }

    /** RGB of an RGBA (memory order, 0xAABBGGRR) colour times r, alpha kept */
    static int scale(int rgba, float r) {
        int c0 = Math.min(255, Math.round((rgba & 0xFF) * r));
        int c1 = Math.min(255, Math.round((rgba >>> 8 & 0xFF) * r));
        int c2 = Math.min(255, Math.round((rgba >>> 16 & 0xFF) * r));
        return rgba & 0xFF000000 | c2 << 16 | c1 << 8 | c0;
    }

    // ------------------------------------------------------------------------------------------------ test access

    /** f the overlay drew for (x, y, z) in the last frame, NaN when it drew nothing there */
    public double drawnValue(int x, int y, int z) {
        Entry e = find(x, y, z);
        return e == null ? Double.NaN : e.lastF;
    }

    /** state of the entry at (x, y, z): -1 none, else ARMING 0 / RUNNING 1 / ENDING 2 / REMOVE 3 */
    public int stateOf(int x, int y, int z) {
        Entry e = find(x, y, z);
        return e == null ? -1 : e.state;
    }
}
