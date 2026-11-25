// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.FrontEnd;
import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.PackCapability.Status;
import dev.elemore.iroh.shaderpack.PackCapability.Verdict;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R-VL9a: the pack gate is a capability check, not a Navidson-only rule. Cases: the repo's test packs (load / refuse),
 * Navidson (unchanged: loads, no refusals), the shader zoo read in place (skipped when absent; expectations from the
 * VL-9 zoo run: Complementary and BSL load, Photon and Bliss are refused with a named reason), in-memory packs for the
 * RQ-VL9-d gaps (backslash comment, 3D custom texture, zip custom texture) and the force-Navidson-only switch.
 * {@code ./gradlew packCapabilityTest}; last line {@code # packcap PASS|FAIL n/m}.
 */
public final class PackCapabilityTest {
    static int pass, total;
    static final List<String> fails = new java.util.ArrayList<>();

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++; else fails.add(what);
        System.out.println((ok ? "PASS " : "FAIL ") + what);
    }

    static Verdict verdict(PackSource src, StandardMacros.Env env) {
        FrontEnd.PackResult r = FrontEnd.run(src, new FrontEnd.Config(env, null, true, null));
        Verdict v = PackCapability.assess(src, r);
        System.out.println("#   " + src.name() + " -> " + v.status() + " refusals=" + v.refusals() + " warnings=" + v.warnings());
        return v;
    }

    public static void main(String[] args) throws Exception {
        System.clearProperty("iroh.pack.navidsonOnly");
        StandardMacros.Env env = StandardMacros.Env.defaults().withLod(true, "auto");
        String home = System.getProperty("user.home");

        check("default: the Navidson-only gate is off", !PackCapability.navidsonOnly());
        for (String p : new String[]{"t01-basic", "t02-options", "t04-targets", "lod-dh", "lod-none"})
            check("test pack " + p + " loads without refusals", verdict(PackSource.open(Paths.get("src/test/packs", p)), env).loads());
        Verdict unsupported = verdict(PackSource.open(Paths.get("src/test/packs/t08-unsupported")), env);
        check("t08-unsupported is refused with reasons", !unsupported.loads() && !unsupported.refusals().isEmpty());

        Path nav = Paths.get(home, ".local/share/atlauncher/instances/Vulkan/shaderpacks/Navidson");
        if (Files.isDirectory(nav)) {
            Verdict v = verdict(PackSource.open(nav), env);
            check("Navidson loads with no refusals", v.loads() && v.refusals().isEmpty());
            System.setProperty("iroh.pack.navidsonOnly", "true");
            check("switch on: Navidson still loads", verdict(PackSource.open(nav), env).loads());
            check("switch on: a test pack is refused as not Navidson",
                    !verdict(PackSource.open(Paths.get("src/test/packs/t01-basic")), env).loads());
            System.clearProperty("iroh.pack.navidsonOnly");
        } else
            System.out.println("# Navidson absent: skipped");

        Map<String, String[]> zoo = new LinkedHashMap<>();
        zoo.put("complementary", new String[]{home + "/Projects/navidson/base/ComplementaryUnbound_r5.9.zip", "load"});
        zoo.put("bsl", new String[]{home + "/.local/share/atlauncher/instances/Picklefart/shaderpacks/BSL_v8.2.09.zip", "load"});
        zoo.put("photon", new String[]{home + "/Downloads/photon_v1.4.zip", "load"});
        zoo.put("bliss", new String[]{home + "/Downloads/Bliss_v2.1.2_(Chocapic13_Shaders_edit).zip", "load"});
        for (var e : zoo.entrySet()) {
            Path p = Paths.get(e.getValue()[0]);
            if (!Files.isRegularFile(p)) {
                System.out.println("# zoo " + e.getKey() + " absent: skipped");
                continue;
            }
            Verdict v = verdict(PackSource.open(p), env);
            if (e.getValue()[1].equals("load")) {
                check("zoo " + e.getKey() + " loads", v.loads());
                if (e.getKey().equals("photon") || e.getKey().equals("bliss"))
                    check("zoo " + e.getKey() + " has no loader-gap refusal or custom texture / splice warning (RQ-VL9-d fixed)",
                            v.refusals().isEmpty() && v.warnings().stream().noneMatch(w -> w.contains("custom texture") || w.contains("backslash")));
            } else
                check("zoo " + e.getKey() + " is refused with a named reason", !v.loads() && !v.refusals().isEmpty());
        }

        // RQ-VL9-d gaps in small in-memory packs
        Map<String, String> base = new LinkedHashMap<>();
        base.put("shaders.properties", "");
        base.put("composite.vsh", "#version 330\nout vec2 uv;\nvoid main(){ uv = gl_MultiTexCoord0.xy; gl_Position = ftransform(); }\n");
        base.put("composite.fsh", "#version 330\nin vec2 uv;\nuniform sampler2D colortex0;\n/* ok */\nvoid main(){ gl_FragData[0] = texture(colortex0, uv); }\n");
        Verdict plain = verdict(PackSource.of("mem-plain", base), env);
        check("in-memory plain pack loads, no warnings", plain.loads() && plain.warnings().isEmpty());

        Map<String, String> splice = new LinkedHashMap<>(base);
        splice.put("composite.fsh", splice.get("composite.fsh").replace("/* ok */", "// comment ending with a backslash \\\nconst int N = 4;")
                .replace("texture(colortex0, uv)", "texture(colortex0, uv) * float(N)"));
        Verdict sv = verdict(PackSource.of("mem-splice", splice), env);
        check("backslash-ended // comment: the next line is kept, the pack loads without a warning (RQ-VL9-d)", sv.loads() && sv.warnings().isEmpty());

        Map<String, String> three = new LinkedHashMap<>(base);
        three.put("shaders.properties", "texture.composite.colortex0=lut.dat TEXTURE_3D R8 2 2 2 RED UNSIGNED_BYTE\n");
        three.put("composite.fsh", "#version 330\nin vec2 uv;\nuniform sampler3D colortex0;\nvoid main(){ gl_FragData[0] = texture(colortex0, vec3(uv,0.)); }\n");
        three.put("lut.dat", "12345678");
        Verdict tv = verdict(PackSource.of("mem-3d", three), env);
        check("raw 3D .dat custom texture of the right size loads with no warning", tv.loads() && tv.warnings().isEmpty());
        three.put("lut.dat", "x");
        Verdict tw = verdict(PackSource.of("mem-3d-short", three), env);
        check("a raw texture of the wrong size loads with a named warning (neutral texture)", tw.loads() && tw.warnings().stream().anyMatch(s -> s.contains("lut.dat")));

        Map<String, String> dim = new LinkedHashMap<>(base);
        dim.put("composite.fsh", "#version 330\nin vec2 uv;\nuniform sampler3D colortex0;\nvoid main(){ gl_FragData[0] = texture(colortex0, vec3(uv,0.)); }\n");
        Verdict dv = verdict(PackSource.of("mem-dim", dim), env);
        check("a 3D declaration of a name Iroh binds 2D loads (neutral 3D texture, per program)", dv.loads());

        var list = PackCapability.scan(Paths.get("src/test/packs"), env);
        check("pack list covers the test packs, with t08 refused and t01 loading",
                list.size() >= 10 && list.stream().anyMatch(e -> e.name().equals("t08-unsupported") && !e.verdict().loads())
                        && list.stream().anyMatch(e -> e.name().equals("t01-basic") && e.verdict().loads()));
        check("every refused list entry carries a reason", list.stream().allMatch(e -> e.verdict().loads() || !e.verdict().refusals().isEmpty()));

        System.out.println("# packcap " + (fails.isEmpty() ? "PASS" : "FAIL") + " " + pass + "/" + total + (fails.isEmpty() ? "" : " failed: " + fails));
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
