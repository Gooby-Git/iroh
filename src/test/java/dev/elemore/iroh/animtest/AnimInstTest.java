package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.inst.InstCore;
import dev.elemore.iroh.anim.inst.InstRecord;
import dev.elemore.iroh.anim.inst.InstRules;
import dev.elemore.iroh.anim.inst.InstScan;
import org.lwjgl.system.MemoryUtil;

import java.util.*;

/**
 * FWA-6, headless (no game, no GPU): ./gradlew animInstTest ; last line "# animinst PASS n/n".
 * <ul>
 * <li>grouping rules ({@link InstRules}): lone lantern, chain columns with a lantern / free / grounded end, a column
 *     across two sections, long columns, sideways chains, phase and motion per group;</li>
 * <li>record packing round trip ({@link InstRecord});</li>
 * <li>life cycle ({@link InstCore}) against a fake world, fake mesher and fake GPU: load, place, break, grounding, a
 *     column across sections, chunk unload (section reset), radius, settings off; after every landing each candidate is
 *     drawn exactly once (static mesh XOR instance list: no hole, no double), and the rebuild count per event;</li>
 * <li>drawing: only visible sections that own instances; nothing when both kinds are off or nothing is in range;</li>
 * <li>steady state: 0 bytes allocated per frame (ThreadMXBean, &lt; 16 KB over 20 000 frames).</li>
 * </ul>
 */
public class AnimInstTest {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    // ------------------------------------------------------------------------------------------------ fake world

    /** block codes by position; anything absent is AIR. States: Integer model kinds (1 lantern, 2 chain). */
    static final Map<Long, Integer> WORLD = new HashMap<>();

    static long key(int x, int y, int z) { return ((long) x & 0x1FFFFF) << 42 | ((long) z & 0x1FFFFF) << 21 | ((long) y & 0x1FFFFF); }

    static int code(int x, int y, int z) { return WORLD.getOrDefault(key(x, y, z), InstRules.AIR); }

    static void set(int x, int y, int z, int code) {
        if (code == InstRules.AIR) WORLD.remove(key(x, y, z));
        else WORLD.put(key(x, y, z), code);
    }

    static final InstRules.View VIEW = AnimInstTest::code;

    // ------------------------------------------------------------------------------------------------ fake GPU + mesher

    static final class Fake implements InstCore.Env {
        final Map<Integer, int[]> ranges = new HashMap<>(); // handle -> records (4 ints each)
        int nextHandle = 0, live, frees;
        final Map<Long, int[]> remeshQueue = new LinkedHashMap<>();
        int remeshAlls;
        boolean noModels;

        public int code(int x, int y, int z) { return AnimInstTest.code(x, y, z); }

        public void remesh(int ox, int oy, int oz) { remeshQueue.put(key(ox, oy, oz), new int[]{ox, oy, oz}); }

        public void remeshAll() { remeshAlls++; }

        public int upload(long owner, long ptr, int count, int old) {
            if (old >= 0) free(owner, old);
            int[] r = new int[count * 4];
            for (int i = 0; i < r.length; i++) r[i] = MemoryUtil.memGetInt(ptr + i * 4L);
            int h = nextHandle;
            nextHandle += count;
            ranges.put(h, r);
            live++;
            return h;
        }

        public void free(long owner, int handle) {
            if (ranges.remove(handle) != null) {
                live--;
                frees++;
            }
        }

        public int ensureModel(Object state) { return noModels ? -1 : (Integer) state - 1; } // lantern 0, chain 1

        public long modelRange(int model, int layer) {
            if (layer != 2) return 0; // both models in the cutout layer
            return model == 0 ? (0L << 32 | 80) : (80L << 32 | 16);
        }
    }

    static Fake env;
    static InstCore core;
    /** the published model table the mesh workers read (fake: ensureModel publishes at once) */
    static int published(int code) { return env.noModels ? -1 : code == InstRules.LANTERN ? 0 : 1; }

