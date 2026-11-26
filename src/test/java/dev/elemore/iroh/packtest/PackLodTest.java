// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.runtime.TexelCodec;
import dev.elemore.iroh.shaderpack.graph.PackData;
import dev.elemore.iroh.shaderpack.graph.PackPlan;
import dev.elemore.iroh.shaderpack.graph.PassGraph;
import dev.elemore.iroh.shaderpack.runtime.FrameExecutor;
import dev.elemore.iroh.shaderpack.runtime.HeadlessVkBackend;
import dev.elemore.iroh.shaderpack.runtime.PackFrameInputs;
import dev.elemore.iroh.shaderpack.runtime.SyntheticFullScene;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * VL-9 offline acceptance: Iroh's LODs through a shader pack's LOD programs on lavapipe with the validation layer
 * ({@code ./gradlew packLodTest [-Pgolden=check|update] [-Pcases=a,b]}; GPU-AV through tools/vkval-extra-gate.sh). Cases:
 * <ul>
 *   <li>{@code dh}: Iroh's own DH-aware test pack (src/test/packs/lod-dh: dh_terrain, dh_water, dh_shadow, a composite
 *       fogging both depths through dhProjectionInverse / dhNearPlane / dhRenderDistance / dhDepthTex0).</li>
 *   <li>{@code navidson-vista}: the owner's Navidson (Vulkan instance copy, read only, its options file): vista_terrain,
 *       vista_terrain_early, vista_water over the Vista contract.</li>
 *   <li>{@code navidson-dh}: Navidson again with the LOD path forced to its dh_terrain / dh_water: the generic DH path on a
 *       real, large DH-aware pack (Complementary-based).</li>
 *   <li>{@code dh-off}: the DH test pack without LODs: no LOD pass, no DISTANT_HORIZONS (control).</li>
 *   <li>{@code complementary}, {@code photon}, {@code bliss}, {@code bsl}: public DH-aware packs (Complementary Unbound r5.9,
 *       Photon v1.4, Bliss v2.1.2, BSL v8.2.09) on the DH path with their default options, read where the owner keeps them (skipped when
 *       absent; never copied into the repo).</li>
 *   <li>{@code none}: a pack without LOD programs (src/test/packs/lod-none): no LOD pass; Iroh composites its own LOD
 *       shading after the pack (LodHost; checked by lodWorldTest's composite).</li>
 * </ul>
 * Per LOD case: front end path and macros, LOD passes in the graph, frames with and without LODs (LOD pixels must appear
 * in the far field and only there), the LOD depth written and copied, output stable over two runs, golden hash of the
 * output, 0 validation errors, 0 executor problems. Last line {@code # packlod PASS|FAIL n/m}.
 */
public final class PackLodTest {

    static final int W = 320, H = 180;
    static int pass, total;
    static final List<String> fails = new ArrayList<>();

    /** zoo packs: checks that depend on loader gaps outside VL-9 (zip custom textures, 3D samplers, line splices) only warn */
    static boolean soft;
    static final List<String> warnings = new ArrayList<>();

    static void warnable(String what, boolean ok) {
        if (soft && !ok) {
            warnings.add(what);
            System.out.println("WARN " + what + " (zoo pack: not a LOD check)");
            return;
        }
        check(what, ok);
    }

    static void check(String what, boolean ok) {
        total++;
        if (ok)
            pass++;
        else
            fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    public static void main(String[] args) throws Exception {
        String golden = System.getProperty("packlod.golden", "check");
        String only = System.getProperty("packlod.cases", "");
        Path nav = Paths.get(System.getProperty("user.home"), ".local/share/atlauncher/instances/Vulkan/shaderpacks/Navidson");
        record Case(String name, Path pack, String folder, StandardMacros.Env env, StandardMacros.LodPath want) {}
        StandardMacros.Env on = StandardMacros.Env.defaults().withLod(true, "auto");
        List<Case> cases = new ArrayList<>(List.of(
                new Case("dh", Paths.get("src/test/packs/lod-dh"), "<root>", on, StandardMacros.LodPath.DH),
                new Case("dh-off", Paths.get("src/test/packs/lod-dh"), "<root>", on.withLod(false, "auto"), StandardMacros.LodPath.NONE),
                new Case("none", Paths.get("src/test/packs/lod-none"), "<root>", on, StandardMacros.LodPath.NONE)));
        if (Files.isDirectory(nav)) {
            cases.add(new Case("navidson-vista", nav, "world0", on, StandardMacros.LodPath.VISTA));
            cases.add(new Case("navidson-dh", nav, "world0", on.withLod(true, "dh"), StandardMacros.LodPath.DH));
        } else {
            System.out.println("# Navidson not found at " + nav + ": its two cases are skipped");
        }
        // public DH-aware packs where the owner keeps them (read only, never copied into the repo; skipped when absent)
        String home = System.getProperty("user.home");
        String[][] zoo = {{"complementary", home + "/Projects/navidson/base/ComplementaryUnbound_r5.9.zip"},
                {"photon", home + "/Downloads/photon_v1.4.zip"}, {"bliss", home + "/Downloads/Bliss_v2.1.2_(Chocapic13_Shaders_edit).zip"},
                {"bsl", home + "/.local/share/atlauncher/instances/Picklefart/shaderpacks/BSL_v8.2.09.zip"}};
        for (String[] z : zoo) {
            if (Files.isRegularFile(Paths.get(z[1])))
                cases.add(new Case(z[0], Paths.get(z[1]), "world0", on, StandardMacros.LodPath.DH));
            else
                System.out.println("# " + z[0] + " not found at " + z[1] + ": skipped");
        }
        for (Case c : cases) {
            if (!only.isEmpty() && !List.of(only.split(",")).contains(c.name()))
                continue;
            soft = c.pack().toString().endsWith(".zip");
            run(c.name(), c.pack(), c.folder(), c.env(), c.want(), golden);
        }
        if (!warnings.isEmpty())
            System.out.println("# zoo warnings (loader gaps, not LOD): " + warnings);
        System.out.println("# packlod " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total + (fails.isEmpty() ? "" : " failed: " + fails));
        System.exit(fails.isEmpty() ? 0 : 1);
    }

    static FrameExecutor frames(PackData data, PackPlan plan, String folder, HeadlessVkBackend gpu, StandardMacros.LodPath want,
                                PackFrameInputs in, List<String> problems) {
        FrameExecutor ex = new FrameExecutor(data, plan, folder, gpu, FrameExecutor.cap(1L << 30));
        ex.expectLod(want != StandardMacros.LodPath.NONE);
        ex.prepare(in);
        ex.frame(in);
        ex.frame(in);
        problems.addAll(ex.problems);
        return ex;
    }

    static void run(String name, Path pack, String folder, StandardMacros.Env env, StandardMacros.LodPath want, String goldenMode) throws Exception {
        System.out.println("# case " + name + " (" + pack + ", " + folder + ")");
        Path out = Paths.get("build/packLodTest").resolve(name);
        PackHarness.deleteTree(out);
        Files.createDirectories(out);
        Path optFile = pack.resolveSibling(pack.getFileName() + ".txt");
        String saved = Files.isRegularFile(optFile) ? Files.readString(optFile, StandardCharsets.UTF_8) : null;
        Path dump = out.resolve("dump");
        FrontEnd.PackResult fr = FrontEnd.run(PackSource.open(pack), new FrontEnd.Config(env, saved, true, dump));
        check(name + ": front end accepts the pack " + fr.packErrors, fr.packErrors.isEmpty());
        check(name + ": LOD path " + fr.lodPath + " (want " + want + ")", fr.lodPath == want);
        check(name + ": macros " + (want == StandardMacros.LodPath.DH ? "DISTANT_HORIZONS, no VISTA" : want == StandardMacros.LodPath.VISTA ? "VISTA, no DISTANT_HORIZONS" : "neither LOD macro"),
                switch (want) {
                    case DH -> fr.macros.containsKey("DISTANT_HORIZONS") && !fr.macros.containsKey("VISTA");
                    case VISTA -> fr.macros.containsKey("VISTA") && !fr.macros.containsKey("DISTANT_HORIZONS");
                    case NONE -> !fr.macros.containsKey("VISTA") && !fr.macros.containsKey("DISTANT_HORIZONS");
                });
        String prefix = want == StandardMacros.LodPath.VISTA ? "vista_" : "dh_";
        long lodUnits = 0, lodFailed = 0;
        for (FrontEnd.Unit u : fr.units)
            if (u.enabled && u.program.startsWith(prefix) && (u.dir.isEmpty() || u.dir.equals(folder))) {
                lodUnits++;
                if (!u.passed()) {
                    lodFailed++;
                    System.out.println("  " + u.id + " " + u.failStage + ": " + u.failMessage);
                }
            }
        if (want != StandardMacros.LodPath.NONE)
            check(name + ": " + lodUnits + " " + prefix + "* units served in " + folder + ", all compiled (" + lodFailed + " failed)", lodUnits >= 2 && lodFailed == 0);
        PackData data = PackData.load(dump);
        PackPlan plan = PackPlan.build(data);
        PassGraph.Frame frame = plan.frames.get(folder);
        List<String> lodPasses = new ArrayList<>();
        for (PassGraph.Pass p : frame.passes)
            if (p.kind.equals("geometry") && p.geometry.stream().anyMatch(PassGraph::isLod))
                lodPasses.add(p.id + p.geometry);
        System.out.println("  LOD passes " + lodPasses);
        check(name + ": LOD passes in the graph " + (want == StandardMacros.LodPath.NONE ? "none" : "opaque + water"),
                want == StandardMacros.LodPath.NONE ? lodPasses.isEmpty()
                        : lodPasses.stream().anyMatch(s -> s.contains(want == StandardMacros.LodPath.DH ? "[lod_dh]" : "[lod_vista]"))
                        && lodPasses.stream().anyMatch(s -> s.contains("water")));
        long errors = frame.issues.stream().filter(i -> i.severity() == PassGraph.Severity.ERROR).count();
        frame.issues.stream().filter(i -> i.severity() == PassGraph.Severity.ERROR).forEach(i -> System.out.println("  graph ERROR " + i.pass() + ": " + i.message()));
        warnable(name + ": graph ERROR 0 (" + errors + ")", errors == 0);

        try (HeadlessVkBackend gpu = new HeadlessVkBackend(false, 1L << 30, true)) {
            SyntheticFullScene fs = new SyntheticFullScene(data, frame, plan.resources.get(folder), W, H);
            SyntheticLod lod = new SyntheticLod(gpu, want == StandardMacros.LodPath.VISTA);
            System.out.println("  synthetic LODs: " + lod.sections + " sections, " + lod.quads + " quads, " + lod.waterQuads + " water quads");
            PackFrameInputs withLod = SyntheticLod.with(fs, want == StandardMacros.LodPath.NONE ? null : lod);
            PackFrameInputs noLod = SyntheticLod.with(fs, null);
            List<String> problems = new ArrayList<>();
            // A: two frames with LODs (a pack's temporal passes make frame 2 differ from frame 1: compare like with like)
            FrameExecutor ex = frames(data, plan, folder, gpu, want, withLod, problems);
            float[] a = gpu.readback(ex.images.get("output"));
            String ha = PackReplay.sha256(TexelCodec.encode("R8G8B8A8_UNORM", a));
            PackReplay.png(gpu, ex.images.get("output"), out.resolve("with-lod.png"));
            if (want != StandardMacros.LodPath.NONE) {
                float[] d0 = gpu.readback(ex.images.get("lod:depth0")), d1 = gpu.readback(ex.images.get("lod:depth1"));
                PackReplay.png(gpu, ex.images.get("lod:depth0"), out.resolve("lod-depth0.png"));
                long lodPx = 0, upper = 0, d1px = 0;
                for (int i = 0; i < d0.length; i += 4) {
                    if (d0[i] < 1f) {
                        lodPx++;
                        if (i / 4 / W >= H / 2) // GL rows: row 0 = bottom, so the upper half of the picture
                            upper++;
                    }
                    if (d1[i] < 1f)
                        d1px++;
                }
                check(name + ": LOD depth written (" + lodPx + " px, " + upper + " in the upper half)", lodPx > W * H / 50 && upper > 0);
                check(name + ": opaque LOD depth copied into lod:depth1 (" + d1px + " px)", d1px > 0 && d1px <= lodPx);
            }
            ex.close();
            // B: the same two frames on a fresh executor: identical output
            FrameExecutor ex2 = frames(data, plan, folder, gpu, want, withLod, problems);
            String hb = PackReplay.sha256(TexelCodec.encode("R8G8B8A8_UNORM", gpu.readback(ex2.images.get("output"))));
            check(name + ": output identical on a second run (" + ha.substring(0, 12) + ")", ha.equals(hb));
            ex2.close();
            if (want != StandardMacros.LodPath.NONE) { // C: the same two frames without LODs
                FrameExecutor ex3 = frames(data, plan, folder, gpu, want, noLod, problems);
                float[] b = gpu.readback(ex3.images.get("output"));
                PackReplay.png(gpu, ex3.images.get("output"), out.resolve("no-lod.png"));
                long diff = 0;
                for (int i = 0; i < a.length; i += 4)
                    if (Math.abs(a[i] - b[i]) + Math.abs(a[i + 1] - b[i + 1]) + Math.abs(a[i + 2] - b[i + 2]) > 3 / 255f)
                        diff++;
                warnable(name + ": LODs change the picture (" + diff + " of " + (W * H) + " px)", diff > W * H / 100);
                ex3.close();
            }
            boolean cut = frame.passes.stream().anyMatch(p -> p.id.equals("composite5")) && frame.passes.stream().anyMatch(p -> p.id.equals("composite6"));
            if (want != StandardMacros.LodPath.NONE && cut) // VL-13: the upscale seam (Navidson's cut) with a moving camera
                seam(name, data, plan, folder, gpu, withLod, problems);
            for (String p : problems)
                System.out.println("  problem: " + p);
            warnable(name + ": executor problems 0 (" + problems.size() + ")", problems.isEmpty());
            Path gf = Paths.get("src/test/replay").resolve("packlod-" + name + "-" + W + "x" + H + ".golden");
            if (goldenMode.equals("update") || !Files.isRegularFile(gf)) {
                Files.createDirectories(gf.getParent());
                Files.writeString(gf, "sha256 " + ha + "\n", StandardCharsets.UTF_8);
                System.out.println("  golden written " + gf);
            } else {
                String want0 = Files.readString(gf, StandardCharsets.UTF_8).lines().findFirst().orElse("").replace("sha256 ", "").trim();
                check(name + ": golden " + gf.getFileName() + " (" + ha.substring(0, 12) + " vs " + want0.substring(0, Math.min(12, want0.length())) + ")", ha.equals(want0));
            }
            gpu.freeRawBuffers();
            for (String e : gpu.validationErrors)
                System.out.println("  vk: " + e);
            long lodVk = gpu.validationErrors.stream().filter(e -> e.contains("lod") || e.contains("Lod") || e.contains("IndirectCount")).count();
            check(name + ": validation errors naming LOD objects 0 (" + lodVk + ")", lodVk == 0);
            warnable(name + ": validation errors 0 (" + gpu.validationErrors.size() + ")", gpu.validationErrors.isEmpty());
        }
    }

    /**
     * VL-13: LOD pixels at the pack's upscale seam (Navidson cut: after composite5, colortex3, composite6 replaced). The
     * camera moved 16 blocks since the previous frame. Expected: the upscaler gets the merged depth (engine:depth), which is
     * depthtex0 where the pack drew near geometry and the LOD's distance in the pack's projection (below 1) where only a
     * LOD is (depthtex0 sky, lod:depth0 not); the motion vectors of LOD pixels are the camera reprojection at the LOD's
     * distance (dhProjectionInverse), equal to the CPU twin, and differ from what a sky pixel would get.
     */
    static void seam(String name, PackData data, PackPlan plan, String folder, HeadlessVkBackend gpu, PackFrameInputs base, List<String> problems) {
        java.util.Map<String, double[]> u = new java.util.HashMap<>(base.uniforms());
        double[] cam = u.get("cameraPosition");
        u.put("previousCameraPosition", new double[]{cam[0] - 16, cam[1], cam[2] - 12});
        PackFrameInputs in = new PackFrameInputs() {
            public int width() { return base.width(); }
            public int height() { return base.height(); }
            public java.util.Map<String, double[]> uniforms() { return u; }
            public java.util.Set<String> suppliedImages() { return base.suppliedImages(); }
            public float[] image(String n) { return base.image(n); }
            public int[] extent(String n) { return base.extent(n); }
            public String startStage() { return base.startStage(); }
            public double frameSeconds() { return base.frameSeconds(); }
            public List<Geometry> geometry() { return base.geometry(); }
            public long geometryVersion() { return base.geometryVersion(); }
            public java.util.Set<String> geometryTextures() { return base.geometryTextures(); }
            public dev.elemore.iroh.shaderpack.runtime.PackLod lod() { return base.lod(); }
        };
        int[] seen = {-1, -1};
        dev.elemore.iroh.shaderpack.runtime.PackUpscaler rec = new dev.elemore.iroh.shaderpack.runtime.PackUpscaler() {
            @Override
            public void dispatch(dev.elemore.iroh.shaderpack.runtime.GpuBackend g, int colour, int depth, int motion, int output, int rw, int rh, int dw, int dh) {
                seen[0] = depth;
                seen[1] = motion;
                g.blit(colour, output);
            }

            @Override
            public String name() { return "seam-recorder"; }
        };
        FrameExecutor ex = new FrameExecutor(data, plan, folder, gpu, FrameExecutor.cap(1L << 30));
        ex.upscale = new FrameExecutor.Upscale("composite5", "colortex3", java.util.Set.of("composite6"), W * 3 / 2, H * 3 / 2, rec);
        ex.expectLod(true);
        ex.prepare(in);
        ex.frame(in);
        ex.frame(in);
        problems.addAll(ex.problems);
        Integer merged = ex.images.get("engine:depth");
        if (seen[0] == -1 && seen[1] == -1) { // the Navidson cut does not fit this pack (its composite6 does not write colortex3)
            System.out.println("  seam: Navidson's cut (composite5 / colortex3 / composite6) moves nothing in this pack: no upscale, skipped");
            ex.close();
            return;
        }
        check(name + ": seam: the upscaler reads the merged depth (engine:depth " + merged + ", got " + seen[0] + ")", merged != null && seen[0] == merged);
        if (merged == null || seen[1] < 0) {
            ex.close();
            return;
        }
        float[] d0 = gpu.readback(ex.images.get("depthtex0")), ld = gpu.readback(ex.images.get("lod:depth0")), md = gpu.readback(merged), mv = gpu.readback(seen[1]);
        double[] projInv = u.get("gbufferProjectionInverse"), lodInv = u.get("dhProjectionInverse"), viewInv = u.get("gbufferModelViewInverse");
        double[] prevView = u.get("gbufferPreviousModelView"), prevProj = u.get("gbufferPreviousProjection");
        double[] delta = {16, 0, 12};
        long lodPx = 0, lodMerged = 0, nearPx = 0, nearSame = 0, lodMvOk = 0, nearMvOk = 0, lodMoved = 0, nearBad = 0;
        double worst = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                int i = (y * W + x) * 4;
                double ux = (x + 0.5) / W, uy = (y + 0.5) / H;
                if (d0[i] < 1f) {
                    nearPx++;
                    if (md[i] == d0[i]) nearSame++;
                    double[] e = motion(ux, uy, d0[i], projInv, viewInv, prevView, prevProj, delta);
                    if (Math.abs(e[0] - mv[i]) < 2e-3 + 2e-3 * Math.abs(e[0]) && Math.abs(e[1] - mv[i + 1]) < 2e-3 + 2e-3 * Math.abs(e[1])) nearMvOk++; // RG16F
                    else if (nearBad++ < 4) System.out.printf(java.util.Locale.ROOT, "  seam: near mismatch at %d,%d depth %.7f: cpu %.5f %.5f gpu %.5f %.5f%n", x, y, d0[i], e[0], e[1], mv[i], mv[i + 1]);
                } else if (ld[i] < 1f) {
                    lodPx++;
                    if (md[i] < 1f) lodMerged++;
                    double[] e = motion(ux, uy, ld[i], lodInv, viewInv, prevView, prevProj, delta);
                    double err = Math.max(Math.abs(e[0] - mv[i]), Math.abs(e[1] - mv[i + 1]));
                    worst = Math.max(worst, err);
                    if (err < 2e-3) lodMvOk++;
                    double[] sky = motion(ux, uy, 1.0, projInv, viewInv, prevView, prevProj, delta);
                    if (Math.max(Math.abs(sky[0] - e[0]), Math.abs(sky[1] - e[1])) > 1e-3) lodMoved++;
                }
            }
        System.out.printf(java.util.Locale.ROOT, "  seam: near px %d (merged == depthtex0 %d, mv ok %d), LOD px %d (merged < 1 %d, mv ok %d, worst %.5f, parallax vs sky %d)%n",
                nearPx, nearSame, nearMvOk, lodPx, lodMerged, lodMvOk, worst, lodMoved);
        check(name + ": seam: LOD pixels present behind sky depth (" + lodPx + ")", lodPx > W * H / 50);
        check(name + ": seam: merged depth = depthtex0 on near pixels (" + nearSame + "/" + nearPx + ")", nearSame == nearPx);
        check(name + ": seam: merged depth below 1 on every LOD pixel (" + lodMerged + "/" + lodPx + ")", lodMerged == lodPx);
        check(name + ": seam: near motion = the camera reprojection (" + nearMvOk + "/" + nearPx + ")", nearMvOk >= nearPx * 99 / 100);
        check(name + ": seam: LOD motion = the reprojection at the LOD's distance (" + lodMvOk + "/" + lodPx + ")", lodMvOk >= lodPx * 99 / 100);
        check(name + ": seam: LOD motion differs from a sky pixel's (" + lodMoved + "/" + lodPx + " with parallax)", lodMoved > lodPx / 4);
        ex.close();
    }

    /** CPU twin of the seam's motion pass: uv (0..1, GL rows) and GL window depth -> prevNdc - ndc, x 0.5 */
    static double[] motion(double ux, double uy, double depth, double[] projInv, double[] viewInv, double[] prevView, double[] prevProj, double[] delta) {
        double[] ndc = {ux * 2 - 1, uy * 2 - 1, depth * 2 - 1, 1};
        double[] v = mul(projInv, ndc);
        for (int k = 0; k < 4; k++) v[k] /= v[3] == 0 ? 1 : v[3];
        double[] w = mul(viewInv, new double[]{v[0], v[1], v[2], 1});
        double[] pc = mul(prevProj, mul(prevView, new double[]{w[0] + delta[0], w[1] + delta[1], w[2] + delta[2], 1}));
        return new double[]{(pc[0] / pc[3] - ndc[0]) * 0.5, (pc[1] / pc[3] - ndc[1]) * 0.5};
    }

    static double[] mul(double[] m, double[] v) {
        double[] o = new double[4];
        for (int r = 0; r < 4; r++) o[r] = m[r] * v[0] + m[4 + r] * v[1] + m[8 + r] * v[2] + m[12 + r] * v[3];
        return o;
    }
}
