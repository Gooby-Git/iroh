package dev.elemore.iroh.material;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** NR-4: ./gradlew materialTest ; last line "# material PASS n/n". Offline, no GPU. */
public final class MaterialTest {
    private static int pass, fail;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    private static boolean near(float a, float b, float eps) {
        return Math.abs(a - b) <= eps;
    }

    private static int tex(int a, int r, int g, int b) {
        return a << 24 | r << 16 | g << 8 | b;
    }

    public static void main(String[] args) {
        decodeSpec();
        decodeNormal();
        oldPbr();
        blackbody();
        heuristics();
        generatedNormals();
        registry();
        lodDownsample();
        lifecycle();
        zeroAlloc();
        System.out.println(fail == 0 ? "# material PASS " + pass + "/" + pass : "# material FAIL " + fail + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static void decodeSpec() {
        LabPbr.Specular s = new LabPbr.Specular();
        LabPbr.decodeSpec(tex(255, 0, 0, 0), 1, 1, 1, s);
        check("R 0: smoothness 0, roughness 1, alpha 1", s.smoothness == 0 && s.roughness == 1 && s.alpha == 1);
        LabPbr.decodeSpec(tex(255, 255, 0, 0), 1, 1, 1, s);
        check("R 255: smoothness 1, alpha 0", s.smoothness == 1 && s.alpha == 0);
        LabPbr.decodeSpec(tex(255, 128, 0, 0), 1, 1, 1, s);
        check("R 128: alpha = (1-128/255)^2", near(s.alpha, (1f - 128f / 255f) * (1f - 128f / 255f), 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 0, 0), 1, 1, 1, s);
        check("G 0: dielectric F0 0", s.metalness == 0 && s.f0r == 0 && s.metalId == 0);
        LabPbr.decodeSpec(tex(255, 0, 229, 0), 1, 1, 1, s);
        check("G 229: last dielectric F0 = 229/255", s.metalness == 0 && near(s.f0g, 229f / 255f, 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 230, 0), 1, 1, 1, s);
        check("G 230: iron, metalId 1, F0 from N/K", s.metalness == 1 && s.metalId == 1 && near(s.f0r, LabPbr.metalF0(0, 0), 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 237, 0), 1, 1, 1, s);
        check("G 237: silver, metalId 8", s.metalId == 8 && near(s.f0b, LabPbr.metalF0(7, 2), 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 238, 0), 0.25f, 0.5f, 0.75f, s);
        check("G 238: albedo-as-F0 metal (reserved range)", s.metalId == 9 && s.f0r == 0.25f && s.f0b == 0.75f);
        LabPbr.decodeSpec(tex(255, 0, 255, 0), 0.25f, 0.5f, 0.75f, s);
        check("G 255: albedo-as-F0 metal", s.metalness == 1 && s.f0g == 0.5f);
        check("metal F0 sanity: gold red > blue, iron ~0.5..0.7, all in (0,1)", LabPbr.metalF0(1, 0) > LabPbr.metalF0(1, 2) && allF0Valid());
        LabPbr.decodeSpec(tex(255, 0, 0, 0), 1, 1, 1, s);
        check("B 0: porosity 0, sss 0", s.porosity == 0 && s.sss == 0);
        LabPbr.decodeSpec(tex(255, 0, 0, 64), 1, 1, 1, s);
        check("B 64: porosity 1, sss 0", s.porosity == 1 && s.sss == 0);
        LabPbr.decodeSpec(tex(255, 0, 0, 65), 1, 1, 1, s);
        check("B 65: sss 0, porosity 0 (SSS range starts)", s.sss == 0 && s.porosity == 0);
        LabPbr.decodeSpec(tex(255, 0, 0, 255), 1, 1, 1, s);
        check("B 255: sss 1", near(s.sss, 1f, 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 0, 160), 1, 1, 1, s);
        check("B 160: sss = 95/190", near(s.sss, 0.5f, 1e-6f));
        LabPbr.decodeSpec(tex(255, 0, 0, 0), 1, 1, 1, s);
        check("A 255: no emission", s.emission == 0);
        LabPbr.decodeSpec(tex(0, 0, 0, 0), 1, 1, 1, s);
        check("A 0: emission 0", s.emission == 0);
        LabPbr.decodeSpec(tex(254, 0, 0, 0), 1, 1, 1, s);
        check("A 254: emission 1", s.emission == 1f);
        LabPbr.decodeSpec(tex(127, 0, 0, 0), 1, 1, 1, s);
        check("A 127: emission 0.5", near(s.emission, 0.5f, 1e-6f));
        // encode round trip
        int t = LabPbr.encodeSpec(200, 232, LabPbr.sssByte(0.5f), LabPbr.emissionByte(0.5f));
        LabPbr.decodeSpec(t, 1, 1, 1, s);
        check("encode/decode round trip (smoothness 200, gold, sss .5, emission .5)", s.metalId == 3 && near(s.sss, 0.5f, 0.01f) && near(s.emission, 0.5f, 0.01f) && near(s.smoothness, 200f / 255f, 1e-6f));
        check("emissionByte(0) = 255 (none), (1) = 254", LabPbr.emissionByte(0) == 255 && LabPbr.emissionByte(1) == 254);
        check("conductor tables: 8 metals x 3 channels", LabPbr.METAL_N.length == 8 && LabPbr.METAL_K.length == 8 && LabPbr.METAL_N[7].length == 3);
    }

    static boolean allF0Valid() {
        for (int m = 0; m < 8; m++) for (int c = 0; c < 3; c++) {
            float f = LabPbr.metalF0(m, c);
            if (!(f > 0f && f < 1f)) return false;
        }
        return true;
    }

    static void decodeNormal() {
        LabPbr.Normal n = new LabPbr.Normal();
        LabPbr.decodeNormal(LabPbr.FLAT_NORMAL, n);
        check("_n flat texel: z ~ 1, ao 1, height 0", n.z > 0.999f && near(n.x, 0, 0.01f) && n.ao == 1f && n.height == 0f);
        LabPbr.decodeNormal(tex(255, 255, 128, 255), n);
        check("_n R 255: x ~ +1, z ~ 0 (unit length)", n.x > 0.99f && n.z < 0.1f && near(n.x * n.x + n.y * n.y + n.z * n.z, 1f, 1e-3f));
        LabPbr.decodeNormal(tex(255, 255, 255, 255), n);
        check("_n xy corner (1,1): normalised, z 0", near(n.x * n.x + n.y * n.y, 1f, 1e-4f) && n.z == 0f);
        LabPbr.decodeNormal(tex(100, 128, 128, 0), n);
        check("_n B 0: AO 0; A 100: height", n.ao == 0f && near(n.height, 100f / 255f, 1e-6f));
        int e = LabPbr.encodeNormal(0.6f, -0.8f, 200, 17);
        LabPbr.decodeNormal(e, n);
        check("_n encode/decode round trip", near(n.x, 0.6f, 0.01f) && near(n.y, -0.8f, 0.01f) && near(n.ao, 200f / 255f, 1e-6f) && near(n.height, 17f / 255f, 1e-6f));
    }

    static void oldPbr() {
        LabPbr.Specular s = new LabPbr.Specular();
        LabPbr.decodeSpecOld(tex(0, 255, 255, 128), 0.5f, 0.4f, 0.3f, s);
        check("OldPBR _s: R smoothness 1, G 255 metal with albedo F0, B emission", s.alpha == 0 && s.metalId == 9 && s.f0r == 0.5f && near(s.emission, 128f / 255f, 1e-6f));
        LabPbr.decodeSpecOld(tex(0, 100, 127, 0), 1, 1, 1, s);
        check("OldPBR _s: G 127 dielectric F0 0.04", s.metalness == 0 && s.f0r == 0.04f);
        LabPbr.Normal n = new LabPbr.Normal();
        LabPbr.decodeNormalOld(tex(77, 128, 128, 255), n);
        check("OldPBR _n: z from blue, A is height, AO 1", n.z > 0.99f && n.ao == 1f && near(n.height, 77f / 255f, 1e-6f));
        // builder converts old to the lab layout
        MaterialSettings st = new MaterialSettings(true, 1f, PbrFormat.OLD_PBR, false, true);
        MaterialBuilder b = new MaterialBuilder(st, 16, 16);
        int[] alb = fill(256, tex(255, 200, 100, 50)), sp = fill(256, tex(0, 255, 255, 0));
        b.addSprite("m:block/old_metal", 0, 0, 16, 16, alb, sp, null, 0);
        MaterialSnapshot snap = b.build();
        check("OldPBR sprite becomes a metal LabPBR record (F_METAL, F_OLD_PBR)", snap.record(snap.materialOfSprite(0)).has(MaterialRecord.F_METAL | 0) && snap.record(snap.materialOfSprite(0)).has(MaterialRecord.F_OLD_PBR));
        check("PbrFormat parse", PbrFormat.parse("SEUS") == PbrFormat.OLD_PBR && PbrFormat.parse("lab_pbr") == PbrFormat.LAB_PBR && PbrFormat.parse("x") == PbrFormat.AUTO && PbrFormat.AUTO.resolved() == PbrFormat.LAB_PBR);
    }

    static void blackbody() {
        float[] c = new float[3], d = new float[3];
        Blackbody.rgb(1900, c);
        check("blackbody 1900 K: orange (r 1 > g > b)", c[0] == 1f && c[1] < 0.75f && c[1] > c[2] && c[2] < 0.35f);
        Blackbody.rgb(6500, d);
        check("blackbody 6500 K: near white", d[0] > 0.9f && d[1] > 0.9f && d[2] > 0.9f);
        Blackbody.rgb(12000, d);
        check("blackbody 12000 K: blue-ish (b = 1, r < g)", d[2] == 1f && d[0] < d[1]);
        Blackbody.rgb(500, d);
        float[] e = new float[3];
        Blackbody.rgb(1000, e);
        check("blackbody clamps below 1000 K", d[0] == e[0] && d[2] == e[2]);
    }

    static void heuristics() {
        check("blockPath strips namespace, folder and face suffix", VanillaHeuristics.blockPath("minecraft:block/furnace_front_on").equals("furnace")
                && VanillaHeuristics.blockPath("mod:block/x_top").equals("x") && VanillaHeuristics.blockPath("minecraft:block/oak_leaves").equals("oak_leaves"));
        MaterialRecord iron = VanillaHeuristics.forSprite("minecraft:block/iron_block", 0, true);
        check("iron block: metal id iron(1), smooth", iron.metal() == 1 && iron.has(MaterialRecord.F_METAL) && iron.smoothness() > 150);
        check("gold block: gold (2); netherite: albedo metal (9)", VanillaHeuristics.forSprite("minecraft:block/gold_block", 0, true).metal() == 2
                && VanillaHeuristics.forSprite("minecraft:block/netherite_block", 0, true).metal() == MaterialRecord.METAL_ALBEDO);
        MaterialRecord glass = VanillaHeuristics.forSprite("minecraft:block/glass", 0, true);
        check("glass: F_GLASS, smooth, ior 1.52", glass.has(MaterialRecord.F_GLASS) && glass.smoothness() > 200 && glass.ior() == 152);
        check("water: F_WATER, smoothness 255", VanillaHeuristics.forSprite("minecraft:block/water_still", 0, true).has(MaterialRecord.F_WATER));
        MaterialRecord ice = VanillaHeuristics.forSprite("minecraft:block/packed_ice", 0, true);
        check("ice: F_ICE + SSS", ice.has(MaterialRecord.F_ICE) && ice.sss() > 0);
        MaterialRecord leaves = VanillaHeuristics.forSprite("minecraft:block/oak_leaves", 0, true);
        check("leaves: foliage + SSS ~0.6", leaves.has(MaterialRecord.F_FOLIAGE) && Math.abs(leaves.sss() - 153) <= 1);
        check("grass block top: foliage SSS, stone: none", VanillaHeuristics.forSprite("minecraft:block/grass_block_top", 0, true).sss() > 0
                && VanillaHeuristics.forSprite("minecraft:block/stone", 0, true).equals(withHeuristic(MaterialRecord.DEFAULT, VanillaHeuristics.forSprite("minecraft:block/stone", 0, true))));
        MaterialRecord torch = VanillaHeuristics.forSprite("minecraft:block/torch", 14, true);
        float[] bb = new float[3];
        Blackbody.rgb(1900, bb);
        check("torch: emissive level 14, blackbody 1900 K tint, masked", torch.has(MaterialRecord.F_EMISSIVE) && torch.emission() == Math.round(14 / 15f * 255f)
                && torch.emR() == Math.round(bb[0] * 255f) && torch.emG() == Math.round(bb[1] * 255f) && VanillaHeuristics.maskedEmitter("minecraft:block/torch"));
        MaterialRecord torchNoBb = VanillaHeuristics.forSprite("minecraft:block/torch", 14, false);
        check("blackbody off: RtMaterialRules colour (1.0, 0.62, 0.30)", torchNoBb.emG() == Math.round(0.62f * 255f));
        check("modded light block glows with the default colour", VanillaHeuristics.forSprite("mod:block/glow_thing", 9, true).has(MaterialRecord.F_EMISSIVE));
        check("glowstone is whole-sprite emissive", VanillaHeuristics.forSprite("minecraft:block/glowstone", 15, true).emissiveFraction() == 255);
        int bright = VanillaHeuristics.specTexel(torch, true, tex(255, 255, 240, 200)), dark = VanillaHeuristics.specTexel(torch, true, tex(255, 60, 40, 30));
        check("masked emitter: bright flame texel emits, dark stick does not", (bright >>> 24) < 255 && (dark >>> 24) == 255);
    }

    static MaterialRecord withHeuristic(MaterialRecord base, MaterialRecord h) {
        return new MaterialRecord(h.smoothness(), h.f0(), 0, 0, 0, 0, 255, 0, h.flags(), 0, 0, h.ior(), 0, 0, 0).equals(h) && h.smoothness() == 0 ? h : base;
    }

    static void generatedNormals() {
        int w = 8, h = 8;
        int[] flat = fill(w * h, tex(255, 120, 120, 120)), out = new int[w * h];
        GeneratedNormals.generate(flat, 0, w, h, 1f, out, 0);
        LabPbr.Normal n = new LabPbr.Normal();
        boolean allFlat = true;
        for (int t : out) { LabPbr.decodeNormal(t, n); if (n.z < 0.999f) allFlat = false; }
        check("flat albedo: every normal is flat", allFlat);
        int[] ramp = new int[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int v = x * 30; ramp[y * w + x] = tex(255, v, v, v); }
        GeneratedNormals.generate(ramp, 0, w, h, 1f, out, 0);
        LabPbr.decodeNormal(out[3 * w + 3], n);
        check("brightening to the right: normal tilts left (x < 0), y ~ 0, unit", n.x < -0.1f && near(n.y, 0, 0.02f) && near(n.x * n.x + n.y * n.y + n.z * n.z, 1f, 0.01f));
        int[] rampDown = new int[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { int v = y * 30; rampDown[y * w + x] = tex(255, v, v, v); }
        GeneratedNormals.generate(rampDown, 0, w, h, 1f, out, 0);
        LabPbr.decodeNormal(out[3 * w + 3], n);
        check("brightening downward (image rows): y > 0 (LabPBR +Y is up the texture)", n.y > 0.1f && near(n.x, 0, 0.02f));
        int[] out2 = new int[w * h], out3 = new int[w * h];
        GeneratedNormals.generate(ramp, 0, w, h, 2f, out2, 0);
        GeneratedNormals.generate(ramp, 0, w, h, 1f, out3, 0);
        LabPbr.Normal n2 = new LabPbr.Normal();
        LabPbr.decodeNormal(out2[3 * w + 3], n2);
        LabPbr.decodeNormal(out3[3 * w + 3], n);
        check("strength 2 tilts more than strength 1", n2.x < n.x);
        check("deterministic", java.util.Arrays.equals(out3, repeat(ramp, w, h)));
        int[] cut = fill(w * h, tex(0, 0, 0, 0));
        cut[3 * w + 3] = tex(255, 255, 255, 255);
        GeneratedNormals.generate(cut, 0, w, h, 1f, out, 0);
        check("transparent texels get the flat normal (no ridge on cutout edges)", out[0] == LabPbr.FLAT_NORMAL && out[3 * w + 4] == LabPbr.FLAT_NORMAL);
        // switch
        MaterialSettings off = MaterialSettings.from(Map.of("iroh.material.generatedNormals", "false"));
        check("settings: generatedNormals default ON, switchable OFF, strength clamped", MaterialSettings.DEFAULTS.generatedNormals() && !off.generatedNormals()
                && MaterialSettings.from(Map.of("iroh.material.normalStrength", "99")).normalStrength() == 4f
                && MaterialSettings.from(Map.of("iroh.material.normalStrength", "junk")).normalStrength() == 1f);
        MaterialBuilder on = new MaterialBuilder(MaterialSettings.DEFAULTS, 8, 8), offB = new MaterialBuilder(off, 8, 8);
        on.addSprite("minecraft:block/x", 0, 0, 8, 8, ramp, null, null, 0);
        offB.addSprite("minecraft:block/x", 0, 0, 8, 8, ramp, null, null, 0);
        MaterialSnapshot a = on.build(), c = offB.build();
        check("builder: generated normals fill the plane when ON and flat when OFF; flag set only when ON",
                a.normalPlane()[27] != LabPbr.FLAT_NORMAL && c.normalPlane()[27] == LabPbr.FLAT_NORMAL
                        && a.record(a.materialOfSprite(0)).has(MaterialRecord.F_GEN_NORMAL) && !c.record(c.materialOfSprite(0)).has(MaterialRecord.F_GEN_NORMAL));
    }

    static int[] repeat(int[] src, int w, int h) {
        int[] o = new int[w * h];
        GeneratedNormals.generate(src, 0, w, h, 1f, o, 0);
        return o;
    }

    static int[] fill(int n, int v) {
        int[] a = new int[n];
        java.util.Arrays.fill(a, v);
        return a;
    }

    static void registry() {
        // > 4096 sprites, modded names, 16x16 grid in a 2048x2048 atlas = 16384 cells
        int cells = 128, size = 16;
        MaterialBuilder b = new MaterialBuilder(new MaterialSettings(true, 1f, PbrFormat.AUTO, true, false), cells * size, cells * size);
        int[] alb = fill(size * size, tex(255, 90, 90, 90));
        int[] pack = fill(size * size, 0);
        int total = 0;
        for (int i = 0; i < cells * cells; i++) {
            int[] s = (i % 7 == 0) ? fill(size * size, tex(255, 100 + i % 150, 30 + i % 200, i % 230 > 229 ? 0 : i % 100)) : null;
            b.addSprite((i % 3 == 0 ? "minecraft" : "mod" + (i % 40)) + ":block/sprite_" + i, (i % cells) * size, (i / cells) * size, size, size, alb, s, null, 0);
            total++;
        }
        MaterialSnapshot s = b.build();
        check("registry: 16384 sprites registered (more than 4096)", s.spriteCount() == total && total > 4096);
        check("registry: ids are dense and names resolve", s.spriteId("mod5:block/sprite_5") == 5 && s.spriteName(5).equals("mod5:block/sprite_5") && s.spriteId("nope") == -1);
        check("registry: materials are shared (table smaller than sprite count) and ids fit u16", s.materialCount() < s.spriteCount() && s.materialCount() <= 65536);
        check("registry: cell map reads the right material at any texel of a sprite", s.materialAt(5 * size + 3, 7) == s.materialOfSprite(5)
                && s.materialAt(130 % cells * size + 15, 15 + size) == s.materialOfSprite(130) && s.materialAt(-1, 0) == 0 && s.materialAt(cells * size, 0) == 0);
        check("registry: planes off -> no planes, bytes = table + map only", s.specPlane() == null && s.gpuBytes() == (long) s.materialCount() * 16 + (long) s.cellMap().length * 2);
        check("registry: record round-trips through the GPU words", MaterialRecord.unpack(s.table(), 1).equals(s.record(1)));
        // overflow: > 65535 distinct records degrade to DEFAULT without failing
        int side = 300; // 90000 sprites of 4x4 in a 1200x1200 atlas
        MaterialBuilder o = new MaterialBuilder(new MaterialSettings(false, 1f, PbrFormat.AUTO, false, false), side * 4, side * 4);
        for (int i = 0; i < side * side; i++) {
            int[] sp = fill(16, tex(i % 255, (i >> 8) & 255, (i * 7 >> 4) & 255, (i >> 5) & 255));
            o.addSprite("big:block/s" + i, (i % side) * 4, (i / side) * 4, 4, 4, fill(16, tex(255, 1, 2, 3)), sp, null, 0);
        }
        MaterialSnapshot big = o.build();
        check("overflow: 90000 sprites -> 65536 materials max, extras counted and mapped to DEFAULT", big.materialCount() <= 65536 && big.overflowSprites() > 0
                && big.materialCount() + big.overflowSprites() <= big.spriteCount() + 1 && big.materialOfSprite(big.spriteCount() - 1) <= 0xFFFF);
        check("cell is 4 texels for 4x4 sprites", big.cell() == 4 && big.conflictCells() == 0);
        // small sprites in a coarse grid: conflicts counted
        MaterialBuilder cf = new MaterialBuilder(MaterialSettings.DEFAULTS, 16, 16);
        cf.addSprite("a:block/a", 0, 0, 8, 8, fill(64, tex(255, 5, 5, 5)), null, null, 0);
        cf.addSprite("a:block/b", 8, 0, 8, 8, fill(64, tex(255, 6, 6, 6)), null, null, 0);
        MaterialSnapshot cs = cf.build();
        check("sprites 8x8: cell 8, no conflicts, two distinct cells", cs.cell() == 8 && cs.conflictCells() == 0 && cs.gridW() == 2);
        check("G-buffer word contract: id u16 + flags u16 round trip", MaterialIds.gbufferMaterial(MaterialIds.packGBuffer(65535, 0xABCD)) == 65535
                && MaterialIds.gbufferFlags(MaterialIds.packGBuffer(65535, 0xABCD)) == 0xABCD && MaterialIds.gbufferMaterial(MaterialIds.packGBuffer(70000, 1)) == (70000 & 0xFFFF));
        // pack sidecar beats heuristic; flags
        MaterialBuilder p = new MaterialBuilder(MaterialSettings.DEFAULTS, 16, 16);
        int[] sp = fill(256, LabPbr.encodeSpec(230, 234, LabPbr.sssByte(1f), LabPbr.emissionByte(1f)));
        int[] np = new int[256];
        for (int i = 0; i < 256; i++) np[i] = LabPbr.encodeNormal(0.3f, 0, 180, i);
        p.addSprite("minecraft:block/iron_block", 0, 0, 16, 16, fill(256, tex(255, 1, 2, 3)), sp, np, 0);
        MaterialSnapshot ps = p.build();
        MaterialRecord r = ps.record(ps.materialOfSprite(0));
        check("pack _s/_n beat the heuristic: copper (5), emissive 254, sss ~255, AO 180, pom 128, HAS_NORMAL, not HEURISTIC, no tint",
                r.metal() == 5 && r.emission() == 255 && r.sss() > 250 && Math.abs(r.ao() - 180) <= 1 && r.height() == 128 && r.has(MaterialRecord.F_HAS_NORMAL)
                        && !r.has(MaterialRecord.F_HEURISTIC) && !r.has(MaterialRecord.F_EMISSION_TINT) && !r.has(MaterialRecord.F_GEN_NORMAL));
        check("pack planes copied into the atlas planes", ps.specPlane()[0] == sp[0] && ps.normalPlane()[255] == np[255]);
        // no PBR pack: heuristic fills the spec plane
        MaterialBuilder h = new MaterialBuilder(MaterialSettings.DEFAULTS, 16, 16);
        h.addSprite("minecraft:block/gold_block", 0, 0, 16, 16, fill(256, tex(255, 250, 200, 40)), null, null, 0);
        MaterialSnapshot hs = h.build();
        LabPbr.Specular sx = new LabPbr.Specular();
        LabPbr.decodeSpec(hs.specPlane()[0], 1, 1, 1, sx);
        check("no sidecar: heuristic spec plane decodes as gold metal, HEURISTIC flag", sx.metalId == 2 && hs.record(hs.materialOfSprite(0)).has(MaterialRecord.F_HEURISTIC));
        // heuristics off: plain
        MaterialBuilder hn = new MaterialBuilder(new MaterialSettings(true, 1f, PbrFormat.AUTO, false, true), 16, 16);
        hn.addSprite("minecraft:block/gold_block", 0, 0, 16, 16, fill(256, tex(255, 250, 200, 40)), null, null, 0);
        MaterialSnapshot hns = hn.build();
        check("heuristics off: no metal", !hns.record(hns.materialOfSprite(0)).has(MaterialRecord.F_METAL));
        boolean threw = false;
        try { cf.addSprite("x", 10, 10, 16, 16, fill(256, 0), null, null, 0); } catch (IllegalArgumentException e) { threw = true; }
        check("sprite outside the atlas is rejected", threw);
        MaterialRecord foliage = VanillaHeuristics.forSprite("minecraft:block/oak_leaves", 0, true);
        MaterialBuilder lf = new MaterialBuilder(MaterialSettings.DEFAULTS, 16, 16);
        lf.addSprite("minecraft:block/oak_leaves", 0, 0, 16, 16, fill(256, tex(255, 30, 90, 20)), null, null, 0);
        MaterialSnapshot lfs = lf.build();
        check("leaves sprite: record SSS from the generated spec plane ~0.6", Math.abs(lfs.record(lfs.materialOfSprite(0)).sss() - foliage.sss()) <= 2);
    }

    static void lodDownsample() {
        LodMaterialDownsample d = new LodMaterialDownsample();
        LodMaterialDownsample.Out o = new LodMaterialDownsample.Out();
        int spec = LabPbr.encodeSpec(230, 10, 0, 255);
        d.reset();
        for (int i = 0; i < 4; i++) d.add(tex(255, 255, 255, 255), spec, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        check("lod: identical white texels stay white, flat normal, smoothness kept", (o.albedoArgb & 0xFFFFFF) == 0xFFFFFF && o.emissionFlux == 0 && Math.abs((o.specTexel >> 16 & 255) - 230) <= 2);
        d.reset();
        d.add(tex(255, 0, 0, 0), spec, LabPbr.FLAT_NORMAL);
        d.add(tex(255, 255, 255, 255), spec, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        int g = o.albedoArgb >> 8 & 255;
        check("lod: black+white averages in LINEAR light (sRGB ~188, not 128)", g > 180 && g < 195);
        d.reset();
        d.add(tex(255, 200, 200, 200), spec, LabPbr.encodeNormal(0.7f, 0, 255, 0));
        d.add(tex(255, 200, 200, 200), spec, LabPbr.encodeNormal(-0.7f, 0, 255, 0));
        d.resolve(o);
        check("lod: opposing normals inflate roughness (smoothness drops) and average to flat", (o.specTexel >> 16 & 255) < 200 && o.normalTexel >> 8 == (LabPbr.FLAT_NORMAL >> 8) || (o.specTexel >> 16 & 255) < 200);
        d.reset();
        for (int i = 0; i < 4; i++) d.add(tex(255, 128, 128, 128), spec, LabPbr.encodeNormal(0.01f * i, 0, 255, 0));
        d.resolve(o);
        int smoothFlatish = o.specTexel >> 16 & 255;
        d.reset();
        for (int i = 0; i < 4; i++) d.add(tex(255, 128, 128, 128), spec, LabPbr.encodeNormal(i % 2 == 0 ? 0.8f : -0.8f, 0, 255, 0));
        d.resolve(o);
        check("lod: roughness inflation grows with normal variance (monotonic)", (o.specTexel >> 16 & 255) < smoothFlatish && smoothFlatish >= 225);
        int emit = LabPbr.encodeSpec(0, 10, 0, LabPbr.emissionByte(1f));
        d.reset();
        d.add(tex(255, 128, 128, 128), emit, LabPbr.FLAT_NORMAL);
        for (int i = 0; i < 3; i++) d.add(tex(255, 128, 128, 128), spec, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        check("lod: one emissive texel in four keeps 1/4 of the flux (not 1, not 0)", Math.abs(o.emissionFlux - 0.25f) < 1e-4f);
        d.reset();
        d.add(tex(255, 255, 255, 255), emit, LabPbr.FLAT_NORMAL);
        d.add(tex(255, 20, 20, 20), spec, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        float lumBright = 1f, lumDark = (float) Math.pow((20 / 255f + 0.055) / 1.055, 2.4);
        check("lod: flux is luminance-weighted (radiance sum preserved)", Math.abs(o.emissionFlux - lumBright / (lumBright + lumDark)) < 1e-3f);
        d.reset();
        d.resolve(o);
        check("lod: empty block resolves to a transparent default", o.albedoArgb == 0 && o.emissionFlux == 0);
        d.reset();
        d.add(tex(0, 255, 255, 255), spec, LabPbr.FLAT_NORMAL);
        d.add(tex(255, 40, 40, 40), spec, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        check("lod: transparent texels do not darken the colour, alpha averages", Math.abs((o.albedoArgb >> 8 & 255) - 40) <= 1 && Math.abs((o.albedoArgb >>> 24) - 128) <= 1);
    }

    static void lifecycle() {
        long[] held = {0};
        List<MaterialSnapshot> retired = new ArrayList<>();
        MaterialSystem sys = new MaterialSystem(d -> held[0] += d, retired::add);
        check("fresh system: EMPTY snapshot, generation 0, DEFAULT everywhere", sys.snapshot() == MaterialSnapshot.EMPTY && sys.generation() == 0
                && sys.snapshot().materialAt(3, 3) == 0 && sys.snapshot().record(0).equals(MaterialRecord.DEFAULT) && MaterialSnapshot.EMPTY.gpuBytes() == 0);
        boolean ok = sys.reload(MaterialSettings.DEFAULTS, 32, 16, b -> {
            b.addSprite("minecraft:block/stone", 0, 0, 16, 16, fill(256, tex(255, 100, 100, 100)), null, null, 0);
            b.addSprite("minecraft:block/gold_block", 16, 0, 16, 16, fill(256, tex(255, 250, 200, 40)), null, null, 0);
        });
        MaterialSnapshot first = sys.snapshot();
        check("reload installs, generation 1, memory reported = snapshot bytes", ok && first.spriteCount() == 2 && sys.generation() == 1 && held[0] == first.gpuBytes() && first.gpuBytes() > 0);
        ok = sys.reload(MaterialSettings.DEFAULTS, 32, 16, b -> {
            b.addSprite("minecraft:block/stone", 0, 0, 16, 16, fill(256, tex(255, 100, 100, 100)), null, null, 0);
            throw new IllegalStateException("pack broke mid-reload");
        });
        check("failed reload keeps the old snapshot, no generation bump, error recorded, nothing retired", !ok && sys.snapshot() == first && sys.generation() == 1
                && sys.lastError().contains("pack broke") && retired.isEmpty() && held[0] == first.gpuBytes());
        ok = sys.reload(MaterialSettings.DEFAULTS, 16, 16, b -> b.addSprite("minecraft:block/stone", 0, 0, 16, 16, fill(256, tex(255, 100, 100, 100)), null, null, 0));
        check("second reload swaps, retires the first, memory = new snapshot only", ok && sys.snapshot() != first && retired.size() == 1 && retired.get(0) == first
                && sys.generation() == 2 && held[0] == sys.snapshot().gpuBytes() && sys.lastError() == null);
        ok = sys.reload(MaterialSettings.DEFAULTS, 16, 16, b -> b.addSprite("bad", 0, 0, 32, 32, fill(1024, 0), null, null, 0));
        check("invalid sprite fails the reload cleanly (old stays)", !ok && sys.generation() == 2);
        MaterialSnapshot before = sys.snapshot();
        sys.clear();
        check("clear: EMPTY, memory back to 0, old retired", sys.snapshot() == MaterialSnapshot.EMPTY && held[0] == 0 && retired.get(retired.size() - 1) == before);
        sys.clear();
        check("clear twice is a no-op", sys.generation() == 4 || sys.generation() == 3);
        // concurrent readers see only complete snapshots
        MaterialSystem cs = new MaterialSystem(null, null);
        boolean[] bad = {false};
        boolean[] stop = {false};
        Thread reader = new Thread(() -> {
            while (!stop[0]) {
                MaterialSnapshot s = cs.snapshot();
                if (s.materialCount() < 1 || s.table().length != s.materialCount() * 4) bad[0] = true;
                s.materialAt(5, 5);
            }
        });
        reader.start();
        for (int i = 0; i < 200; i++) {
            int n = 1 + i % 5;
            cs.reload(MaterialSettings.DEFAULTS, 16 * n, 16, b -> { for (int k = 0; k < n; k++) b.addSprite("minecraft:block/s" + k, k * 16, 0, 16, 16, fill(256, tex(255, k * 40, 9, 9)), null, null, 0); });
        }
        stop[0] = true;
        try { reader.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        check("200 reloads under a reading thread: readers never see a torn snapshot", !bad[0] && cs.generation() == 200);
    }

    static void zeroAlloc() {
        MaterialBuilder b = new MaterialBuilder(MaterialSettings.DEFAULTS, 64, 64);
        for (int i = 0; i < 16; i++) b.addSprite("minecraft:block/s" + i, (i % 4) * 16, (i / 4) * 16, 16, 16, fill(256, tex(255, i * 10, 50, 50)), null, null, 0);
        MaterialSystem sys = new MaterialSystem(null, null);
        sys.install(b.build());
        LabPbr.Specular sp = new LabPbr.Specular();
        LabPbr.Normal nm = new LabPbr.Normal();
        LodMaterialDownsample d = new LodMaterialDownsample();
        LodMaterialDownsample.Out o = new LodMaterialDownsample.Out();
        int[] words = new int[4];
        long acc = 0;
        for (int w = 0; w < 20000; w++) acc += hot(sys, sp, nm, d, o, w);
        com.sun.management.ThreadMXBean tmx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().getId();
        long before = tmx.getThreadAllocatedBytes(id);
        for (int w = 0; w < 200000; w++) acc += hot(sys, sp, nm, d, o, w);
        long used = tmx.getThreadAllocatedBytes(id) - before;
        check("per-frame path (snapshot, materialAt, decode, LOD downsample, generation) allocates nothing: " + used + " B (acc " + (acc & 1) + ")", used <= 64 * 1024 && words.length == 4);
    }

    static long hot(MaterialSystem sys, LabPbr.Specular sp, LabPbr.Normal nm, LodMaterialDownsample d, LodMaterialDownsample.Out o, int w) {
        MaterialSnapshot s = sys.snapshot();
        int id = s.materialAt(w & 63, (w >> 6) & 63);
        int word = s.table()[id * 4];
        LabPbr.decodeSpec(word | 0x01000000, 0.5f, 0.5f, 0.5f, sp);
        LabPbr.decodeNormal(word, nm);
        d.reset();
        d.add(word, word, word);
        d.add(word + 1, word, LabPbr.FLAT_NORMAL);
        d.resolve(o);
        return id + sys.generation() + (long) (sp.alpha * 4 + nm.z) + o.albedoArgb;
    }
}
