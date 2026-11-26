package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimDecider;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimPlan;
import dev.elemore.iroh.anim.AnimRegistry;
import dev.elemore.iroh.anim.AnimRuntime;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.anim.AnimSettings;
import dev.elemore.iroh.anim.AnimState;
import dev.elemore.iroh.config.IrohOptions;
import dev.elemore.iroh.config.PackMigration;
import net.vulkanmod.config.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * FWA-1: the animation core without the game: decider table, registry and blacklist, section mask, the settings rows and
 * their defaults, the fwa.json import, the coexistence rule, and "LOD never reads AnimSectionMask".
 * ./gradlew animCoreTest ; last line "# animcore PASS n/n".
 */
public class AnimCoreTest {
    static int pass, total;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    static AnimState st(String id, AnimKind k, String... kv) { return AnimState.of(id, k, kv); }

    static List<AnimPlan> d(AnimState a, AnimState b) { return AnimDecider.decide(a, b, AnimSettings.defaults(), 100); }

    static AnimSettings with(java.util.function.Consumer<Config> f) {
        Config c = new Config();
        f.accept(c);
        return AnimSettings.of(c);
    }

    public static void main(String[] args) throws Exception {
        AnimSettings def = AnimSettings.defaults();
        // ---- defaults (plan section 6 + owner 2026-11-25: lantern and chain on) ----
        check(def.enabled() && def.distance() == 32 && def.permanentDistance() == 64 && def.speedPct() == 100, "defaults: on, one-shot radius 32, permanent radius 64, speed 100");
        check(def.lantern() && def.chain(), "defaults: lantern and chain swinging ON (owner decision)");
        check(def.redstone() && def.doors() && def.chest() && def.swingWeather() && def.swingIntensityPct() == 100 && def.easing().name().equals("DEFAULT"), "defaults: every other row on, intensity 100, easing DEFAULT");

        // ---- one-shot decider: every kind, trigger property both ways ----
        Object[][] oneShot = {
                {AnimKind.DOOR, "minecraft:oak_door", "open", "false", "true"},
                {AnimKind.TRAPDOOR, "minecraft:oak_trapdoor", "open", "true", "false"},
                {AnimKind.FENCE_GATE, "minecraft:oak_fence_gate", "open", "false", "true"},
                {AnimKind.LEVER, "minecraft:lever", "powered", "false", "true"},
                {AnimKind.BUTTON, "minecraft:stone_button", "powered", "true", "false"},
                {AnimKind.REPEATER, "minecraft:repeater", "delay", "1", "3"},
                {AnimKind.CAULDRON, "minecraft:water_cauldron", "level", "1", "2"},
                {AnimKind.COMPOSTER, "minecraft:composter", "level", "3", "4"},
                {AnimKind.DRIPLEAF, "minecraft:big_dripleaf", "tilt", "none", "partial"},
                {AnimKind.REDSTONE_DUST, "minecraft:redstone_wire", "power", "0", "15"},
                {AnimKind.BOOKSHELF, "minecraft:chiseled_bookshelf", "slot_2_occupied", "false", "true"},
                {AnimKind.CAMPFIRE, "minecraft:campfire", "lit", "true", "false"},
                {AnimKind.VAULT, "minecraft:vault", "vault_state", "inactive", "active"},
        };
        for (Object[] r : oneShot) {
            AnimKind k = (AnimKind) r[0];
            String id = (String) r[1], p = (String) r[2];
            AnimState a = st(id, k, p, (String) r[3], "facing", "north"), b = st(id, k, p, (String) r[4], "facing", "north");
            List<AnimPlan> plans = d(a, b);
            check(plans.size() == 1 && plans.get(0).type() == AnimPlan.Type.ONE_SHOT && plans.get(0).kind() == k, k + ": " + p + " change plans one animation");
            check(d(a, a).isEmpty(), k + ": no change, no animation");
            check(d(AnimState.AIR, b).isEmpty() && d(a, AnimState.AIR).isEmpty(), k + ": placing or breaking never animates (an open door that appears is just there)");
            check(d(st("minecraft:stone", AnimKind.NONE), b).isEmpty(), k + ": replacing another block never animates");
            AnimState other = st(id + "_x", k, p, (String) r[4]);
            check(d(a, other).isEmpty(), k + ": a different block of the same kind never animates");
            check(AnimDecider.decide(a, b, with(c -> c.animEnabled = false), 1).isEmpty(), k + ": master switch off -> nothing");
            check(AnimDecider.decide(a, b, def, 33.0 * 33.0).isEmpty() && AnimDecider.decide(a, b, def, 32.0 * 32.0).size() == 1, k + ": one-shot radius 32 is the cut");
        }
        // an unrelated property change is not a trigger
        check(d(st("minecraft:oak_door", AnimKind.DOOR, "open", "false", "hinge", "left"), st("minecraft:oak_door", AnimKind.DOOR, "open", "false", "hinge", "right")).isEmpty(), "door: hinge change alone is not a trigger");
        check(d(st("minecraft:oak_door", AnimKind.DOOR, "open", "false", "powered", "false"), st("minecraft:oak_door", AnimKind.DOOR, "open", "false", "powered", "true")).isEmpty(), "door: powered alone (no swing) is not a trigger");
        // per-kind switches
        AnimState da = st("minecraft:oak_door", AnimKind.DOOR, "open", "false"), db = st("minecraft:oak_door", AnimKind.DOOR, "open", "true");
        check(AnimDecider.decide(da, db, with(c -> c.animDoors = false), 1).isEmpty(), "doors switch off -> no door animation");
        AnimState ta = st("minecraft:lever", AnimKind.LEVER, "powered", "false"), tb = st("minecraft:lever", AnimKind.LEVER, "powered", "true");
        check(AnimDecider.decide(ta, tb, with(c -> c.animDoors = false), 1).size() == 1, "doors switch off leaves levers alone");
        // redstone
        AnimState ra = st("minecraft:iron_door", AnimKind.DOOR, "open", "false", "powered", "false"), rb = st("minecraft:iron_door", AnimKind.DOOR, "open", "true", "powered", "true");
        check(AnimDecider.decide(ra, rb, with(c -> c.animRedstone = false), 1).isEmpty() && AnimDecider.decide(ra, rb, def, 1).size() == 1, "animate redstone off skips redstone-driven doors only");
        AnimState pa = st("minecraft:iron_door", AnimKind.DOOR, "open", "false", "powered", "false"), pb = st("minecraft:iron_door", AnimKind.DOOR, "open", "true", "powered", "false");
        check(AnimDecider.decide(pa, pb, with(c -> c.animRedstone = false), 1).size() == 1, "animate redstone off keeps hand-opened doors");
        // speed
        check(Math.abs(AnimDecider.decide(da, db, with(c -> c.animSpeed = 200), 1).get(0).durationTicks() - 5) < 1e-9
                && Math.abs(AnimDecider.decide(da, db, with(c -> c.animSpeed = 50), 1).get(0).durationTicks() - 20) < 1e-9, "door lasts 10 ticks at 100%, 5 at 200%, 20 at 50%");
        check(Math.abs(d(ta, tb).get(0).durationTicks() - 5) < 1e-9, "lever lasts 5 ticks");
        // block entity kinds have no state-change plan
        check(d(st("minecraft:chest", AnimKind.CHEST, "type", "single"), st("minecraft:chest", AnimKind.CHEST, "type", "left")).isEmpty(), "chest: lid is a renderer hook (FWA-5), no plan");

        // ---- permanent kinds ----
        AnimState lOff = st("minecraft:lantern", AnimKind.LANTERN, "hanging", "false"), lOn = st("minecraft:lantern", AnimKind.LANTERN, "hanging", "true");
        check(d(AnimState.AIR, lOn).size() == 1 && d(AnimState.AIR, lOn).get(0).type() == AnimPlan.Type.PERMANENT_START, "hanging lantern placed -> permanent start");
        check(d(AnimState.AIR, lOff).isEmpty(), "standing lantern placed -> nothing");
        check(d(lOn, AnimState.AIR).size() == 1 && d(lOn, AnimState.AIR).get(0).type() == AnimPlan.Type.PERMANENT_STOP, "hanging lantern broken -> permanent stop");
        check(d(lOn, lOn).isEmpty(), "unchanged lantern -> nothing");
        List<AnimPlan> sw = d(lOn, st("minecraft:stone", AnimKind.NONE));
        check(sw.size() == 1 && sw.get(0).type() == AnimPlan.Type.PERMANENT_STOP, "lantern replaced by stone -> stop");
        check(AnimDecider.decide(AnimState.AIR, lOn, with(c -> c.animLantern = false), 1).isEmpty(), "lantern switch off -> never starts");
        check(AnimDecider.decide(lOn, AnimState.AIR, with(c -> c.animLantern = false), 1).size() == 1, "...but a stop is always emitted (clean-up)");
        check(AnimDecider.decide(AnimState.AIR, lOn, def, 65.0 * 65.0).isEmpty() && AnimDecider.decide(AnimState.AIR, lOn, def, 64.0 * 64.0).size() == 1, "permanent radius 64 is the cut");
        AnimState cUp = st("minecraft:chain", AnimKind.CHAIN, "axis", "y"), cSide = st("minecraft:chain", AnimKind.CHAIN, "axis", "x");
        check(d(AnimState.AIR, cUp).size() == 1 && d(AnimState.AIR, cSide).isEmpty(), "chain: only the vertical one swings");
        check(d(st("minecraft:jukebox", AnimKind.JUKEBOX, "has_record", "false"), st("minecraft:jukebox", AnimKind.JUKEBOX, "has_record", "true")).get(0).type() == AnimPlan.Type.PERMANENT_START, "jukebox record inserted -> start");
        check(d(st("minecraft:lectern", AnimKind.LECTERN, "has_book", "true"), st("minecraft:lectern", AnimKind.LECTERN, "has_book", "false")).get(0).type() == AnimPlan.Type.PERMANENT_STOP, "lectern book taken -> stop");
        check(d(AnimState.AIR, st("minecraft:bell", AnimKind.BELL, "attachment", "floor")).size() == 1, "bell placed -> start");
        check(d(st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "false"), st("minecraft:end_portal_frame", AnimKind.END_FRAME, "eye", "true")).size() == 1, "end frame eye -> start");

