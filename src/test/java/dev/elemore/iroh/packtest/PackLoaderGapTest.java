// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.Cpp;
import dev.elemore.iroh.shaderpack.CustomTexture;
import dev.elemore.iroh.shaderpack.PackSource;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * R-VL9d, the pure parts (no GPU): the preprocessor and a backslash at the end of a {@code //} comment, the custom
 * texture line parser and raw decoder, and reading one file out of a zip or folder pack.
 * {@code ./gradlew packLoaderGapTest}; last line {@code # loadergap PASS|FAIL n/m}.
 */
public final class PackLoaderGapTest {
    static int pass, total;
    static final List<String> fails = new ArrayList<>();

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++; else fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    static String cpp(String src) {
        Cpp c = new Cpp((from, path) -> null, false);
        c.run("t.glsl", src);
        return c.text();
    }

    public static void main(String[] args) throws Exception {
        // ---- 1. preprocessor: a // comment ending in a backslash keeps the next line live (Bliss: SAMPLECOUNT)
        String t = cpp("/// --- RAYMARCHING STUFF --- \\\nint SAMPLECOUNT = 4;\nvoid main(){}\n");
        check("// comment ending in a backslash: the next line is not spliced into it", t.contains("int SAMPLECOUNT = 4;"));
        check("the backslash is dropped from the output (the downstream compiler would splice it again)",
                t.lines().noneMatch(l -> l.endsWith("\\")));
        t = cpp("int a = 1; // trailing \\\nint b = 2;\n");
        check("code before the // comment stays, next line stays", t.contains("int a = 1;") && t.contains("int b = 2;"));
        t = cpp("#define SUM(a, b) \\\n  ((a) + (b))\nint x = SUM(1, 2);\n");
        check("a #define continuation still joins its lines", t.replace(" ", "").contains("intx=((1)+(2));"));
        t = cpp("#define LONG 1 + \\\n 2\nint x = LONG;\n");
        check("a plain continuation outside a comment still joins", t.replace(" ", "").contains("intx=1+2;"));
        t = cpp("/* block \\\n still block */ int c = 3;\n");
        check("a backslash inside a block comment is harmless", t.contains("int c = 3;"));
        t = cpp("string s = \"http://x\\\";\nint d = 4;\n");
        check("// inside a string is not a comment", t.contains("int d = 4;"));
        t = cpp("int e = 5; // last line \\\n");
        check("a comment ending in a backslash on the last line", t.contains("int e = 5;") && !t.contains("\\"));
        t = cpp("// one \\\n// two \\\nint f = 6;\n");
        check("two commented lines each ending in a backslash", t.contains("int f = 6;"));
        t = cpp("#define KEEP 1 // note \\\nint g = KEEP;\n");
        check("a #define with a trailing // comment ending in a backslash does not eat the next line", t.replace(" ", "").contains("intg=1;"));
        // line numbers survive (origins): the line after the comment is line 2
        Cpp c = new Cpp((from, path) -> null, false);
        c.run("t.glsl", "// x \\\nint h;\n");
        check("origins: the declaration keeps its own line number", c.origins().stream().anyMatch(o -> o.line() == 2));

        // ---- 2. custom texture lines
        CustomTexture a = CustomTexture.parse("image/atmosphere/scattering.dat TEXTURE_3D RGB16F 32 64 32 RGB HALF_FLOAT");
        check("Photon 3D half-float line parses", a != null && a.raw() && a.dim() == 3 && a.w() == 32 && a.h() == 64 && a.d() == 32
                && a.vk().equals("R16G16B16A16_SFLOAT") && a.channels() == 3 && a.problem() == null);
        check("its byte size is 32*64*32*3*2 = 393216 (the file in the pack)", a.expectedBytes() == 393216);
        CustomTexture w = CustomTexture.parse("image/worley_swirley.dat TEXTURE_3D R8 64 64 64 RED UNSIGNED_BYTE");
        check("Photon R8 line parses, 262144 bytes", w != null && w.vk().equals("R8_UNORM") && w.expectedBytes() == 262144 && w.problem() == null);
        check("a bare path is a 2D image file", CustomTexture.parse("texture/noises.png").dim() == 2 && !CustomTexture.parse("texture/noises.png").raw());
        check("a resource location is not a pack file", CustomTexture.parse("minecraft:textures/environment/clouds.png") == null);
        check("a TEXTURE_2D raw line", CustomTexture.parse("a.dat TEXTURE_2D RGBA8 4 4 RGBA UNSIGNED_BYTE").expectedBytes() == 64);
        check("an unsupported internal format reports a problem", CustomTexture.parse("a.dat TEXTURE_3D R11F_G11F_B10F 4 4 4 RGB FLOAT").problem() != null);
        byte[] raw = new byte[4 * 4 * 4];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) (i < 32 ? 64 : 192);
        float[] px = CustomTexture.parse("v.dat TEXTURE_3D R8 4 4 4 RED UNSIGNED_BYTE").decode(raw);
        check("R8 decode: red = byte/255, g = b = 0, a = 1", px.length == 256 && Math.abs(px[0] - 64 / 255f) < 1e-6 && px[1] == 0 && px[3] == 1
                && Math.abs(px[4 * 63] - 192 / 255f) < 1e-6);
        byte[] half = new byte[2 * 3 * 2];
        half[0] = 0x00; half[1] = 0x3c; // 1.0 half, little endian
        float[] hp = CustomTexture.parse("h.dat TEXTURE_3D RGB16F 2 1 1 RGB HALF_FLOAT").decode(half);
        check("half-float decode (1.0, 0, 0 -> r = 1, a = 1)", hp[0] == 1f && hp[1] == 0 && hp[3] == 1);
        boolean threw = false;
        try { CustomTexture.parse("v.dat TEXTURE_3D R8 4 4 4 RED UNSIGNED_BYTE").decode(new byte[5]); } catch (IllegalArgumentException e) { threw = true; }
        check("a file of the wrong size is refused", threw);

        // ---- 3. one file out of a zip (folder one level down, case-insensitive) and out of a folder
        Path tmp = Files.createTempDirectory("rvl9d");
        Path zip = tmp.resolve("pack.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new ZipEntry("MyPack/shaders/image/Vol.dat"));
            z.write(raw);
            z.closeEntry();
            z.putNextEntry(new ZipEntry("MyPack/shaders/composite.fsh"));
            z.write("x".getBytes());
            z.closeEntry();
        }
        byte[] got = PackSource.readFile(zip, "image/Vol.dat");
        check("zip: a custom texture file is read at runtime", got != null && got.length == 64 && got[40] == (byte) 192);
        check("zip: a case-different name is found", PackSource.readFile(zip, "image/vol.dat") != null);
        check("zip: a missing file is null", PackSource.readFile(zip, "image/none.dat") == null);
        check("zip: a path that leaves shaders/ is null", PackSource.readFile(zip, "../x") == null);
        Path folder = tmp.resolve("folderpack");
        Files.createDirectories(folder.resolve("shaders/image"));
        Files.write(folder.resolve("shaders/image/vol.dat"), raw);
        check("folder: the same call reads a folder pack", PackSource.readFile(folder, "image/vol.dat") != null
                && PackSource.readFile(folder, "image/VOL.dat") != null);

        System.out.println("# loadergap " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total + (fails.isEmpty() ? "" : " failed: " + fails));
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
