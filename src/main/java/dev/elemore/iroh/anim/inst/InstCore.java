package dev.elemore.iroh.anim.inst;

import dev.elemore.iroh.anim.AnimSectionMask;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;

/**
 * FWA-6: the permanent animation layer (swinging chains and lanterns) without Minecraft or Vulkan: which blocks are
 * hidden from the section mesh, which sections own an instance list, when a section must be rebuilt, and what is drawn.
 * Render thread only. The game side is {@link InstLayer}; the tests drive this class with fakes.
 *
 * <p>Life cycle of a section (consistency by construction, no hole and no double draw):
 * <ul>
 * <li>A mesh worker reports every candidate of the section ({@link InstScan}) and leaves out of the mesh exactly the
 *     masked candidates that have a model; those become the section's instance list when the build LANDS
 *     ({@link #sectionBuilt}). So the static mesh and the instance list on screen always come from the same build.</li>
 * <li>Then the mask is reconciled with what is wanted (layer on, kind enabled, section within the radius, model known):
 *     a difference updates {@link AnimSectionMask} and asks for one important rebuild; until it lands the old pair stays.</li>
 * <li>Grouping (pivot, phase, swing) is read from the live world when a list is (re)uploaded; a block change that can
 *     alter a column marks every section of the column for a parameter refresh (no rebuild: the mesh does not change).</li>
 * <li>A reset section (relocation, unload, world change) frees its list and shows its blocks.</li>
 * </ul>
 * Per frame: one camera-section compare and a settings compare; {@link #plan} walks the sections that own instances.
 * No allocation in steady state.
 */
public final class InstCore {

    /** the world and the GPU as the core sees them */
    public interface Env extends InstRules.View {
        /** ask for an important rebuild of the section with this origin (block coordinates) */
        void remesh(int ox, int oy, int oz);

        /** every section with geometry should be rebuilt (collection was off and turned on) */
        void remeshAll();

        /** upload {@code count} records from {@code ptr}; frees {@code old} (a previous return value, or -1) after the frames in flight; returns the first element index */
        int upload(long owner, long ptr, int count, int old);

        /** free a range returned by {@link #upload} after the frames in flight */
        void free(long owner, int handle);

        /** the model id of a candidate state, building it when needed; -1 = cannot be instanced */
        int ensureModel(Object state);

        /** the vertex range of a model in a layer: first vertex << 32 | vertex count (count 0 = no quads in that layer) */
        long modelRange(int model, int layer);
    }

    public interface Visibility {
        boolean visible(Object owner);
    }

    public interface DrawSink {
        /** one instanced draw: the model's vertex range, the section's instance range, the section origin */
        void draw(int ox, int oy, int oz, int firstVertex, int vertexCount, int firstInstance, int instanceCount);
    }

    /** one section's state */
    public static final class Sec {
        public final long key;
        public final int ox, oy, oz;
        /** the game's section object (visibility), null until a build of it landed */
        public Object owner;
        final long id;
        // the last landed build's candidates
        int n;
        short[] idx = new short[0];
        byte[] code = new byte[0];
        int[] model = new int[0], light = new int[0];
        boolean[] inst = new boolean[0];
        Object[] state = new Object[0];
        final long[] cand = new long[64];
        /** positions this layer hid in AnimSectionMask */
        final long[] mine = new long[64];
        // the uploaded instance list: sorted by model, one run per model
        int handle = -1, count, runs;
        int[] runModel = new int[2], runFirst = new int[2], runCount = new int[2];
        boolean inRadius, radiusKnown, paramsDirty, drawListed;

        Sec(long key, int ox, int oy, int oz, long id) {
            this.key = key;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.id = id;
        }

        public int instances() { return count; }

        /** first element of the uploaded instance list (-1: none) */
        public int handle() { return handle; }

        public boolean hides(int localIdx) { return bit(mine, localIdx); }
    }

    private final Env env;
    private final Long2ObjectOpenHashMap<Sec> sections = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Sec> drawable = new ArrayList<>();
    private final ArrayList<Sec> dirty = new ArrayList<>();
    private final InstRules.Group group = new InstRules.Group();
    private long nextId = 1;
    private long scratch;
    private int scratchCap;
    private final long[] setScratch = new long[64], clearScratch = new long[64];