        // ---- registry: classes and blacklist ----
        check(AnimRegistry.classify("mymod:door", List.of("MyDoor", "DoorBlock", "Block")) == AnimKind.DOOR, "modded door classified by its DoorBlock ancestor");
        check(AnimRegistry.classify("minecraft:stone_button", List.of("ButtonBlock", "FaceAttachedHorizontalDirectionalBlock", "Block")) == AnimKind.BUTTON, "button");
        check(AnimRegistry.classify("hardcore_torches:lit_lantern", List.of("HardcoreLanternBlock", "Block")) == AnimKind.LANTERN, "lantern subclasses by name suffix");
        check(AnimRegistry.classify("minecraft:stone", List.of("Block")) == AnimKind.NONE, "plain block -> NONE");
        check(AnimRegistry.classify("create:copper_door", List.of("DoorBlock")) == AnimKind.NONE, "default blacklist: block id");
        check(AnimRegistry.classify("framedblocks:framed_door", List.of("DoorBlock")) == AnimKind.NONE, "default blacklist: whole mod");
        check(AnimRegistry.classify("minecraft:oak_door", List.of("DoorBlock")) == AnimKind.DOOR, "blacklist does not catch vanilla");
        AnimRegistry.setBlacklist(java.util.Set.of("minecraft"), java.util.Set.of());
        check(AnimRegistry.classify("minecraft:oak_door", List.of("DoorBlock")) == AnimKind.NONE, "custom blacklist replaces the defaults");
        AnimRegistry.resetBlacklist();

