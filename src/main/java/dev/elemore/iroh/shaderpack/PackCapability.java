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
import java.util.stream.Stream;

/**
 * R-VL9a: the pack gate. Replaces the hard Navidson-only rule (owner 2026-11-21) by a capability check, after the owner
 * made Iroh a general performance mod (2026-11-25): a pack loads when the front end compiles every program it will
 * draw and nothing it needs is on the list of known unsupported features. Everything refused carries a reason string
 * (logged by the runtime and listed by {@link #scan}); a pack that loads with a known gap carries warnings, never a
 * silent fallback. {@code -Diroh.pack.navidsonOnly=true} (or env {@code IROH_PACK_NAVIDSON_ONLY=1}) forces the old rule.
 * <p>
 * RQ-VL9-d (fixed in R-VL9d): a {@code //} comment ending in a backslash no longer swallows the next line, custom
 * textures load from zips, raw 1D/2D/3D texels ({@code .dat}, {@code TEXTURE_3D}) are decoded, and each program binds
 * the dimensionality it declares. Still warned: a custom texture that is missing, has a size its format words do not
 * match, or an unsupported raw format (the sampler gets a neutral texture).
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

        // sampler dimensionality (RQ-VL9-d, fixed): each program binds its own declared dimensionality (a 3D declaration of
        // a name that is a 2D target elsewhere gets the custom 3D texture, else a neutral 3D one), so no refusal.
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
        // custom textures (folder and zip packs alike, 2D images and raw 1D/2D/3D texels)
        Map<String, String> all = new LinkedHashMap<>(r.properties.customTextures);
        r.properties.textures.forEach((k, v) -> all.putIfAbsent(baseName(k.substring(k.indexOf('.') + 1)), v));
        for (Map.Entry<String, String> e : all.entrySet()) {
            String name = e.getKey();
            String v = e.getValue().strip();
            if (!sampled.contains(name) || v.contains(":") && !v.contains("TEXTURE_") || v.startsWith("fallback"))
                continue;
            CustomTexture ct = CustomTexture.parse(v);
            if (ct == null)
                continue;
            byte[] data = pack.bytes(ct.path());
            if (ct.dim() == 1) {
                warnings.add("custom texture " + name + " (" + ct.path() + ") is 1D: not supported, neutral texture");
                continue;
            }
            if (data == null) {
                warnings.add("custom texture " + name + " (" + ct.path() + ") is missing from the pack: neutral texture");
            } else if (ct.raw()) {
                String prob = ct.problem();
                if (prob != null)
                    warnings.add(prob + ": neutral texture");
                else if (data.length != ct.expectedBytes())
                    warnings.add("custom texture " + name + " (" + ct.path() + "): " + data.length + " bytes, its format words need "
                            + ct.expectedBytes() + ": neutral texture");
            }
            Set<String> ds = dims.get(name);
            if (ds != null && !ds.contains(ct.dim() + "D"))
                warnings.add("custom texture " + name + " (" + ct.path() + ") is " + ct.dim() + "D but the programs declare " + ds
                        + ": it is never bound");
        }

        Status s = !refusals.isEmpty() ? Status.REFUSED : warnings.isEmpty() ? Status.SUPPORTED : Status.WARNINGS;
        Verdict v = new Verdict(s, List.copyOf(refusals), List.copyOf(warnings));
        record(pack.name(), v);
        return v;
    }

    /** {@code colortex6.1}: the pack's trailing index word is not part of the sampler name (UNVERIFIED reading of the Photon line) */
    public static String baseName(String name) {
        return name.replaceFirst("\\.\\d+$", "");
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
