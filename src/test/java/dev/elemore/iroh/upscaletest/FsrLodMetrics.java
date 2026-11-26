// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.upscaletest;

import dev.elemore.iroh.lod.render.LodFsrScene;
import dev.elemore.iroh.temporal.TemporalMath;
import dev.elemore.iroh.temporal.VelocityPass;
import dev.elemore.iroh.upscale.JitterSequence;
import dev.elemore.iroh.upscale.fsr.FsrUpscaler;
import dev.elemore.iroh.upscale.fsr.NativeLoader;
import org.joml.Matrix4d;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.io.File;
import java.nio.LongBuffer;
import java.util.*;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Card VL-13 (FSR-Q2 style): far terrain as FSR input, on lavapipe. Iroh's real LOD renderer draws Vista's seed batch under
 * a near-terrain stand-in ({@link LodFsrScene}) at render size (Quality 1.5x: 320x180 -> 480x270) with the upscaler's
 * Halton jitter; the main colour + depth after the LOD composite go through Iroh's real velocity pass (camera motion from
 * depth, as in game) into FSR 3.1 (DEPTH_INFINITE, near 0.05, the game's flags). Truth = the same scene at display size,
 * 4x4 stratified sub-pixel samples, each with its own dither step (crossfades integrated). FSR off = the display-size
 * frame without jitter (what the game shows with the upscaler off). Three camera paths of 32 frames at 60 fps: STATIC,
 * PAN (yaw 0.5 deg / frame) and DOLLY (1 block / frame forward, real sections building and fading in behind the seam).
 * Pixel classes from the truth frame: NEAR (real terrain), FADE (real terrain whose section is still fading in, LOD
 * dissolving over it), LOD, SEAM (2 px around the real / LOD boundary), SKY. Metrics per class, last 3 frames: RMSE vs
 * truth (all pixels and edge pixels), and shimmer = mean |(out_t - out_t-1) - (truth_t - truth_t-1)| (luma).
 * Variants: FSR with the shipped LOD inputs (temporal dither + LOD textures at a display pixel's footprint), "legacy" (the
 * pre-VL-13 inputs), "LOD unjittered" (convention check: far terrain without the jitter must be clearly worse); -Psweep adds
 * dither only, half / pixel-art / AMD-formula bias and T&C 0.8 on LOD water.
 * {@code ./gradlew fsrLodMetrics [-Pdump=dir] [-Psweep]}; last line {@code # fsrlod PASS|FAIL n/n}.
 */
public final class FsrLodMetrics {
    static final int DW = 480, DH = 270, RW = 320, RH = 180, NF = 32, FRAME_MS = 16, TRANSITION_MS = 400, REF_N = 4;
    static final int[] MEASURED = {NF - 3, NF - 2, NF - 1};
    static final String[] CLASS = {"SKY", "NEAR", "FADE", "LOD", "SEAM", "WATER", "BAND"};
    static final int SKY = 0, NEAR = 1, FADE = 2, LOD = 3, SEAM = 4, WATER = 5, BAND = 6;
    /**
     * shipped = what LodSession sets under FSR: temporal dither + the resolution bias log2(render / display) (LOD textures
     * sampled at a DISPLAY pixel's footprint, the truth's own mip choice); legacy = pre-VL-13 inputs; the rest are the
     * sweep that chose the bias (pixel-art = the near terrain's sampler bias, formula = AMD's log2 ratio - 1).
     */
    record Variant(String name, boolean dither, float bias, float jitterSign) {}

    static final float BIAS_RATIO = (float) (Math.log((double) RW / DW) / Math.log(2.0));
    /** {@code -Psweep}: the bias / dither sweep and the LOD-water T&C experiment as extra rows (default: the three gated variants) */
    static final boolean SWEEP = Boolean.getBoolean("fsrlod.sweep");
    static final Variant[] GATED = {new Variant("shipped", true, BIAS_RATIO, 1f), new Variant("legacy", false, 0f, 1f),
            new Variant("lod-unjit", true, BIAS_RATIO, 0f)};
    static final Variant[] VARIANTS = !SWEEP ? GATED : new Variant[]{GATED[0], GATED[1], GATED[2], new Variant("dither-only", true, 0f, 1f),
            new Variant("bias-half", true, BIAS_RATIO / 2, 1f),
            new Variant("bias-pixelart", true, dev.elemore.iroh.upscale.MipBias.resolve(dev.elemore.iroh.upscale.MipBias.Mode.PIXEL_ART, RW, DW), 1f),
            new Variant("bias-formula", true, dev.elemore.iroh.upscale.MipBias.resolve(dev.elemore.iroh.upscale.MipBias.Mode.FORMULA, RW, DW), 1f)};
    static final String[] VARIANT = java.util.Arrays.stream(VARIANTS).map(Variant::name).toArray(String[]::new);
    static int pass, fail;

    enum Path { STATIC, PAN, DOLLY }

    static void ck(boolean ok, String what) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static LodFsrScene.Pose pose(LodFsrScene s, LodFsrScene.Pose p0, Path path, int t) {
        return switch (path) {
            case STATIC -> p0;
            case PAN -> new LodFsrScene.Pose(p0.x(), p0.y(), p0.z(), p0.yaw() + 0.5f * t, p0.pitch());
            case DOLLY -> {
                var f = p0.fwd();
                double l = Math.hypot(f.x, f.z), x = p0.x() + f.x / l * t, z = p0.z() + f.z / l * t;
                yield new LodFsrScene.Pose(x, Math.max(p0.y(), s.groundY(x, z) + 12), z, p0.yaw(), p0.pitch());
            }
        };
    }

    static int build(Path p) {
        return p == Path.DOLLY ? 6 : 0;
    }

    static long now(int t) {
        return 100_000L + (long) FRAME_MS * t;
    }

    /** Render-size frames of one path: [variant][frame] = {rgba, depth} */
    record Seq(float[][][] rgba, float[][][] depth, LodFsrScene.Pose[] poses, int vkErrors, long memGrowth, long lodDepthPx, long skyPx, byte[][] water) {}

    static Seq renderSeq(LodFsrScene.Pose p0, Path path) throws Exception {
        float[][][] c = new float[VARIANT.length][NF][], d = new float[VARIANT.length][NF][];
        LodFsrScene.Pose[] poses = new LodFsrScene.Pose[NF];
        int phases = JitterSequence.phaseCount(RW, DW);
        long mem0 = 0, memMax = 0, lodDepthPx = 0, skyPx = 0;
        byte[][] water = new byte[NF][];
        try (LodFsrScene s = new LodFsrScene(RW, RH, p0, TRANSITION_MS)) {
            for (int t = 0; t < NF; t++) {
                LodFsrScene.Pose p = pose(s, p0, path, t);
                poses[t] = p;
                float[] j = JitterSequence.offset(t, phases);
                int dither = 1 + (t % 63); // the game: frameIndex & 63 while jittering
                LodFsrScene.Out a = null;
                for (int v = 0; v < VARIANTS.length; v++) {
                    Variant vr = VARIANTS[v];
                    LodFsrScene.Out o = v == 0 ? s.frame(p, now(t), build(path), j[0], j[1], vr.jitterSign(), vr.dither() ? dither : 0, vr.bias())
                            : s.redraw(p, now(t), j[0], j[1], vr.jitterSign(), vr.dither() ? dither : 0, vr.bias());
                    if (v == 0) a = o;
                    c[v][t] = o.rgba();
                    d[v][t] = o.depth();
                }
                water[t] = new byte[RW * RH]; // LOD water at render size (experiment: T&C on it, as near water gets)
                for (int i = 0; i < RW * RH; i++)
                    if (s.lastNearDepth[i] >= 1f && a.depth()[i] < 1f && blueAt(a.rgba(), i)) water[t][i] = 1;
                if (t == NF - 1) // the LOD depth reached the main depth (the FSR depth input) where the game had sky
                    for (int i = 0; i < RW * RH; i++)
                        if (s.lastNearDepth[i] >= 1f) {
                            skyPx++;
                            if (a.depth()[i] < 1f) lodDepthPx++;
                        }
                long m = s.deviceBytes();
                if (t == 2) mem0 = memMax = m;
                memMax = Math.max(memMax, m);
            }
            return new Seq(c, d, poses, s.validationErrors(), memMax - mem0, lodDepthPx, skyPx, water);
        }
    }

    /** Display-size truth + FSR-off frames + classes for one path. */
    record Truth(float[][] off, float[][] ref, byte[][] cls, int vkErrors) {}

    static Truth truthSeq(LodFsrScene.Pose p0, Path path) throws Exception {
        float[][] off = new float[NF][], ref = new float[NF][];
        byte[][] cls = new byte[NF][];
        try (LodFsrScene s = new LodFsrScene(DW, DH, p0, TRANSITION_MS)) {
            for (int t = 0; t < NF; t++) {
                LodFsrScene.Pose p = pose(s, p0, path, t);
                off[t] = s.frame(p, now(t), build(path), 0f, 0f, 1f, 0, 0f).rgba();
                if (Arrays.binarySearch(MEASURED, t) < 0) continue;
                LodFsrScene.Out r = s.reference(p, now(t), REF_N);
                ref[t] = r.rgba();
                cls[t] = classes(s.realClass(p), r.depth(), r.rgba(), p, s);
            }
            return new Truth(off, ref, cls, s.validationErrors());
        }
    }

    /** LOD water = a LOD pixel whose truth is blue-dominant (the stand-in atlas: water is the only blue block; sky has depth 1) */
    static boolean blueAt(float[] rgba, int i) {
        return blue(rgba, i);
    }

    static boolean blue(float[] rgba, int i) {
        float r = rgba[i * 4], g = rgba[i * 4 + 1], b = rgba[i * 4 + 2];
        return b > g + 0.05f && b > r + 0.10f;
    }

    static byte[] classes(byte[] real, float[] depth, float[] rgba, LodFsrScene.Pose p, LodFsrScene s) {
        byte[] c = new byte[DW * DH];
        for (int i = 0; i < c.length; i++)
            c[i] = (byte) (real[i] == 1 ? NEAR : real[i] == 2 ? FADE : depth[i] < 1f ? (blue(rgba, i) ? WATER : LOD) : SKY);
        // BAND: LOD pixels inside a level crossfade (horizontal distance within band/2 + 4 blocks of a level boundary)
        var lv = s.levels();
        org.joml.Matrix4f inv = new org.joml.Matrix4f(s.projection()).mul(p.view()).invert();
        org.joml.Vector3f fwd = p.fwd();
        for (int y = 0; y < DH; y++)
            for (int x = 0; x < DW; x++) {
                int i = y * DW + x;
                if (c[i] != LOD) continue;
                org.joml.Vector4f q = new org.joml.Vector4f((x + 0.5f) / DW * 2 - 1, (y + 0.5f) / DH * 2 - 1, 0.5f, 1f);
                inv.transform(q);
                org.joml.Vector3f d = new org.joml.Vector3f(q.x / q.w, q.y / q.w, q.z / q.w).normalize();
                double t = 0.05 / (1 - depth[i]) / d.dot(fwd), hd = Math.hypot(d.x * t, d.z * t);
                for (int l = 0; l + 1 < lv.count(); l++)
                    if (Math.abs(hd - lv.end()[l]) < lv.band() / 2 + 4) c[i] = BAND;
            }
        byte[] o = c.clone();
        for (int y = 0; y < DH; y++)
            for (int x = 0; x < DW; x++) {
                int k = c[y * DW + x];
                if (k != NEAR && k != FADE && k != LOD && k != WATER && k != BAND) continue;
                boolean isReal = k == NEAR || k == FADE;
                search:
                for (int dy = -2; dy <= 2; dy++)
                    for (int dx = -2; dx <= 2; dx++) {
                        int xx = x + dx, yy = y + dy;
                        if (xx < 0 || yy < 0 || xx >= DW || yy >= DH) continue;
                        int n = c[yy * DW + xx];
                        if (((n == LOD || n == WATER || n == BAND) && isReal) || ((n == NEAR || n == FADE) && !isReal)) {
                            o[y * DW + x] = SEAM;
                            break search;
                        }
                    }
            }
        return o;
    }

    static float lum(float[] a, int i) {
        return 0.299f * a[i * 4] + 0.587f * a[i * 4 + 1] + 0.114f * a[i * 4 + 2];
    }

    /** {rmse all, rmse edges, pixels, edge pixels} of {@code out} vs {@code ref} over class k */
    static double[] rmse(float[] out, float[] ref, byte[] cls, int k) {
        double s = 0, se = 0;
        int n = 0, ne = 0;
        for (int y = 1; y < DH - 1; y++)
            for (int x = 1; x < DW - 1; x++) {
                int i = y * DW + x;
                if (cls[i] != k) continue;
                double e = 0;
                for (int ch = 0; ch < 3; ch++) {
                    double v = out[i * 4 + ch] - ref[i * 4 + ch];
                    e += v * v;
                }
                e /= 3;
                s += e;
                n++;
                float l = lum(ref, i);
                float g = Math.max(Math.max(Math.abs(l - lum(ref, i - 1)), Math.abs(l - lum(ref, i + 1))),
                        Math.max(Math.abs(l - lum(ref, i - DW)), Math.abs(l - lum(ref, i + DW))));
                if (g > 0.04f) {
                    se += e;
                    ne++;
                }
            }
        return new double[]{n == 0 ? 0 : Math.sqrt(s / n), ne == 0 ? 0 : Math.sqrt(se / ne), n, ne};
    }

    /** mean |(out_t - out_p) - (ref_t - ref_p)| in luma over class k of frame t */
    static double shimmer(float[] out, float[] outPrev, float[] ref, float[] refPrev, byte[] cls, int k) {
        double s = 0;
        int n = 0;
        for (int i = 0; i < DW * DH; i++) {
            if (cls[i] != k) continue;
            s += Math.abs((lum(out, i) - lum(outPrev, i)) - (lum(ref, i) - lum(refPrev, i)));
            n++;
        }
        return n == 0 ? 0 : s / n;
    }

    static long view(FsrReplay.Img i) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(s).sType$Default().image(i.image()).viewType(VK_IMAGE_VIEW_TYPE_2D).format(i.format());
            vi.subresourceRange().set(i.aspect(), 0, 1, 0, 1);
            LongBuffer p = s.mallocLong(1);
            FsrReplay.vk(vkCreateImageView(FsrReplay.device, vi, null, p), "view");
            return p.get(0);
        }
    }

    static Matrix4d pr(LodFsrScene.Pose p) {
        org.joml.Matrix4f proj = new org.joml.Matrix4f().perspective((float) Math.toRadians(70), (float) RW / RH, 0.05f, Float.POSITIVE_INFINITY, true);
        return new Matrix4d().set(proj).mul(new Matrix4d().set(p.view()));
    }

    /** FSR over one variant's frames, motion vectors by Iroh's velocity pass from the frames' depth. */
    static float[][] fsr(Seq q, int variant, VelocityPass vp, long[] views, float waterTc) {
        int phases = JitterSequence.phaseCount(RW, DW);
        FsrReplay.FrameSource src = (t, jx, jy, color, depth, mv) -> {
            float[] j = JitterSequence.offset(t, phases);
            if (j[0] != jx || j[1] != jy) throw new IllegalStateException("jitter mismatch at frame " + t);
            System.arraycopy(q.rgba()[variant][t], 0, color, 0, color.length);
            System.arraycopy(q.depth()[variant][t], 0, depth, 0, depth.length);
        };
        FsrReplay.mvHook = new FsrReplay.MvHook() {
            long depthView, mvView, depthImg, mvImg;

            @Override
            public void record(int t, float jx, float jy, FsrReplay.Img depth, FsrReplay.Img mv) {
                if (depth.image() != depthImg) { depthImg = depth.image(); depthView = view(depth); }
                if (mv.image() != mvImg) { mvImg = mv.image(); mvView = view(mv); }
                LodFsrScene.Pose cur = q.poses()[t], prev = q.poses()[Math.max(0, t - 1)];
                VelocityPass.Frame f = new VelocityPass.Frame();
                f.width = RW; f.height = RH; f.mode = 0;
                Matrix4d c = pr(cur);
                f.reproject = TemporalMath.reprojection(pr(prev), c, cur.x() - prev.x(), cur.y() - prev.y(), cur.z() - prev.z(), new Matrix4d());
                f.invCurPR = new Matrix4d(c).invert();
                f.jitterNdcX = TemporalMath.jitterNdcX(jx, RW);
                f.jitterNdcY = TemporalMath.jitterNdcY(jy, RH);
                f.jitterPxX = jx; f.jitterPxY = jy;
                f.endDepthView = depthView; f.sceneDepthView = 0L; f.velocityView = mvView;
                f.colourView = views[0]; f.mergedDepthView = views[1]; f.reactiveView = views[2]; f.tcView = views[3];
                FsrReplay.layout(mv, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                vp.record(FsrReplay.cmd, 0, f);
                FsrReplay.layout(mv, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
        };
        if (waterTc > 0)
            FsrReplay.maskHook = (t, opaque, rb, tb) -> {
                System.arraycopy(q.rgba()[variant][t], 0, opaque, 0, opaque.length);
                java.util.Arrays.fill(rb, (byte) 0);
                for (int i = 0; i < tb.length; i++) tb[i] = q.water()[t][i] != 0 ? (byte) Math.round(waterTc * 255) : 0;
            };
        try {
            return FsrReplay.runFsr(RW, RH, DW, DH, NF, src, false, false, 0.05f, 1e30f, false).outputs();
        } finally {
            FsrReplay.mvHook = null;
            FsrReplay.maskHook = null;
        }
    }

    record Row(double[][] rmse, double[] shimmer) {} // rmse[class] = {all, edge}, shimmer[class]

    static Row measure(float[][] out, Truth tr) {
        double[][] r = new double[CLASS.length][2];
        double[] sh = new double[CLASS.length];
        for (int k = 0; k < CLASS.length; k++) {
            for (int t : MEASURED) {
                double[] e = rmse(out[t], tr.ref()[t], tr.cls()[t], k);
                r[k][0] += e[0] / MEASURED.length;
                r[k][1] += e[1] / MEASURED.length;
            }
            for (int m = 1; m < MEASURED.length; m++) {
                int t = MEASURED[m];
                sh[k] += shimmer(out[t], out[t - 1], tr.ref()[t], tr.ref()[t - 1], tr.cls()[t], k) / (MEASURED.length - 1);
            }
        }
        return new Row(r, sh);
    }

    /** pixel-weighted RMSE over the far-terrain classes (LOD, BAND, WATER, FADE, SEAM) of the last measured frame's classes */
    static double far(Row r, Truth tr) {
        long[] n = new long[CLASS.length];
        for (byte b : tr.cls()[NF - 1]) n[b]++;
        double s = 0;
        long tot = 0;
        for (int k : new int[]{LOD, BAND, WATER, FADE, SEAM}) {
            s += r.rmse()[k][0] * r.rmse()[k][0] * n[k];
            tot += n[k];
        }
        return Math.sqrt(s / Math.max(1, tot));
    }

    static String fmt(Row r, int k) {
        return String.format(Locale.ROOT, "%.4f / %.4f / %.4f", r.rmse()[k][0], r.rmse()[k][1], r.shimmer()[k]);
    }

    public static void main(String[] args) throws Exception {
        if (!LodFsrScene.load()) {
            System.out.println("# fsrlod SKIP (Vista's recorded seed batch is missing; -Plodbatch=<file>)");
            System.exit(0);
        }
        if (!NativeLoader.load()) {
            System.out.println("# fsrlod FAIL setup: libiroh_fsr unavailable: " + NativeLoader.unavailableReason());
            System.exit(1);
        }
        String dump = null;
        for (String a : args) if (a.startsWith("--dump=")) dump = a.substring(7);
        LodFsrScene.Pose p0 = LodFsrScene.startPose();
        Map<Path, Seq> seqs = new EnumMap<>(Path.class);
        Map<Path, Truth> truths = new EnumMap<>(Path.class);
        int vkLod = 0;
        long t0 = System.nanoTime();
        for (Path path : Path.values()) {
            Seq q = renderSeq(p0, path);
            Truth tr = truthSeq(p0, path);
            seqs.put(path, q);
            truths.put(path, tr);
            vkLod += q.vkErrors() + tr.vkErrors();
            ck(q.lodDepthPx() > q.skyPx() / 4, path + ": LOD depth reaches the main depth (FSR's depth input) behind the near terrain's sky: "
                    + q.lodDepthPx() + " of " + q.skyPx() + " px");
            ck(q.memGrowth() <= 0, path + ": LOD device memory flat over frames 2.." + (NF - 1) + " (growth " + q.memGrowth() + " bytes)");
        }
        System.out.printf(Locale.ROOT, "     LOD frames + truth: %.1f s%n", (System.nanoTime() - t0) / 1e9);

        StringBuilder rep = new StringBuilder();
        FsrReplay.init(false, rep);
        System.out.print(rep);
        FsrReplay.extraFlags = FsrUpscaler.DEPTH_INFINITE;
        FsrReplay.releaseRuns = true;
        VelocityPass vp = new VelocityPass(FsrReplay.device, 1);
        int st = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        FsrReplay.Img colourD = FsrReplay.image(VK_FORMAT_R8G8B8A8_UNORM, RW, RH, st, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img mergedD = FsrReplay.image(VK_FORMAT_R32_SFLOAT, RW, RH, st, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img reactD = FsrReplay.image(VK_FORMAT_R8_UNORM, RW, RH, st, VK_IMAGE_ASPECT_COLOR_BIT);
        FsrReplay.Img tcD = FsrReplay.image(VK_FORMAT_R8_UNORM, RW, RH, st, VK_IMAGE_ASPECT_COLOR_BIT);
        long[] views = {view(colourD), view(mergedD), view(reactD), view(tcD)};
        FsrReplay.begin();
        for (FsrReplay.Img o : new FsrReplay.Img[]{colourD, mergedD, reactD, tcD}) FsrReplay.layout(o, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
        FsrReplay.submitWait();

        Map<Path, Row[]> rows = new EnumMap<>(Path.class);
        Map<Path, Row> offRows = new EnumMap<>(Path.class);
        for (Path path : Path.values()) {
            Seq q = seqs.get(path);
            Truth tr = truths.get(path);
            Row[] r = new Row[VARIANT.length + (SWEEP ? 1 : 0)];
            for (int v = 0; v < r.length; v++) { // sweep's extra row: shipped inputs + T&C 0.8 on LOD water (experiment)
                float[][] out = v < VARIANT.length ? fsr(q, v, vp, views, 0f) : fsr(q, 0, vp, views, 0.8f);
                r[v] = measure(out, tr);
                if (dump != null && v < 2) dumpPngs(dump, path.name().toLowerCase() + (v == 0 ? "" : "-" + VARIANT[v]), out, tr);
            }
            rows.put(path, r);
            offRows.put(path, measure(tr.off(), tr));
        }

        System.out.println("     per class: RMSE vs truth (all / edges) / shimmer; frames " + Arrays.toString(MEASURED) + ", Quality 1.5x " + RW + "x" + RH + " -> " + DW + "x" + DH);
        for (Path path : Path.values()) {
            Truth tr = truths.get(path);
            int[] n = new int[CLASS.length];
            for (byte b : tr.cls()[NF - 1]) n[b]++;
            System.out.printf(Locale.ROOT, "     %s (pixels: NEAR %d, FADE %d, LOD %d, BAND %d, WATER %d, SEAM %d, SKY %d; shipped vs legacy inputs differ in %d render px)%n", path, n[NEAR], n[FADE], n[LOD], n[BAND], n[WATER], n[SEAM], n[SKY], inputDiff(seqs.get(path)));
            for (int k : new int[]{NEAR, FADE, LOD, BAND, WATER, SEAM}) {
                if (n[k] == 0) continue;
                StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "       %-5s off %s", CLASS[k], fmt(offRows.get(path), k)));
                for (int v = 0; v < rows.get(path).length; v++) b.append(" | ").append(v < VARIANT.length ? VARIANT[v] : "water-tc").append(' ').append(fmt(rows.get(path)[v], k));
                System.out.println(b);
            }
        }

        // ---- checks
        double gainSum = 0;
        for (Path path : Path.values()) {
            Row off = offRows.get(path), shipped = rows.get(path)[0], legacy = rows.get(path)[1], unjit = rows.get(path)[2];
            Truth tr = truths.get(path);
            double lodS = shipped.rmse()[LOD][0], lodOff = off.rmse()[LOD][0];
            ck(lodS <= lodOff, String.format(Locale.ROOT, "%s: LOD under FSR no worse than FSR off (RMSE %.4f vs %.4f)", path, lodS, lodOff));
            double farS = far(shipped, tr), farL = far(legacy, tr), farOff = far(off, tr);
            gainSum += 1 - farS / farL;
            ck(farS <= farL * 1.01, String.format(Locale.ROOT, "%s: far terrain (LOD, band, water, fade, seam) with the VL-13 inputs no worse than the pre-VL-13 output "
                    + "(RMSE %.4f vs %.4f, %+.1f%%; FSR off %.4f)", path, farS, farL, 100 * (farS / farL - 1), farOff));
            ck(unjit.rmse()[LOD][0] > lodS * 1.05, String.format(Locale.ROOT, "%s: LOD without the jitter is clearly worse (RMSE %.4f vs %.4f): the LOD draws use the frame's jitter",
                    path, unjit.rmse()[LOD][0], lodS));
            double lodEdge = shipped.rmse()[LOD][1] / off.rmse()[LOD][1], nearEdge = shipped.rmse()[NEAR][1] / off.rmse()[NEAR][1];
            ck(lodEdge <= nearEdge * 1.2, String.format(Locale.ROOT, "%s: LOD edge RMSE FSR/off %.2f not worse than near terrain's %.2f (x1.2)", path, lodEdge, nearEdge));
            double seam = shipped.rmse()[SEAM][0] / off.rmse()[SEAM][0];
            ck(seam <= nearEdge * 1.2, String.format(Locale.ROOT, "%s: hand-over seam RMSE FSR/off %.2f (%.4f vs %.4f) does not smear more than near edges (%.2f x1.2)",
                    path, seam, shipped.rmse()[SEAM][0], off.rmse()[SEAM][0], nearEdge));
            if (path == Path.STATIC)
                ck(shipped.shimmer()[LOD] < 0.001, String.format(Locale.ROOT, "STATIC: LOD shimmer under FSR %.5f < 0.001 (near %.5f)", shipped.shimmer()[LOD], shipped.shimmer()[NEAR]));
            else
                ck(shipped.shimmer()[LOD] <= off.shimmer()[LOD], String.format(Locale.ROOT, "%s: LOD shimmer under FSR %.4f no worse than FSR off %.4f", path, shipped.shimmer()[LOD], off.shimmer()[LOD]));
        }
        ck(gainSum / Path.values().length >= 0.03, String.format(Locale.ROOT, "far terrain improves on the pre-VL-13 output by >= 3%% on average over the three paths (%.1f%%)",
                100 * gainSum / Path.values().length));
        ck(vkLod == 0, "validation layer on the LOD renderer: " + vkLod + " errors");
        System.out.println("# fsrlod " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        vp.destroy();
        System.exit(fail == 0 ? 0 : 1);
    }

    static void dumpPngs(String dir, String stem, float[][] out, Truth tr) {
        File d = new File(dir);
        d.mkdirs();
        int t = NF - 1;
        FsrReplay.png(out[t], DW, DH, new File(d, stem + "-fsr.png"));
        FsrReplay.png(tr.ref()[t], DW, DH, new File(d, stem + "-truth.png"));
        FsrReplay.png(tr.off()[t], DW, DH, new File(d, stem + "-off.png"));
        byte[] c = tr.cls()[t];
        float[] m = new float[DW * DH * 4];
        float[][] pal = {{0, 0, 0}, {0, 0.6f, 0}, {1, 1, 0}, {0.5f, 0.3f, 0.1f}, {1, 0, 0}, {0, 0.3f, 1}, {1, 0, 1}};
        for (int i = 0; i < c.length; i++) { m[i * 4] = pal[c[i]][0]; m[i * 4 + 1] = pal[c[i]][1]; m[i * 4 + 2] = pal[c[i]][2]; m[i * 4 + 3] = 1; }
        FsrReplay.png(m, DW, DH, new File(d, stem + "-classes.png"));
    }

    /** render pixels whose colour differs between the shipped and the legacy LOD inputs at the last frame */
    static int inputDiff(Seq q) {
        int n = 0;
        float[] a = q.rgba()[0][NF - 1], b = q.rgba()[1][NF - 1];
        for (int i = 0; i < RW * RH; i++)
            if (Math.abs(a[i * 4] - b[i * 4]) + Math.abs(a[i * 4 + 1] - b[i * 4 + 1]) + Math.abs(a[i * 4 + 2] - b[i * 4 + 2]) > 1e-6f) n++;
        return n;
    }
}