    // settings and camera (as last applied)
    private boolean active, lantern, chain;
    private int radius = 64;
    private int camSx = Integer.MIN_VALUE, camSy, camSz;
    private double camX, camY, camZ;

    // counters (tests, debug line)
    public long remeshes, uploads, frees;
    public int drawsLastPlan, sectionsLastPlan;

    public InstCore(Env env) {
        this.env = env;
    }

    // ------------------------------------------------------------------------------------------------ settings, camera

    /** wanted state of the layer (master switch, renderer, mode) and the two kinds; returns true if anything changed */
    public boolean configure(boolean active, boolean lantern, boolean chain, int radius) {
        if (active == this.active && lantern == this.lantern && chain == this.chain && radius == this.radius)
            return false;
        this.active = active;
        this.lantern = lantern;
        this.chain = chain;
        boolean radiusChanged = radius != this.radius;
        this.radius = radius;
        for (Sec s : sections.values()) {
            if (radiusChanged) s.radiusKnown = false;
            reconcile(s);
        }
        return true;
    }

    /**
     * Mesh workers report candidates while the layer is active, also with both kinds off: then nothing is hidden or drawn,
     * but switching a kind on rebuilds only the sections that hold candidates (not the whole render distance).
     */
    public boolean collecting() { return active; }

    public int radius() { return radius; }

    /** camera moved: the radius is re-evaluated only when the camera enters another section */
    public void camera(double x, double y, double z) {
        camX = x;
        camY = y;
        camZ = z;
        int sx = (int) Math.floor(x) >> 4, sy = (int) Math.floor(y) >> 4, sz = (int) Math.floor(z) >> 4;
        if (sx == camSx && sy == camSy && sz == camSz)
            return;
        camSx = sx;
        camSy = sy;
        camSz = sz;
        for (Sec s : sections.values()) {
            boolean was = s.inRadius;
            s.radiusKnown = false;
            if (inRadius(s) != was)
                reconcile(s);
        }
    }

    boolean inRadius(Sec s) {
        if (!s.radiusKnown) {
            s.inRadius = withinRadius(s.ox, s.oy, s.oz);
            s.radiusKnown = true;
        }
        return s.inRadius;
    }

    /** the section's centre is within the radius of the camera */
    private boolean withinRadius(int ox, int oy, int oz) {
        double dx = ox + 8 - camX, dy = oy + 8 - camY, dz = oz + 8 - camZ;
        return dx * dx + dy * dy + dz * dz <= (double) radius * radius;
    }

    // ------------------------------------------------------------------------------------------------ build landing

    public Sec get(int x, int y, int z) {
        return sections.get(AnimSectionMask.sectionKey(x, y, z));
    }

    private Sec getOrCreate(int x, int y, int z) {
        long key = AnimSectionMask.sectionKey(x, y, z);
        Sec s = sections.get(key);
        if (s == null) {
            s = new Sec(key, x & ~15, y & ~15, z & ~15, nextId++);
            sections.put(key, s);
        }
        return s;
    }

    /**
     * A build of the section at origin (ox, oy, oz) landed (it is on screen from now on). {@code scan} = its candidates
     * (null: none). Returns the section state (null when the section has nothing for this layer).
     */
    public Sec sectionBuilt(Object owner, int ox, int oy, int oz, InstScan scan) {
        Sec s = sections.get(AnimSectionMask.sectionKey(ox, oy, oz));
        if (s == null) {
            if (scan == null || scan.n == 0)
                return null;
            s = getOrCreate(ox, oy, oz);
        }
        s.owner = owner;
        setCandidates(s, scan);
        upload(s);
        reconcile(s);
        // a column crossing into the sections above / below may have changed at its end
        markDirty(sections.get(AnimSectionMask.sectionKey(ox, oy + 16, oz)));
        markDirty(sections.get(AnimSectionMask.sectionKey(ox, oy - 16, oz)));
        return dropIfEmpty(s) ? null : s;
    }

