package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.graph.PackData;
import dev.elemore.iroh.shaderpack.graph.PackPlan;
import dev.elemore.iroh.shaderpack.runtime.FrameExecutor;
import dev.elemore.iroh.shaderpack.runtime.HeadlessVkBackend;
import dev.elemore.iroh.shaderpack.runtime.PackFrameInputs;
import dev.elemore.iroh.shaderpack.runtime.SyntheticFullScene;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IRIS-2: CPU cost of the pack geometry passes per batch, the in-game shape of FULL mode (a shadow list of
 * {@code shadow:<class>} batches and main lists, new Geometry records every frame, indirect draws), on lavapipe with
 * zero-count indirect draws so the GPU does nothing: what is left is the executor (uniform blocks) and the backend
 * (descriptor sets, command recording). Fullscreen passes are skipped.
 * <pre>./gradlew packShadowCpuBench [-Ppack=..zip] [-Pbatches=400]</pre>
 * Last line {@code # shadowcpu <us per batch> us/batch, <ms> ms/frame for <n> batches}: the recording time of runStages only
 * (frameBegin's fence wait and frameEnd's submit are outside the timer). Run with -Pvalidate=off for numbers.
 */
public final class PackShadowCpuBench {

    public static void main(String[] args) throws Exception {
        String packArg = System.getProperty("user.home") + "/.cache/iroh-fixlodvis/ComplementaryReimagined_r5.10.zip";
        int batches = 400;
        for (String a : args) {
            if (a.startsWith("--pack="))
                packArg = a.substring(7);
            else if (a.startsWith("--batches="))
                batches = Integer.parseInt(a.substring(10));
        }
        Path pack = Paths.get(packArg);
        String name = pack.getFileName().toString();
        Path optFile = pack.resolveSibling(name + ".txt");
        String saved = Files.isRegularFile(optFile) ? Files.readString(optFile, StandardCharsets.UTF_8) : null;
        Path dump = Paths.get("build/packShadowCpuBench/_dump").resolve(PackHarness.safe(name));
        PackHarness.deleteTree(dump);
        FrontEnd.PackResult fr = FrontEnd.run(PackSource.open(pack), new FrontEnd.Config(StandardMacros.Env.defaults(), saved, true, dump));
        if (!fr.packErrors.isEmpty())
            throw new IllegalStateException("front end refused the pack: " + fr.packErrors);
        PackData data = PackData.load(dump);
        PackPlan plan = PackPlan.build(data);
        String folder = "world0";
        SyntheticFullScene fs = new SyntheticFullScene(data, plan.frames.get(folder), plan.resources.get(folder), 320, 180);
        final int n = batches;
        String[] classes = {"terrain_solid", "terrain_cutout_mipped", "terrain_translucent"};
        final class Bench implements PackFrameInputs {
            long version;
            List<Geometry> list = new ArrayList<>();

            public int width() { return fs.width(); }
            public int height() { return fs.height(); }
            public Map<String, double[]> uniforms() { return fs.uniforms(); }
            public Set<String> suppliedImages() { return fs.suppliedImages(); }
            public float[] image(String s) { return fs.image(s); }
            public int[] extent(String s) { return fs.extent(s); }
            public String startStage() { return fs.startStage(); }
            public double frameSeconds() { return fs.frameSeconds(); }
            public Map<String, Integer> copySources() { return fs.copySources(); }
            public Map<String, float[]> clearValues() { return fs.clearValues(); }
            public Set<String> geometryTextures() { return fs.geometryTextures(); }
            public Map<String, Integer> geometryImages() { return fs.geometryImages(); }
            public List<Geometry> geometry() { return list; }
            public long geometryVersion() { return version; }

            void next() { // as PackRuntimeImpl.collectTerrain: same list object, cleared, new records, version++
                list.clear();
                version++;
                for (int i = 0; i < n; i++) {
                    String c = classes[i % 3];
                    double[] o = {(i % 7) * 128 - 448, (i / 7 % 3) * 128 - 128, (i / 21) * 128 - 640};
                    Indirect ind = new Indirect(1, 1, 0, 1, 0, 0, 20); // zero draws: no GPU work, all CPU work
                    list.add(new Geometry("shadow:" + c, "wide-terrain", null, 0, o, ind));
                    if (i % 2 == 0)
                        list.add(new Geometry(c, "wide-terrain", null, 0, o, ind));
                }
            }
        }
        Bench in = new Bench();
        try (HeadlessVkBackend gpu = new HeadlessVkBackend(false, 1L << 30, false, 2)) {
            FrameExecutor ex = new FrameExecutor(data, plan, folder, gpu, FrameExecutor.cap(1L << 30));
            Set<String> skip = new HashSet<>();
            for (var p : plan.frames.get(folder).passes)
                if (p.geometry == null)
                    skip.add(p.id);
            ex.skip = skip;
            in.next();
            ex.prepare(in);
            for (int f = 0; f < 20; f++) {
                in.next();
                ex.frame(in);
            }
            int frames = 100;
            long rec = 0; // recording only: frameBegin waits for the slot's fence and frameEnd submits (lavapipe GPU time)
            for (int f = 0; f < frames; f++) {
                in.next();
                ex.frameBegin(in);
                long t0 = System.nanoTime();
                ex.runStages(in, in.startStage(), null, false);
                rec += System.nanoTime() - t0;
                ex.frameEnd(in);
            }
            double ms = rec / 1e6 / frames;
            int total = in.geometry().size();
            System.out.printf("# shadowcpu %.2f us/batch, %.3f ms/frame for %d batches (%s, problems %d)%n",
                    ms * 1000 / total, ms, total, name, ex.problems.size());
            for (String p : ex.problems)
                System.out.println("PROBLEM " + p);
        }
    }
}
