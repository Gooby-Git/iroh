// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.shaderpack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * R-VL9a: the pack gate. Replaces the hard Navidson-only rule (owner 2026-11-21) by a capability check, after the owner
 * made Iroh a general performance mod (2026-11-25): a pack loads when the front end compiles every program it will
 * draw and nothing it needs is on the list of known unsupported features. Everything refused carries a reason string
 * (logged by the runtime and listed by {@link #scan}); a pack that loads with a known gap carries warnings, never a
 * silent fallback. {@code -Diroh.pack.navidsonOnly=true} (or env {@code IROH_PACK_NAVIDSON_ONLY=1}) forces the old rule.
 * <p>
 * Known gaps (RQ-VL9-d, not fixed here): a {@code //} comment ending in a backslash (the preprocessor splices the next
 * line; warned, and a pack that breaks on it fails to compile and is refused), custom textures that cannot be read from
 * a zip or folder (warned: the sampler gets a neutral texture), raw 3D {@code .dat} / {@code TEXTURE_3D} custom
 * textures and a sampler name declared with two dimensionalities or as 3D where Iroh binds a 2D target (refused).
 */
public final class PackCapability {

    public enum Status { SUPPORTED, WARNINGS, REFUSED }

    public record Verdict(Status status, List<String> refusals, List<String> warnings) {
        public boolean loads() {
            return status != Status.REFUSED;
        }

        /** one line for logs and the pack list */
        public String summary() {
            return switch (status) {
                case SUPPORTED -> "supported";
                case WARNINGS -> "loads with warnings: " + String.join("; ", warnings);
                case REFUSED -> "refused: " + String.join("; ", refusals);
            };
        }
    }

    /** one row of the pack list */
    public record Entry(String name, Verdict verdict) {}

    private static final Pattern BUILTIN_2D = Pattern.compile("(colortex|gcolor|gdepth|gnormal|composite|shadowcolor|shadowtex|depthtex)\\d*|gdepthtex|shadow|watershadow");
    private static final Pattern SPLICE = Pattern.compile("(?m)//[^\\n]*\\\\[ \\t]*\\r?$");
    private static final Set<String> GLSL_EXT = Set.of("glsl", "fsh", "vsh", "csh", "gsh", "tcs", "tes", "inc", "h", "frag", "vert", "comp");

    private static final Map<String, Verdict> LATEST = new TreeMap<>();

    private PackCapability() {}

    /** the safety switch: force the old Navidson-only behaviour */
    public static boolean navidsonOnly() {
        return Boolean.getBoolean("iroh.pack.navidsonOnly") || "1".equals(System.getenv("IROH_PACK_NAVIDSON_ONLY"));
    }

    /** cheap check before the front end runs: only the safety switch can refuse here; null = go on */
    public static String preCheck(PackSource pack) {
        return navidsonOnly() ? NavidsonOnly.refusal(pack) : null;
    }

    /** the verdict for a pack the front end has run on (with {@code compile} true) */
    public static Verdict assess(PackSource pack, FrontEnd.PackResult r) {
        List<String> refusals = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String old = preCheck(pack);
        if (old != null)
            refusals.add(old);

        refusals.addAll(r.packErrors);

        // programs that will be drawn and did not translate or compile
        Map<String, List<String>> failed = new TreeMap<>();
        for (FrontEnd.Unit u : r.units)
            if (u.enabled && !u.passed())
                failed.computeIfAbsent(u.failClass, k -> new ArrayList<>()).add(u.id);
        failed.forEach((cls, ids) -> refusals.add(ids.size() + " program(s) cannot be built (" + cls + "): "
                + String.join(", ", ids.subList(0, Math.min(4, ids.size()))) + (ids.size() > 4 ? ", ..." : "")));

        // sampler dimensionality (RQ-VL9-d): one binding name = one dimensionality, and Iroh's own targets are 2D
        Map<String, Set<String>> dims = new TreeMap<>();
        Set<String> sampled = new LinkedHashSet<>();
        for (FrontEnd.Unit u : r.units) {
            if (!u.enabled || !u.passed())
                continue;
            for (PackGlsl.Unit pu : u.parsed.values())
                for (PackGlsl.Decl d : pu.decls)
                    if ("sampler".equals(d.kind) && d.type != null) {
                        dims.computeIfAbsent(d.name, k -> new LinkedHashSet<>()).add(dimOf(d.type));
                        sampled.add(d.name);
                    }
        }
        dims.forEach((name, ds) -> {
            if (ds.size() > 1)
                refusals.add("sampler " + name + " is declared with different dimensionalities " + ds
                        + " (Iroh binds one view per name; RQ-VL9-d sampler dimensionality)");
            else if (ds.contains("3D") && BUILTIN_2D.matcher(name).matches())
                refusals.add("sampler " + name + " is declared 3D but is one of Iroh's 2D targets (RQ-VL9-d sampler dimensionality)");
        });

        // custom textures
        boolean zip = !"memory".equals(pack.origin()) && !Files.isDirectory(Path.of(pack.origin()));
        Map<String, String> all = new LinkedHashMap<>(r.properties.customTextures);
        r.properties.textures.forEach((k, v) -> all.putIfAbsent(k.substring(k.indexOf('.') + 1), v));
        for (Map.Entry<String, String> e : all.entrySet()) {
            String name = e.getKey();
            String v = e.getValue().strip();
            if (!sampled.contains(name) || v.contains(":") && !v.contains("TEXTURE_") || v.startsWith("fallback"))
                continue;
            String file = v.split("\\s+")[0];
            if (v.contains("TEXTURE_3D") || file.toLowerCase(Locale.ROOT).endsWith(".dat"))
                refusals.add("custom texture " + name + " (" + file + ") is a raw 3D texture: not supported yet (RQ-VL9-d)");
            else if (zip)
                warnings.add("custom texture " + name + " (" + file + ") cannot be read from a zip pack: the sampler gets a neutral texture (RQ-VL9-d)");
            else if (!pack.exists(file))
                warnings.add("custom texture " + name + " (" + file + ") is missing from the pack: neutral texture");
        }

        // a // comment ending in a backslash: Iroh's preprocessor splices the next line into it (RQ-VL9-d)
        List<String> spliced = new ArrayList<>();
        for (String p : pack.paths()) {
            int dot = p.lastIndexOf('.');
            if (dot < 0 || !GLSL_EXT.contains(p.substring(dot + 1).toLowerCase(Locale.ROOT)))
                continue;
            String t = pack.text(p);
            Matcher m = t == null ? null : SPLICE.matcher(t);
            if (m != null && m.find())
                spliced.add(p + ":" + (1 + (int) t.substring(0, m.start()).chars().filter(c -> c == '\n').count()));
        }
        if (!spliced.isEmpty())
            warnings.add(spliced.size() + " file(s) have a // comment ending in a backslash, e.g. " + spliced.get(0)
                    + ": the next line is spliced into the comment (RQ-VL9-d); a program that depends on it fails to build and is refused above");

        Status s = !refusals.isEmpty() ? Status.REFUSED : warnings.isEmpty() ? Status.SUPPORTED : Status.WARNINGS;
        Verdict v = new Verdict(s, List.copyOf(refusals), List.copyOf(warnings));
        record(pack.name(), v);
        return v;
    }

    private static String dimOf(String type) {
        String t = type.replaceFirst("^[ui]?sampler", "").replace("Shadow", "");
        return t.isEmpty() ? "?" : t;
    }

    static synchronized void record(String name, Verdict v) {
        LATEST.put(name, v);
    }

    /** the latest verdict per pack name seen in this session (for the pack list) */
    public static synchronized Map<String, Verdict> latest() {
        return new TreeMap<>(LATEST);
    }

    /**
     * The pack list: every pack folder / zip in {@code dir} with its verdict. Runs the front end on each (slow: call off
     * the render thread).
     */
    public static List<Entry> scan(Path dir, StandardMacros.Env env) {
        List<Entry> out = new ArrayList<>();
        List<Path> ps = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.sorted().forEach(ps::add);
        } catch (IOException e) {
            return out;
        }
        for (Path p : ps) {
            String fn = p.getFileName().toString();
            if (!(Files.isDirectory(p) || fn.toLowerCase(Locale.ROOT).endsWith(".zip")))
                continue;
            try {
                PackSource src = PackSource.open(p);
                Verdict v = assess(src, FrontEnd.run(src, new FrontEnd.Config(env, null, true, null)));
                out.add(new Entry(fn, v));
            } catch (Exception e) {
                Verdict v = new Verdict(Status.REFUSED, List.of("cannot read the pack: " + e.getMessage()), List.of());
                record(fn, v);
                out.add(new Entry(fn, v));
            }
        }
        return out;
    }
}