    private void setCandidates(Sec s, InstScan scan) {
        int n = scan == null ? 0 : scan.n;
        if (s.idx.length < n) {
            int c = Math.max(n, s.idx.length * 2);
            s.idx = new short[c];
            s.code = new byte[c];
            s.model = new int[c];
            s.light = new int[c];
            s.inst = new boolean[c];
            s.state = new Object[c];
        }
        java.util.Arrays.fill(s.cand, 0);
        for (int i = 0; i < n; i++) {
            s.idx[i] = scan.idx[i];
            s.code[i] = scan.code[i];
            s.model[i] = scan.model[i];
            s.light[i] = scan.light[i];
            s.inst[i] = scan.inst[i];
            s.state[i] = scan.state[i];
            setBit(s.cand, scan.idx[i]);
        }
        for (int i = n; i < s.n; i++)
            s.state[i] = null;
        s.n = n;
    }

    private boolean enabled(int code) {
        return active && (code == InstRules.CHAIN ? chain : code == InstRules.LANTERN && lantern);
    }

    /** mask = wanted; one AnimSectionMask update and one rebuild request when it differs */
    private void reconcile(Sec s) {
        long[] set = setScratch, clear = clearScratch;
        java.util.Arrays.fill(set, 0);
        java.util.Arrays.fill(clear, 0);
        boolean any = false;
        boolean radiusOk = inRadius(s);
        for (int i = 0; i < s.n; i++) {
            int li = s.idx[i];
            boolean want = radiusOk && enabled(s.code[i]);
            if (want && s.model[i] < 0)
                want = (s.model[i] = env.ensureModel(s.state[i])) >= 0;
            boolean has = bit(s.mine, li);
            if (want && !has) {
                setBit(set, li);
                any = true;
            } else if (!want && has) {
                setBit(clear, li);
                any = true;
            }
        }
        for (int w = 0; w < 64; w++) { // hidden positions that are no candidates any more
            long stale = s.mine[w] & ~s.cand[w];
            if (stale != 0) {
                clear[w] |= stale;
                any = true;
            }
        }
        if (!any)
            return;
        for (int w = 0; w < 64; w++)
            s.mine[w] = (s.mine[w] | set[w]) & ~clear[w];
        if (AnimSectionMask.update(s.ox, s.oy, s.oz, set, clear)) {
            remeshes++;
            env.remesh(s.ox, s.oy, s.oz);
        }
    }

    // ------------------------------------------------------------------------------------------------ instance lists

    private void markDirty(Sec s) {
        if (s != null && s.count > 0 && !s.paramsDirty) {
            s.paramsDirty = true;
            dirty.add(s);
        }
    }

    /** this build's instance list (its masked candidates with a model), grouped from the live world, sorted by model */
    private void upload(Sec s) {
        int k = 0;
        for (int i = 0; i < s.n; i++)
            if (s.inst[i]) k++;
        if (k == 0) {
            freeList(s);
            return;
        }
        ensureScratch(k);
        s.runs = 0;
        int written = 0;
        // one pass per distinct model (few per section)
        while (written < k) {
            int m = -1;
            for (int i = 0; i < s.n; i++) {
                if (!s.inst[i] || s.model[i] < 0) continue;
                if (m < 0 && !written(s, s.model[i])) m = s.model[i];
            }
            if (m < 0) break;
            int first = written;
            for (int i = 0; i < s.n; i++) {
                if (!s.inst[i] || s.model[i] != m) continue;
                writeRecord(scratch + (long) written * InstRecord.BYTES, s, i);
                written++;
            }
            addRun(s, m, first, written - first);
        }
        s.handle = env.upload(s.id, scratch, written, s.handle);
        s.count = written;
        uploads++;
        if (!s.drawListed) {
            s.drawListed = true;
            drawable.add(s);
        }
    }

    private static boolean written(Sec s, int model) {
        for (int r = 0; r < s.runs; r++)
            if (s.runModel[r] == model) return true;
        return false;
    }

