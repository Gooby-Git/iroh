package dev.elemore.iroh.animtest;

import dev.elemore.iroh.anim.AnimCompat;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimRegistry;
import dev.elemore.iroh.anim.ber.BerGate;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

/**
 * FWA-8: default blacklist, class-first / name-second classification of modded blocks, the two pack-mod decisions
 * (enhancedblockentities, immersive winds) and, when the pack's jars are on this machine, the bytecode facts those
 * decisions rest on. Headless, read-only. ./gradlew animCompatTest ; last line "# animcompat PASS n/n".
 */
public class AnimCompatTest {
    static int pass, total, skipped;

    static void check(boolean ok, String what) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    static Set<String> p(String... s) { return Set.of(s); }

    static final Set<String> DOOR = p("facing", "half", "hinge", "open", "powered");
    static final Set<String> TRAP = p("facing", "half", "open", "powered", "waterlogged");
    static final Set<String> GATE = p("facing", "in_wall", "open", "powered");

    static AnimKind k(String id, Set<String> props, String... vanillaChain) {
        return AnimRegistry.classify(id, List.of(vanillaChain), props);
    }

    public static void main(String[] args) throws Exception {
        AnimRegistry.resetBlacklist();

        // ---- default blacklist ----
        for (String id : new String[]{"create:andesite_door", "tfmg:steel_door", "dawnoftimebuilder:paper_door", "northstar:iron_space_door"})
            check(AnimRegistry.isBlacklisted(id) && k(id, DOOR, "DoorBlock", "Block") == AnimKind.NONE, "blacklisted block id stays static: " + id);
        for (String id : new String[]{"framedblocks:framed_door", "copycats:copycat_door", "create_connected:x", "domum_ornamentum:door", "malisisdoorsreborn:d"})
            check(AnimRegistry.isBlacklisted(id), "blacklisted mod: " + id);
        check(!AnimRegistry.isBlacklisted("minecraft:oak_door") && !AnimRegistry.isBlacklisted("supplementaries:gold_door"), "vanilla and pack doors are not blacklisted");
        check(k("framedblocks:framed_lantern", p("hanging"), "LanternBlock") == AnimKind.NONE, "blacklist beats the class pass for lanterns too");
        check(k("create:copper_door", DOOR) == AnimKind.NONE, "blacklist beats the name pass");

        // ---- class first: the modded blocks the pack scan found (vanilla ancestors only, as AnimRegistry.kindOf builds the chain) ----
        check(k("farmersdelight:rope_fence_gate", GATE, "FenceGateBlock", "Block") == AnimKind.FENCE_GATE, "farmersdelight RopeFenceGateBlock -> FENCE_GATE");
        check(k("supplementaries:gold_door", DOOR, "DoorBlock", "Block") == AnimKind.DOOR, "supplementaries GoldDoorBlock -> DOOR");
        check(k("supplementaries:netherite_trapdoor", TRAP, "TrapDoorBlock", "Block") == AnimKind.TRAPDOOR, "supplementaries NetheriteTrapdoorBlock -> TRAPDOOR");
        check(k("supplementaries:iron_gate", GATE, "FenceGateBlock", "Block") == AnimKind.FENCE_GATE, "supplementaries IronGateBlock -> FENCE_GATE");
        check(k("mythrais:wrought_iron_short_gate", GATE, "FenceGateBlock", "Block") == AnimKind.FENCE_GATE, "mythrais WroughtIronShortGateBlock -> FENCE_GATE");
        check(k("frogi_lib:spruce_trapdoor_open", TRAP, "TrapDoorBlock", "Block") == AnimKind.TRAPDOOR, "frogi-lib SpruceTrapdoorOpen -> TRAPDOOR");
        check(k("enderscape:bulb_lantern", p("hanging", "waterlogged"), "LanternBlock", "Block") == AnimKind.LANTERN, "enderscape BulbLanternBlock -> LANTERN");
        check(k("thinner_air:safety_lantern", p("hanging"), "LanternBlock", "Block") == AnimKind.LANTERN, "thinner_air SafetyLanternBlock -> LANTERN");
        check(k("loot_n_explore:frozen_chain", p("axis"), "ChainBlock", "Block") == AnimKind.CHAIN, "loot_n_explore FrozenChainBlock -> CHAIN");
        check(k("lootr:lootr_chest", p("facing", "type"), "ChestBlock", "Block") == AnimKind.CHEST, "lootr LootrChestBlock -> CHEST");
        check(k("lootr:lootr_shulker", p("facing"), "ShulkerBoxBlock", "Block") == AnimKind.SHULKER, "lootr LootrShulkerBlock -> SHULKER");
        check(k("nether_descent:campfire", p("lit"), "CampfireBlock", "Block") == AnimKind.CAMPFIRE, "NetherDescentCampfireBlock -> CAMPFIRE");
        check(k("friendsandfoes:copper_button", p("powered"), "ButtonBlock", "Block") == AnimKind.BUTTON, "friendsandfoes CopperButtonBlock -> BUTTON");

        // ---- name second: only when no vanilla ancestor, and only with the state properties the animation needs ----
        check(k("mymod:glass_door", DOOR, "Block") == AnimKind.DOOR, "name pass: *_door with door properties -> DOOR");
        check(k("mymod:hatch_trapdoor", TRAP, "Block") == AnimKind.TRAPDOOR, "name pass: *trapdoor with trapdoor properties -> TRAPDOOR");
        check(k("mymod:iron_gate", GATE, "Block") == AnimKind.FENCE_GATE, "name pass: *_gate with in_wall + open -> FENCE_GATE");
        check(k("mymod:brass_lantern", p("hanging"), "Block") == AnimKind.LANTERN, "name pass: *lantern with hanging -> LANTERN");
        check(k("mymod:rusty_chain", p("axis"), "Block") == AnimKind.CHAIN, "name pass: *_chain with axis -> CHAIN");
        check(k("mymod:glass_door", p("facing"), "Block") == AnimKind.NONE, "name pass: a *_door without door properties stays static");
        check(k("citadels:gate_wall", p("facing"), "Block") == AnimKind.NONE, "name pass: gate_wall is not a *_gate");
        check(k("mymod:stained_lantern_glass", p("lit"), "Block") == AnimKind.NONE, "name pass: lantern in the middle of a name without hanging stays static");
        check(k("mymod:chain_link_fence", p("axis"), "Block") == AnimKind.NONE, "name pass: chain_link_fence is not a chain");
        check(k("mymod:plain", p(), "Block") == AnimKind.NONE, "plain block -> NONE");
        // class pass wins over the name: a modded door class with a gate-ish name
        check(k("mymod:garden_gate", DOOR, "DoorBlock", "Block") == AnimKind.DOOR, "class pass wins over the name pass");
        // legacy two-argument form unchanged
        check(AnimRegistry.classify("mymod:glass_door", List.of("Block")) == AnimKind.NONE, "two-argument classify has no name pass");

        // ---- enhancedblockentities: which hooks it bypasses ----
        check(!AnimCompat.ebeBypasses(AnimKind.CHEST), "ebe: chest lid openness still comes through ChestLidController -> hook works with it");
        check(AnimCompat.ebeBypasses(AnimKind.SHULKER) && AnimCompat.ebeBypasses(AnimKind.BELL), "ebe: shulker and bell are drawn by its own override -> hooks skipped");
        check(!AnimCompat.ebeBypasses(AnimKind.LECTERN) && !AnimCompat.ebeBypasses(AnimKind.DOOR), "ebe: lectern and block-state kinds are not touched");
        check(BerGate.decide(true, true, false, true, AnimCompat.ebeBypasses(AnimKind.CHEST)), "gate: chest easing active with enhancedblockentities loaded");
        check(!BerGate.decide(true, true, false, true, AnimCompat.ebeBypasses(AnimKind.SHULKER)), "gate: shulker bob skipped with enhancedblockentities loaded");

        // ---- immersive winds swaying lanterns (a second renderer for vanilla lanterns) ----
        check(AnimCompat.swayingLanternsOn("{ \"enableSwayingLanterns\": true }"), "immersive winds config: swaying lanterns on");
        check(!AnimCompat.swayingLanternsOn("{\n  \"enableSwayingLanterns\": false,\n  \"enableSwayingGrass\": true\n}"), "immersive winds config: swaying lanterns off (the pack's setting)");
        check(!AnimCompat.swayingLanternsOn(""), "immersive winds config: empty -> off");
        check(AnimCompat.yieldLantern(true, true) && !AnimCompat.yieldLantern(true, false) && !AnimCompat.yieldLantern(false, true),
                "lantern animation yields only when immersive winds is loaded AND its swaying lanterns are on");

        // ---- bytecode facts, when the pack's jars are present ----
        Path mods = Path.of(System.getProperty("user.home"), ".local/share/atlauncher/instances/Vulkan/mods");
        Path ebe = mods.resolve("enhancedblockentities-0.10.2+1.21.jar"), lootr = mods.resolve("lootr-fabric-1.21.1-1.11.38.124.jar");
        if (Files.isRegularFile(ebe)) {
            Set<String> chest = utf8(ebe, "foundationgames/enhancedblockentities/client/render/entity/ChestBlockEntityRendererOverride.class");
            check(chest.contains("method_11274") && !chest.contains("net/minecraft/class_5560"),
                    "bytecode: ebe chest override reads LidBlockEntity.getOpenNess (method_11274), never a lid controller of its own");
            Set<String> shulker = utf8(ebe, "foundationgames/enhancedblockentities/client/render/entity/ShulkerBoxBlockEntityRendererOverride.class");
            check(shulker.contains("method_11312") && !shulker.contains("net/minecraft/class_5560"), "bytecode: ebe shulker override computes the lid itself from getProgress (method_11312): the renderer-side bob never runs");
            Set<String> bell = utf8(ebe, "foundationgames/enhancedblockentities/client/render/entity/BellBlockEntityRendererOverride.class");
            check(bell.contains("field_17095") && bell.contains("method_15374"), "bytecode: ebe bell override swings from the block entity ticks with its own Mth.sin");
            Set<String> disp = utf8(ebe, "foundationgames/enhancedblockentities/mixin/BlockEntityRenderDispatcherMixin.class");
            check(disp.contains("cancel"), "bytecode: ebe cancels BlockEntityRenderDispatcher.render for baked entities (before any renderer hook)");
        } else skip("enhancedblockentities jar not present");
        if (Files.isRegularFile(lootr)) {
            Set<String> lc = utf8(lootr, "noobanidus/mods/lootr/common/block/entity/LootrChestBlockEntity.class");
            check(lc.contains("net/minecraft/class_5560") && lc.contains("method_11274"), "bytecode: lootr chest keeps a vanilla ChestLidController behind getOpenNess -> chest easing applies");
            Set<String> ls = utf8(lootr, "noobanidus/mods/lootr/fabric/client/block/LootrShulkerBlockRenderer.class");
            check(ls.contains("getProgress"), "bytecode: lootr shulker has its own renderer (no bob from Iroh; documented, harmless)");
        } else skip("lootr jar not present");

        System.out.println("# animcompat " + (pass == total ? "PASS " : "FAIL ") + pass + "/" + total + (skipped > 0 ? " (" + skipped + " jar groups skipped)" : ""));
        if (pass != total) System.exit(1);
    }

    static void skip(String why) { skipped++; System.out.println("skip " + why); }

    /** Utf8 constants of one class entry of a jar (minimal constant-pool walk). */
    static Set<String> utf8(Path jar, String entry) throws Exception {
        Set<String> out = new HashSet<>();
        try (ZipFile z = new ZipFile(jar.toFile())) {
            var e = z.getEntry(entry);
            if (e == null) return out;
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(z.getInputStream(e).readAllBytes()));
            in.readInt(); in.readUnsignedShort(); in.readUnsignedShort();
            int n = in.readUnsignedShort();
            for (int i = 1; i < n; i++) {
                int t = in.readUnsignedByte();
                switch (t) {
                    case 1 -> out.add(new String(in.readNBytes(in.readUnsignedShort()), StandardCharsets.UTF_8));
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                    case 5, 6 -> { in.skipBytes(8); i++; }
                    case 7, 8, 16, 19, 20 -> in.skipBytes(2);
                    case 15 -> in.skipBytes(3);
                    default -> { return out; }
                }
            }
        }
        return out;
    }
}
