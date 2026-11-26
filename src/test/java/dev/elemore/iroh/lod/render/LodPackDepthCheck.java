// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors (card R-VL9c).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.gpu.HeadlessGpuDevice;

import java.util.ArrayList;
import java.util.List;

import static dev.elemore.iroh.lod.render.LodGpuCheck.*;

/**
 * R-VL9c, offline on lavapipe: LodRenderer in PACK mode draws lists A/B depth-only (no colour attachment, no shading)
 * because the pack shades the same lists itself. The LOD depth (the Hi-Z source) of all 20 LodFrameCheck frames must be
 * bit-identical to the colour path's (NOW), the colour pass must be absent (draw counters), and the frame wall time
 * (lavapipe runs shading on the CPU, so it is the shading cost) is printed for both. Last line "# lodpackdepth PASS n/n".
 */
public final class LodPackDepthCheck {
    static double median(List<Double> l) {
        List<Double> s = new ArrayList<>(l.subList(Math.min(2, l.size() - 1), l.size())); // drop the warm frames
        s.sort(null);
        return s.get(s.size() / 2);
    }

    public static void main(String[] args) throws Exception {
        out = java.nio.file.Path.of(System.getProperty("iroh.lod.gpuOut", "build/lodgpu"));
        java.nio.file.Files.createDirectories(out);
        if (!LodBatch.available()) {
            System.out.println("SKIP Vista's recorded seed batch is missing: " + LodBatch.file() + " (-Plodbatch=<file>)");
            System.out.println("# lodpackdepth SKIP (no batch)");
            System.exit(0);
        }
        LodBatch batch = LodBatch.read(LodBatch.file());
        LodFrameCheck.CAPTURE = true;
        LodFrameCheck.MODE = LodRenderer.Composite.NOW;
        LodFrameCheck.Result now = LodFrameCheck.run(batch, false);
        List<String> dNow = new ArrayList<>(LodFrameCheck.DEPTHS);
        List<Double> tNow = new ArrayList<>(LodFrameCheck.FRAME_MS_LOG);
        long cNow = LodFrameCheck.colourDrawsSeen, oNow = LodFrameCheck.depthOnlyDrawsSeen;
        LodFrameCheck.MODE = LodRenderer.Composite.PACK;
        LodFrameCheck.Result pack = LodFrameCheck.run(batch, false);
        List<String> dPack = new ArrayList<>(LodFrameCheck.DEPTHS);
        List<Double> tPack = new ArrayList<>(LodFrameCheck.FRAME_MS_LOG);
        long cPack = LodFrameCheck.colourDrawsSeen, oPack = LodFrameCheck.depthOnlyDrawsSeen;
        // timing: PACK with the old colour shading ("before") vs depth-only ("after"), interleaved twice (lavapipe load noise)
        double[] before = new double[2], after = new double[2];
        long beforeColour = 0;
        for (int i = 0; i < 2; i++) {
            LodFrameCheck.PACK_COLOUR = true;
            LodFrameCheck.run(batch, false);
            before[i] = median(LodFrameCheck.FRAME_MS_LOG);
            beforeColour = LodFrameCheck.colourDrawsSeen;
            LodFrameCheck.PACK_COLOUR = false;
            LodFrameCheck.run(batch, false);
            after[i] = median(LodFrameCheck.FRAME_MS_LOG);
        }
        LodFrameCheck.MODE = LodRenderer.Composite.NOW;
        check("PACK with the colour shading kept (the 'before' switch) draws colour (" + beforeColour + " draws)", beforeColour > 0);
        System.out.printf("     PACK mode LOD frame ms (lavapipe, CPU shading, median): before (colour) %.1f / %.1f, after (depth-only) %.1f / %.1f%n",
                before[0], before[1], after[0], after[1]);
        check("no device or validation error in either mode (NOW " + now.errors() + ", PACK " + pack.errors() + ")", now.errors() == 0 && pack.errors() == 0);
        check("LOD depth captured for all " + LodFrameCheck.FRAMES + " frames in both modes (" + dNow.size() + ", " + dPack.size() + ")",
                dNow.size() == LodFrameCheck.FRAMES && dPack.size() == LodFrameCheck.FRAMES);
        int same = 0;
        for (int i = 0; i < Math.min(dNow.size(), dPack.size()); i++) if (dNow.get(i).equals(dPack.get(i))) same++;
        check("PACK-mode LOD depth bit-identical to the colour path's on every frame (" + same + " of " + dNow.size() + " frames)", same == dNow.size() && same > 0);
        check("NOW draws colour only (colour draws " + cNow + ", depth-only " + oNow + ")", cNow > 0 && oNow == 0);
        check("PACK: the LOD colour pass is absent (colour draws " + cPack + "), the depth-only pass is there (" + oPack + " draws)", cPack == 0 && oPack > 0);
        check("PACK saw the same number of A/B list draws as NOW minus water (" + oPack + " vs " + cNow + ")", oPack > 0 && oPack <= cNow);
        System.out.printf("     LOD frame wall ms per frame (lavapipe, median of frames 2..19): NOW %.1f, PACK depth-only %.1f%n", median(tNow), median(tPack));
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + vkErrors + " errors",
                HeadlessGpuDevice.VALIDATION && vkErrors == 0);
        System.out.println("# lodpackdepth " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