    private static void addRun(Sec s, int model, int first, int count) {
        if (s.runs == s.runModel.length) {
            s.runModel = java.util.Arrays.copyOf(s.runModel, s.runs * 2);
            s.runFirst = java.util.Arrays.copyOf(s.runFirst, s.runs * 2);
            s.runCount = java.util.Arrays.copyOf(s.runCount, s.runs * 2);
        }
        s.runModel[s.runs] = model;
        s.runFirst[s.runs] = first;
        s.runCount[s.runs] = count;
        s.runs++;
    }

    private void writeRecord(long ptr, Sec s, int i) {
        int li = s.idx[i];
        int x = s.ox + (li & 15), z = s.oz + (li >> 4 & 15), y = s.oy + (li >> 8 & 15);
        InstRules.Group g = group;
        InstRules.group(env, x, y, z, s.code[i], g);
        double amp = InstRules.amplitude(g);
        int cycles = InstRules.cycles(g);
        InstRecord.put(ptr,
                InstRecord.word0(li, s.model[i], g.swings ? 1 : 0),
                InstRecord.word1(lightShort(s.light[i]), (g.pivotY - y) * 16),
                InstRecord.word2(InstRules.phase(x, g.topY, z), amp),
                InstRecord.word3(cycles, InstRules.crossCycles(cycles)));
    }

    /** CompressedVertexBuilder.packLight of a LightTexture-packed int (bit 0 cleared: the model vertex owns it) */
    public static int lightShort(int light) {
        return (((light >>> 8) & 0xFF00) | (light & 0xFE)) & 0xFFFE;
    }

    private void ensureScratch(int records) {
        int bytes = records * InstRecord.BYTES;
        if (bytes > scratchCap) {
            int cap = Math.max(bytes, scratchCap * 2);
            scratch = scratch == 0 ? MemoryUtil.nmemAlloc(cap) : MemoryUtil.nmemRealloc(scratch, cap);
            scratchCap = cap;
        }
    }

    private void freeList(Sec s) {
        if (s.handle >= 0) {
            env.free(s.id, s.handle);
            frees++;
        }
        s.handle = -1;
        s.count = 0;
        s.runs = 0;
        if (s.drawListed) {
            s.drawListed = false;
            drawable.remove(s);
        }
    }

    private boolean dropIfEmpty(Sec s) {
        if (s.n != 0 || s.count != 0)
            return false;
        for (long w : s.mine)
            if (w != 0) return false;
        sections.remove(s.key);
        if (s.paramsDirty) dirty.remove(s);
        return true;
    }

    // ------------------------------------------------------------------------------------------------ events

    /**
     * A block changed at (x, y, z) (the world already holds the new state). {@code oldCode} / {@code newCode} are
     * InstRules codes of the two states (CHAIN / LANTERN for candidates); {@code newState} is the new state (opaque).
     * Hides a new candidate at once when it will be instanced (so the rebuild the change causes already leaves it out),
     * shows a removed one, and marks the column's sections for a parameter refresh.
     */
    public void blockChanged(int x, int y, int z, int oldCode, int newCode, Object newState) {
        boolean oldCand = oldCode == InstRules.CHAIN || oldCode == InstRules.LANTERN;
        boolean newCand = newCode == InstRules.CHAIN || newCode == InstRules.LANTERN;
        if (newCand && enabled(newCode) && withinRadius(x & ~15, y & ~15, z & ~15) && env.ensureModel(newState) >= 0) {
            Sec s = getOrCreate(x, y, z);
            int li = (x & 15) | (z & 15) << 4 | (y & 15) << 8;
            if (!bit(s.mine, li)) {
                setBit(s.mine, li);
                setBit(s.cand, li); // until the build lands (it replaces the candidate set)
                AnimSectionMask.update(s.ox, s.oy, s.oz, single(li), null);
            }
        } else if (oldCand) {
            Sec s = get(x, y, z);
            int li = (x & 15) | (z & 15) << 4 | (y & 15) << 8;
            if (s != null && bit(s.mine, li)) {
                clearBit(s.mine, li);
                long[] c = single(li);
                AnimSectionMask.update(s.ox, s.oy, s.oz, null, c);
            }
        }
        if (sections.isEmpty())
            return;
        // the column through (x, z) around y: its members' sections refresh their parameters
        int lo = y, hi = y;
        while (hi - y < InstRules.MAX_LENGTH && isMember(env.code(x, hi + 1, z))) hi++;
        while (y - lo < InstRules.MAX_LENGTH && isMember(env.code(x, lo - 1, z))) lo--;
        for (int sy = (lo - 1) >> 4; sy <= (hi + 1) >> 4; sy++)
            markDirty(sections.get(AnimSectionMask.sectionKey(x, sy << 4, z)));
    }