        // ---- section mask ----
        check(AnimSectionMask.isEmpty() && AnimSectionMask.bitsFor(0, 0, 0) == null, "mask starts empty: the mesher gets null");
        check(AnimSectionMask.hide(5, 70, -3) && !AnimSectionMask.hide(5, 70, -3), "hide reports only the first change");
        long[] bits = AnimSectionMask.bitsFor(0, 64, -16);
        check(bits != null && AnimSectionMask.test(bits, 5, 70, -3) && !AnimSectionMask.test(bits, 6, 70, -3), "lookup per section: only the hidden position tests true");
        check(AnimSectionMask.bitsFor(16, 64, -16) == null && AnimSectionMask.bitsFor(0, 80, -16) == null, "neighbour sections have no entry (one lookup, no per-block work)");
        check(AnimSectionMask.contains(5, 70, -3) && !AnimSectionMask.contains(5, 71, -3), "contains()");
        AnimSectionMask.hide(-1, 0, -1);
        check(AnimSectionMask.contains(-1, 0, -1) && AnimSectionMask.bitsFor(-16, 0, -16) != null, "negative coordinates map to their own section");
        check(AnimSectionMask.show(5, 70, -3) && !AnimSectionMask.show(5, 70, -3) && AnimSectionMask.bitsFor(0, 64, -16) == null, "show removes the position and an emptied section's entry");
        AnimSectionMask.show(-1, 0, -1);
        check(AnimSectionMask.isEmpty(), "mask empty again after every position is shown");

