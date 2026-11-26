package dev.elemore.iroh.tier;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Old saved values -> {@link RenderTier}. Runs when {@code renderTier} is missing or unreadable in config/iroh.json (then
 * the new key is saved, so each migration logs exactly once). Inputs are the raw legacy keys as strings:
 * {@code renderingLevel} (the five-level setting: Off/GLSL/Low/Medium/High), {@code look} + {@code rtPreset} (the RT dev
 * keys), {@code shadersEnabled} + {@code shaderPack}.
 * <p>
 * Order: renderTier (valid: nothing to migrate) > renderingLevel > look RAY_TRACED (+ preset) > shaders on with a pack = GLSL > OFF.
 * Preset keys: safe -> LOW, balanced -> MEDIUM, max -> HIGH (the RT-PLAN names), low/medium/high as written, ultra -> HIGH,
 * path_traced / crazy -> CRAZY, anything else -> MEDIUM (the old default) with a log line.
 */
public final class TierMigration {
    private TierMigration() {}

    public record Result(RenderTier tier, boolean migrated, List<String> log) {}

    public static Result migrate(Map<String, String> saved) {
        List<String> log = new ArrayList<>();
        String cur = saved.get("renderTier");
        RenderTier t = RenderTier.parse(cur);
        if (t != null) return new Result(t, false, log);
        if (cur != null && !cur.isBlank()) log.add("renderTier '" + cur + "' is not a tier: migrating from the old keys");

        String lvl = saved.get("renderingLevel");
        if (lvl != null && !lvl.isBlank()) {
            RenderTier m = level(lvl);
            if (m != null) return done(m, "renderingLevel " + lvl, log);
            log.add("renderingLevel '" + lvl + "' unknown, ignored");
        }
        String look = saved.get("look");
        if (look != null && look.trim().equalsIgnoreCase("RAY_TRACED")) {
            return done(preset(saved.get("rtPreset"), log), "look RAY_TRACED, rtPreset " + saved.get("rtPreset"), log);
        }
        boolean on = "true".equalsIgnoreCase(String.valueOf(saved.get("shadersEnabled")).trim());
        String pack = saved.get("shaderPack");
        if (on && pack != null && !pack.isBlank()) return done(RenderTier.GLSL, "shadersEnabled with pack " + pack, log);
        return done(RenderTier.OFF, "no old render setting", log);
    }

    /** The five-level names; "Navidson" was the old name of the pack look. */
    static RenderTier level(String s) {
        String k = s.trim().toUpperCase(Locale.ROOT);
        if (k.equals("NAVIDSON")) return RenderTier.GLSL;
        RenderTier t = RenderTier.parse(k);
        return t;
    }

    /** RT preset key (or RtPreset name) -> tier. Null/blank is the old default MEDIUM, quietly. */
    public static RenderTier preset(String p, List<String> log) {
        if (p == null || p.isBlank()) return RenderTier.MEDIUM;
        switch (p.trim().toLowerCase(Locale.ROOT)) {
            case "safe", "low": return RenderTier.LOW;
            case "balanced", "medium": return RenderTier.MEDIUM;
            case "max", "high", "ultra": return RenderTier.HIGH;
            case "path_traced", "pathtraced", "crazy": return RenderTier.CRAZY;
            default:
                log.add("rt preset '" + p + "' unknown: MEDIUM");
                return RenderTier.MEDIUM;
        }
    }

    private static Result done(RenderTier t, String why, List<String> log) {
        log.add("render tier migrated: " + why + " -> " + t);
        return new Result(t, true, log);
    }
}
