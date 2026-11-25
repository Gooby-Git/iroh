package dev.elemore.iroh.shaderpack.ui;

import dev.elemore.iroh.shaderpack.OptionModel;
import dev.elemore.iroh.shaderpack.OptionModel.Kind;
import dev.elemore.iroh.shaderpack.OptionModel.Option;
import dev.elemore.iroh.shaderpack.PackProperties;
import dev.elemore.iroh.shaderpack.PackSource;
import dev.elemore.iroh.shaderpack.StandardMacros;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * UI-PACKS: one pack's option screens, built from the public shaders.properties keys ({@code screen}, {@code screen.<name>},
 * {@code screen.<name>.columns}, {@code sliders}, {@code profile.<name>}) and the option declarations the loader already
 * finds ({@link OptionModel}). Values are saved the Iris way: {@code <pack>.txt} next to the pack (Java properties
 * text, {@code NAME=value}, only values that differ from the pack's defaults), which is also where the pack loader reads
 * them ({@code PackRuntimeImpl}). Labels come from the pack's {@code lang/en_us.lang} ({@code option.NAME},
 * {@code option.NAME.comment}, {@code value.NAME.VALUE}, {@code screen.NAME}, {@code profile.NAME}). Pure data, no
 * Minecraft classes.
 * <p>
 * Screen entries: an option name, {@code [Sub]} (a link to {@code screen.Sub}), {@code <profile>} (the profile row),
 * {@code <empty>} (a gap) and {@code *} (every option no screen lists). A pack without a {@code screen} line gets every
 * option on the main screen. Profile entries: {@code NAME} (on), {@code !NAME} (off), {@code NAME=value} or
 * {@code NAME:value}, and {@code profile.Other} (include).
 */
public final class PackOptionsModel {

    /** One slot of a screen. */
    public sealed interface Item permits OptionItem, LinkItem, ProfileItem, EmptyItem {}

    /** @param slider shown as a slider over {@link #valuesOf} (listed in {@code sliders} and with more than one value) */
    public record OptionItem(Option option, boolean slider) implements Item {}

    public record LinkItem(String screen) implements Item {}

    public record ProfileItem() implements Item {}

    public record EmptyItem() implements Item {}

    private final String packName;
    private final OptionModel options;
    private final PackProperties props;
    private final Map<String, String> lang;
    private final Map<String, String> defaults = new TreeMap<>();
    private final Set<String> listed = new HashSet<>();
    private final Map<String, String> savedUnknown;

    private PackOptionsModel(String packName, OptionModel options, PackProperties props, Map<String, String> lang) {
        this.packName = packName;
        this.options = options;
        this.props = props;
        this.lang = lang;
        for (Option o : options.options().values())
            defaults.put(o.name, o.defaultValue);
        this.savedUnknown = new TreeMap<>(options.savedUnknown());
        for (List<String> l : props.screens.values())
            for (String t : l)
                if (options.options().containsKey(t))
                    listed.add(t);
    }

    /** the saved-options file of a pack: {@code <pack file name>.txt} next to it (Iris's convention) */
    public static Path optionsFile(Path pack) {
        return pack.resolveSibling(pack.getFileName() + ".txt");
    }

    /** Opens the pack (folder or zip) and its saved values; a missing .txt means defaults. Slow-ish: off the render thread. */
    public static PackOptionsModel load(Path pack) throws IOException {
        PackSource src = PackSource.open(pack);
        Path txt = optionsFile(pack);
        return of(src, Files.isRegularFile(txt) ? Files.readString(txt, StandardCharsets.UTF_8) : null);
    }

    public static PackOptionsModel of(PackSource src, String savedText) {
        OptionModel om = OptionModel.discover(src);
        om.applySaved(savedText);
        StandardMacros.Env env = StandardMacros.Env.defaults();
        PackProperties pp = PackProperties.read(src, StandardMacros.of(env, StandardMacros.lodPath(env, src)), om);
        return new PackOptionsModel(src.name(), om, pp, readLang(src));
    }