        // ---- coexistence and inert-until-renderer ----
        check(!AnimRuntime.decideActive(true, true, true), "mod fwa loaded -> Iroh animations off");
        check(AnimRuntime.decideActive(true, true, false) && !AnimRuntime.decideActive(false, true, false) && !AnimRuntime.decideActive(true, false, false), "active needs master switch and a renderer");
        check(!AnimRuntime.active(), "no renderer installed -> inactive (the hooks return at the first line)");

        // ---- settings rows ----
        List<IrohOptions.Opt<?>> rows = IrohOptions.inCategory(IrohOptions.Category.ANIMATIONS);
        check(rows.size() == 29, "Animations tab has 29 rows (got " + rows.size() + ")");
        String[] ids = {"animEnabled", "animDistance", "animPermanentDistance", "animSpeed", "animRedstone", "animDoors", "animTrapdoors", "animFenceGates", "animLevers",
                "animButtons", "animRepeaters", "animCauldron", "animComposter", "animDripleaf", "animRedstoneDust", "animBookshelf", "animCampfire", "animVault", "animChest",
                "animShulker", "animJukebox", "animLectern", "animBell", "animEndFrame", "animLantern", "animChain", "animSwingIntensity", "animSwingWeather", "animEasing"};
        boolean all = true;
        for (String id : ids) if (IrohOptions.byId(id) == null || IrohOptions.byId(id).category != IrohOptions.Category.ANIMATIONS) { all = false; System.out.println("  missing " + id); }
        check(all, "every row of FWA-PLAN section 6 is registered");
        check(IrohOptions.ANIM_LANTERN.defaultValue && IrohOptions.ANIM_CHAIN.defaultValue && IrohOptions.ANIM_DISTANCE.defaultValue == 32 && IrohOptions.ANIM_PERMANENT_DISTANCE.defaultValue == 64, "option defaults: lantern/chain on, 32 / 64");

        // ---- first run: nothing from fwa.json -> defaults; with fwa.json -> imported once ----
        Path a = Files.createTempDirectory("iroh-anim-a");
        Config ca = new Config();
        IrohOptions.load(ca, a);
        check(ca.animLantern && ca.animChain && ca.animDistance == 32 && ca.animPermanentDistance == 64, "first run without fwa.json: shipped defaults");
        String saved = Files.readString(a.resolve("iroh.json"));
        check(saved.contains("\"animLantern\": true") && saved.contains("\"animDistance\": 32"), "animation rows are written to iroh.json");

