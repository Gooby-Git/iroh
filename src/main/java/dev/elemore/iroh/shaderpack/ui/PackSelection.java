package dev.elemore.iroh.shaderpack.ui;

import dev.elemore.iroh.tier.RenderTier;
import net.vulkanmod.config.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * UI-PACKS: the selected shader pack and what it means for the render tier (RenderTier is the one setting), in Iroh's config
 * ({@code config/iroh.json}: {@code shaderPack}, {@code shadersEnabled}, {@code renderTier}); and how a selection
 * reaches the existing pack runtime (the {@code iroh.pack.path} and {@code iroh.pack.enabled} switches whose handlers
 * reload / enable / disable on the render thread). {@link #select} and {@link #plan} are pure and unit-tested;
 * {@link #apply} is the one call that touches the runtime.
 */
public final class PackSelection {
    private PackSelection() {}

    /** the saved tier ("" / unknown = OFF: IrohOptions.load migrates the old keys before anything reads this) */
    static RenderTier tierOf(Config cfg) {
        RenderTier t = RenderTier.parse(cfg.renderTier);
        return t == null ? RenderTier.OFF : t;
    }

    /** what the runtime switches must read after a selection: the pack folder (null = none) and the on/off state */
    public record Plan(Path path, boolean enabled) {}

    /**
     * Sets the selection in {@code cfg}: a pack while the tier is Off switches to GLSL; None while GLSL switches
     * back to Off; every other tier keeps its tier (the pack path is not used there).
     *
     * @return true when the render tier changed
     */
    public static boolean select(Config cfg, String packId) {
        RenderTier before = tierOf(cfg);
        RenderTier after = before;
        boolean none = packId == null || packId.isBlank();
        cfg.shaderPack = none ? "" : packId;
        cfg.shadersEnabled = !none;
        if (!none && before == RenderTier.OFF)
            after = RenderTier.GLSL;
        else if (none && before == RenderTier.GLSL)
            after = RenderTier.OFF;
        cfg.renderTier = after.name();
        return after != before;
    }

    /** the runtime state the config asks for: the pack path is on only at tier GLSL with a pack chosen */
    public static Plan plan(Config cfg, Path packsDir) {
        boolean has = cfg.shaderPack != null && !cfg.shaderPack.isBlank();
        if (tierOf(cfg) != RenderTier.GLSL || !has)
            return new Plan(null, false);
        return new Plan(packsDir.resolve(cfg.shaderPack), true);
    }

    /** at launch: should the config start the pack path (the -Diroh.pack.enabled property still wins) */
    public static boolean startupWanted(Config cfg) {
        return cfg != null && tierOf(cfg) == RenderTier.GLSL
                && cfg.shaderPack != null && !cfg.shaderPack.isBlank();
    }

    /** {@link #startupWanted} for the running game's config; false where Minecraft's classes are not there (offline tools) */
    public static boolean startupWantedFromGame() {
        try {
            return startupWanted(net.vulkanmod.Initializer.CONFIG);
        } catch (Throwable t) {
            return false;
        }
    }

    /** a pack's name in titles: the file name without .zip */
    public static String packDisplayName(Path pack) {
        return PackListModel.displayName(pack.getFileName().toString());
    }

    /** the shaderpacks folder of the game directory */
    public static Path packsDir(Path gameDir) {
        return gameDir.resolve("shaderpacks");
    }

    /**
     * Pushes {@link #plan} into the pack runtime switches (render thread: the switch handlers run there). Path first, so
     * an already running pack reloads onto the new folder; then the enabled state.
     */
    public static String apply(Config cfg, Path packsDir) {
        Plan p = plan(cfg, packsDir);
        dev.elemore.iroh.shaderpack.runtime.PackSwitches.registerAll();
        if (p.path() != null)
            dev.elemore.iroh.debug.DebugSwitches.set(dev.elemore.iroh.shaderpack.runtime.PackSwitches.PATH, p.path().toString());
        String r = dev.elemore.iroh.debug.DebugSwitches.set(dev.elemore.iroh.shaderpack.runtime.PackSwitches.ENABLED, p.enabled() ? "on" : "off");
        return p.enabled() ? r + restartNote(fullAtStartup()) : r;
    }

    /** IRIS-1: a pack switched on in a session that did not start with one runs post-only until a restart */
    public static String restartNote(boolean fullThisSession) {
        return fullThisSession ? "" : " (restart the game for full shader pack rendering: shadows and lighting)";
    }

    private static boolean fullAtStartup() {
        try {
            return dev.elemore.iroh.shaderpack.runtime.PackStartup.FULL;
        } catch (Throwable t) {
            return false;
        }
    }

    /** the pack folders and zips of the shaderpacks folder, sorted (the list the scan runs over); empty when missing */
    public static List<Path> packFiles(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> Files.isDirectory(p) || p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    .sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * "Add shader pack" (drag and drop of .zip files or pack folders): copies each into {@code dir}, never overwriting
     * (a name clash gets " (2)", ...). Only a zip or a folder with a {@code shaders/} folder is taken.
     *
     * @return the names added
     */
    public static List<String> add(Path dir, List<Path> sources) {
        List<String> added = new java.util.ArrayList<>();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            return added;
        }
        for (Path src : sources) {
            String fn = src.getFileName().toString();
            boolean zip = Files.isRegularFile(src) && fn.toLowerCase(Locale.ROOT).endsWith(".zip");
            boolean folder = Files.isDirectory(src) && Files.isDirectory(src.resolve("shaders"));
            if (!zip && !folder)
                continue;
            Path to = freeName(dir, fn);
            try {
                if (zip)
                    Files.copy(src, to, StandardCopyOption.COPY_ATTRIBUTES);
                else
                    copyTree(src, to);
                added.add(to.getFileName().toString());
            } catch (IOException e) {
                // a half copy must not stay in the list
                try {
                    deleteTree(to);
                } catch (IOException ignored) {
                }
            }
        }
        return added;
    }

    static Path freeName(Path dir, String fn) {
        Path p = dir.resolve(fn);
        if (!Files.exists(p))
            return p;
        String base = fn, ext = "";
        if (fn.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            base = fn.substring(0, fn.length() - 4);
            ext = fn.substring(fn.length() - 4);
        }
        for (int i = 2; ; i++) {
            p = dir.resolve(base + " (" + i + ")" + ext);
            if (!Files.exists(p))
                return p;
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p))
                    Files.createDirectories(t);
                else
                    Files.copy(p, t);
            }
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p))
            return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : (Iterable<Path>) s.sorted(java.util.Comparator.reverseOrder())::iterator)
                Files.delete(x);
        }
    }
}
