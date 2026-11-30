package dev.elemore.iroh.material;

import dev.elemore.iroh.material.game.AtlasSource;
import dev.elemore.iroh.material.game.MaterialHost;
import dev.elemore.iroh.material.game.MaterialPacking;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** NR-1: ./gradlew materialGameTest ; last line "# materialGame PASS n/n". Offline, no Minecraft, no GPU. */
public final class MaterialGameTest {
    private static int pass, fail;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    private static int u(ByteBuffer b, int i) { return b.get(i) & 255; }

    record Sp(String name, int x, int y, int w, int h, int[] albedo, int[] spec, int[] normal) implements AtlasSource.SpriteView {}

    static int[] fill(int n, int v) { int[] a = new int[n]; java.util.Arrays.fill(a, v); return a; }

    public static void main(String[] args) {
        packing();
        mips();
        standIns();
        hostAccounting();
        sourceWalk();
        bigAtlas();
        System.out.println(fail == 0 ? "# materialGame PASS " + pass + "/" + pass : "# materialGame FAIL " + fail + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static void packing() {
        short[] map = {1, 2, 3, (short) 0xFFFE, 5, 6};
        ByteBuffer c = MaterialPacking.cellMap(map, 3, 2);
        check("cell map: 12 bytes, little endian u16 row-major", c.remaining() == 12 && u(c, 0) == 1 && u(c, 2) == 2 && u(c, 6) == 0xFE && u(c, 7) == 0xFF && u(c, 10) == 6);

        int count = 300;
        int[] words = new int[count * 4];
        for (int i = 0; i < count; i++) {
            MaterialRecord r = new MaterialRecord(i & 255, 10, 0, 0, 0, 0, 255, 0, i, 0, 128, 50, 0, 0, 0);
            r.pack(words, i);
        }
        ByteBuffer t = MaterialPacking.table(words, count);
        check("table: 256 x 2 texels of 16 bytes", t.remaining() == 256 * 2 * 16 && MaterialPacking.tableHeight(count) == 2 && MaterialPacking.tableHeight(256) == 1 && MaterialPacking.tableHeight(257) == 2);
        t.order(ByteOrder.LITTLE_ENDIAN);
        boolean ok = true;
        for (int i : new int[]{0, 1, 255, 256, 299}) {
            int texel = ((i >> 8) * 256 + (i & 255)) * 16;
            for (int k = 0; k < 4; k++) ok &= t.getInt(texel + k * 4) == words[i * 4 + k];
            MaterialRecord back = MaterialRecord.unpack(new int[]{t.getInt(texel), t.getInt(texel + 4), t.getInt(texel + 8), t.getInt(texel + 12)}, 0);
            ok &= back.flags() == i && back.smoothness() == (i & 255);
        }
        check("table: texel (i & 255, i >> 8) holds the 4 words of record i (MaterialRecord.pack order)", ok);
        check("table: unused tail texels are zero", t.getInt((256 + 44) * 16) == 0);

        ByteBuffer p = MaterialPacking.planeLevel0(new int[]{0x80112233, 0xFF000102}, 2, 1);
        check("plane: bytes R,G,B,A from a<<24|r<<16|g<<8|b", u(p, 0) == 0x11 && u(p, 1) == 0x22 && u(p, 2) == 0x33 && u(p, 3) == 0x80 && u(p, 4) == 0 && u(p, 6) == 2 && u(p, 7) == 255);
        MaterialRecord d = MaterialRecord.DEFAULT;
        check("snapshot EMPTY table = DEFAULT words (stand-in table source)", MaterialSnapshot.EMPTY.table().length == 4 && MaterialRecord.unpack(MaterialSnapshot.EMPTY.table(), 0).equals(d));
    }

    static ByteBuffer px(int... rgba) {
        ByteBuffer b = ByteBuffer.allocateDirect(rgba.length).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : rgba) b.put((byte) v);
        return b.flip();
    }

    static void mips() {
        check("mip count: capped by the image, floor 1", MaterialPacking.mipLevels(4096, 4096, 5) == 5 && MaterialPacking.mipLevels(4, 4, 9) == 3 && MaterialPacking.mipLevels(1, 1, 4) == 1 && MaterialPacking.mipLevels(2048, 1024, 1) == 1);
        check("mip sizes and chain bytes", MaterialPacking.levelSize(5, 1) == 2 && MaterialPacking.levelSize(1, 3) == 1 && MaterialPacking.chainBytes(4, 4, 3) == (16 + 4 + 1) * 4L);
        // _s: dielectric mean, metal wins when half or more, emission 255 = none
        ByteBuffer s = px(100, 4, 10, 255, 200, 8, 30, 255, 100, 4, 10, 255, 200, 8, 30, 255);
        ByteBuffer s1 = MaterialPacking.nextSpec(s, 2, 2);
        check("spec mip: R,B mean, G dielectric mean, no emission stays 255", s1.remaining() == 4 && u(s1, 0) == 150 && u(s1, 1) == 6 && u(s1, 2) == 20 && u(s1, 3) == 255);
        ByteBuffer m = px(0, 231, 0, 255, 0, 240, 0, 255, 0, 4, 0, 255, 0, 4, 0, 255);
        check("spec mip: half metal -> the largest metal code (not a mixed code)", u(MaterialPacking.nextSpec(m, 2, 2), 1) == 240);
        ByteBuffer m1 = px(0, 231, 0, 255, 0, 4, 0, 255, 0, 4, 0, 255, 0, 4, 0, 255);
        check("spec mip: a quarter metal -> dielectric mean", u(MaterialPacking.nextSpec(m1, 2, 2), 1) == 4);
        ByteBuffer e = px(0, 4, 0, 200, 0, 4, 0, 255, 0, 4, 0, 255, 0, 4, 0, 255);
        check("spec mip: emission 200 + three dark texels = 50 (flux kept, 255 counts as 0)", u(MaterialPacking.nextSpec(e, 2, 2), 3) == 50);
        // _n: opposite tilts cancel, flat stays flat, AO/height mean
        ByteBuffer n = px(191, 128, 255, 255, 64, 128, 200, 255, 191, 128, 255, 255, 64, 128, 200, 255);
        ByteBuffer n1 = MaterialPacking.nextNormal(n, 2, 2);
        check("normal mip: opposite tilts cancel to flat, AO mean", Math.abs(u(n1, 0) - 128) <= 1 && Math.abs(u(n1, 1) - 128) <= 1 && u(n1, 2) == 228 && u(n1, 3) == 255);
        ByteBuffer t = px(255, 128, 255, 255, 255, 128, 255, 255, 255, 128, 255, 255, 255, 128, 255, 255);
        check("normal mip: equal tilts stay tilted and unit length", u(MaterialPacking.nextNormal(t, 2, 2), 0) == 255);
        ByteBuffer odd = MaterialPacking.nextSpec(ByteBuffer.allocateDirect(3 * 1 * 4).order(ByteOrder.LITTLE_ENDIAN), 3, 1);
        check("odd sizes: 3x1 -> 1x1 without reading out of range", odd.remaining() == 4);
    }

    static void standIns() {
        ByteBuffer s = MaterialPacking.solid(MaterialPacking.STAND_IN_SPEC), n = MaterialPacking.solid(MaterialPacking.STAND_IN_NORMAL);
        check("stand-in spec (0,10,0,255) / normal (128,128,255,255)", u(s, 0) == 0 && u(s, 1) == 10 && u(s, 2) == 0 && u(s, 3) == 255 && u(n, 0) == 128 && u(n, 2) == 255 && n.remaining() == 4);
        check("format features: sampled+transfer(+linear) accepted, missing refused", MaterialPacking.usable(0x1 | 0x4000, false) && !MaterialPacking.usable(0x1 | 0x4000, true) && MaterialPacking.usable(0x1 | 0x4000 | 0x1000, true) && !MaterialPacking.usable(0x1, false));
    }

    static void hostAccounting() {
        MaterialHost h = new MaterialHost();
        long[] sum = {0};
        for (int round = 0; round < 3; round++) {
            boolean ok = h.system().reload(MaterialSettings.DEFAULTS, 64, 64, b -> b.addSprite("m:block/a" , 0, 0, 16, 16, fill(256, 0xFF808080), null, null, 0));
            if (!ok) check("host reload " + round, false);
        }
        long held = h.held();
        check("host: held = the current snapshot's bytes (replace swaps, not adds)", held == h.system().snapshot().gpuBytes() && held > 0);
        int gen = h.system().generation();
        h.system().clear();
        check("host: clear -> held sums to 0, generation bumped, replaced snapshots retired", h.held() == 0 && h.system().generation() == gen + 1 && h.retiredCount() == 3);
        boolean failed = !h.system().reload(MaterialSettings.DEFAULTS, 64, 64, b -> { throw new IllegalStateException("boom"); });
        check("host: failed reload keeps the state and reports", failed && h.held() == 0 && h.system().lastError() != null);
        MaterialHost keep = new MaterialHost();
        keep.system().reload(MaterialSettings.DEFAULTS, 64, 64, b -> b.addSprite("m:block/a", 0, 0, 16, 16, fill(256, 0xFF808080), null, null, 0));
        long before = keep.held();
        keep.system().reload(MaterialSettings.DEFAULTS, 64, 64, b -> { throw new IllegalStateException("boom"); });
        check("host: failed reload leaves the last good snapshot and its bytes", keep.held() == before && keep.system().snapshot().spriteCount() == 1);
    }

    static void sourceWalk() {
        List<Sp> l = new ArrayList<>();
        l.add(new Sp("z:block/z", 16, 0, 16, 16, fill(256, 0xFF00FF00), fill(256, 0xFFC80000), null));
        l.add(new Sp("a:block/a", 0, 0, 16, 16, fill(256, 0xFFFF0000), null, fill(256, 0xFF8080FF)));
        l.add(new Sp("bad:block/outside", 60, 60, 16, 16, fill(256, 0), null, null));
        AtlasSource.Stats st = new AtlasSource.Stats();
        List<String> warns = new ArrayList<>();
        MaterialHost h = new MaterialHost();
        boolean ok = h.system().reload(MaterialSettings.DEFAULTS, 64, 64, AtlasSource.of(l, st, warns::add));
        MaterialSnapshot s = h.system().snapshot();
        check("walk: bad sprite skipped + counted + one warning, rest added sorted by name", ok && st.added == 2 && st.skipped == 1 && warns.size() == 1 && s.spriteName(0).equals("a:block/a") && s.spriteName(1).equals("z:block/z"));
        check("walk: sidecar flags counted", st.withSpec == 1 && st.withNormal == 1);
        check("walk: spec plane texel of the _s sprite is the sidecar value", (s.specPlane()[16] >>> 16 & 255) == 0xC8 && s.cellMap().length == s.gridW() * s.gridH());
        int[] sp = s.specPlane(), np = s.normalPlane();
        ByteBuffer pb = MaterialPacking.planeLevel0(sp, 64, 64);
        check("walk: plane upload bytes of the sidecar texel: R = 0xC8 (smoothness), A = 255", u(pb, 16 * 4) == 0xC8 && u(pb, 16 * 4 + 3) == 255);
        MaterialSettings off = new MaterialSettings(true, 1f, PbrFormat.AUTO, true, false);
        MaterialHost h2 = new MaterialHost();
        h2.system().reload(off, 64, 64, AtlasSource.of(l, new AtlasSource.Stats(), x -> {}));
        check("planes off: snapshot planes are null (MaterialGpu then returns the stand-ins)", h2.system().snapshot().specPlane() == null && h2.system().snapshot().normalPlane() == null);
    }

    static void bigAtlas() {
        int atlas = 4096, sz = 64, per = atlas / sz;
        List<Sp> l = new ArrayList<>();
        int[] alb = new int[sz * sz];
        for (int i = 0; i < alb.length; i++) alb[i] = 0xFF000000 | (i * 2654435761L > 0 ? (int) (i * 2654435761L) & 0xFFFFFF : 0);
        for (int i = 0; i < per * per; i++) l.add(new Sp("pk:block/s" + i, (i % per) * sz, (i / per) * sz, sz, sz, alb, null, null));
        MaterialHost h = new MaterialHost();
        long t0 = System.nanoTime();
        boolean ok = h.system().reload(MaterialSettings.DEFAULTS, atlas, atlas, AtlasSource.of(l, new AtlasSource.Stats(), x -> {}));
        long t1 = System.nanoTime();
        MaterialSnapshot s = h.system().snapshot();
        ByteBuffer a = MaterialPacking.planeLevel0(s.specPlane(), atlas, atlas), b = MaterialPacking.planeLevel0(s.normalPlane(), atlas, atlas);
        int lw = atlas;
        for (int lv = 1; lv < 5; lv++) {
            a = MaterialPacking.nextSpec(a, lw, lw);
            b = MaterialPacking.nextNormal(b, lw, lw);
            lw >>= 1;
        }
        long t2 = System.nanoTime();
        MaterialPacking.cellMap(s.cellMap(), s.gridW(), s.gridH());
        MaterialPacking.table(s.table(), s.materialCount());
        System.out.println("# 4096x4096 atlas, " + per * per + " sprites of " + sz + "x" + sz + ": reload (build + planes + table) " + (t1 - t0) / 1_000_000 + " ms, plane bytes + 4 mips of both " + (t2 - t1) / 1_000_000 + " ms, snapshot " + (s.gpuBytes() >> 20) + " MiB");
        check("4096x4096 atlas reloads and packs", ok && s.atlasW() == atlas && a.remaining() == 256 * 256 * 4 && b.remaining() == 256 * 256 * 4);
    }
}