    /** per section origin key: the positions the landed build meshed statically (candidates only) */
    static final Map<Long, Set<Integer>> STATIC = new HashMap<>();
    static final Map<Long, InstCore.Sec> SECS = new HashMap<>();
    static int builds;

    /** the mesher's candidate handling (BuildTask) for the section at (ox, oy, oz), then the landing */
    static void build(int ox, int oy, int oz, boolean collect) {
        long[] bits = AnimSectionMask.bitsFor(ox, oy, oz);
        InstScan scan = null;
        Set<Integer> stat = new HashSet<>();
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++) {
                    int c = code(ox + x, oy + y, oz + z);
                    if (c != InstRules.CHAIN && c != InstRules.LANTERN) continue;
                    int li = x | z << 4 | y << 8;
                    boolean hidden = bits != null && AnimSectionMask.test(bits, x, y, z);
                    int model = hidden ? published(c) : -1;
                    boolean inst = hidden && model >= 0;
                    if (collect) {
                        if (scan == null) scan = new InstScan();
                        scan.add(li, c, model, 0x00F000F0, inst, c == InstRules.LANTERN ? 1 : 2);
                    }
                    if (!inst) stat.add(li);
                }
        builds++;
        STATIC.put(key(ox, oy, oz), stat);
        Object owner = "sec" + ox + "," + oy + "," + oz;
        InstCore.Sec s = core.sectionBuilt(owner, ox, oy, oz, scan);
        if (s != null) SECS.put(key(ox, oy, oz), s);
        else SECS.remove(key(ox, oy, oz));
    }

    /** process the rebuild requests (each lands at once) until none is left; returns the number of builds */
    static int settle(boolean collect) {
        int n = 0;
        while (!env.remeshQueue.isEmpty()) {
            Iterator<int[]> it = env.remeshQueue.values().iterator();
            int[] o = it.next();
            it.remove();
            build(o[0], o[1], o[2], collect);
            if (++n > 100) break;
        }
        return n;
    }

    /** every candidate of the section is drawn exactly once: static (this build) XOR in the section's instance list */
    static boolean drawnOnce(int ox, int oy, int oz) {
        Set<Integer> stat = STATIC.getOrDefault(key(ox, oy, oz), Set.of());
        Set<Integer> inst = new HashSet<>();
        InstCore.Sec s = SECS.get(key(ox, oy, oz));
        int[] rec = s == null ? new int[0] : records(s);
        for (int i = 0; i < rec.length; i += 4) inst.add(InstRecord.localIdx(rec[i]));
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++) {
                    int c = code(ox + x, oy + y, oz + z);
                    if (c != InstRules.CHAIN && c != InstRules.LANTERN) continue;
                    int li = x | z << 4 | y << 8;
                    if (stat.contains(li) == inst.contains(li)) return false;
                }
        return true;
    }

    static int[] records(InstCore.Sec s) {
        int[] r = s == null || s.handle() < 0 ? null : env.ranges.get(s.handle());
        return r == null ? new int[0] : r;
    }

    static int[] recordAt(InstCore.Sec s, int localIdx) {
        int[] r = records(s);
        for (int i = 0; i < r.length; i += 4) if (InstRecord.localIdx(r[i]) == localIdx) return Arrays.copyOfRange(r, i, i + 4);
        return null;
    }

    static int li(int x, int y, int z) { return (x & 15) | (z & 15) << 4 | (y & 15) << 8; }

    static void reset(boolean lantern, boolean chain) {
        WORLD.clear();
        STATIC.clear();
        SECS.clear();
        AnimSectionMask.clear();
        env = new Fake();
        core = new InstCore(env);
        core.camera(8, 70, 8);
        core.configure(true, lantern, chain, 64);
        builds = 0;
    }

    // ------------------------------------------------------------------------------------------------ cases

    static void rules() {
        InstRules.Group g = new InstRules.Group();
        WORLD.clear();
        set(0, 70, 0, InstRules.SOLID);
        set(0, 69, 0, InstRules.LANTERN);
        check(InstRules.group(VIEW, 0, 69, 0, InstRules.LANTERN, g) && g.pivotY == 70 && g.length == 1 && g.swings,
                "lone hanging lantern: pivot at its own top face (y+1), length 1, swings");
        WORLD.clear();
        set(0, 70, 0, InstRules.SOLID);
        for (int y = 67; y <= 69; y++) set(0, y, 0, InstRules.CHAIN);
        set(0, 66, 0, InstRules.LANTERN);
        boolean same = true;
        int phase0 = -1;
        for (int y = 66; y <= 69; y++) {
            InstRules.group(VIEW, 0, y, 0, code(0, y, 0), g);
            same &= g.pivotY == 70 && g.topY == 69 && g.length == 4 && g.swings;
        }
        check(same, "3 chains + lantern under a block: one group, every member pivot 70 (top chain's top face), length 4, swings");
        WORLD.clear();
        for (int y = 67; y <= 69; y++) set(0, y, 0, InstRules.CHAIN);
        InstRules.group(VIEW, 0, 68, 0, InstRules.CHAIN, g);
        check(g.swings && g.length == 3 && g.pivotY == 70, "a chain column with a free (air) end swings; nothing above still hangs from its top");
        set(0, 66, 0, InstRules.SOLID);
        InstRules.group(VIEW, 0, 67, 0, InstRules.CHAIN, g);
        check(!g.swings && InstRules.amplitude(g) == 0, "a column resting on a solid block is held at both ends: no swing, amplitude 0");
        set(0, 66, 0, InstRules.LANTERN);
        set(0, 65, 0, InstRules.SOLID);
        InstRules.group(VIEW, 0, 66, 0, InstRules.LANTERN, g);
        check(g.swings && g.length == 4, "a lantern at the bottom swings even with a block under it (it hangs 1/16 above)");
        WORLD.clear();
        set(0, 70, 0, InstRules.CHAIN);
        set(0, 69, 0, InstRules.SOLID); // a sideways chain / standing lantern counts as solid
        InstRules.group(VIEW, 0, 70, 0, InstRules.CHAIN, g);
        check(!g.swings, "an upright chain on a sideways chain (SOLID code) is grounded");
        WORLD.clear();
        for (int y = 60; y < 60 + InstRules.MAX_LENGTH + 4; y++) set(0, y, 0, InstRules.CHAIN);
        InstRules.group(VIEW, 0, 70, 0, InstRules.CHAIN, g);
        check(!g.swings, "a column longer than MAX_LENGTH (" + InstRules.MAX_LENGTH + ") does not swing");
        WORLD.clear();
        // a column across a section boundary (y 63 | 64): both halves see the same group
        for (int y = 60; y <= 67; y++) set(5, y, 5, InstRules.CHAIN);
        set(5, 59, 5, InstRules.LANTERN);
        InstRules.Group a = new InstRules.Group(), b = new InstRules.Group();
        InstRules.group(VIEW, 5, 62, 5, InstRules.CHAIN, a);
        InstRules.group(VIEW, 5, 66, 5, InstRules.CHAIN, b);
        check(a.pivotY == b.pivotY && a.topY == b.topY && a.length == b.length && a.length == 9 && a.swings,
                "a column across sections: members below and above the boundary get the same group (pivot " + a.pivotY + ", length " + a.length + ")");
        // motion
        InstRules.Group g1 = new InstRules.Group(), g4 = new InstRules.Group();
        WORLD.clear();
        set(0, 69, 0, InstRules.LANTERN);
        InstRules.group(VIEW, 0, 69, 0, InstRules.LANTERN, g1);
        for (int y = 67; y <= 69; y++) set(1, y, 0, InstRules.CHAIN);
        set(1, 66, 0, InstRules.LANTERN);
        InstRules.group(VIEW, 1, 66, 0, InstRules.LANTERN, g4);
        check(InstRules.amplitude(g4) < InstRules.amplitude(g1) && InstRules.cycles(g4) < InstRules.cycles(g1) && InstRules.cycles(g4) >= 1,
                "longer groups: smaller angle and slower sway (pendulum)");
        int c1 = InstRules.cycles(g1);
        check(InstRules.crossCycles(c1) != c1 && c1 * 1.0 / InstRules.TIME_WRAP > 0.2 && c1 * 1.0 / InstRules.TIME_WRAP < 1.0,
                "sway cycles are whole cycles of the time wrap (" + c1 + " per " + InstRules.TIME_WRAP + " s), cross sway differs");
        double p0 = InstRules.phase(1, 69, 0), p1 = InstRules.phase(2, 69, 0), p2 = InstRules.phase(1, 69, 0);
        check(p0 == p2 && p0 != p1 && p0 >= 0 && p0 < 1, "phase: stable for a position, different for a neighbour column, in [0, 1)");
    }

    static void records() {
        long p = MemoryUtil.nmemAlloc(16);
        int[][] cases = {{0, 0, 0, 16}, {4095, 4095, 0xFFFF, 32 * 16}, {li(15, 15, 15), 7, 0xF0F0, -16}};
        boolean ok = true;
        for (int[] c : cases) {
            InstRecord.put(p, InstRecord.word0(c[0], c[1], 1), InstRecord.word1(c[2], c[3]), InstRecord.word2(0.75, 0.06), InstRecord.word3(853, 1170));
            int w0 = MemoryUtil.memGetInt(p), w1 = MemoryUtil.memGetInt(p + 4), w2 = MemoryUtil.memGetInt(p + 8);
            ok &= InstRecord.localIdx(w0) == c[0] && InstRecord.model(w0) == c[1] && InstRecord.light(w1) == (c[2] & 0xFFFE)
                    && InstRecord.pivot16(w1) == c[3] && Math.abs(InstRecord.phase(w2) - 0.75) < 1e-4 && Math.abs(InstRecord.amplitude(w2) - 0.06) < 1e-5;
        }
        check(ok, "record round trip: local index, model, light (bit 0 left to the model), signed pivot, phase, amplitude");
        int lt = (12 << 20) | (3 << 4); // sky 12, block 3
        check(InstCore.lightShort(lt) == ((12 << 12 | 3 << 4) & 0xFFFE), "instance light = CompressedVertexBuilder.packLight of the block light, sprite bit cleared");
        MemoryUtil.nmemFree(p);
    }

    static void lifecycle() {
        // (a) load: a section with a hanging lantern under a block, in range
        reset(true, true);
        set(5, 75, 5, InstRules.SOLID);
        set(5, 74, 5, InstRules.LANTERN);
        build(0, 64, 0, true);
        check(drawnOnce(0, 64, 0) && env.remeshQueue.size() == 1, "load: first build meshes the lantern statically, then asks for ONE rebuild with it masked");
        int n = settle(true);
        InstCore.Sec s = SECS.get(key(0, 64, 0));
        check(n == 1 && s != null && s.instances() == 1 && drawnOnce(0, 64, 0) && env.remeshQueue.isEmpty(),
                "load: after the rebuild the lantern is in the instance list only (1 instance, no further rebuild)");
        int[] r = recordAt(s, li(5, 74, 5));
        check(r != null && InstRecord.pivot16(r[1]) == 16 && InstRecord.amplitude(r[2]) > 0 && InstRecord.model(r[0]) == 0,
                "load: lantern record pivot +16/16, swings, lantern model");

        // (b) place a chain between the block and a new lantern below: early hide, the change's own rebuild suffices
        set(5, 74, 5, InstRules.CHAIN);
        core.blockChanged(5, 74, 5, InstRules.LANTERN, InstRules.CHAIN, 2);
        set(5, 73, 5, InstRules.LANTERN);
        core.blockChanged(5, 73, 5, InstRules.AIR, InstRules.LANTERN, 1);
        int before = builds;
        build(0, 64, 0, true); // vanilla's rebuild for the change
        settle(true);
        s = SECS.get(key(0, 64, 0));
        int[] rc = recordAt(s, li(5, 74, 5)), rl = recordAt(s, li(5, 73, 5));
        check(builds - before == 1 && s.instances() == 2 && drawnOnce(0, 64, 0), "place: hidden at once, one rebuild (the change's own), 2 instances");
        check(rc != null && rl != null && InstRecord.pivot16(rc[1]) == 16 && InstRecord.pivot16(rl[1]) == 32 && rc[2] == rl[2] && rc[3] == rl[3],
                "place: chain + lantern swing as one group about the chain's top (pivot 75 for both, same phase and motion)");

        // (c) grounding without a rebuild: a block under the lantern does not hold it; replacing the lantern by a block grounds the chain
        int rem = (int) core.remeshes;
        set(5, 73, 5, InstRules.SOLID);
        core.blockChanged(5, 73, 5, InstRules.LANTERN, InstRules.SOLID, null);
        build(0, 64, 0, true); // the change rebuilds its section anyway (the lantern is gone)
        settle(true);
        s = SECS.get(key(0, 64, 0));
        rc = recordAt(s, li(5, 74, 5));
        check(s.instances() == 1 && rc != null && InstRecord.amplitude(rc[2]) == 0 && drawnOnce(0, 64, 0),
                "break + block below: the lantern leaves the list, the chain is grounded (amplitude 0)");
        check(core.remeshes == rem, "break: no extra rebuild request (the mask was cleared before the change's rebuild)");

        // (d) a column across sections: chains y 60..67 (sections 48 and 64), lantern at 59; then ground it from below
        reset(true, true);
        for (int y = 60; y <= 67; y++) set(3, y, 3, InstRules.CHAIN);
        set(3, 59, 3, InstRules.LANTERN);
        build(0, 48, 0, true);
        build(0, 64, 0, true);
        settle(true);
        InstCore.Sec lo = SECS.get(key(0, 48, 0)), hi = SECS.get(key(0, 64, 0));
        int[] a = recordAt(lo, li(3, 62, 3)), b = recordAt(hi, li(3, 66, 3)), l = recordAt(lo, li(3, 59, 3));
        check(a != null && b != null && l != null && InstRecord.pivot16(a[1]) == (68 - 62) * 16 && InstRecord.pivot16(b[1]) == (68 - 66) * 16
                        && a[2] == b[2] && a[3] == b[3] && l[2] == a[2],
                "two sections: every member hangs from y 68 with the same phase and motion");
        long up0 = core.uploads;
        int builds0 = builds;
        set(3, 59, 3, InstRules.SOLID); // the lantern replaced by a block: the column is grounded
        core.blockChanged(3, 59, 3, InstRules.LANTERN, InstRules.SOLID, null);
        build(0, 48, 0, true); // the change's rebuild of its own section
        settle(true);
        core.frame(8); // parameter refresh of the other section
        hi = SECS.get(key(0, 64, 0));
        b = recordAt(hi, li(3, 66, 3));
        check(b != null && InstRecord.amplitude(b[2]) == 0 && builds - builds0 == 1 && core.uploads > up0,
                "two sections: grounding below refreshes the upper section's list (amplitude 0) without rebuilding it");

        // (e) chunk unload / relocation: the section resets
        int liveBefore = env.live;
        core.sectionReset(hi);
        SECS.remove(key(0, 64, 0));
        long[] bits = AnimSectionMask.bitsFor(0, 64, 0);
        int[] draws = {0};
        core.plan(2, o -> true, (ox, oy, oz, fv, vc, fi, ic) -> { if (oy == 64) draws[0]++; });
        check(env.live == liveBefore - 1 && bits == null && draws[0] == 0 && core.get(0, 64, 0) == null,
                "unload: the list is freed, the section's hidden bits are cleared, nothing of it is drawn");

        // (f) radius: the camera walks away; sections out of range go back to the static mesh, nothing is drawn
        reset(true, true);
        set(5, 74, 5, InstRules.LANTERN);
        build(0, 64, 0, true);
        settle(true);
        core.camera(500, 70, 8);
        int nr = settle(true);
        int[] d2 = {0};
        core.plan(2, o -> true, (ox, oy, oz, fv, vc, fi, ic) -> d2[0]++);
        check(nr == 1 && drawnOnce(0, 64, 0) && !core.anyDrawable() && d2[0] == 0 && env.live == 0,
                "radius: out of range = one rebuild back to static, list freed, 0 draws");
        core.camera(8, 70, 8);
        settle(true);
        check(core.anyDrawable() && drawnOnce(0, 64, 0), "radius: back in range = instanced again");

        // (g) settings: both kinds off -> nothing hidden, nothing drawn; workers keep reporting, so switching on rebuilds only these sections
        core.configure(true, false, false, 64);
        settle(core.collecting());
        int[] d3 = {0};
        core.plan(2, o -> true, (ox, oy, oz, fv, vc, fi, ic) -> d3[0]++);
        check(d3[0] == 0 && !core.anyDrawable() && AnimSectionMask.isEmpty() && drawnOnce(0, 64, 0) && env.live == 0,
                "both kinds off: no block hidden, no list, 0 draws");
        core.configure(true, true, false, 64);
        int rb = settle(core.collecting());
        check(core.anyDrawable() && rb == 1 && env.remeshAlls == 0, "lantern kind on again: ONE rebuild of the section that holds it (no full rebuild)");
        set(6, 74, 5, InstRules.CHAIN);
        core.blockChanged(6, 74, 5, InstRules.AIR, InstRules.CHAIN, 2);
        build(0, 64, 0, true);
        settle(true);
        s = SECS.get(key(0, 64, 0));
        check(s.instances() == 1 && drawnOnce(0, 64, 0) && !s.hides(li(6, 74, 5)), "chain kind off: a placed chain stays in the static mesh");

        // (h) no model (e.g. a modded lantern whose model is refused): never hidden
        reset(true, true);
        env.noModels = true;
        set(5, 74, 5, InstRules.LANTERN);
        build(0, 64, 0, true);
        int nm = settle(true);
        check(nm == 0 && drawnOnce(0, 64, 0) && AnimSectionMask.isEmpty(), "no model: the block stays static, no rebuild");

        // (i) master switch off (layer inactive): everything shown again
        reset(true, true);
        set(5, 74, 5, InstRules.LANTERN);
        build(0, 64, 0, true);
        settle(true);
        core.configure(false, true, true, 64);
        settle(false);
        check(!core.anyDrawable() && AnimSectionMask.isEmpty() && drawnOnce(0, 64, 0) && env.live == 0, "layer off: shown, list freed, nothing drawn");

        // (j) random place / break sequences: after every landing each candidate is drawn exactly once
        Random rnd = new Random(6);
        boolean ok = true;
        reset(true, true);
        for (int it = 0; it < 400 && ok; it++) {
            int x = rnd.nextInt(4), y = 64 + rnd.nextInt(20), z = rnd.nextInt(3);
            int old = code(x, y, z), nw = new int[]{InstRules.AIR, InstRules.SOLID, InstRules.CHAIN, InstRules.LANTERN}[rnd.nextInt(4)];
            set(x, y, z, nw);
            core.blockChanged(x, y, z, old, nw, nw == InstRules.LANTERN ? (Object) 1 : nw == InstRules.CHAIN ? (Object) 2 : null);
            build(0, y & ~15, 0, true); // the change's own rebuild (vanilla marks its section dirty)
            if (rnd.nextInt(5) == 0) core.camera(rnd.nextInt(3) == 0 ? 300 : 8, 70, 8);
            settle(true);
            core.frame(64);
            ok = drawnOnce(0, 64, 0) && drawnOnce(0, 80, 0);
        }
        check(ok, "400 random place/break/camera steps: every candidate drawn exactly once after each landing");
    }

    static void drawing() {
        reset(true, true);
        set(5, 74, 5, InstRules.LANTERN);
        set(5, 74, 21, InstRules.LANTERN);
        set(21, 74, 5, InstRules.LANTERN);
        set(21, 73, 5, InstRules.CHAIN); // a chain is not under the lantern: separate model run
        set(21, 72, 5, InstRules.CHAIN);
        for (int[] o : new int[][]{{0, 64, 0}, {0, 64, 16}, {16, 64, 0}}) build(o[0], o[1], o[2], true);
        settle(true);
        Set<Object> visible = Set.of("sec0,64,0", "sec16,64,0");
        List<String> drawn = new ArrayList<>();
        int d = core.plan(2, visible::contains, (ox, oy, oz, fv, vc, fi, ic) -> drawn.add(ox + "," + oz + ":" + vc + "x" + ic));
        check(d == 3 && core.sectionsLastPlan == 2 && !drawn.contains("0,16:80x1"),
                "draws: only the 2 visible sections of 3, one draw per model run (" + drawn + ")");
        int dOther = core.plan(1, o -> true, (ox, oy, oz, fv, vc, fi, ic) -> {});
        check(dOther == 0, "a layer without model quads draws nothing");
    }

    static void allocation() {
        reset(true, true);
        core.camera(40, 70, 40);
        core.configure(true, true, true, 128);
        for (int sx = 0; sx < 7; sx++)
            for (int sz = 0; sz < 7; sz++) {
                set(sx * 16 + 5, 74, sz * 16 + 5, InstRules.LANTERN);
                set(sx * 16 + 6, 74, sz * 16 + 5, InstRules.CHAIN);
            }
        for (int sx = 0; sx < 7; sx++)
            for (int sz = 0; sz < 7; sz++) build(sx * 16, 64, sz * 16, true);
        settle(true);
        int[] count = {0};
        InstCore.Visibility vis = o -> true;
        InstCore.DrawSink sink = (ox, oy, oz, fv, vc, fi, ic) -> count[0] += ic;
        for (int i = 0; i < 2000; i++) { // warm up
            core.camera(40, 70, 40);
            core.configure(true, true, true, 128);
            core.frame(8);
            core.plan(2, vis, sink);
        }
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        long a0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) {
            core.camera(40 + (i & 7) * 0.01, 70, 40); // moving inside one section
            core.configure(true, true, true, 128);
            core.frame(8);
            core.plan(2, vis, sink);
        }
        long a1 = mx.getThreadAllocatedBytes(tid);
        check(a1 - a0 < 16 * 1024 && core.drawsLastPlan == 98, "steady state with " + core.drawableCount() + " sections, " + core.drawsLastPlan
                + " draws/frame: " + (a1 - a0) + " B over 20000 frames (< 16 KB)");
        reset(false, false);
        long b0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) {
            core.camera(40, 70, 40);
            core.configure(true, false, false, 64);
            core.frame(8);
            core.plan(2, vis, sink);
        }
        long b1 = mx.getThreadAllocatedBytes(tid);
        check(b1 - b0 < 16 * 1024 && core.drawsLastPlan == 0, "idle (both kinds off): " + (b1 - b0) + " B over 20000 frames, 0 draws");
    }

    public static void main(String[] args) {
        rules();
        records();
        lifecycle();
        drawing();
        allocation();
        System.out.println("# animinst " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }
}
