// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.graph.PackData;
import dev.elemore.iroh.shaderpack.graph.PackPlan;
import dev.elemore.iroh.shaderpack.runtime.FrameExecutor;
import dev.elemore.iroh.shaderpack.runtime.HeadlessVkBackend;
import dev.elemore.iroh.shaderpack.runtime.SyntheticScene;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * R-VL9d on lavapipe with the validation layer: a pack ZIP whose custom textures (a 2D PNG and a raw 3D {@code .dat}) are
 * read at runtime, and per-program sampler dimensionality (composite declares {@code sampler3D colortex0} and gets the
 * 3D custom texture, composite1 declares {@code sampler2D colortex0} and keeps the real 2D target; the final program
 * declares a 3D sampler for a name nothing provides in 3D and gets a neutral 3D texture). The output pixel proves the
 * values arrived; zero validation errors prove no 2D/3D view mismatch. {@code ./gradlew packTextureTest};
 * last line {@code # packtexture PASS|FAIL n/m}.
 */
public final class PackTextureTest {
    static int pass, total;
    static final List<String> fails = new ArrayList<>();

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++; else fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    static void put(ZipOutputStream z, String name, byte[] b) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(b);
        z.closeEntry();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Paths.get("build/packTexture");
        Files.createDirectories(dir);
        Path zip = dir.resolve("texpack.zip");
        BufferedImage bi = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 2; y++)
            for (int x = 0; x < 2; x++)
                bi.setRGB(x, y, 0xff000000 | (10 << 16) | (200 << 8) | 50);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(bi, "png", png);
        byte[] vol = new byte[4 * 4 * 4]; // z layers 0,1 = 64; 2,3 = 192
        for (int i = 0; i < vol.length; i++) vol[i] = (byte) (i < 32 ? 64 : 192);
        String vsh = "#version 330\nout vec2 uv;\nvoid main(){ uv = gl_MultiTexCoord0.xy; gl_Position = ftransform(); }\n";
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            put(z, "texpack/shaders/shaders.properties",
                    ("customTexture.mytex = img/c.png\ntexture.composite.colortex0 = img/v.dat TEXTURE_3D R8 4 4 4 RED UNSIGNED_BYTE\n").getBytes());
            put(z, "texpack/shaders/img/c.png", png.toByteArray());
            put(z, "texpack/shaders/img/v.dat", vol);
            put(z, "texpack/shaders/composite.vsh", vsh.getBytes());
            put(z, "texpack/shaders/composite.fsh", ("#version 330\nin vec2 uv;\nuniform sampler3D colortex0;\nuniform sampler2D mytex;\n"
                    + "/* DRAWBUFFERS:1 */\nvoid main(){ gl_FragData[0] = vec4(texture(colortex0, vec3(uv, 0.9)).r, texture(mytex, uv).rgb); }\n").getBytes());
            put(z, "texpack/shaders/composite1.vsh", vsh.getBytes());
            // sampler2D colortex0 here is the real target (the 3D custom texture belongs to the programs that declare 3D)
            put(z, "texpack/shaders/composite1.fsh", ("#version 330\nin vec2 uv;\nuniform sampler2D colortex0;\nuniform sampler2D colortex1;\nuniform sampler3D depthtex0;\n"
                    + "/* DRAWBUFFERS:2 */\nvoid main(){ vec4 own = texture(colortex0, uv); vec4 three = texture(depthtex0, vec3(uv, 0.5));\n"
                    + "  gl_FragData[0] = texture(colortex1, uv) + 0.0 * own + 0.0 * three; }\n").getBytes());
            put(z, "texpack/shaders/final.vsh", vsh.getBytes());
            put(z, "texpack/shaders/final.fsh", "#version 330\nin vec2 uv;\nuniform sampler2D colortex2;\nvoid main(){ gl_FragColor = texture(colortex2, uv); }\n".getBytes());
        }

        StandardMacros.Env env = StandardMacros.Env.defaults();
        PackSource src = PackSource.open(zip);
        Path dump = dir.resolve("dump");
        PackHarness.deleteTree(dump);
        FrontEnd.PackResult r = FrontEnd.run(src, new FrontEnd.Config(env, null, true, dump));
        var verdict = PackCapability.assess(src, r);
        System.out.println("# verdict " + verdict.status() + " " + verdict.summary());
        check("the zip pack loads (no refusal) and has no custom texture warning", verdict.loads()
                && verdict.warnings().stream().noneMatch(s -> s.contains("custom texture")));

        PackData data = PackData.load(dump);
        PackPlan plan = PackPlan.build(data);
        String folder = plan.frames.keySet().iterator().next();
        try (HeadlessVkBackend gpu = new HeadlessVkBackend(false, 1L << 30, true)) {
            FrameExecutor ex = new FrameExecutor(data, plan, folder, gpu, FrameExecutor.cap(1L << 30));
            SyntheticScene scene = new SyntheticScene(data, plan.frames.get(folder), plan.resources.get(folder), 16, 9);
            ex.prepare(scene);
            ex.frame(scene);
            ex.frame(scene);
            float[] out = gpu.readback(ex.images.get("output"));
            int n = (4 * (4 * 16 + 8));
            System.out.printf("# centre texel %.3f %.3f %.3f %.3f%n", out[n], out[n + 1], out[n + 2], out[n + 3]);
            check("no executor problems (custom textures all found and decoded)", ex.problems.isEmpty());
            if (!ex.problems.isEmpty()) System.out.println("#   " + ex.problems);
            check("the 3D custom texture reached the sampler3D program (z = 0.9 reads the 192 layers)", Math.abs(out[n] - 192 / 255f) < 0.03);
            check("the zip PNG reached the sampler2D mytex", Math.abs(out[n + 1] - 10 / 255f) < 0.02 && Math.abs(out[n + 2] - 200 / 255f) < 0.02
                    && Math.abs(out[n + 3] - 50 / 255f) < 0.02);
            check("zero validation errors (no 2D/3D view mismatch on colortex0 / depthtex0)", gpu.validationErrors.isEmpty());
            if (!gpu.validationErrors.isEmpty())
                gpu.validationErrors.stream().limit(5).forEach(e -> System.out.println("#   " + e));
        }
        System.out.println("# packtexture " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total + (fails.isEmpty() ? "" : " failed: " + fails));
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
