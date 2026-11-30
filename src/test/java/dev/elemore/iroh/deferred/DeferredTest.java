package dev.elemore.iroh.deferred;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * NR-1 offline (no GPU): ./gradlew deferredTest ; last line "# deferred-unit PASS|FAIL n/n".
 * G-buffer layout twin (pack/unpack, octahedral exactness on the six axes, error bound off-axis, material id contract),
 * format gate, effect switches, shader expansion of every look pass (includes resolve, post.comp's function block found),
 * bandwidth budget numbers.
 */
public final class DeferredTest {
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) {
        float[][] axes = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        boolean exact = true;
        for (float[] a : axes) {
            exact &= Arrays.equals(GBufferLayout.unoct16(GBufferLayout.oct16(a[0], a[1], a[2])), a);
            exact &= Arrays.equals(GBufferLayout.unoct8(GBufferLayout.oct8(a[0], a[1], a[2])), a);
        }
        check("octahedral 16 and 8 bit codes are exact on the six cube axes", exact);
        java.util.Random r = new java.util.Random(7);
        double worst16 = 0, worst8 = 0;
        for (int i = 0; i < 200000; i++) {
            double x = r.nextGaussian(), y = r.nextGaussian(), z = r.nextGaussian(), l = Math.sqrt(x * x + y * y + z * z);
            float[] n = {(float) (x / l), (float) (y / l), (float) (z / l)};
            float[] a = GBufferLayout.unoct16(GBufferLayout.oct16(n[0], n[1], n[2])), b = GBufferLayout.unoct8(GBufferLayout.oct8(n[0], n[1], n[2]));
            worst16 = Math.max(worst16, Math.toDegrees(Math.acos(Math.min(1, n[0] * a[0] + n[1] * a[1] + n[2] * a[2]))));
            worst8 = Math.max(worst8, Math.toDegrees(Math.acos(Math.min(1, n[0] * b[0] + n[1] * b[1] + n[2] * b[2]))));
        }
        check(String.format("oct16 worst error %.4f deg (< 0.05), oct8 %.3f deg (< 1.5)", worst16, worst8), worst16 < 0.05 && worst8 < 1.5);

        int[] g = GBufferLayout.packOpaque(new float[]{0, 0, 1}, new float[]{0, 1, 0}, new float[]{0.2f, 0.5f, 1f}, 0.75f, 7 / 15f, 1f,
                0xBEEF, GBufferLayout.F_VALID | GBufferLayout.F_AXIS | GBufferLayout.F_SPRITE, 230);
        check("pack/unpack: albedo " + Arrays.toString(GBufferLayout.albedo(g)), near(GBufferLayout.albedo(g), new float[]{0.2f, 0.5f, 1f}, 0.51f / 255f));
        check("pack/unpack: roughness, light, material id u16, flags, f0 byte",
                Math.abs(GBufferLayout.roughness(g) - 0.75f) < 0.5f / 255f && Math.abs(GBufferLayout.blockLight(g) - 7 / 15f) < 0.5f / 255f
                        && GBufferLayout.skyLight(g) == 1f && GBufferLayout.material(g) == 0xBEEF && GBufferLayout.valid(g)
                        && GBufferLayout.flags(g) == (GBufferLayout.F_VALID | GBufferLayout.F_AXIS | GBufferLayout.F_SPRITE) && GBufferLayout.f0Byte(g) == 230);
        check("material word follows NR-4's contract (MaterialIds.packGBuffer: id u16 | flags u16)",
                dev.elemore.iroh.material.MaterialIds.gbufferMaterial(g[3]) == 0xBEEF
                        && dev.elemore.iroh.material.MaterialIds.gbufferFlags(g[3]) == (GBufferLayout.flags(g) | 230 << 8));
        check("an all-zero texel (the clear) is invalid", !GBufferLayout.valid(new int[4]));
        int[] t = GBufferLayout.packTranslucent(new float[]{0, 1, 0}, 12, GBufferLayout.MEDIUM_WATER, GBufferLayout.F_VALID);
        check("translucent texel: medium + id + flags + normal", GBufferLayout.medium(t) == GBufferLayout.MEDIUM_WATER && GBufferLayout.translucentMaterial(t) == 12
                && GBufferLayout.translucentFlags(t) == GBufferLayout.F_VALID && Arrays.equals(GBufferLayout.translucentNormal(t), new float[]{0, 1, 0}));

        check("formats: mandatory features pass, a missing one is named",
                GBufferFormats.reason(GBufferFormats.NEED, GBufferFormats.NEED, 8, 8) == null
                        && GBufferFormats.reason(org.lwjgl.vulkan.VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT, GBufferFormats.NEED, 8, 8).contains("R32G32B32A32_UINT")
                        && GBufferFormats.reason(GBufferFormats.NEED, GBufferFormats.NEED, 1, 8) != null);
        check("effects switch: default all three, none = 0, single names",
                DeferredRuntime.parseEffects("sky,fog,grade") == 7 && DeferredRuntime.parseEffects("none") == 0 && DeferredRuntime.parseEffects("fog") == DeferredRuntime.E_FOG
                        && DeferredRuntime.parseEffects("all") == 7);
        check("debug views parse", DeferredRuntime.parseView("relight") == 5 && DeferredRuntime.parseView("translucent") == 8 && DeferredRuntime.parseView("") == 0);

        boolean expanded = true;
        for (String f : new String[]{"fullscreen.vert", "sky.frag", "mist.frag", "grade.frag", "gbview.frag"}) {
            String s = DeferredShaders.source(f);
            expanded &= !s.contains("#include") && s.startsWith("#version");
        }
        check("look shaders expand (rt_frame, rt_look, post.comp functions, gbuffer.glsl), no #include left", expanded);
        String gb = DeferredShaders.source("gbview.frag");
        check("gbview uses the same gbuffer.glsl as the terrain variant", gb.contains("gbPackOpaque") && gb.contains("GB_MEDIUM_WATER"));
        String java = read("/assets/vulkanmod/shaders/include/gbuffer.glsl");
        check("GLSL and Java flag values agree", java.contains("GB_VALID = 1u, GB_SPRITE = 2u, GB_ENTITY = 4u, GB_LOD = 8u, GB_AXIS = 16u, GB_EMISSIVE = 32u")
                && GBufferLayout.F_EMISSIVE == 32 && GBufferLayout.F_AXIS == 16);

        long b1440 = GBufferLayout.bytes(2560, 1440), bq = GBufferLayout.bytes(1707, 960);
        System.out.printf("  budget: 1440p native %.1f MB, FSR Quality %.1f MB per frame (opaque 16 B + translucent 8 B per px)%n", b1440 / 1e6, bq / 1e6);
        check("bandwidth budget as documented (24 B/px)", b1440 == 2560L * 1440 * 24);

        System.out.println("# deferred-unit " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static boolean near(float[] a, float[] b, float e) {
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > e) return false;
        return true;
    }

    static String read(String p) {
        try (var in = DeferredTest.class.getResourceAsStream(p)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
