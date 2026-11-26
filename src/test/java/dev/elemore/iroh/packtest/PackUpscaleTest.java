// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.debug.DebugSwitches;
import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.graph.PackData;
import dev.elemore.iroh.shaderpack.graph.PackPlan;
import dev.elemore.iroh.shaderpack.runtime.FrameExecutor;
import dev.elemore.iroh.shaderpack.runtime.GpuBackend;
import dev.elemore.iroh.shaderpack.runtime.HeadlessVkBackend;
import dev.elemore.iroh.shaderpack.runtime.SyntheticFullScene;
import dev.elemore.iroh.temporal.BicubicPass;
import dev.elemore.iroh.temporal.TemporalFrame;
import dev.elemore.iroh.temporal.UpscaleSwitches;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;

/**
 * P4-8 (owner rescope 2026-11-25: no FSR under GLSL shader packs, "a basic upscaling method"): offline acceptance of the
 * shader-pack upscale on lavapipe with the validation layer ({@code ./gradlew packUpscaleTest}; last line
 * {@code # packupscale PASS|FAIL n/m}).
 * <ol>
 *   <li>Frame rules (pure): under a pack TemporalFrame never jitters, runs no velocity pass, no debug view, no mip bias, and a
 *       render scale of 1.0 opens no world phase (byte-identical to before: nothing runs).</li>
 *   <li>Per pack (Navidson from the Vulkan instance, Iroh's DH-style test pack, the zoo zips where the owner keeps them):
 *       the pack's FULL synthetic frame at render size (320x180) and natively at display size (480x270, the reference);
 *       the render-size output upscaled to display size by {@link BicubicPass} (the game's code, on the GPU) and by the
 *       bilinear blit (the fallback); RMSE and edge RMSE (pixels where the reference gradient is large) of both against
 *       the reference; the GPU bicubic equals its CPU twin; 0 validation errors.</li>
 * </ol>
 * Metrics are written to build/packUpscaleTest/metrics.txt (fsr.md / iris-loader.md take them from there).
 */
public final class PackUpscaleTest {
    static final int RW = 320, RH = 180, DW = 480, DH = 270;
    static int pass, total;
    static final List<String> fails = new ArrayList<>();
    static final StringBuilder metrics = new StringBuilder();

