package dev.elemore.iroh.tiertest;

import dev.elemore.iroh.boot.StackSize;
import dev.elemore.iroh.memory.MemoryShares;
import dev.elemore.iroh.rt.*;
import dev.elemore.iroh.rt.game.RtGuardMemory;
import dev.elemore.iroh.rt.game.RtSwitch;
import dev.elemore.iroh.tier.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * TIER-0 ({@code ./gradlew tierTest}): the seven-tier setting without a game. Migration of every old value, capability
 * gating with ray query on and off, the dev gate and the per-tier implemented flag, the button-label rule (and that
 * every label key exists), hot swap through spied seams (no swapchain, no chunk reload, pack and RT never both on),
 * zero RT allocation below LOW through the iroh-rt memory owner, and the LWJGL stack size. Last line "# tier PASS n/n".
 */
public final class TierTest {
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static Map<String, String> saved(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static RenderTier mig(String... kv) {
        return TierMigration.migrate(saved(kv)).tier();
    }

    public static void main(String[] a) throws IOException {
        stackSize(); // first: nothing in this JVM may have created a MemoryStack yet
        enumShape();
        migration();
        gating();
        buttonRule();
        hotSwap();
        zeroAllocation();
        rtSettings();
        sources();
        packTier();
        System.out.println("# tier " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        if (fail != 0) System.exit(1);
    }

    static void enumShape() {
        check("seven tiers in ladder order", Arrays.toString(RenderTier.values()).equals("[OFF, GLSL, NO_RT, LOW, MEDIUM, HIGH, CRAZY]"));
        check("OFF/GLSL/NO_RT landed (NR-1), LOW..CRAZY not yet (one boolean per tier flips them)",
                RenderTier.OFF.implemented && RenderTier.GLSL.implemented && RenderTier.NO_RT.implemented && !RenderTier.LOW.implemented
                        && !RenderTier.MEDIUM.implemented && !RenderTier.HIGH.implemented && !RenderTier.CRAZY.implemented);
        check("only LOW..CRAZY are ray traced", RenderTier.NO_RT.rt() == false && RenderTier.LOW.rt() && RenderTier.CRAZY.rt() && !RenderTier.GLSL.rt());
        check("parse: any case, '-' and ' ' for '_'", RenderTier.parse("no-rt") == RenderTier.NO_RT && RenderTier.parse(" Crazy ") == RenderTier.CRAZY
                && RenderTier.parse("NO RT") == RenderTier.NO_RT && RenderTier.parse("sparkles") == null && RenderTier.parse(null) == null);
    }

    static void migration() {
        check("old Off -> OFF", mig("renderingLevel", "Off") == RenderTier.OFF);
        check("old GLSL -> GLSL", mig("renderingLevel", "GLSL") == RenderTier.GLSL);
        check("old Navidson -> GLSL", mig("renderingLevel", "Navidson") == RenderTier.GLSL);
        check("old Low/Medium/High keep their name", mig("renderingLevel", "Low") == RenderTier.LOW && mig("renderingLevel", "medium") == RenderTier.MEDIUM
                && mig("renderingLevel", "HIGH") == RenderTier.HIGH);
        check("RT dev flags: look RAY_TRACED + safe/balanced/max -> LOW/MEDIUM/HIGH",
                mig("look", "RAY_TRACED", "rtPreset", "safe") == RenderTier.LOW && mig("look", "RAY_TRACED", "rtPreset", "balanced") == RenderTier.MEDIUM
                        && mig("look", "RAY_TRACED", "rtPreset", "max") == RenderTier.HIGH);
        check("RtPreset names map: LOW/MEDIUM/HIGH same, ULTRA -> HIGH, PATH_TRACED -> CRAZY; no preset = the old default MEDIUM",
                mig("look", "RAY_TRACED", "rtPreset", "LOW") == RenderTier.LOW && mig("look", "RAY_TRACED", "rtPreset", "ULTRA") == RenderTier.HIGH
                        && mig("look", "RAY_TRACED", "rtPreset", "PATH_TRACED") == RenderTier.CRAZY && mig("look", "RAY_TRACED") == RenderTier.MEDIUM);
        TierMigration.Result bad = TierMigration.migrate(saved("look", "RAY_TRACED", "rtPreset", "wild"));
        check("unknown preset -> MEDIUM and a log line about it", bad.tier() == RenderTier.MEDIUM && bad.log().stream().anyMatch(l -> l.contains("wild")));
        check("pack default: shaders on with a pack (Navidson) -> GLSL", mig("shadersEnabled", "true", "shaderPack", "Navidson") == RenderTier.GLSL);
        check("pack default: shaders off, no pack, nothing saved -> OFF",
                mig("shadersEnabled", "false", "shaderPack", "Navidson") == RenderTier.OFF && mig("shadersEnabled", "true", "shaderPack", "") == RenderTier.OFF
                        && mig() == RenderTier.OFF);
        check("look NAVIDSON without shaders on stays OFF (the old look was only a choice, not shaders)", mig("look", "NAVIDSON") == RenderTier.OFF);
        TierMigration.Result keep = TierMigration.migrate(saved("renderTier", "NO_RT", "look", "RAY_TRACED"));
        check("a valid renderTier wins and is not migrated (no log)", keep.tier() == RenderTier.NO_RT && !keep.migrated() && keep.log().isEmpty());
        TierMigration.Result junk = TierMigration.migrate(saved("renderTier", "ultra-mega", "renderingLevel", "High"));
        check("an unreadable renderTier migrates from the old keys, saying so", junk.tier() == RenderTier.HIGH && junk.migrated()
                && junk.log().size() == 2 && junk.log().get(0).contains("ultra-mega"));
        TierMigration.Result one = TierMigration.migrate(saved("renderingLevel", "Medium"));
        check("each migration logs exactly one line (and the caller then saves renderTier, so it never repeats)", one.migrated() && one.log().size() == 1
                && TierMigration.migrate(saved("renderTier", one.tier().name())).log().isEmpty());
        check("the owner's pack config today (shadersEnabled true, shaderPack Navidson, no look) is GLSL",
                mig("shadersEnabled", "true", "shaderPack", "Navidson", "upscaler", "FSR3") == RenderTier.GLSL);
    }

    static void gating() {
        for (RenderTier t : RenderTier.values()) {
            if (!t.needsRayQuery) continue;
            check(t + " without ray query: disabled with the hardware reason, even in dev mode",
                    TierGate.NEEDS_RT.equals(TierGate.reason(t, false, false)) && TierGate.NEEDS_RT.equals(TierGate.reason(t, false, true)));
        }
        check("OFF and GLSL are always selectable (caps off, no dev)", TierGate.selectable(RenderTier.OFF, false, false) && TierGate.selectable(RenderTier.GLSL, false, false));
        check("NO_RT needs no ray query and has landed (NR-1): selectable on a GPU without it, with or without the dev gate",
                TierGate.selectable(RenderTier.NO_RT, false, true) && TierGate.reason(RenderTier.NO_RT, false, true) == null
                        && TierGate.selectable(RenderTier.NO_RT, false, false));
        for (RenderTier t : new RenderTier[]{RenderTier.LOW, RenderTier.MEDIUM, RenderTier.HIGH, RenderTier.CRAZY}) {
            check(t + " with ray query but not landed: 'in development' without -Diroh.dev, selectable with it",
                    TierGate.IN_DEVELOPMENT.equals(TierGate.reason(t, true, false)) && TierGate.reason(t, true, true) == null);
        }
        check("dev mode is -Diroh.dev=true", !TierGate.devMode() || "true".equals(System.getProperty("iroh.dev")));
        System.setProperty("iroh.dev", "true");
        check("devMode() reads the property", TierGate.devMode());
        System.clearProperty("iroh.dev");
        check("devMode() off without it", !TierGate.devMode());
    }

    static void buttonRule() throws IOException {
        for (RenderTier t : RenderTier.values()) {
            boolean adv = t.ordinal() >= RenderTier.NO_RT.ordinal();
            check(t + " -> " + (adv ? "Advanced Options" : "Shader Settings"),
                    t.advancedOptionsButton() == adv && t.buttonKey().equals(adv ? "iroh.shaders.advancedOptions" : "iroh.shaders.shaderSettings"));
        }
        String lang = Files.readString(Path.of("src/main/resources/assets/vulkanmod/lang/en_us.json"));
        boolean keys = true;
        for (RenderTier t : RenderTier.values()) keys &= lang.contains("\"" + t.labelKey() + "\"") && lang.contains("\"" + t.buttonKey() + "\"");
        for (String k : List.of("shaderSettings", "advancedOptions")) keys &= lang.contains("\"iroh.shaders." + k + "\": \"" + (k.equals("shaderSettings") ? "Shader Settings" : "Advanced Options") + "\"");
        check("every tier label key and both button labels exist in en_us.json with the owner's wording", keys);
        String screens = Files.readString(Path.of("src/main/java/dev/elemore/iroh/ui/TierScreens.java"));
        int sections = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([a-z]+)\"[,)]").matcher(screens.substring(screens.indexOf("ADVANCED_SECTIONS"), screens.indexOf("public static Screen shaderSettings")));
        boolean all = true;
        while (m.find()) { sections++; all &= lang.contains("\"iroh.advanced.section." + m.group(1) + "\""); }
        check("Advanced Options placeholder: " + sections + " section headings, all with lang text", sections == 12 && all);
        String opts = Files.readString(Path.of("src/main/java/net/vulkanmod/config/option/Options.java"));
        check("the Shaders tab shows the tier row and the context button (name follows the picked tier)",
                opts.contains("toOption(IrohOptions.RENDER_TIER)") && opts.contains("setNameSupplier(() -> Component.translatable(picked.get().buttonKey()))")
                        && opts.contains("new Option<?>[]{tier, tierButton}"));
    }

    /** Records every seam call and tracks which sides are on. */
    static final class Spy implements TierSwitch.Seams {
        final List<String> calls = new ArrayList<>();
        boolean packOn, rtOn, bothOn;

        public void pack(boolean on) { calls.add("pack:" + on); packOn = on; bothOn |= packOn && rtOn; }

        public String rt(boolean on, RenderTier tier) { calls.add("rt:" + on + ":" + tier); rtOn = on; bothOn |= packOn && rtOn; return null; }
    }

    static void hotSwap() throws IOException {
        int bad = 0, n = 0;
        for (RenderTier from : RenderTier.values()) {
            for (RenderTier to : RenderTier.values()) {
                Spy s = new Spy();
                s.packOn = from == RenderTier.GLSL;
                s.rtOn = from.rt();
                TierSwitch.apply(from, to, s);
                n++;
                List<String> want = new ArrayList<>();
                if (from != to) {
                    if (from.rt() && !to.rt()) want.add("rt:false:" + to);
                    if (from == RenderTier.GLSL && to != RenderTier.GLSL) want.add("pack:false");
                    if (to == RenderTier.GLSL) want.add("pack:true");
                    if (to.rt()) want.add("rt:true:" + to);
                }
                if (!s.calls.equals(want) || s.bothOn || s.packOn != (to == RenderTier.GLSL) || s.rtOn != to.rt()) {
                    bad++;
                    System.out.println("  swap " + from + " -> " + to + ": " + s.calls + " want " + want);
                }
            }
        }
        check("all " + n + " swaps call exactly the pack / RT seams needed, leaving side first, pack and RT never on together", bad == 0);
        Spy same = new Spy();
        TierSwitch.apply(RenderTier.HIGH, RenderTier.HIGH, same);
        check("same tier: no seam call", same.calls.isEmpty());
        Spy offGlsl = new Spy();
        TierSwitch.apply(RenderTier.OFF, RenderTier.NO_RT, offGlsl);
        check("OFF -> NO_RT touches neither the pack nor RT seam (NR-1's runtime follows the tier row itself: DeferredRuntime.tierChanged)", offGlsl.calls.isEmpty());
        TierSwitch.Seams restart = new TierSwitch.Seams() {
            public void pack(boolean on) { }
            public String rt(boolean on, RenderTier t) { return on ? "restart" : null; }
        };
        check("a seam note ('restart') comes back to the row", "restart".equals(TierSwitch.apply(RenderTier.OFF, RenderTier.LOW, restart))
                && TierSwitch.apply(RenderTier.LOW, RenderTier.OFF, restart) == null);

        // no swapchain, no chunk reload: the seam interface cannot express them, the switch code never names them,
        // and the game's seam implementation only calls the two existing runtime entry points
        String sw = strip(Files.readString(Path.of("src/main/java/dev/elemore/iroh/tier/TierSwitch.java")));
        boolean clean = true;
        try (Stream<Path> files = Files.list(Path.of("src/main/java/dev/elemore/iroh/tier"))) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String t = strip(Files.readString(p));
                for (String f : List.of("Swapchain", "allChanged", "reloadResourcePacks", "levelRenderer", "Minecraft", "setSectionDirty", "recreate"))
                    if (t.contains(f)) { clean = false; System.out.println("  " + p + " names " + f); }
            }
        }
        check("tier package never names the swapchain, allChanged, a resource reload or Minecraft", clean && sw.contains("interface Seams"));
        String opts = Files.readString(Path.of("src/main/java/dev/elemore/iroh/config/IrohOptions.java"));
        int g0 = opts.indexOf("GAME_SEAMS = new TierSwitch.Seams()"), g1 = opts.indexOf("};", g0);
        String seams = opts.substring(g0, g1);
        check("game seams = PackSelection.apply (the pack switches for config.renderTier + the selected pack) + RtFrameHooks.applyLook, nothing else",
                seams.contains("PackSelection.apply(config,") && seams.contains("RtFrameHooks.applyLook(on)") && !seams.contains("allChanged")
                        && !seams.contains("Swapchain") && !seams.contains("reload"));
        check("the tier row's applier runs TierSwitch.apply(from, v, GAME_SEAMS) and RtSwitch.tierChanged, nothing else",
                opts.contains("TierSwitch.apply(from, v, GAME_SEAMS)") && opts.contains("RtSwitch.tierChanged(v)") && !opts.contains("RENDER_TIER.reload"));
    }

    static String strip(String s) {
        return s.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
    }

    static final RtCapabilities RT = new RtCapabilities(true, true, true, false, false, 16L << 30);

    static void zeroAllocation() {
        // the real iroh-rt memory owner (RtGuardMemory, MemoryGuard owner "iroh-rt" with the MemoryShares ceiling)
        int[] guardCalls = {0};
        boolean allInert = true, none = true;
        for (RenderTier t : new RenderTier[]{RenderTier.OFF, RenderTier.GLSL, RenderTier.NO_RT}) {
            RtGuardMemory mem = new RtGuardMemory(RtGuardMemory.DEFAULT_CAP, b -> { guardCalls[0]++; return true; });
            int[] registrations = {0};
            RtSettings s = RtSettings.from(Map.of("iroh.dev", "true", "iroh.rt.tier", t.name())); // dev gate ON, capable device
            RtRuntime r = RtRuntime.create(s, RT, mem, RtMemoryModel.radvAssumed(), f -> registrations[0]++);
            allInert &= r == RtRuntime.INERT && !r.active() && registrations[0] == 0 && r.deviceExtensions().length == 0;
            r.feed().sectionBuilt(new SectionGeometry(0, 0, 0, 0, 0, 16, new int[]{1000, 0, 0}, new long[3], new float[0], 1));
            none &= mem.usedBytes() == 0 && r.frame(0, 0, 0) == 0;
        }
        check("below LOW (OFF, GLSL, NO_RT) the runtime is INERT even with the dev gate and a capable GPU: no feed, no device extensions", allInert);
        check("below LOW the iroh-rt owner is never asked for a byte (used 0, guard never consulted, no frame work)", none && guardCalls[0] == 0);
        check("the iroh-rt owner is MemoryShares.Owner.RT", RtMemory.OWNER.equals("iroh-rt") && MemoryShares.Owner.RT.absolute > 0);
        for (RenderTier t : new RenderTier[]{RenderTier.LOW, RenderTier.MEDIUM, RenderTier.HIGH, RenderTier.CRAZY}) {
            int[] reg = {0};
            RtRuntime r = RtRuntime.create(RtSettings.from(Map.of("iroh.dev", "true", "iroh.rt.tier", t.name())), RT,
                    new RtGuardMemory(RtGuardMemory.DEFAULT_CAP, b -> true), RtMemoryModel.radvAssumed(), f -> reg[0]++);
            check(t + " with the dev gate and a capable GPU: RT runtime active", r.active() && reg[0] == 1);
        }
        RtRuntime noGpu = RtRuntime.create(RtSettings.from(Map.of("iroh.dev", "true", "iroh.rt.tier", "HIGH")), RtCapabilities.NONE,
                new RtGuardMemory(RtGuardMemory.DEFAULT_CAP, b -> true), RtMemoryModel.radvAssumed(), f -> { });
        check("HIGH without ray query support stays INERT", noGpu == RtRuntime.INERT);
        RtRuntime noDev = RtRuntime.create(RtSettings.from(Map.of("iroh.rt.tier", "HIGH")), RT,
                new RtGuardMemory(RtGuardMemory.DEFAULT_CAP, b -> true), RtMemoryModel.radvAssumed(), f -> { });
        check("HIGH without a dev gate stays INERT (nothing ships RT yet)", noDev == RtRuntime.INERT);
    }

    static void rtSettings() {
        check("RtSettings default = OFF, gate off, RT inactive", RtSettings.DEFAULT.tier() == RenderTier.OFF && !RtSettings.DEFAULT.devGate() && !RtSettings.DEFAULT.active(RT));
        check("RtSettings: -Diroh.dev opens the RT gate like -Diroh.rt", RtSettings.from(Map.of("iroh.dev", "true", "iroh.rt.tier", "low")).active(RT)
                && RtSettings.from(Map.of("iroh.rt", "true", "iroh.rt.tier", "low")).active(RT));
        check("RtSettings: old dev flags still map (look RAY_TRACED + preset ultra -> HIGH)", RtSettings.from(Map.of("iroh.rt.look", "RAY_TRACED", "iroh.rt.preset", "ULTRA")).tier() == RenderTier.HIGH);
        check("RtSettings: tier property beats the old flags", RtSettings.from(Map.of("iroh.rt.tier", "LOW", "iroh.rt.look", "RAY_TRACED", "iroh.rt.preset", "max")).tier() == RenderTier.LOW);
        check("derived look/preset: CRAZY = RAY_TRACED + PATH_TRACED, NO_RT = NAVIDSON",
                RtSettings.from(Map.of("iroh.rt.tier", "CRAZY")).look() == RtLook.RAY_TRACED && RtSettings.from(Map.of("iroh.rt.tier", "CRAZY")).preset() == RtPreset.PATH_TRACED
                        && RtSettings.from(Map.of("iroh.rt.tier", "NO_RT")).look() == RtLook.NAVIDSON);
        String[] keep = {"iroh.rt", "iroh.rt.look", "iroh.rt.tier", "iroh.dev", "iroh.rt.preset"};
        Map<String, String> save = new HashMap<>();
        for (String k : keep) { if (System.getProperty(k) != null) save.put(k, System.getProperty(k)); System.clearProperty(k); }
        RtSwitch.resetForTest();
        check("iroh.json renderTier LOW alone does not request RT features (no dev gate)", (RtSwitch.configTier = "LOW") != null && !RtSwitch.requestedAtLaunch());
        RtSwitch.setConfigTier("LOW");
        System.setProperty("iroh.dev", "true");
        check("renderTier LOW + -Diroh.dev requests RT at launch", RtSwitch.requestedAtLaunch());
        check("the pack path stays off for an RT tier (rule 8 follows the tier)", RtSwitch.lookRayTraced());
        RtSwitch.tierChanged(RenderTier.GLSL);
        check("a runtime change to GLSL lifts rule 8; to HIGH sets it again", !RtSwitch.lookRayTraced() && RtSwitch.tier() == RenderTier.GLSL);
        RtSwitch.tierChanged(RenderTier.HIGH);
        check("tierChanged(HIGH): rule 8 on", RtSwitch.lookRayTraced());
        RtSwitch.resetForTest();
        RtSwitch.setConfigTier("NO_RT");
        check("renderTier NO_RT: never requests RT features, rule 8 off", !RtSwitch.requestedAtLaunch() && !RtSwitch.lookRayTraced());
        RtSwitch.resetForTest();
        for (String k : keep) System.clearProperty(k);
        save.forEach(System::setProperty);
    }

    /** LOD-SYNC3: UI-PACKS' pack selection follows RenderTier (the one setting). */
    static void packTier() throws IOException {
        net.vulkanmod.config.Config c = new net.vulkanmod.config.Config();
        c.renderTier = "GLSL";
        c.shaderPack = "Navidson";
        check("saved GLSL tier + a selected pack: the pack starts at launch", dev.elemore.iroh.shaderpack.ui.PackSelection.startupWanted(c));
        c.renderTier = "OFF";
        check("saved OFF tier + a selected pack: nothing starts", !dev.elemore.iroh.shaderpack.ui.PackSelection.startupWanted(c));
        dev.elemore.iroh.shaderpack.ui.PackSelection.select(c, "Navidson");
        check("picking a pack while Off switches the tier to GLSL", c.renderTier.equals("GLSL") && c.shadersEnabled);
        dev.elemore.iroh.shaderpack.ui.PackSelection.select(c, null);
        check("picking None while GLSL switches the tier to Off", c.renderTier.equals("OFF") && !c.shadersEnabled);
        c.renderTier = "";
        check("an unsaved tier reads as Off for the pack path", !dev.elemore.iroh.shaderpack.ui.PackSelection.startupWanted(c));
        String lvl = Files.readString(Path.of("src/main/java/dev/elemore/iroh/config/IrohOptions.java"));
        check("no RenderingLevel setting is left (TierMigration still reads the old renderingLevel key)",
                !lvl.contains("RENDERING_LEVEL") && !Files.exists(Path.of("src/main/java/dev/elemore/iroh/config/RenderingLevel.java")));
    }

    static void stackSize() {
        List<Integer> set = new ArrayList<>();
        String unset = StackSize.ensure(() -> null, set::add);
        check("not set by the user: 256 KiB, one log line", set.equals(List.of(256)) && unset.contains("256 KiB") && !unset.contains("\n"));
        set.clear();
        String user = StackSize.ensure(() -> 1024, set::add);
        check("set by the user (even smaller): left alone, one log line", set.isEmpty() && user.contains("1024 KiB"));
        set.clear();
        StackSize.ensure(() -> 32, set::add);
        check("a user value below 256 is still the user's", set.isEmpty());
        if (System.getProperty("org.lwjgl.system.stackSize") != null) {
            check("(real LWJGL check skipped: the property is set for this run)", true);
            return;
        }
        String line = StackSize.ensure();
        check("real LWJGL: Configuration.STACK_SIZE is 256 after ensure()", org.lwjgl.system.Configuration.STACK_SIZE.get() == 256 && line.contains("256 KiB"));
        // MemoryStack reads Configuration.STACK_SIZE once, in its static initialiser: ensure() ran before it, so the
        // first MemoryStack of this thread (the render thread in game) has the new size
        int size = org.lwjgl.system.MemoryStack.stackGet().getSize();
        check("the first MemoryStack on this thread is 256 KiB (" + size + " bytes)", size == 256 * 1024);
        check("a second ensure() leaves the value (now 'set')", StackSize.ensure().contains("left as is"));
        try {
            String fm = Files.readString(Path.of("src/main/resources/fabric.mod.json"));
            check("fabric.mod.json registers the preLaunch entrypoint (runs before Minecraft's classes load)",
                    fm.replaceAll("\\s+", "").contains("\"preLaunch\":[\"dev.elemore.iroh.boot.IrohPreLaunch\"]")
                            && net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint.class.isAssignableFrom(dev.elemore.iroh.boot.IrohPreLaunch.class));
        } catch (IOException e) {
            check("fabric.mod.json readable", false);
        }
    }

    static void sources() throws IOException {
        // the old selection is gone from the options registry and the Config
        String opts = Files.readString(Path.of("src/main/java/dev/elemore/iroh/config/IrohOptions.java"));
        String cfg = Files.readString(Path.of("src/main/java/net/vulkanmod/config/Config.java"));
        check("the Look row and Config.look are replaced by renderTier", !opts.contains("Opt<dev.elemore.iroh.rt.RtLook> LOOK") && !cfg.contains("public String look ")
                && cfg.contains("public String renderTier") && opts.contains("RENDER_TIER = enumOpt(\"renderTier\""));
        check("load migrates once and saves (migrateTier before the animation import, first run too)",
                opts.contains("boolean saveNow = migrateTier(root, log);") && opts.contains("migrateTier(null, log);") && opts.contains("RtSwitch.setConfigTier(config.renderTier)"));
    }
}
