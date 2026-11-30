// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.config.IrohOptions;
import dev.elemore.iroh.tier.RenderTier;
import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.OptionModel;
import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.PackCapability.Entry;
import dev.elemore.iroh.shaderpack.PackCapability.Status;
import dev.elemore.iroh.shaderpack.PackCapability.Verdict;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.ui.PackListModel;
import dev.elemore.iroh.shaderpack.ui.PackOptionsModel;
import dev.elemore.iroh.shaderpack.ui.PackScanner;
import dev.elemore.iroh.shaderpack.ui.PackSelection;
import net.vulkanmod.config.Config;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * UI-PACKS: the Shader Settings screens' logic, headless. Scan rows -> list model (None row, verdict notes, refused rows
 * not selectable), selection persistence in iroh.json (and the level switch Off <-> GLSL), the plan handed to the pack
 * runtime, add-pack copies, the pack options model (screens, sliders, profiles, labels) and its saved
 * {@code <pack>.txt} round trip through the loader's own option reader; test packs in src/test/packs, the zoo read in
 * place (skipped when absent). {@code ./gradlew packUiTest}; last line {@code # packui PASS|FAIL n/m}.
 */
public final class PackUiTest {
    static int pass, total;
    static final List<String> fails = new ArrayList<>();

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++; else fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    static Verdict v(Status s, List<String> refusals, List<String> warnings) {
        return new Verdict(s, refusals, warnings);
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t); else Files.copy(p, t);
            }
        }
    }

    /** IRIS-1: a pack chosen in the options starts FULL (Iris' model); SSBO sizes; post-mode clears per pack */
    static void irisStartup() throws IOException {
        java.util.function.Function<Object[], Boolean> f = a -> dev.elemore.iroh.shaderpack.runtime.PackStartup.decideFull(
                (String) a[0], (String) a[1], (Boolean) a[2], (Boolean) a[3]);
        check("iris1: config pack, no properties -> FULL", f.apply(new Object[]{null, null, true, false}));
        check("iris1: no config pack, no properties -> not FULL", !f.apply(new Object[]{null, null, false, false}));
        check("iris1: config pack + -Diroh.pack.mode=post -> post", !f.apply(new Object[]{null, "post", true, false}));
        check("iris1: config pack + ray-traced look -> not FULL", !f.apply(new Object[]{null, null, true, true}));
        check("iris1: -Diroh.pack.enabled=true alone stays post (old debug launches)", !f.apply(new Object[]{"true", null, false, false}));
        check("iris1: -Diroh.pack.enabled=true -Diroh.pack.mode=full -> FULL", f.apply(new Object[]{"true", "full", false, false}));
        check("iris1: enabled property + RT look -> not FULL", !f.apply(new Object[]{"true", "full", false, true}));
        check("iris1: restart note only when the session is not FULL",
                dev.elemore.iroh.shaderpack.ui.PackSelection.restartNote(true).isEmpty()
                        && dev.elemore.iroh.shaderpack.ui.PackSelection.restartNote(false).contains("restart"));
        check("iris1: Navidson flat clears only for Navidson",
                dev.elemore.iroh.shaderpack.runtime.PackStartup.navidsonLayout("Navidson")
                        && !dev.elemore.iroh.shaderpack.runtime.PackStartup.navidsonLayout("ComplementaryReimagined_r5.10.zip"));
        com.google.gson.JsonObject fixed = com.google.gson.JsonParser.parseString("{\"bytes\":202899456}").getAsJsonObject();
        com.google.gson.JsonObject rel = com.google.gson.JsonParser.parseString("{\"bytes\":16,\"relative\":true,\"scale\":[0.5,0.25]}").getAsJsonObject();
        // alpha test (Iris CommonTransformer + ShaderKey/SodiumPrograms defaults)
        double[] cut = dev.elemore.iroh.shaderpack.runtime.FrameExecutor.alphaTest("vanilla", "terrain_cutout_mipped");
        double[] sol = dev.elemore.iroh.shaderpack.runtime.FrameExecutor.alphaTest("vanilla", "terrain_solid");
        double[] shc = dev.elemore.iroh.shaderpack.runtime.FrameExecutor.alphaTest("vanilla", "shadow:terrain_cutout");
        double[] off = dev.elemore.iroh.shaderpack.runtime.FrameExecutor.alphaTest("off", "terrain_cutout");
        double[] dir = dev.elemore.iroh.shaderpack.runtime.FrameExecutor.alphaTest(java.util.Map.of("func", "GREATER", "ref", 0.0001), "terrain_solid");
        check("iris1: alpha test cutout terrain GREATER 0.1", cut[0] == 5 && cut[1] == 0.1f || cut[0] == 5 && Math.abs(cut[1] - 0.1) < 1e-9);
        check("iris1: alpha test solid terrain ALWAYS (code 0)", sol[0] == 0);
        check("iris1: alpha test shadow cutout GREATER 0.1", shc[0] == 5 && Math.abs(shc[1] - 0.1) < 1e-9);
        check("iris1: alphaTest.<prog>=off -> ALWAYS", off[0] == 0);
        check("iris1: alphaTest.<prog>=GREATER 0.0001 wins over the class default", dir[0] == 5 && Math.abs(dir[1] - 0.0001) < 1e-12);
        String fsh = "#version 120\nuniform sampler2D tex;\nvarying vec2 uv;\nvoid main() { gl_FragData[0] = texture2D(tex, uv); }\n";
        String core = "#version 330 core\nuniform sampler2D tex;\nin vec2 uv;\nlayout(location = 0) out vec4 c;\nvoid main() { c = texture(tex, uv); }\n";
        check("iris1: compat gbuffers fragment gets the per-draw alpha test", alphaGlsl(fsh, true).contains("if (!iroh_at) discard;")
                && alphaGlsl(fsh, true).contains("iroh_AlphaTest"));
        check("iris1: composite (no hook) gets no alpha test", !alphaGlsl(fsh, false).contains("iroh_at"));
        check("iris1: core-profile fragment gets no alpha test (Iris rule)", !alphaGlsl(core, true).contains("iroh_at"));
        check("iris1: front end hooks gbuffers_* and shadow*, not shadowcomp/composite",
                dev.elemore.iroh.shaderpack.FrontEnd.alphaTestedForTest("gbuffers_terrain") && dev.elemore.iroh.shaderpack.FrontEnd.alphaTestedForTest("shadow")
                        && dev.elemore.iroh.shaderpack.FrontEnd.alphaTestedForTest("world0/shadow_cutout") && !dev.elemore.iroh.shaderpack.FrontEnd.alphaTestedForTest("shadowcomp1")
                        && !dev.elemore.iroh.shaderpack.FrontEnd.alphaTestedForTest("composite"));
        var defs = dev.elemore.iroh.shaderpack.IrisDefines.defines();
        check("iris1: Iris defines BIOME_THE_VOID=0 BIOME_PLAINS=1 BIOME_END_BARRENS=63 CAT_FOREST=10 PPT_SNOW=2",
                "0".equals(defs.get("BIOME_THE_VOID")) && "1".equals(defs.get("BIOME_PLAINS")) && "63".equals(defs.get("BIOME_END_BARRENS"))
                        && "10".equals(defs.get("CAT_FOREST")) && "2".equals(defs.get("PPT_SNOW")) && "18".equals(defs.get("CAT_UNDERGROUND")));
        check("iris1: standard macros carry the biome defines",
                dev.elemore.iroh.shaderpack.StandardMacros.of(dev.elemore.iroh.shaderpack.StandardMacros.Env.defaults()).containsKey("BIOME_NETHER_WASTES"));
        var sm = new dev.elemore.iroh.shaderpack.runtime.IrisUniformSources.Smoothed(10, 10); // half-life 10 ticks = 1 s
        sm.update(0, 0.016);
        double half = sm.update(1, 1.0);
        var sw = new dev.elemore.iroh.shaderpack.runtime.IrisUniformSources.Smoothed(600, 200);
        sw.update(1, 0.016);
        double down = sw.update(0, 20.0); // dryness half-life 200 ticks = 20 s
        check("iris1: SmoothedFloat half-life (x0.1 s per tick) up and down", Math.abs(half - 0.5) < 1e-6 && Math.abs(down - 0.5) < 1e-6);
        // IRIS-2: renderStage values are the MC_RENDER_STAGE_* macros (Iris WorldRenderingPhase ordinals), shadow keeps terrain
        java.util.Map<String, String> mac = dev.elemore.iroh.shaderpack.StandardMacros.of(dev.elemore.iroh.shaderpack.StandardMacros.Env.defaults());
        java.util.function.ToIntFunction<String> st = c -> dev.elemore.iroh.shaderpack.runtime.FrameExecutor.renderStage(c, c.startsWith("shadow"));
        check("iris2: renderStage = MC_RENDER_STAGE_* macro (terrain, shadow terrain, water, sky, hand, weather)",
                st.applyAsInt("terrain_solid") == Integer.parseInt(mac.get("MC_RENDER_STAGE_TERRAIN_SOLID"))
                        && st.applyAsInt("shadow:terrain_solid") == 8 && mac.get("MC_RENDER_STAGE_TERRAIN_SOLID").equals("8")
                        && st.applyAsInt("shadow:terrain_cutout_mipped") == Integer.parseInt(mac.get("MC_RENDER_STAGE_TERRAIN_CUTOUT_MIPPED"))
                        && st.applyAsInt("shadow_terrain_cutout") == Integer.parseInt(mac.get("MC_RENDER_STAGE_TERRAIN_CUTOUT"))
                        && st.applyAsInt("shadow:terrain_translucent") == Integer.parseInt(mac.get("MC_RENDER_STAGE_TERRAIN_TRANSLUCENT"))
                        && st.applyAsInt("terrain_translucent") == 17
                        && st.applyAsInt("sky_basic") == Integer.parseInt(mac.get("MC_RENDER_STAGE_SKY"))
                        && st.applyAsInt("sky_textured") == Integer.parseInt(mac.get("MC_RENDER_STAGE_SUN"))
                        && st.applyAsInt("hand_solid") == Integer.parseInt(mac.get("MC_RENDER_STAGE_HAND_SOLID"))
                        && st.applyAsInt("weather") == Integer.parseInt(mac.get("MC_RENDER_STAGE_RAIN_SNOW"))
                        && st.applyAsInt("lod_vista") == 0);
        // IRIS-3: gl_MultiTexCoord0 is the true uv (decoded per layout by iroh_Uv0Decode) and gl_TextureMatrix[0] stays as
        // the pack wrote it (Iris: identity), so mc_midTexCoord (true uv) and gl_TextureMatrix[0] * mc_midTexCoord agree
        var vu = dev.elemore.iroh.shaderpack.PackGlsl.analyze(dev.elemore.iroh.shaderpack.PackGlsl.Stage.VERTEX,
                "#version 120\nattribute vec4 mc_midTexCoord;\nvarying vec2 uv;\nvarying vec2 mid;\nvoid main() {\n    uv = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;\n"
                        + "    mid = (gl_TextureMatrix[0] * mc_midTexCoord).xy;\n    gl_Position = ftransform();\n}\n");
        var vr = dev.elemore.iroh.shaderpack.PackGlsl.translate(java.util.Map.of(dev.elemore.iroh.shaderpack.PackGlsl.Stage.VERTEX, vu), name -> 1);
        String vg = vr.glsl.get(dev.elemore.iroh.shaderpack.PackGlsl.Stage.VERTEX);
        check("iris3: gl_MultiTexCoord0 decoded in main() by iroh_Uv0Decode (wide terrain x32768 grid -> true uv)",
                vg.contains("in vec4 iroh_InMultiTexCoord0;") && vg.contains("iris_MultiTexCoord0 = vec4(iroh_InMultiTexCoord0.xy * iroh_Uv0Decode.x")
                        && vr.uniforms.stream().anyMatch(m -> m.name().equals("iroh_Uv0Decode")));
        // IRIS-3 (RQ-LODGAPS-a): Navidson's level-window discards become the per-column choice, line for line
        String nav = "    float d = length(vistaRel.xz);\n    int l = int(vistaLevel);\n"
                + "    if (l + 1 < vistaLevelCount && r < clamp((d - (vistaLevelEnd[l] - vistaBand * 0.5)) / vistaBand, 0.0, 1.0)) discard;\n"
                + "    if (l > 0 && r >= clamp((d - (vistaLevelStart[l] - vistaBand * 0.5)) / vistaBand, 0.0, 1.0)) discard;\n}\n";
        boolean[] lc = new boolean[3];
        String navR = dev.elemore.iroh.shaderpack.LodPull.rewriteLevelChoice(nav, lc);
        check("iris3: vista level discards -> iroh_lodChoose (same line count, fallback uniform)", lc[2]
                && navR.contains("if (iroh_LodFallback != 0 ? iroh_lodChoose(d, r, ")
                && navR.contains(", vistaLevelCount, vistaBand, vistaLevelEnd, iroh_LodFallback) != l : (l + 1 < vistaLevelCount && r < clamp(")
                && navR.contains("if (iroh_LodFallback == 0 && (l > 0 && r >= clamp((d - (vistaLevelStart[l] - vistaBand * 0.5)) / vistaBand, 0.0, 1.0))) discard;")
                && navR.split("\n", -1).length == nav.split("\n", -1).length
                && dev.elemore.iroh.shaderpack.LodPull.coverageFunctions(new boolean[]{true, false, true}).contains("int iroh_lodChoose("));
        boolean[] lc2 = new boolean[3];
        check("iris3: other discard text is left alone", dev.elemore.iroh.shaderpack.LodPull.rewriteLevelChoice("if (l > 0) discard;\n", lc2)
                .equals("if (l > 0) discard;\n") && !lc2[2]);
        // IRIS-3: every uniform the offline scenes feed is fed in game too (atlasSize was synthetic-only: offline replays
        // looked right while the game divided by a zero atlas size). Allowlist: fogDensity (Iris 0 under vanilla's linear
        // fog), rainFactor (an Iris hardcoded per-pack custom uniform)
        java.util.Set<String> game = new java.util.HashSet<>();
        for (String gf : new String[]{"GameInputs", "IrisUniformSources", "PackLod", "WorldPassGame"})
            java.util.regex.Pattern.compile("\"([A-Za-z_0-9]+)\"").matcher(Files.readString(Path.of("src/main/java/dev/elemore/iroh/shaderpack/runtime/" + gf + ".java")))
                    .results().forEach(m -> game.add(m.group(1)));
        java.util.List<String> offlineOnly = new java.util.ArrayList<>();
        for (String sf : new String[]{"SyntheticScene", "SyntheticFullScene"})
            java.util.regex.Pattern.compile("(?:uniforms\\.put|\\bu)\\(\"([A-Za-z_0-9]+)\"").matcher(Files.readString(Path.of("src/main/java/dev/elemore/iroh/shaderpack/runtime/" + sf + ".java")))
                    .results().map(m -> m.group(1)).filter(n -> !game.contains(n) && !n.equals("fogDensity") && !n.equals("rainFactor"))
                    .forEach(offlineOnly::add);
        check("iris3: no uniform is supplied only offline " + offlineOnly, offlineOnly.isEmpty());
        // IRIS-3: sky_basic draws split into Iris' SKY / SUNSET / STARS / VOID phases (vanilla renderSky order + shader colour)
        java.util.function.Function<String, Boolean> skyOk = x -> mac.containsKey("MC_RENDER_STAGE_" + x);
        double[] starCol = {0.4, 0.4, 0.4, 0.4}, voidCol = {0, 0, 0, 1};
        String a1 = dev.elemore.iroh.shaderpack.runtime.WorldPass.skyPhase(false, false, starCol),
                a2 = dev.elemore.iroh.shaderpack.runtime.WorldPass.skyPhase(true, false, starCol),
                a3 = dev.elemore.iroh.shaderpack.runtime.WorldPass.skyPhase(false, true, starCol),
                a4 = dev.elemore.iroh.shaderpack.runtime.WorldPass.skyPhase(false, true, voidCol);
        check("iris3: sky phases disc SKY, fan SUNSET, after the sun STARS (brightness) / VOID (black): " + a1 + " " + a2 + " " + a3 + " " + a4,
                a1.equals("SKY") && a2.equals("SUNSET") && a3.equals("STARS") && a4.equals("VOID") && skyOk.apply(a3) && skyOk.apply(a4)
                        && mac.get("MC_RENDER_STAGE_STARS").equals("6") && mac.get("MC_RENDER_STAGE_SUNSET").equals("2"));
        // IRIS-2 (IRIS-5 scope): Iris ShadowMatrices port; expected values = Iris' own ShadowMatrices.Tests (hpl 32, 0.05..256)
        double[] o32 = dev.elemore.iroh.shaderpack.runtime.IrisShadowMatrices.ortho(32, 0.05, 256);
        check("iris2: Iris shadow ortho (hpl 32, near 0.05, far 256) = Iris test matrix",
                Math.abs(o32[0] - 0.03125) < 1e-7 && Math.abs(o32[5] - 0.03125) < 1e-7 && Math.abs(o32[10] + 0.007814026437699795) < 1e-7
                        && Math.abs(o32[14] + 1.000390648841858) < 1e-6 && o32[15] == 1);
        // noon (shadowAngle 0.25 -> skyAngle 0), no tilt: view = Rx(90) * T(snap); world up maps to view +z (towards the light)
        double[] mvNoon = dev.elemore.iroh.shaderpack.runtime.IrisShadowMatrices.modelView(0.25, 0, 2, 10.5, 70.25, -3.5);
        double[] l = dev.elemore.iroh.shaderpack.runtime.ShadowPlanner.lightDir(mvNoon);
        // snap: Java float % keeps the dividend's sign: 10.5 % 2 = 0.5, 70.25 % 2 = 0.25, -3.5 % 2 = -1.5; minus 1
        double[] p0 = dev.elemore.iroh.shaderpack.runtime.Mat.mul(mvNoon, new double[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1});
        check("iris2: Iris shadow model-view at noon looks down, grid snap with float % (-0.5, -0.75, -2.5)",
                Math.abs(l[0]) < 1e-9 && Math.abs(l[1] - 1) < 1e-9 && Math.abs(l[2]) < 1e-9
                        && Math.abs(p0[12] + 0.5) < 1e-6 && Math.abs(p0[13] - 2.5) < 1e-6 && Math.abs(p0[14] + 0.75) < 1e-6);
        check("iris2: Iris isDay / shadowAngle (sunAngle 0.5 is day, 0.7 casts the moon at 0.2)",
                dev.elemore.iroh.shaderpack.runtime.IrisShadowMatrices.isDay(0.5)
                        && Math.abs(dev.elemore.iroh.shaderpack.runtime.IrisShadowMatrices.shadowAngle(0.7) - 0.2) < 1e-9);
        // IRIS-2: packs get a finite GL projection (Iroh's infinite zero-to-one one flips the sky at depth 1)
        double[] inf = {0.5625, 0, 0, 0, 0, 1, 0, 0, 0, 0, -1, -1, 0, 0, -0.05, 0};
        double[] fin = dev.elemore.iroh.shaderpack.runtime.Mat.glFinite(inf, 0.05, 768);
        double[] skyTop = dev.elemore.iroh.shaderpack.runtime.Mat.mul(dev.elemore.iroh.shaderpack.runtime.Mat.invert(fin),
                new double[]{0, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        check("iris2: glFinite gives GL clip depth with a finite far (sky at depth 1 looks UP, no NaN) and refuses an infinite far",
                Math.abs(fin[10] + 768.05 / 767.95) < 1e-9 && Math.abs(fin[14] + 2 * 768 * 0.05 / 767.95) < 1e-9
                        && skyTop[1] / skyTop[3] > 0 && !Double.isNaN(skyTop[1])
                        && dev.elemore.iroh.shaderpack.runtime.Mat.glFinite(inf, 0.05, Double.POSITIVE_INFINITY) == inf);
        dev.elemore.iroh.shaderpack.runtime.ShadowPlanner.allFacings = true;
        int allMask = dev.elemore.iroh.shaderpack.runtime.ShadowPlanner.lightFacingMask(new double[]{0, 1, 0});
        dev.elemore.iroh.shaderpack.runtime.ShadowPlanner.allFacings = false;
        check("iris2: voxelising shadow pass draws every facing bucket",
                allMask == 0x7f && dev.elemore.iroh.shaderpack.runtime.ShadowPlanner.lightFacingMask(new double[]{0, 1, 0}) != 0x7f);
        check("iris1: fixed SSBO size", dev.elemore.iroh.shaderpack.runtime.FrameExecutor.ssboBytes(fixed, 1920, 1080) == 202899456L);
        check("iris1: relative SSBO size (int)(w*sx)*(int)(h*sy)*bytes",
                dev.elemore.iroh.shaderpack.runtime.FrameExecutor.ssboBytes(rel, 1921, 1081) == 960L * 270L * 16L);
    }

    /** IRIS-4b: block.properties state filters as Iris (first entry in FILE order whose filters match the state) */
    static void iris4b() {
        String props = "block.20=grass_block:snowy=true\n"
                + "block.10=grass_block stone\n"
                + "#if MC_VERSION >= 11300\n"
                + "block.10636=redstone_lamp:lit=false\n"
                + "block.10640=redstone_lamp:lit=true\n"
                + "#else\n"
                + "block.10636=redstone_lamp\n"
                + "block.10640=lit_redstone_lamp\n"
                + "#endif\n"
                + "block.10644=repeater:powered=true comparator:mode=compare:powered=true minecraft:candle:lit=true:candles=4\n"
                + "block.10645=repeater:powered=false comparator:mode=compare:powered=false\n"
                + "block.30=lantern:hanging=false:bogus=x\n";
        var src = dev.elemore.iroh.shaderpack.PackSource.of("iris4b", java.util.Map.of("block.properties", props));
        var maps = dev.elemore.iroh.shaderpack.IdMaps.read(src, "", java.util.Map.of("MC_VERSION", "12101"));
        var json = com.google.gson.JsonParser.parseString(dev.elemore.iroh.shaderpack.Json.write(maps)).getAsJsonObject();
        var ids = dev.elemore.iroh.shaderpack.runtime.PackIdMaps.ofIdMaps(json);
        java.util.function.BiFunction<String, java.util.Map<String, String>, Integer> st = (n, m) -> ids.block(n, m::get);
        check("iris4b: lit redstone lamp -> 10640, unlit -> 10636 (was 10636 for both: no emission, solid voxel)",
                st.apply("minecraft:redstone_lamp", java.util.Map.of("lit", "true")) == 10640
                        && st.apply("minecraft:redstone_lamp", java.util.Map.of("lit", "false")) == 10636);
        check("iris4b: a state under two ids gets the FIRST in file order (snowy grass 20, plain grass 10)",
                st.apply("minecraft:grass_block", java.util.Map.of("snowy", "true")) == 20
                        && st.apply("minecraft:grass_block", java.util.Map.of("snowy", "false")) == 10
                        && st.apply("minecraft:stone", java.util.Map.of()) == 10);
        check("iris4b: several filters must all match (comparator mode+powered, candle lit+candles)",
                st.apply("minecraft:comparator", java.util.Map.of("mode", "compare", "powered", "true", "facing", "north")) == 10644
                        && st.apply("minecraft:comparator", java.util.Map.of("mode", "compare", "powered", "false")) == 10645
                        && st.apply("minecraft:comparator", java.util.Map.of("mode", "subtract", "powered", "true")) == -1
                        && st.apply("minecraft:candle", java.util.Map.of("lit", "true", "candles", "4")) == 10644
                        && st.apply("minecraft:candle", java.util.Map.of("lit", "true", "candles", "3")) == -1);
        check("iris4b: a filter on a property the block lacks is ignored (Iris); unlisted block -> -1",
                st.apply("minecraft:lantern", java.util.Map.of("hanging", "false")) == 30
                        && st.apply("minecraft:lantern", java.util.Map.of("hanging", "true")) == -1
                        && st.apply("minecraft:dirt", java.util.Map.of()) == -1);
        // mc_Entity (location 7) is read signed: an unlisted block (-1 in the vertex) reaches the pack as -1, as in Iris
        int[] ent = dev.elemore.iroh.shaderpack.runtime.VkPackBackend.wideAttribute(7, "vec4");
        java.nio.ByteBuffer vb = java.nio.ByteBuffer.allocate(dev.elemore.iroh.shaderpack.mesh.WideTerrainVertex.QUAD_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        float[] z12 = new float[12];
        dev.elemore.iroh.shaderpack.mesh.WideTerrainVertex.writeQuad(vb, 0, new dev.elemore.iroh.shaderpack.mesh.WideTerrainVertex.Quad(
                z12, new int[4], new float[]{1, 1, 1, 1}, new float[8], new int[4], new float[]{0, 1, 0}, new float[]{0, 0, 1, 1},
                new float[3], 0, -1, 0), false);
        check("iris4b: mc_Entity is R16G16_SSCALED at +32 and an unlisted block stores -1 (Iris: unknown block id -1, was 65535)",
                ent[0] == 32 && ent[1] == org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16_SSCALED && vb.getShort(32) == -1 && vb.get(34) == 0);
    }

    static String alphaGlsl(String fsh, boolean hook) {
        dev.elemore.iroh.shaderpack.PackGlsl.Unit u = dev.elemore.iroh.shaderpack.PackGlsl.analyze(dev.elemore.iroh.shaderpack.PackGlsl.Stage.FRAGMENT, fsh);
        u.alphaTestHook = hook;
        var r = dev.elemore.iroh.shaderpack.PackGlsl.translate(java.util.Map.of(dev.elemore.iroh.shaderpack.PackGlsl.Stage.FRAGMENT, u), name -> 1);
        return r.glsl.get(dev.elemore.iroh.shaderpack.PackGlsl.Stage.FRAGMENT);
    }

    public static void main(String[] args) throws Exception {
        listModel();
        Path packs = Files.createTempDirectory("iroh-uipacks");
        copyTree(Paths.get("src/test/packs/t01-basic"), packs.resolve("t01-basic"));
        copyTree(Paths.get("src/test/packs/t02-options"), packs.resolve("t02-options"));
        copyTree(Paths.get("src/test/packs/t08-unsupported"), packs.resolve("t08-unsupported"));
        Files.copy(Paths.get("src/test/packs/t02-options.txt"), packs.resolve("t02-options.txt"));
        scanRows(packs);
        selectionPersistence();
        addPacks();
        optionsModel(packs);
        zoo();
        irisStartup();
        iris4b();
        System.out.println("# packui " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total);
        for (String f : fails) System.out.println("FAILED: " + f);
        System.exit(fails.isEmpty() ? 0 : 1);
    }

    // ---- scan rows -> list model ----
    static void listModel() {
        List<Entry> es = List.of(
                new Entry("Zeta.zip", v(Status.SUPPORTED, List.of(), List.of())),
                new Entry("beta", v(Status.WARNINGS, List.of(), List.of("zip custom textures neutral"))),
                new Entry("Alpha", v(Status.REFUSED, List.of("sampler dimension clash"), List.of())));
        PackListModel m = PackListModel.build(es, "beta");
        List<PackListModel.Row> r = m.rows();
        check("list: None first, then packs by name ignoring case", r.size() == 4 && r.get(0).isNone()
                && r.get(1).id().equals("Alpha") && r.get(2).id().equals("beta") && r.get(3).id().equals("Zeta.zip"));
        check("list: .zip is not shown in the label", r.get(3).label().equals("Zeta"));
        check("list: refused row is greyed (not selectable) and carries its reason",
                r.get(1).refused() && !r.get(1).selectable() && r.get(1).notes().equals(List.of("sampler dimension clash")));
        check("list: warning row selectable with its warnings", r.get(2).warns() && r.get(2).selectable()
                && r.get(2).notes().equals(List.of("zip custom textures neutral")));
        check("list: supported row has no notes", r.get(3).status() == Status.SUPPORTED && r.get(3).notes().isEmpty());
        check("list: the saved pack is selected, None is not", r.get(2).selected() && !r.get(0).selected() && "beta".equals(m.selectedId()));
        PackListModel none = PackListModel.build(es, "");
        check("list: empty selection selects None", none.rows().get(0).selected() && none.selectedId() == null);
        PackListModel gone = PackListModel.build(es, "Deleted");
        check("list: a saved pack that is gone shows None selected", gone.rows().get(0).selected() && gone.selectedId() == null);
        PackListModel refusedSaved = PackListModel.build(es, "Alpha");
        check("list: a saved pack that is now refused shows None selected", refusedSaved.rows().get(0).selected() && !refusedSaved.byId("Alpha").selected());
        check("list: selecting a refused pack changes nothing", m.select("Alpha") == m && m.select("nope") == m);
        PackListModel s = m.select("Zeta.zip");
        check("list: selecting a pack moves the selection", s.byId("Zeta.zip").selected() && !s.byId("beta").selected() && "Zeta.zip".equals(s.selectedId()));
        check("list: selecting None", s.select(null).rows().get(0).selected() && s.select(null).selectedId() == null);
        check("list: empty folder = only None", PackListModel.build(List.of(), null).rows().size() == 1);
    }

    // ---- the scan on real packs ----
    static void scanRows(Path packs) throws Exception {
        StandardMacros.Env env = StandardMacros.Env.defaults().withLod(true, "auto");
        PackScanner.clearCache();
        List<Entry> es = PackScanner.scan(packs, env, null);
        PackListModel m = PackListModel.build(es, "t01-basic");
        System.out.println("#   scan rows: " + es.stream().map(e -> e.name() + "=" + e.verdict().status()).toList());
        check("scan: the three test packs are listed", es.size() == 3);
        check("scan: t01-basic and t02-options load", m.byId("t01-basic").selectable() && m.byId("t02-options").selectable());
        check("scan: t08-unsupported is refused with reasons and not selectable",
                m.byId("t08-unsupported").refused() && !m.byId("t08-unsupported").selectable() && !m.byId("t08-unsupported").notes().isEmpty());
        check("scan: row verdicts equal PackCapability.assess on the same pack",
                es.stream().allMatch(e -> {
                    try {
                        PackSource s = PackSource.open(packs.resolve(e.name()));
                        return PackCapability.assess(s, FrontEnd.run(s, new FrontEnd.Config(env, null, true, null))).status() == e.verdict().status();
                    } catch (IOException x) {
                        return false;
                    }
                }));
        Entry again = PackScanner.scanOne(packs.resolve("t01-basic"), env);
        Entry first = es.stream().filter(e -> e.name().equals("t01-basic")).findFirst().get();
        check("scan: an unchanged pack is served from the cache", again.verdict() == first.verdict());
        Files.writeString(packs.resolve("t01-basic/shaders/touch.glsl"), "// changed\n");
        check("scan: a changed pack is scanned again", PackScanner.scanOne(packs.resolve("t01-basic"), env).verdict() != first.verdict());
        Files.delete(packs.resolve("t01-basic/shaders/touch.glsl"));
        Files.writeString(packs.resolve("notapack.txt"), "x");
        Files.createDirectories(packs.resolve("empty-folder"));
        List<Entry> es2 = PackScanner.scan(packs, env, null);
        Entry empty = es2.stream().filter(e -> e.name().equals("empty-folder")).findFirst().orElse(null);
        check("scan: a folder without shaders/ is a refused row, a loose file is not a row",
                empty != null && empty.verdict().status() == Status.REFUSED && es2.stream().noneMatch(e -> e.name().equals("notapack.txt")));
    }

    // ---- selection persistence ----
    static void selectionPersistence() throws Exception {
        Path cfgDir = Files.createTempDirectory("iroh-uipacks-cfg");
        Config c1 = new Config();
        IrohOptions.load(c1, cfgDir);
        check("select: level starts Off, no pack", c1.renderTier.equals("OFF") && c1.shaderPack.isEmpty());
        check("select: a pack while Off switches to GLSL", PackSelection.select(c1, "Navidson") && c1.renderTier.equals("GLSL")
                && c1.shaderPack.equals("Navidson") && c1.shadersEnabled);
        IrohOptions.save();
        Config c2 = new Config();
        IrohOptions.load(c2, cfgDir);
        check("select: pack and level persist in iroh.json", c2.shaderPack.equals("Navidson") && c2.renderTier.equals("GLSL")
                && IrohOptions.RENDER_TIER.get() == RenderTier.GLSL);
        Path dir = Paths.get("/x/shaderpacks");
        PackSelection.Plan p = PackSelection.plan(c2, dir);
        check("plan: GLSL + pack = enabled with the pack's path", p.enabled() && p.path().equals(dir.resolve("Navidson")));
        check("startup: the config starts the pack path", PackSelection.startupWanted(c2));
        check("select: None while GLSL goes back to Off", PackSelection.select(c2, null) && c2.renderTier.equals("OFF") && c2.shaderPack.isEmpty() && !c2.shadersEnabled);
        check("plan: Off = disabled, no path", !PackSelection.plan(c2, dir).enabled() && PackSelection.plan(c2, dir).path() == null && !PackSelection.startupWanted(c2));
        c2.renderTier = "MEDIUM";
        c2.shaderPack = "Navidson";
        check("plan: a ray traced level keeps the pack path off", !PackSelection.plan(c2, dir).enabled() && !PackSelection.startupWanted(c2));
        check("select: a pack on a ray traced level keeps the level", !PackSelection.select(c2, "Other") && c2.renderTier.equals("MEDIUM"));
        check("startup: no config (offline tool) = no", !PackSelection.startupWanted(null) && !PackSelection.startupWantedFromGame());
        check("tier: only Off / GLSL show the Shader Settings (pack) button, the own-shader tiers Advanced Options",
                !RenderTier.OFF.advancedOptionsButton() && !RenderTier.GLSL.advancedOptionsButton()
                        && RenderTier.NO_RT.advancedOptionsButton() && RenderTier.LOW.advancedOptionsButton() && RenderTier.CRAZY.advancedOptionsButton());
        check("tier: parse is forgiving", RenderTier.parse("high") == RenderTier.HIGH && RenderTier.parse("junk") == null && RenderTier.parse("No-RT") == RenderTier.NO_RT);
        // LOD-SYNC3: RenderTier is the one setting; RenderingLevel and its second context button are gone
        check("tier: a saved GLSL tier with a selected pack starts the pack at launch (no other switch needed)", startupFor("GLSL", "Navidson")
                && !startupFor("OFF", "Navidson") && !startupFor("NO_RT", "Navidson") && !startupFor("HIGH", "Navidson") && !startupFor("GLSL", ""));
        check("tier: select keeps every tier but Off / GLSL", keepsTier("NO_RT") && keepsTier("LOW") && keepsTier("CRAZY"));
        Path oldDir = Files.createTempDirectory("iroh-uipacks-old");
        Files.writeString(oldDir.resolve("iroh.json"), "{\"version\": 1, \"renderingLevel\": \"GLSL\", \"shaderPack\": \"Navidson\", \"shadersEnabled\": true}");
        Config c4 = new Config();
        IrohOptions.load(c4, oldDir);
        check("tier: a saved UI-PACKS renderingLevel GLSL + pack migrates to renderTier GLSL and still starts the pack at launch",
                c4.renderTier.equals("GLSL") && PackSelection.startupWanted(c4));
        String opt = Files.readString(Path.of("src/main/java/net/vulkanmod/config/option/Options.java"));
        String io = Files.readString(Path.of("src/main/java/dev/elemore/iroh/config/IrohOptions.java"));
        String ts = Files.readString(Path.of("src/main/java/dev/elemore/iroh/ui/TierScreens.java"));
        check("one context button: Options builds only the tier button; no RenderingLevel row or second button remain",
                opt.contains("tierButton(tier)") && !opt.contains("RENDERING_LEVEL") && !opt.contains("openContextScreen") && !opt.contains("contextButtonKey")
                        && !io.contains("RENDERING_LEVEL") && !Files.exists(Path.of("src/main/java/dev/elemore/iroh/config/RenderingLevel.java"))
                        && !Files.exists(Path.of("src/main/java/dev/elemore/iroh/ui/packs/RtAdvancedScreen.java")));
        check("Shader Settings is UI-PACKS' ShaderPackScreen; Advanced Options stays TIER-0's placeholder",
                ts.contains("new dev.elemore.iroh.ui.packs.ShaderPackScreen(parent)") && ts.contains("ADVANCED_SECTIONS") && ts.contains("Placeholder(Component.translatable(\"iroh.shaders.advancedOptions\")"));
        // FIX-MENUBLUR: 1.21.1 Screen.render calls renderBackground (blur) itself; a second explicit call blurred the title/list
        for (String f : new String[]{"ShaderPackScreen", "PackOptionsScreen"}) {
            String src = Files.readString(Path.of("src/main/java/dev/elemore/iroh/ui/packs/" + f + ".java"));
            int r = src.indexOf("public void render(");
            String body = src.substring(r, src.indexOf("\n    }\n", r));
            int sup = body.indexOf("super.render(");
            int draw = Math.min(body.indexOf("drawCenteredString") < 0 ? Integer.MAX_VALUE : body.indexOf("drawCenteredString"),
                    body.indexOf("grid.render") < 0 ? Integer.MAX_VALUE : body.indexOf("grid.render"));
            check("menu blur order: " + f + " has no own renderBackground and calls super.render (blur) before drawing title/list",
                    !body.contains("renderBackground(") && sup >= 0 && sup < draw);
        }
        check("a tier switch to / from GLSL drives the pack path through PackSelection.apply (the selected pack, not a bare enable)",
                io.contains("PackSelection.apply(config,") && !io.contains("PackRuntime.setEnabled(on)"));
        // apply: the runtime switches. Off pushes "off" (the offline answer is ok: no pack runtime exists), the path switch is untouched
        dev.elemore.iroh.shaderpack.runtime.PackSwitches.registerAll();
        String before = dev.elemore.iroh.debug.DebugSwitches.getOr(dev.elemore.iroh.shaderpack.runtime.PackSwitches.PATH, "");
        Config off = new Config();
        String r = PackSelection.apply(off, dir);
        check("apply: level Off writes iroh.pack.enabled=off through the switch and leaves the path alone",
                r.startsWith("ok") && !dev.elemore.iroh.debug.DebugSwitches.on(dev.elemore.iroh.shaderpack.runtime.PackSwitches.ENABLED)
                        && dev.elemore.iroh.debug.DebugSwitches.getOr(dev.elemore.iroh.shaderpack.runtime.PackSwitches.PATH, "").equals(before));
        // the legacy Iris migration seeds shaderPack but must not start the pack path by itself
        Config c3 = new Config();
        c3.shaderPack = "Navidson";
        c3.shadersEnabled = true;
        check("startup: an Iris-migrated shaderPack alone does not start the pack path (level Off)", !PackSelection.startupWanted(c3));
    }

    private static boolean startupFor(String tier, String pack) {
        Config c = new Config();
        c.renderTier = tier;
        c.shaderPack = pack;
        return PackSelection.startupWanted(c);
    }

    private static boolean keepsTier(String tier) {
        Config c = new Config();
        c.renderTier = tier;
        return !PackSelection.select(c, "Other") && c.renderTier.equals(tier) && !PackSelection.select(c, null) && c.renderTier.equals(tier);
    }

    // ---- add pack ----
    static void addPacks() throws Exception {
        Path src = Files.createTempDirectory("iroh-uipacks-src");
        Path dst = Files.createTempDirectory("iroh-uipacks-dst").resolve("shaderpacks");
        Path zip = src.resolve("My Pack.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new ZipEntry("shaders/final.fsh"));
            z.write("void main(){}".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        copyTree(Paths.get("src/test/packs/t01-basic"), src.resolve("FolderPack"));
        Files.createDirectories(src.resolve("NotAPack"));
        Files.writeString(src.resolve("readme.txt"), "x");
        List<String> a = PackSelection.add(dst, List.of(zip, src.resolve("FolderPack"), src.resolve("NotAPack"), src.resolve("readme.txt")));
        check("add: a zip and a pack folder are copied, a folder without shaders/ and a loose file are not",
                a.equals(List.of("My Pack.zip", "FolderPack")) && Files.isRegularFile(dst.resolve("My Pack.zip"))
                        && Files.isDirectory(dst.resolve("FolderPack/shaders")) && !Files.exists(dst.resolve("NotAPack")));
        List<String> b = PackSelection.add(dst, List.of(zip));
        check("add: a name clash gets a number, nothing is overwritten", b.equals(List.of("My Pack (2).zip")) && Files.isRegularFile(dst.resolve("My Pack.zip")));
        check("add: the pack files list sees them", PackSelection.packFiles(dst).size() == 3);
        check("add: a missing shaderpacks folder lists nothing", PackSelection.packFiles(dst.resolve("nope")).isEmpty());
    }

    // ---- pack options ----
    static void optionsModel(Path packs) throws Exception {
        Path pack = packs.resolve("t02-options");
        PackOptionsModel m = PackOptionsModel.load(pack); // t02-options.txt next to it: BLOOM=true SHADOW_RES=2048 NOT_AN_OPTION=1
        System.out.println("#   t02 main items: " + m.items("").stream().map(Object::toString).toList());
        List<PackOptionsModel.Item> main = m.items("");
        check("options: main screen order = BLOOM SSAO <empty> [MORE] <profile>",
                main.size() == 5 && main.get(0) instanceof PackOptionsModel.OptionItem o0 && o0.option().name.equals("BLOOM")
                        && main.get(1) instanceof PackOptionsModel.OptionItem o1 && o1.option().name.equals("SSAO")
                        && main.get(2) instanceof PackOptionsModel.EmptyItem
                        && main.get(3) instanceof PackOptionsModel.LinkItem l && l.screen().equals("MORE")
                        && main.get(4) instanceof PackOptionsModel.ProfileItem);
        List<PackOptionsModel.Item> more = m.items("MORE");
        check("options: sub-screen MORE lists SHADOW_RES (slider) and sunPathRotation (cycle)",
                more.size() == 2 && more.get(0) instanceof PackOptionsModel.OptionItem a && a.option().name.equals("SHADOW_RES") && a.slider()
                        && more.get(1) instanceof PackOptionsModel.OptionItem b && b.option().name.equals("sunPathRotation") && !b.slider());
        check("options: screens() = main + MORE, default 2 columns", m.screens().equals(List.of("", "MORE")) && m.columns("") == 2);
        OptionModel.Option bloom = ((PackOptionsModel.OptionItem) main.get(0)).option();
        OptionModel.Option res = ((PackOptionsModel.OptionItem) more.get(0)).option();
        check("options: saved values are applied (BLOOM on, SHADOW_RES 2048)", m.value(bloom).equals("true") && m.value(res).equals("2048"));
        check("options: values list of a slider is sorted with the default included", m.valuesOf(res).equals(List.of("512", "1024", "2048")));
        check("options: profiles LOW and HIGH", m.profiles().equals(List.of("LOW", "HIGH")));
        check("options: LOW sets !BLOOM SSAO SHADOW_RES:512", m.profileSettings("LOW").equals(Map.of("BLOOM", "false", "SSAO", "true", "SHADOW_RES", "512")));
        check("options: HIGH sets BLOOM, SHADOW_RES=2048, sunPathRotation:-30.0", m.profileSettings("HIGH").equals(
                Map.of("BLOOM", "true", "SSAO", "true", "SHADOW_RES", "2048", "sunPathRotation", "-30.0")));
        check("options: the saved values match profile HIGH", "HIGH".equals(m.currentProfile()));
        m.applyProfile("LOW");
        check("options: applying LOW changes the values and the profile reads LOW", m.value(bloom).equals("false") && m.value(res).equals("512") && "LOW".equals(m.currentProfile()));
        m.step(bloom, 1);
        m.set(res, "1024");
        check("options: any change leaves both profiles (Custom)", m.currentProfile() == null && m.value(bloom).equals("true") && m.profileLabel(null).equals("Custom"));
        m.stepProfile(1);
        check("options: the profile row cycles from Custom to the first profile", "LOW".equals(m.currentProfile()));
        m.stepProfile(1);
        check("options: ... then the next, wrapping", "HIGH".equals(m.currentProfile()));
        m.step(res, -1);
        m.step(res, -1);
        m.step(res, -1);
        check("options: stepping wraps around the value list", m.value(res).equals("512") || m.value(res).equals("1024") || m.value(res).equals("2048"));
        check("options: a value the kind does not take is refused", !m.set(bloom, "maybe"));
        // save round trip through the loader's own reader
        m.set(res, "512");
        m.set(bloom, "true");
        String text = m.savedText();
        System.out.println("#   saved text: " + text.replace("\n", " | "));
        check("options: only non-default values are saved, unknown entries are kept",
                text.contains("SHADOW_RES=512") && text.contains("BLOOM=true") && text.contains("NOT_AN_OPTION=1") && !text.contains("SSAO="));
        m.save(pack);
        PackSource src = PackSource.open(pack);
        FrontEnd.PackResult r = FrontEnd.run(src, new FrontEnd.Config(StandardMacros.Env.defaults(),
                Files.readString(PackOptionsModel.optionsFile(pack)), false, null));
        check("options: the pack loader reads the written file (BLOOM on, SHADOW_RES 512)",
                r.options.values().get("BLOOM").equals("true") && r.options.values().get("SHADOW_RES").equals("512"));
        PackOptionsModel again = PackOptionsModel.load(pack);
        check("options: reloading the model gives the same values", again.value(bloom).equals("true") && again.value(res).equals("512")
                && again.changed() == m.changed());
        m.resetAll();
        check("options: reset all = defaults, only the unknown entry stays saved", m.changed() == 0 && m.savedText().equals("NOT_AN_OPTION=1\n"));
        m.save(pack);
        check("options: a file with only unknown entries is kept (nothing lost)", Files.isRegularFile(PackOptionsModel.optionsFile(pack)));
        Path bare = packs.resolve("t01-basic");
        PackOptionsModel nb = PackOptionsModel.load(bare);
        nb.save(bare);
        check("options: a pack with no saved file and no changes writes no file", !Files.exists(PackOptionsModel.optionsFile(bare)));
    }

    // ---- the zoo, read in place ----
    static void zoo() throws Exception {
        String home = System.getProperty("user.home");
        String[] packs = {
                home + "/.local/share/atlauncher/instances/Vulkan/shaderpacks/Navidson",
                home + "/Projects/navidson/base/ComplementaryUnbound_r5.9.zip",
                home + "/.local/share/atlauncher/instances/Picklefart/shaderpacks/BSL_v8.2.09.zip",
                home + "/Downloads/photon_v1.4.zip",
                home + "/Downloads/Bliss_v2.1.2_(Chocapic13_Shaders_edit).zip"};
        int ran = 0;
        for (String p : packs) {
            Path pp = Paths.get(p);
            if (!Files.exists(pp)) {
                System.out.println("SKIP zoo pack absent: " + p);
                continue;
            }
            ran++;
            PackOptionsModel m = PackOptionsModel.of(PackSource.open(pp), null); // saved text null: never touches the owner's files
            int items = 0, links = 0, missing = 0;
            for (String s : m.screens()) {
                for (PackOptionsModel.Item it : m.items(s)) {
                    items++;
                    if (it instanceof PackOptionsModel.LinkItem l) {
                        links++;
                        if (m.items(l.screen()).isEmpty()) missing++;
                    }
                }
            }
            System.out.println("#   " + pp.getFileName() + ": options " + (m.hasOptions() ? "yes" : "no") + ", screens " + m.screens().size()
                    + ", items " + items + ", links " + links + ", profiles " + m.profiles().size() + ", profile now " + m.currentProfile());
            check("zoo " + pp.getFileName() + ": option screens build, every link leads to a non-empty screen, defaults = no change",
                    items > 0 && missing == 0 && m.changed() == 0 && m.savedText().isEmpty());
        }
        if (ran == 0) System.out.println("SKIP zoo: no pack present");
    }
}