    static Map<String, String> readLang(PackSource src) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String p : src.paths()) {
            if (!p.toLowerCase(Locale.ROOT).equals("lang/en_us.lang"))
                continue;
            String t = src.text(p);
            if (t == null)
                break;
            for (String line : t.replace("\r", "").split("\n")) {
                String l = line.strip();
                int eq = l.indexOf('=');
                if (l.isEmpty() || l.startsWith("#") || eq <= 0)
                    continue;
                m.put(l.substring(0, eq).strip(), l.substring(eq + 1).strip());
            }
        }
        return m;
    }

    public String packName() {
        return packName;
    }

    public boolean hasOptions() {
        return !options.options().isEmpty();
    }

    // ---- screens ----

    /** the screen names ("" = main) in file order, main first */
    public List<String> screens() {
        List<String> out = new ArrayList<>();
        out.add("");
        for (String s : props.screens.keySet())
            if (!s.isEmpty())
                out.add(s);
        return out;
    }

    public int columns(String screen) {
        String c = props.screenColumns.get(screen);
        if (c != null)
            try {
                return Math.max(1, Math.min(4, Integer.parseInt(c.trim())));
            } catch (NumberFormatException ignored) {
            }
        return 2;
    }

    public List<Item> items(String screen) {
        List<String> toks = props.screens.get(screen);
        List<Item> out = new ArrayList<>();
        if (toks == null) {
            if (!screen.isEmpty())
                return out;
            if (!props.profiles.isEmpty())
                out.add(new ProfileItem());
            for (Option o : options.options().values())
                out.add(optionItem(o));
            return out;
        }
        for (String t : toks) {
            if (t.equals("<empty>")) {
                out.add(new EmptyItem());
            } else if (t.equals("<profile>")) {
                if (!props.profiles.isEmpty())
                    out.add(new ProfileItem());
            } else if (t.equals("*")) {
                for (Option o : options.options().values())
                    if (!listed.contains(o.name))
                        out.add(optionItem(o));
            } else if (t.startsWith("[") && t.endsWith("]") && t.length() > 2) {
                String sub = t.substring(1, t.length() - 1);
                if (props.screens.containsKey(sub))
                    out.add(new LinkItem(sub));
            } else {
                Option o = options.options().get(t);
                if (o != null)
                    out.add(optionItem(o));
            }
        }
        return out;
    }

    private OptionItem optionItem(Option o) {
        return new OptionItem(o, props.sliders.contains(o.name) && o.kind != Kind.BOOL && valuesOf(o).size() > 1);
    }

    // ---- values ----

    public String value(Option o) {
        return options.values().getOrDefault(o.name, o.defaultValue);
    }

    public boolean isDefault(Option o) {
        return value(o).equals(o.defaultValue);
    }

    /** the values an option cycles / slides over: true/false, or the declared list (default included) */
    public List<String> valuesOf(Option o) {
        if (o.kind == Kind.BOOL)
            return List.of("false", "true");
        List<String> v = new ArrayList<>(o.values);
        if (!v.contains(o.defaultValue))
            v.add(o.defaultValue);
        String cur = value(o);
        if (!v.contains(cur))
            v.add(cur);
        if (v.size() > 1 && v.stream().allMatch(PackOptionsModel::numeric))
            v.sort((a, b) -> Double.compare(Double.parseDouble(a), Double.parseDouble(b)));
        return v;
    }

    private static boolean numeric(String s) {
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** a value the option does not accept (not its kind) changes nothing; returns whether it was set */
    public boolean set(Option o, String v) {
        if (o.ambiguous)
            return false;
        if (o.kind == Kind.BOOL && !v.equals("true") && !v.equals("false"))
            return false;
        options.set(o.name, v);
        return true;
    }

    /** one step through the option's values, wrapping around */
    public void step(Option o, int dir) {
        List<String> v = valuesOf(o);
        int i = Math.max(0, v.indexOf(value(o)));
        set(o, v.get(Math.floorMod(i + dir, v.size())));
    }

    public void resetAll() {
        for (Option o : options.options().values())
            options.set(o.name, o.defaultValue);
    }

    /** the number of options that differ from the pack's defaults */
    public int changed() {
        int n = 0;
        for (Option o : options.options().values())
            if (!isDefault(o))
                n++;
        return n;
    }

    // ---- profiles ----

    public List<String> profiles() {
        return new ArrayList<>(props.profiles.keySet());
    }

    /** name -> value of every option the profile sets (includes followed; a cycle is cut) */
    public Map<String, String> profileSettings(String profile) {
        return resolve(profile, new HashSet<>());
    }

    private Map<String, String> resolve(String profile, Set<String> seen) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> toks = props.profiles.get(profile);
        if (toks == null || !seen.add(profile))
            return out;
        for (String t : toks) {
            if (t.startsWith("profile.")) {
                out.putAll(resolve(t.substring(8), seen));
            } else if (t.startsWith("!")) {
                put(out, t.substring(1), "false");
            } else {
                int sep = firstOf(t, '=', ':');
                if (sep < 0)
                    put(out, t, "true");
                else
                    put(out, t.substring(0, sep), t.substring(sep + 1));
            }
        }
        return out;
    }

    private void put(Map<String, String> out, String name, String value) {
        if (options.options().containsKey(name))
            out.put(name, value);
    }

    private static int firstOf(String s, char a, char b) {
        int i = s.indexOf(a), j = s.indexOf(b);
        return i < 0 ? j : j < 0 ? i : Math.min(i, j);
    }

    /** the first profile whose every setting is the current value, null = "Custom" */
    public String currentProfile() {
        for (String p : props.profiles.keySet()) {
            Map<String, String> s = profileSettings(p);
            if (!s.isEmpty() && s.entrySet().stream().allMatch(e -> sameValue(options.options().get(e.getKey()), e.getValue())))
                return p;
        }
        return null;
    }

    private boolean sameValue(Option o, String v) {
        String cur = value(o);
        return cur.equals(v) || (numeric(cur) && numeric(v) && Double.parseDouble(cur) == Double.parseDouble(v));
    }

    public void applyProfile(String profile) {
        for (Map.Entry<String, String> e : profileSettings(profile).entrySet())
            set(options.options().get(e.getKey()), e.getValue());
    }

    /** cycles the profile row: through the profiles, Custom ({@code null} current) counts as before the first */
    public void stepProfile(int dir) {
        List<String> ps = profiles();
        if (ps.isEmpty())
            return;
        String cur = currentProfile();
        int i = cur == null ? (dir > 0 ? -1 : 0) : ps.indexOf(cur);
        applyProfile(ps.get(Math.floorMod(i + dir, ps.size())));
    }

    // ---- labels ----

    public String label(Option o) {
        return lang.getOrDefault("option." + o.name, o.name);
    }

    public String comment(Option o) {
        String c = lang.get("option." + o.name + ".comment");
        if (c != null)
            return c;
        String raw = o.comment == null ? "" : o.comment;
        int br = raw.indexOf('[');
        return (br >= 0 ? raw.substring(0, br) : raw).strip();
    }

    public String valueLabel(Option o, String v) {
        if (o.kind == Kind.BOOL)
            return lang.getOrDefault("value." + o.name + "." + v, v.equals("true") ? "On" : "Off");
        return lang.getOrDefault("value." + o.name + "." + v, v);
    }

    public String screenLabel(String screen) {
        return screen.isEmpty() ? packName : lang.getOrDefault("screen." + screen, screen);
    }

    public String profileLabel(String profile) {
        return profile == null ? "Custom" : lang.getOrDefault("profile." + profile, profile);
    }

    // ---- saving ----

    /** the {@code <pack>.txt} text: every value that differs from the pack's default, plus entries this model did not know */
    public String savedText() {
        Map<String, String> out = new TreeMap<>(savedUnknown);
        for (Option o : options.options().values())
            if (!o.ambiguous && !isDefault(o))
                out.put(o.name, value(o));
        StringBuilder sb = new StringBuilder();
        out.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return sb.toString();
    }

    /** Writes {@code <pack>.txt} (replaced atomically); with nothing to save the file is removed. */
    public void save(Path pack) throws IOException {
        Path txt = optionsFile(pack);
        String text = savedText();
        if (text.isEmpty()) {
            Files.deleteIfExists(txt);
            return;
        }
        Path tmp = txt.resolveSibling(txt.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, txt, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
}