    static void check(String what, boolean ok) {
        total++;
        if (ok)
            pass++;
        else
            fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    public static void main(String[] args) throws Exception {
        frameRules();
        Path nav = Paths.get(System.getProperty("user.home"), ".local/share/atlauncher/instances/Vulkan/shaderpacks/Navidson");
        String home = System.getProperty("user.home");
        record Case(String name, Path pack, String folder, boolean soft) {}
        List<Case> cases = new ArrayList<>();
        if (Files.isDirectory(nav))
            cases.add(new Case("navidson", nav, "world0", false));
        cases.add(new Case("lod-dh", Paths.get("src/test/packs/lod-dh"), "<root>", false));
        String[][] zoo = {{"complementary", home + "/Projects/navidson/base/ComplementaryUnbound_r5.9.zip"},
                {"bsl", home + "/.local/share/atlauncher/instances/Picklefart/shaderpacks/BSL_v8.2.09.zip"},
                {"photon", home + "/Downloads/photon_v1.4.zip"}, {"bliss", home + "/Downloads/Bliss_v2.1.2_(Chocapic13_Shaders_edit).zip"}};
        for (String[] z : zoo)
            if (Files.isRegularFile(Paths.get(z[1])))
                cases.add(new Case(z[0], Paths.get(z[1]), "world0", true));
            else
                System.out.println("# " + z[0] + " not found at " + z[1] + ": skipped");
        Path out = Paths.get("build/packUpscaleTest");
        Files.createDirectories(out);
        metrics.append(String.format(Locale.ROOT, "# render %dx%d -> display %dx%d; reference = the pack rendered natively at display size%n", RW, RH, DW, DH));
        metrics.append("# pack            bicubic RMSE  bilinear RMSE   bicubic edge  bilinear edge   sharp bic  sharp bil   edge px\n");
        metrics.append("# sharp = mean gradient on reference edge pixels, result / reference (1 = as crisp as native)\n");
        try (HeadlessVkBackend gpu = new HeadlessVkBackend(false, 1L << 30, true)) {
            BicubicPass bic = new BicubicPass(gpu.vkDevice(), 1);
            try {
                for (Case c : cases)
                    try {
                        run(gpu, bic, c.name(), c.pack(), c.folder(), out);
                    } catch (Exception e) {
                        if (!c.soft())
                            throw e;
                        System.out.println("WARN " + c.name() + ": " + e + " (zoo pack: loader gap, not an upscale check)");
                        metrics.append(String.format(Locale.ROOT, "%-16s (not rendered: %s)%n", c.name(), e.getMessage()));
                    }
            } finally {
                bic.destroy();
            }
            for (String e : gpu.validationErrors)
                System.out.println("  vk: " + e);
            System.out.println("# validation errors over the whole run (pack frames included): " + gpu.validationErrors.size());
        }
        inFlight();
        Files.writeString(out.resolve("metrics.txt"), metrics.toString(), StandardCharsets.UTF_8);
        System.out.print(metrics);
        System.out.println("# packupscale " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total + (fails.isEmpty() ? "" : " failed: " + fails));
        System.exit(fails.isEmpty() ? 0 : 1);
    }

    /**
     * B7-FIX lesson: 3 frames in flight, no per-frame wait; the pass's per-slot descriptor sets are rewritten while the other
     * slots' frames may still run, and the source / target are replaced (resize, pack switch) every 4 frames with deferred
     * frees. Must stay validation clean (sync validation on: syncval in the task).
     */
    static void inFlight() {
        try (HeadlessVkBackend gpu = new HeadlessVkBackend(false, 1L << 30, true, 3)) {
            BicubicPass bic = new BicubicPass(gpu.vkDevice(), gpu.inFlight);
            Set<String> use = Set.of("STORAGE", "SAMPLED", "TRANSFER_SRC", "TRANSFER_DST", "COLOR_ATTACHMENT");
            int src = -1, dst = -1, made = 0;
            for (int f = 0; f < 12; f++) {
                if (f % 4 == 0) {
                    if (src >= 0) {
                        gpu.freeImage(src);
                        gpu.freeImage(dst);
                    }
                    int rw = 96 + f * 8, rh = 54 + f * 4;
                    src = gpu.createImage(new GpuBackend.ImageDesc("in " + f, "R8G8B8A8_UNORM", rw, rh, 1, 1, use));
                    dst = gpu.createImage(new GpuBackend.ImageDesc("out " + f, "R8G8B8A8_UNORM", rw * 3 / 2, rh * 3 / 2, 1, 1, use));
                    made++;
                }
                gpu.beginFrame();
                gpu.barrier(-1, "ANY", "ANY"); // after the new images' creation clears (setup work lands in this frame's buffer)
                gpu.clear(src, new float[]{f / 12f, 0.5f, 1 - f / 12f, 1});
                gpu.barrier(-1, "ANY", "ANY");
                var ds = gpu.desc(src);
                bic.record(gpu.commandBuffer(), gpu.slot(), gpu.imageView(src), VK_IMAGE_LAYOUT_GENERAL, gpu.imageView(dst),
                        ds.width(), ds.height(), ds.width() * 3 / 2, ds.height() * 3 / 2);
                gpu.barrier(-1, "ANY", "ANY");
                gpu.endFrame();
            }
            gpu.submitAndDrain();
            float[] px = gpu.readback(dst);
            boolean flat = true;
            for (int i = 0; i < px.length; i += 4)
                flat &= Math.abs(px[i] - 11 / 12f) < 2 / 255f && Math.abs(px[i + 2] - 1 / 12f) < 2 / 255f;
            bic.destroy();
            for (String e : gpu.validationErrors)
                System.out.println("  vk (in flight): " + e);
            check("3 frames in flight, 12 frames, " + made + " source/target swaps: validation clean (" + gpu.validationErrors.size() + ")",
                    gpu.validationErrors.isEmpty());
            check("in flight: last frame's flat colour upscaled exactly", flat);
        }
    }

    /** TemporalFrame under a pack: no jitter, no velocity, no bias; render scale 1.0 = off */
    static void frameRules() {
        UpscaleSwitches.registerAll();
        TemporalFrame.resetForTest();
        TemporalFrame.PACK = true;
        DebugSwitches.set(UpscaleSwitches.JITTER, "on");
        DebugSwitches.set(UpscaleSwitches.VELOCITY, "on");
        DebugSwitches.set(UpscaleSwitches.DEBUG_VIEW, "velocity");
        DebugSwitches.set(UpscaleSwitches.MIP_BIAS, "-1.0");
        DebugSwitches.set(UpscaleSwitches.MODE, "quality");
        TemporalFrame.beginFrame(2560, 1440, true, true);
        check("pack + quality: active at render size " + TemporalFrame.renderW + "x" + TemporalFrame.renderH,
                TemporalFrame.ACTIVE && TemporalFrame.renderW < 2560 && TemporalFrame.renderH < 1440);
        check("pack: never jitters (even with jitter=on and a temporal upscaler)", !TemporalFrame.JITTER_ON && TemporalFrame.jitterPxX == 0 && TemporalFrame.jitterPxY == 0);
        check("pack: no velocity pass, no debug view", !TemporalFrame.velocityOn && TemporalFrame.debugMode == 0);
        check("pack: no mip bias", !TemporalFrame.MIP_ON && TemporalFrame.mipBias == 0f);
        DebugSwitches.set(UpscaleSwitches.MODE, "native");
        TemporalFrame.beginFrame(2560, 1440, true, true);
        check("pack + render scale 1.0 (native): no world phase at all", !TemporalFrame.ACTIVE && !TemporalFrame.IN_WORLD);
        TemporalFrame.PACK = false;
        DebugSwitches.set(UpscaleSwitches.MODE, "quality");
        TemporalFrame.beginFrame(2560, 1440, true, true);
        check("no pack + quality + temporal upscaler: jitter and velocity as before", TemporalFrame.ACTIVE && TemporalFrame.JITTER_ON && TemporalFrame.velocityOn);
        for (String k : new String[]{UpscaleSwitches.JITTER, UpscaleSwitches.VELOCITY, UpscaleSwitches.MIP_BIAS})
            DebugSwitches.set(k, "auto");
        DebugSwitches.set(UpscaleSwitches.DEBUG_VIEW, "off");
        DebugSwitches.set(UpscaleSwitches.MODE, "off");
        TemporalFrame.beginFrame(2560, 1440, false, false);
        TemporalFrame.resetForTest();
        float[] w = {0, 0.25f, 0.5f, 0.75f};
        boolean sum1 = true;
        for (float t : w) {
            double[] k = BicubicPass.weights(t);
            sum1 &= Math.abs(k[0] + k[1] + k[2] + k[3] - 1) < 1e-12;
        }
        check("Catmull-Rom weights sum to 1; t=0 picks the centre tap", sum1 && BicubicPass.weights(0)[1] == 1.0);
    }

    static float[] frame(PackData data, PackPlan plan, String folder, HeadlessVkBackend gpu, int w, int h, FrameExecutor[] keep) {
        SyntheticFullScene in = new SyntheticFullScene(data, plan.frames.get(folder), plan.resources.get(folder), w, h);
        FrameExecutor ex = new FrameExecutor(data, plan, folder, gpu, FrameExecutor.cap(1L << 30));
        ex.prepare(in);
        for (int i = 0; i < 4; i++) // the pack's own temporal passes settle (same frame count at both sizes)
            ex.frame(in);
        keep[0] = ex;
        return gpu.readback(ex.images.get("output"));
    }

    static void run(HeadlessVkBackend gpu, BicubicPass bic, String name, Path pack, String folder, Path out) throws Exception {
        System.out.println("# case " + name + " (" + pack + ", " + folder + ")");
        Path optFile = pack.resolveSibling(pack.getFileName() + ".txt");
        String saved = Files.isRegularFile(optFile) ? Files.readString(optFile, StandardCharsets.UTF_8) : null;
        Path dump = out.resolve(name).resolve("dump");
        PackHarness.deleteTree(dump);
        FrontEnd.PackResult fr = FrontEnd.run(PackSource.open(pack), new FrontEnd.Config(StandardMacros.Env.defaults(), saved, true, dump));
        if (!fr.packErrors.isEmpty())
            throw new IllegalStateException("front end: " + fr.packErrors);
        PackData data = PackData.load(dump);
        PackPlan plan = PackPlan.build(data);
        if (!plan.frames.containsKey(folder))
            folder = plan.frames.containsKey("<root>") ? "<root>" : plan.frames.keySet().iterator().next();
        FrameExecutor[] keep = new FrameExecutor[1];
        float[] ref = frame(data, plan, folder, gpu, DW, DH, keep);
        keep[0].close();
        float[] low = frame(data, plan, folder, gpu, RW, RH, keep);
        FrameExecutor ex = keep[0];
        int src = ex.images.get("output");
        Set<String> use = Set.of("STORAGE", "SAMPLED", "TRANSFER_SRC", "TRANSFER_DST", "COLOR_ATTACHMENT");
        int bImg = gpu.createImage(new GpuBackend.ImageDesc("bicubic", "R8G8B8A8_UNORM", DW, DH, 1, 1, use));
        int lImg = gpu.createImage(new GpuBackend.ImageDesc("bilinear", "R8G8B8A8_UNORM", DW, DH, 1, 1, use));
        int v0 = gpu.validationErrors.size();
        gpu.beginFrame();
        gpu.barrier(-1, "ANY", "ANY");
        bic.record(gpu.commandBuffer(), 0, gpu.imageView(src), VK_IMAGE_LAYOUT_GENERAL, gpu.imageView(bImg), RW, RH, DW, DH);
        gpu.blit(src, lImg); // the game's fallback (UpscalerAdapter.Bilinear: vkCmdBlitImage LINEAR)
        gpu.barrier(-1, "ANY", "ANY");
        gpu.endFrame();
        float[] b = gpu.readback(bImg), l = gpu.readback(lImg);
        check(name + ": bicubic + bilinear frame validation clean (" + (gpu.validationErrors.size() - v0) + ")", gpu.validationErrors.size() == v0);
        PackReplay.png(gpu, bImg, out.resolve(name + "-bicubic.png"));
        PackReplay.png(gpu, lImg, out.resolve(name + "-bilinear.png"));
        PackReplay.png(gpu, ex.images.get("output"), out.resolve(name + "-render.png"));
        gpu.freeImage(bImg);
        gpu.freeImage(lImg);
        ex.close();
        // CPU twin of the shader (RGBA8 input, clamp, then RGBA8 output)
        double worst = 0;
        for (int y = 0; y < DH; y++)
            for (int x = 0; x < DW; x++) {
                double px = (x + 0.5) * RW / DW - 0.5, py = (y + 0.5) * RH / DH - 0.5;
                int fx = (int) Math.floor(px), fy = (int) Math.floor(py);
                double[] wx = BicubicPass.weights(px - fx), wy = BicubicPass.weights(py - fy);
                for (int ch = 0; ch < 3; ch++) {
                    double acc = 0;
                    for (int j = 0; j < 4; j++)
                        for (int i = 0; i < 4; i++) {
                            int sx = Math.min(RW - 1, Math.max(0, fx - 1 + i)), sy = Math.min(RH - 1, Math.max(0, fy - 1 + j));
                            acc += wx[i] * wy[j] * low[(sy * RW + sx) * 4 + ch];
                        }
                    acc = Math.max(0, Math.min(1, acc));
                    worst = Math.max(worst, Math.abs(acc - b[(y * DW + x) * 4 + ch]));
                }
            }
        check(name + ": GPU bicubic == CPU twin (worst " + String.format(Locale.ROOT, "%.4f", worst) + ", <= 1.5 LSB)", worst <= 1.5 / 255);
        // metrics against the native display-size reference
        double sb = 0, sl = 0, eb = 0, el = 0, gRef = 0, gB = 0, gL = 0;
        long n = 0, ne = 0;
        boolean finite = true;
        for (int y = 1; y < DH - 1; y++)
            for (int x = 1; x < DW - 1; x++) {
                int i = (y * DW + x) * 4;
                double g = grad(ref, i), gb = grad(b, i), gl = grad(l, i);
                boolean edge = g > 0.25;
                for (int ch = 0; ch < 3; ch++) {
                    finite &= Float.isFinite(b[i + ch]);
                    double db = b[i + ch] - ref[i + ch], dl = l[i + ch] - ref[i + ch];
                    sb += db * db;
                    sl += dl * dl;
                    if (edge) {
                        eb += db * db;
                        el += dl * dl;
                    }
                }
                n++;
                if (edge) {
                    ne++;
                    gRef += g;
                    gB += gb;
                    gL += gl;
                }
            }
        double rb = Math.sqrt(sb / (3.0 * n)), rl = Math.sqrt(sl / (3.0 * n));
        double reb = ne == 0 ? 0 : Math.sqrt(eb / (3.0 * ne)), rel = ne == 0 ? 0 : Math.sqrt(el / (3.0 * ne));
        double shB = gRef == 0 ? 0 : gB / gRef, shL = gRef == 0 ? 0 : gL / gRef;
        metrics.append(String.format(Locale.ROOT, "%-16s %12.5f %14.5f %14.5f %14.5f %10.3f %10.3f %9d%n", name, rb, rl, reb, rel, shB, shL, ne));
        check(name + ": bicubic output finite", finite);
        // RMSE against a native-resolution frame is reported, not gated: a pack's own noise and sub-pixel geometry differ
        // between the two resolutions and RMSE rewards blur. What bicubic must deliver is crisper edges than bilinear.
        check(name + String.format(Locale.ROOT, ": bicubic edges at least as crisp as bilinear (%.3f vs %.3f of native)", shB, shL), ne == 0 || shB >= shL);
    }

    static double grad(float[] px, int i) {
        double g = 0;
        for (int ch = 0; ch < 3; ch++)
            g += Math.abs(px[i + 4 + ch] - px[i - 4 + ch]) + Math.abs(px[i + DW * 4 + ch] - px[i - DW * 4 + ch]);
        return g;
    }
}