        Path b = Files.createTempDirectory("iroh-anim-b");
        Files.writeString(b.resolve("fwa.json"), "{\"animation_render_distance\":\"96\",\"infinite_animation_render_distance\":\"256\",\"lantern_state\":\"false\",\"chain_state\":\"true\"}");
        Config cb = new Config();
        List<String> log = IrohOptions.load(cb, b);
        check(cb.animDistance == 96 && cb.animPermanentDistance == 128 && cb.animLantern && cb.animChain, "fwa.json imported on first run (distances clamped to 8..128; lantern_state/chain_state NOT imported: both stay on, owner 2026-11-25)");
        log.forEach(l -> System.out.println("  log: " + l));

        Path c = Files.createTempDirectory("iroh-anim-c");
        Files.writeString(c.resolve("iroh.json"), "{\"advCulling\": 2}");
        Files.writeString(c.resolve("fwa.json"), "{\"animation_render_distance\":\"32\",\"infinite_animation_render_distance\":\"64\",\"lantern_state\":\"false\",\"chain_state\":\"false\"}");
        Config cc = new Config();
        IrohOptions.load(cc, c);
        check(cc.animDistance == 32 && cc.animPermanentDistance == 64 && cc.animLantern && cc.animChain, "existing iroh.json without animation keys: fwa.json radii imported; the pack's lantern/chain false does not turn swinging off");
        Files.writeString(c.resolve("fwa.json"), "{\"lantern_state\":\"true\",\"animation_render_distance\":\"50\"}");
        Config cc2 = new Config();
        IrohOptions.load(cc2, c);
        check(cc2.animLantern && cc2.animDistance == 32, "import happens once: a later fwa.json change is ignored");

        Path e = Files.createTempDirectory("iroh-anim-e");
        Files.writeString(e.resolve("iroh.json"), "{\"animLantern\": true, \"animDistance\": 40}");
        Files.writeString(e.resolve("fwa.json"), "{\"lantern_state\":\"false\",\"animation_render_distance\":\"90\"}");
        Config ce = new Config();
        IrohOptions.load(ce, e);
        check(ce.animLantern && ce.animDistance == 40, "iroh.json that already has animation keys is never overridden by fwa.json");
        Path g = Files.createTempDirectory("iroh-anim-g");
        Files.writeString(g.resolve("fwa.json"), "not json");
        Config cg = new Config();
        IrohOptions.load(cg, g);
        check(cg.animLantern && cg.animDistance == 32, "garbage fwa.json is ignored");
        IrohOptions.load(new Config(), Files.createTempDirectory("iroh-anim-reset"));

        // ---- LOD never reads AnimSectionMask (FWA-PLAN 4.5): only the anim package, the section mesher and this test may name it ----
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> w = Files.walk(Path.of("src/main/java"))) {
            for (Path f : (Iterable<Path>) w.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String ps = f.toString().replace('\\', '/');
                if (ps.contains("/dev/elemore/iroh/anim/") || ps.endsWith("/build/task/BuildTask.java")) continue;
                if (Files.readString(f).contains("AnimSectionMask")) offenders.add(ps);
            }
        } catch (IOException x) { offenders.add(x.toString()); }
        check(offenders.isEmpty(), "AnimSectionMask is referenced only by the anim package and BuildTask" + (offenders.isEmpty() ? "" : " " + offenders));
        boolean lodHits = false;
        try (Stream<Path> w = Files.walk(Path.of("src/main/java"))) {
            for (Path f : (Iterable<Path>) w.filter(p -> p.toString().toLowerCase().matches(".*/(lod|distant|vista)[^/]*(/.*)?\\.java"))::iterator)
                if (Files.readString(f).contains("AnimSectionMask")) lodHits = true;
        }
        check(!lodHits, "no LOD / distant-terrain source names AnimSectionMask");

        System.out.println("# animcore " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total);
        if (pass != total) System.exit(1);
    }
}