    private static boolean isMember(int code) {
        return code == InstRules.CHAIN || code == InstRules.LANTERN;
    }

    private final long[] singleScratch = new long[64];

    private long[] single(int li) {
        java.util.Arrays.fill(singleScratch, 0);
        setBit(singleScratch, li);
        return singleScratch;
    }

    /** the section left the grid (relocation, unload) or the world changed: free its list and show its blocks */
    public void sectionReset(Sec s) {
        if (s == null || sections.get(s.key) != s)
            return;
        freeList(s);
        boolean any = false;
        for (long w : s.mine) any |= w != 0;
        if (any)
            AnimSectionMask.update(s.ox, s.oy, s.oz, null, s.mine);
        java.util.Arrays.fill(s.mine, 0);
        s.n = 0;
        java.util.Arrays.fill(s.state, null);
        s.owner = null;
        sections.remove(s.key);
        if (s.paramsDirty) {
            s.paramsDirty = false;
            dirty.remove(s);
        }
    }

    /** every section reset (world change / grid rebuild) */
    public void clear() {
        for (Sec s : new ArrayList<>(sections.values()))
            sectionReset(s);
        dirty.clear();
        drawable.clear();
        camSx = Integer.MIN_VALUE;
    }

    /** once per frame: refresh the parameters of at most {@code budget} sections whose columns changed */
    public void frame(int budget) {
        for (int n = 0; n < budget && !dirty.isEmpty(); n++) {
            Sec s = dirty.remove(dirty.size() - 1);
            s.paramsDirty = false;
            if (sections.get(s.key) == s && s.count > 0)
                upload(s);
        }
    }

    // ------------------------------------------------------------------------------------------------ drawing

    /** this frame's draws of one layer: sections that own instances and are visible this frame */
    public int plan(int layer, Visibility vis, DrawSink sink) {
        int draws = 0, secs = 0;
        for (int i = 0, n = drawable.size(); i < n; i++) {
            Sec s = drawable.get(i);
            if (s.owner == null || !vis.visible(s.owner))
                continue;
            boolean drew = false;
            for (int r = 0; r < s.runs; r++) {
                long range = env.modelRange(s.runModel[r], layer);
                int count = (int) range;
                if (count == 0)
                    continue;
                sink.draw(s.ox, s.oy, s.oz, (int) (range >>> 32), count, s.handle + s.runFirst[r], s.runCount[r]);
                draws++;
                drew = true;
            }
            if (drew) secs++;
        }
        drawsLastPlan = draws;
        sectionsLastPlan = secs;
        return draws;
    }

    public boolean anyDrawable() { return !drawable.isEmpty(); }

    public int sectionCount() { return sections.size(); }

    public int drawableCount() { return drawable.size(); }

    public int instanceCount() {
        int c = 0;
        for (int i = 0; i < drawable.size(); i++) c += drawable.get(i).count;
        return c;
    }

    /** instance records of a section's current list (tests): 4 ints per record, in list order */
    public int[] records(Sec s, java.util.function.LongFunction<int[]> reader) {
        return reader.apply(((long) s.handle << 32) | s.count);
    }

    static boolean bit(long[] b, int i) { return (b[i >> 6] & (1L << (i & 63))) != 0; }

    static void setBit(long[] b, int i) { b[i >> 6] |= 1L << (i & 63); }

    static void clearBit(long[] b, int i) { b[i >> 6] &= ~(1L << (i & 63)); }
}
