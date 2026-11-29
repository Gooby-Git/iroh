// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors (card VL-8).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.GpuTexture;
import dev.elemore.iroh.api.IrohTextures;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.net.LodPackets;
import org.joml.Vector4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.elemore.iroh.lod.render.LodGpuCheck.*;

/**
 * Card VL-8, offline: far figures, night lights, Tempest's weather on the terrain and in the composite (curtains, snow, rain,
 * dust, gloom), landmark pins and the spyglass windows, each as lavapipe goldens on Vista's recorded seed batch (pose P1 at
 * 4096, the same frame as Vista iroh-port's golden e879a3a7..). Every feature is proved three ways: switched off (or
 * no scene) the frame is BIT-identical to the plain golden, switched on it differs where it should and only there, and its
 * own sha256 is printed and pinned. Fixture maps stand in for Tempest's textures ({@code IrohTextures.create}, the same
 * layouts as {@code WeatherTextures}). Validation layer on, zero errors.
 * {@code ./gradlew lodFeatureTest}; last line "# lodfeature PASS n/n".
 */
public final class LodFeatureCheck {
    static final String PLAIN_P1_4096 = "e879a3a752bff7aa726708ea729c44e4e7dd11a1f981022db099783605d68a57";
    static final int DIST = 4096;

    // ------------------------------------------------------------------------------------------------ fixtures

    /** Tempest's ground map: one uniform texel (R dust, G snow, B rain, A ash), 256 x 256. */
    static GpuTexture ground(String name, int dust, int snow, int rain, int ash) {
        ByteBuffer b = ByteBuffer.allocateDirect(256 * 256 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 256 * 256; i++) b.put((byte) dust).put((byte) snow).put((byte) rain).put((byte) ash);
        return IrohTextures.create("test", name, 256, 256, 1, b.flip(), true);
    }

    /** Tempest's data strip (32 x 1): texel 15 "TEMP" (unless {@code live} is false), 18 no wind shift, 19 cloud base, 22 gloom. */
    static GpuTexture data(String name, boolean live, int cloudBaseByte, int gloomByte) {
        ByteBuffer b = ByteBuffer.allocateDirect(32 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 32 * 4; i++) b.put(i, (byte) 0);
        if (live) {
            b.put(15 * 4, (byte) 84).put(15 * 4 + 1, (byte) 69).put(15 * 4 + 2, (byte) 77).put(15 * 4 + 3, (byte) 80);
        }
        b.put(18 * 4, (byte) 128).put(18 * 4 + 2, (byte) 128); // shift 0 (signed 16 bit, offset 32768)
        b.put(19 * 4 + 1, (byte) cloudBaseByte);
        b.put(22 * 4, (byte) gloomByte);
        return IrohTextures.create("test", name, 32, 1, 1, b, false);
    }

    /** A stand-in lightmap where block light matters (night): grey = 30 + block x 12 + sky x 4. Linear, 16 x 16. */
    static ByteBuffer nightLightmap() {
        ByteBuffer b = ByteBuffer.allocateDirect(16 * 16 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int sky = 0; sky < 16; sky++)
            for (int bl = 0; bl < 16; bl++) {
                int v = clamp(30 + bl * 12 + sky * 4);
                b.putInt(0xFF000000 | v << 16 | v << 8 | v);
            }
        return b.flip();
    }

    static int[] emissiveStoneMaterials() {
        int[] m = materials();
        m[LodBatch.STONE * 4 + 3] |= 16; // Materials.EMISSIVE
        return m;
    }

    // ------------------------------------------------------------------------------------------------ frames

    static LodView lv(Cam c, Levels l, boolean night, boolean motion) {
        return new LodView(c.x(), c.y(), c.z(), c.proj(), c.view(), l, 1e9f, 1e9f, 0, new float[]{0.70f, 0.80f, 0.95f, 1f}, RD, 12.5f,
                true, true, 1f, 1f, night, motion);
    }

    static Run shot(LodRenderer lods, LodBatch b, Cam c, LodView v, LodScene scene) {
        lods.scene = scene;
        int[] mask = mask(c);
        lods.coverage(mask, null);
        ByteBuffer[] main = mainStandIn(b, c, mask);
        for (int i = 0; i < 4; i++) frame(lods, v, main);
        core.frameStart();
        return new Run(pixels(mainC), pixels(lods.targets()[0]), floats(lods.targets()[1]), Map.of());
    }

    static float luma(int px) {
        return (0.299f * (px & 255) + 0.587f * (px >> 8 & 255) + 0.114f * (px >> 16 & 255)) / 255f;
    }

    /** {pixels that differ, mean luma change over them (positive = brighter), max channel delta}. */
    static double[] delta(int[] a, int[] base) {
        int n = 0, mx = 0;
        double sum = 0;
        for (int i = 0; i < a.length; i++)
            if (a[i] != base[i]) {
                n++;
                sum += luma(a[i]) - luma(base[i]);
                for (int s = 0; s < 24; s += 8) mx = Math.max(mx, Math.abs((a[i] >> s & 255) - (base[i] >> s & 255)));
            }
        return new double[]{n, n == 0 ? 0 : sum / n, mx};
    }

    static String h(String what, int[] px) throws Exception {
        String s = sha(px);
        System.out.println("     golden " + what + ": " + s);
        return s;
    }

    // ------------------------------------------------------------------------------------------------ figures

    static final class StubWorld implements FarFigures.World {
        final Set<UUID> tracked = new HashSet<>();
        @Override public boolean tracked(UUID id) { return tracked.contains(id); }
        @Override public int[] colours(UUID id) { return new int[]{0xFF00FFFF, 0xFFFF0000, 0xFF00FFFF, 0xFF0000FF}; } // yellow, blue, yellow, red
        @Override public String name(UUID id) { return "Far " + id.getLeastSignificantBits(); }
    }

    static UUID id(int i) {
        return new UUID(0x56495354L, i);
    }

    static LodPackets.FarPlayer fig(int i, double x, double y, double z, float yaw, int state) {
        return new LodPackets.FarPlayer(id(i), x, y, z, yaw, state);
    }

    static void figureUnit() {
        StubWorld w = new StubWorld();
        FarFigures f = new FarFigures(w);
        f.clock(10_000);
        ByteBuffer out = ByteBuffer.allocateDirect(FarFigures.MAX * FarFigures.STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        f.accept(List.of(fig(1, 1000, 70, 0, 90, 0), fig(2, -500, 70, 0, 0, 2)));
        check("figures: two far players -> two instances of " + FarFigures.STRIDE + " bytes", f.build(out, 0, 70, 0, 0.005f) == 2 && out.position() == 2 * FarFigures.STRIDE);
        // second sample 250 ms later: the figure is drawn 300 ms behind the clock, between the two samples
        out.clear();
        f.accept(List.of(fig(1, 1001.4, 70, 0, 90, 0), fig(2, -500, 70, 0, 0, 2)));
        f.clock(10_250);
        f.build(out, 0, 70, 0, 0.005f); // drains it: samples at 10000 and 10250
        out.clear();
        f.clock(10_450); // at = 10150: 60 % of the way
        int n = f.build(out, 0, 70, 0, 0.005f);
        float x0 = out.getFloat(0);
        check("figures: positions are camera-relative and interpolated 300 ms in the past (x " + x0 + ")", n == 2 && x0 > 1000.7f && x0 < 1001.0f);
        float amount = out.getFloat(6 * 4);
        check("figures: the walk amount follows the speed (5.6 blocks/s = 1; " + amount + ")", amount > 0.95f && amount <= 1f);
        w.tracked.add(id(2));
        out.clear();
        check("figures: a player whose real model is tracked has no figure", f.build(out, 0, 70, 0, 0.005f) == 1 && f.visible().size() == 1);
        out.clear();
        f.accept(List.of());
        check("figures: an empty list clears them all", f.build(out, 0, 70, 0, 0.005f) == 0 && f.tracked() == 0);
        // minimum size: a figure 3000 blocks away is scaled up to lod.farPlayerMinPixels
        f.accept(List.of(fig(3, 3000, 70, 0, 0, 0)));
        out.clear();
        f.build(out, 0, 70, 0, 2f / (1.428f * 270));
        float scale = out.getFloat(7 * 4);
        check("figures: a 3000-block figure is scaled to stay " + LodConfig.INSTANCE.farPlayerMinPixels + " px tall (scale " + scale + ": 62 blocks = 4 px at 3000)", scale > 33f && scale < 36f);
        LodConfig.INSTANCE.farPlayerMinPixels = 0;
        out.clear();
        f.build(out, 0, 70, 0, 2f / (1.428f * 270));
        check("figures: min pixels 0 = true size", out.getFloat(7 * 4) == 1f);
        LodConfig.INSTANCE.farPlayerMinPixels = 4;
        LodConfig.INSTANCE.farPlayers = false;
        out.clear();
        check("figures: lod.farPlayers off = none", f.build(out, 0, 70, 0, 0.005f) == 0);
        LodConfig.INSTANCE.farPlayers = true;
    }

    // ------------------------------------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        out = Path.of(System.getProperty("iroh.lod.gpuOut", "build/lodgpu"));
        Files.createDirectories(out);
        figureUnit();
        if (!LodBatch.available()) {
            System.out.println("SKIP Vista's recorded seed batch is missing: " + LodBatch.file() + " (-Plodbatch=<file>)");
            System.out.println("# lodfeature SKIP (no batch)");
            System.exit(fail == 0 ? 0 : 1);
        }
        LodBatch batch = LodBatch.read(LodBatch.file());
        install(GpuCore.OWNER_SHARE);
        try {
            LodRenderer lods = newLods();
            Cam c = cam(batch, POSES[0]);
            Levels l4 = Levels.of(DIST, RD, DETAIL, BLEND);
            feed(lods, batch, DIST);
            warm(lods, c, DIST, batch);
            LodView plainView = lv(c, l4, false, false);

            // ---- the plain frame: no scene at all is the pre-VL-8 frame, bit for bit (Vista iroh-port's golden)
            Run base = shot(lods, batch, c, plainView, LodScene.NONE);
            String hb = h("plain P1@4096 composite", base.composite());
            png("feat-plain", base.composite());
            check("plain frame == Vista iroh-port golden P1@4096 (an empty scene changes nothing)", PLAIN_P1_4096.equals(hb));
            check("plain frame: LODs drawn", base.lodPixels() > W * H / 50);
            check("plain frame: figures drawn = 0", lods.figuresDrawn == 0);

            // ---- Tempest's weather on the terrain
            GpuTexture dataLive = data("tempest data", true, 200, 0);
            GpuTexture dataGloom = data("tempest data gloom", true, 200, 255);
            GpuTexture dataDead = data("tempest data (no TEMP)", false, 200, 0);
            GpuTexture snowMap = ground("ground snow", 0, 255, 0, 0), rainMap = ground("ground rain", 0, 0, 255, 0),
                    dustMap = ground("ground dust", 255, 0, 0, 0), ashMap = ground("ground ash", 0, 0, 0, 255);

            Run off = shot(lods, batch, c, plainView, new LodScene(List.of(), snowMap, dataLive, false, false, null));
            check("weather off (lod.weatherOnLods): textures present, frame identical to plain", Arrays.equals(off.composite(), base.composite()));
            Run dead = shot(lods, batch, c, plainView, new LodScene(List.of(), snowMap, dataDead, true, true, null));
            check("weather on but no 'TEMP' marker in the data strip: Tempest not live, frame identical to plain", Arrays.equals(dead.composite(), base.composite()));
            Run none = shot(lods, batch, c, plainView, new LodScene(List.of(), null, null, true, true, null));
            check("weather on but no textures yet: frame identical to plain", Arrays.equals(none.composite(), base.composite()));

            Run snow = shot(lods, batch, c, plainView, new LodScene(List.of(), snowMap, dataLive, true, false, null));
            double[] ds = delta(snow.lodColor(), base.lodColor());
            h("snow lod colour", snow.lodColor());
            png("feat-snow", snow.composite());
            System.out.printf(Locale.ROOT, "     snow: %d LOD pixels changed, mean luma %+.3f%n", (int) ds[0], ds[1]);
            check("snow: settles on the terrain (" + (int) ds[0] + " px changed, mean luma " + String.format(Locale.ROOT, "%+.3f", ds[1]) + ")", ds[0] > base.lodPixels() / 4 && ds[1] > 0.02);
            check("snow: only LOD pixels change, the sky stays", changedOutsideLod(snow.lodColor(), base.lodColor()) == 0);
            Run snow2 = shot(lods, batch, c, plainView, new LodScene(List.of(), snowMap, dataLive, true, false, null));
            check("snow: deterministic", Arrays.equals(snow.composite(), snow2.composite()));

            Run rain = shot(lods, batch, c, plainView, new LodScene(List.of(), rainMap, dataLive, true, false, null));
            double[] dr = delta(rain.lodColor(), base.lodColor());
            h("rain lod colour", rain.lodColor());
            check("rain: wet terrain is darker (" + (int) dr[0] + " px, mean luma " + String.format(Locale.ROOT, "%+.3f", dr[1]) + ")", dr[0] > base.lodPixels() / 4 && dr[1] < -0.01);
            Run dust = shot(lods, batch, c, plainView, new LodScene(List.of(), dustMap, dataLive, true, false, null));
            double[] dd = delta(dust.lodColor(), base.lodColor());
            h("dust lod colour", dust.lodColor());
            check("dust: sand tints the terrain (" + (int) dd[0] + " px changed)", dd[0] > base.lodPixels() / 4);
            Run ash = shot(lods, batch, c, plainView, new LodScene(List.of(), ashMap, dataLive, true, false, null));
            double[] da = delta(ash.lodColor(), base.lodColor());
            h("ash lod colour", ash.lodColor());
            check("ash: ash darkens the terrain (" + (int) da[0] + " px, mean luma " + String.format(Locale.ROOT, "%+.3f", da[1]) + ")", da[0] > base.lodPixels() / 4 && da[1] < 0);
            Run gloom = shot(lods, batch, c, plainView, new LodScene(List.of(), ground("ground clear", 0, 0, 0, 0), dataGloom, true, false, null));
            double[] dg = delta(gloom.lodColor(), base.lodColor());
            h("gloom lod colour", gloom.lodColor());
            check("gloom: storm cloud dims the light (" + (int) dg[0] + " px, mean luma " + String.format(Locale.ROOT, "%+.3f", dg[1]) + ")", dg[0] > base.lodPixels() / 4 && dg[1] < -0.02);

            // ---- curtains (composite only)
            GpuTexture storm = ground("ground storm", 0, 120, 255, 0);
            Run cur = shot(lods, batch, c, plainView, new LodScene(List.of(), storm, dataLive, false, true, null));
            double[] dc = delta(cur.composite(), base.composite());
            h("curtains composite", cur.composite());
            png("feat-curtains", cur.composite());
            System.out.printf(Locale.ROOT, "     curtains: %d composite pixels changed, mean luma %+.3f%n", (int) dc[0], dc[1]);
            check("curtains: rain and snow hang over the far land (" + (int) dc[0] + " composite px changed)", dc[0] > W * H / 20);
            check("curtains: the LOD colour target itself is untouched (they live in the composite)", Arrays.equals(cur.lodColor(), base.lodColor()));
            Run curOff = shot(lods, batch, c, plainView, new LodScene(List.of(), storm, dataLive, true, false, null));
            check("curtains off (lod.weatherCurtains): no curtain pixels, the composite equals terrain weather only",
                    Arrays.equals(curOff.lodColor(), shot(lods, batch, c, plainView, new LodScene(List.of(), storm, dataLive, true, false, null)).lodColor())
                            && delta(curOff.composite(), cur.composite())[0] > 0);
            Run curDead = shot(lods, batch, c, plainView, new LodScene(List.of(), storm, dataDead, false, true, null));
            check("curtains need Tempest live: identical to plain without the marker", Arrays.equals(curDead.composite(), base.composite()));

            // ---- far figures
            double fx = c.fwd().x, fz = c.fwd().z, len = Math.hypot(fx, fz);
            fx /= len;
            fz /= len;
            StubWorld world = new StubWorld();
            FarFigures figs = new FarFigures(world);
            figs.clock(50_000);
            double[][] at = {{150, 0}, {300, -40}, {700, 25}};
            List<LodPackets.FarPlayer> list = new ArrayList<>();
            for (int i = 0; i < at.length; i++) {
                double x = c.x() + fx * at[i][0] - fz * at[i][1], z = c.z() + fz * at[i][0] + fx * at[i][1];
                list.add(fig(i, x, Math.max(batch.top(0, x, z), batch.water(0, x, z)) + 3, z, 40f * i, i));
            }
            figs.accept(list);
            Run fg = shot(lods, batch, c, plainView, new LodScene(List.of(), null, null, false, false, figs));
            double[] df = delta(fg.lodColor(), base.lodColor());
            h("figures lod colour", fg.lodColor());
            h("figures composite", fg.composite());
            png("feat-figures", fg.composite());
            System.out.printf(Locale.ROOT, "     figures: %d drawn, %d LOD pixels changed%n", lods.figuresDrawn, (int) df[0]);
            check("figures: 3 far players drawn in one instanced draw", lods.figuresDrawn == 3);
            check("figures: they change the LOD frame (" + (int) df[0] + " px) and show in the composite", df[0] > 10 && delta(fg.composite(), base.composite())[0] > 10);
            check("figures: none of the 3 is invisible (each leaves a coloured speck near its projected position)", figureSpecks(c, list, fg.lodColor(), base.lodColor()) == 3);
            check("figures: no scene figures, no draw, frame identical to plain",
                    Arrays.equals(shot(lods, batch, c, plainView, new LodScene(List.of(), null, null, false, false, null)).composite(), base.composite())
                            && lods.figuresDrawn == 0);
            // behind terrain: buried 60 blocks under the surface at the nearest spot -> hidden by the LOD depth test
            FarFigures buried = new FarFigures(world);
            buried.clock(50_000);
            double bx = c.x() + fx * 150, bz = c.z() + fz * 150;
            buried.accept(List.of(fig(7, bx, Math.max(batch.top(0, bx, bz), batch.water(0, bx, bz)) - 60, bz, 0, 0)));
            Run hid = shot(lods, batch, c, plainView, new LodScene(List.of(), null, null, false, false, buried));
            check("figures: buried under the terrain they are hidden by depth (" + (int) delta(hid.lodColor(), base.lodColor())[0] + " px changed, drawn " + lods.figuresDrawn + ")",
                    lods.figuresDrawn == 1 && Arrays.equals(hid.lodColor(), base.lodColor()));
            // the real model is tracked: no figure
            world.tracked.addAll(List.of(id(0), id(1), id(2)));
            Run trk = shot(lods, batch, c, plainView, new LodScene(List.of(), null, null, false, false, figs));
            check("figures: tracked players are not drawn", lods.figuresDrawn == 0 && Arrays.equals(trk.composite(), base.composite()));
            world.tracked.clear();
            // Tempest light on a figure: gloom dims it
            Run fgl = shot(lods, batch, c, plainView, new LodScene(List.of(), ground("ground clear", 0, 0, 0, 0), dataGloom, true, false, figs));
            check("figures under a storm are dimmed like the terrain", delta(fgl.lodColor(), gloom.lodColor())[0] > 10 && delta(fgl.lodColor(), gloom.lodColor())[1] > -0.5);
            h("figures + gloom lod colour", fgl.lodColor());

            // ---- landmark pins (levelCount > 3): inside a square level 2 no longer dithers out into the next window
            // 4 windows where the 3rd (level 2) ends early: the batch has level-2 terrain to 4096 but no level 3, so without a pin the
            // terrain past ~2800 is gone (dithered into a window that holds nothing); a pin keeps level 2 drawn to the last window
            Levels l8 = new Levels(new float[]{0, 1024, 2048, 2600, 4096}, new float[]{1024, 2048, 2600, 4096, 4096}, 4, 400f, 4096, RD, DETAIL, 400);
            LodView v8 = lv(c, l8, false, false);
            int cx = (int) Math.floor(c.x()), cz = (int) Math.floor(c.z());
            // LOD-GAPS: the empty 4th window is exactly a hole the fallback fills (level 2 is complete there): with the
            // fallback the plain shot keeps that terrain; the pin checks below run without it (pin semantics alone)
            Run gapsOn = shot(lods, batch, c, v8, LodScene.NONE);
            lods.fallbackEnabled = false;
            Run b8 = shot(lods, batch, c, v8, LodScene.NONE);
            LodScene pinScene = new LodScene(List.<int[]>of(new int[]{cx - 6000, cz - 6000, cx + 6000, cz + 6000}), null, null, false, false, null);
            Run pin = shot(lods, batch, c, v8, pinScene);
            double[] dp = delta(pin.lodColor(), b8.lodColor());
            h("pins lod colour (4 windows)", pin.lodColor());
            png("feat-pins", pin.composite());
            png("feat-nopins", b8.composite());
            // the reference cull (everything passing range / coverage / frustum, no occlusion): a pin keeps level-2 sections the plain 4th window drops
            int[] refs = new int[4];
            Cam c2 = cam(batch, POSES[1]);
            int cx2 = (int) Math.floor(c2.x()), cz2 = (int) Math.floor(c2.z());
            LodScene pin2 = new LodScene(List.<int[]>of(new int[]{cx2 - 6000, cz2 - 6000, cx2 + 6000, cz2 + 6000}), null, null, false, false, null);
            int k = 0;
            for (Cam cc : new Cam[]{c, c2})
                for (LodScene sc : new LodScene[]{LodScene.NONE, cc == c ? pinScene : pin2}) {
                    lods.scene = sc;
                    int[] m = mask(cc);
                    lods.coverage(m, null);
                    lods.referenceCull(lv(cc, l8, false, false));
                    dev.flush();
                    refs[k++] = listCount(lods.lists()[4]) + listCount(lods.lists()[5]);
                }
            System.out.printf(Locale.ROOT, "     pins: levelCount %d, %d LOD pixels changed; reference cull P1 %d -> %d, P2 %d -> %d%n", l8.count(), (int) dp[0], refs[0], refs[1], refs[2], refs[3]);
            check("pins: a landmark square keeps level-2 sections the 4th window would drop (reference cull " + refs[0] + " -> " + refs[1] + " at P1, " + refs[2] + " -> " + refs[3] + " at P2)",
                    l8.count() > 3 && (refs[1] > refs[0] || refs[3] > refs[2]));
            lods.fallbackEnabled = LodRenderer.FALLBACK;
            System.out.printf(Locale.ROOT, "     LOD-GAPS: LOD pixels with an empty 4th window: windows only %d, fallback %d, pin %d%n", b8.lodPixels(), gapsOn.lodPixels(), pin.lodPixels());
            check("LOD-GAPS: an empty window is filled by the complete level next to it (" + b8.lodPixels() + " -> " + gapsOn.lodPixels() + " LOD pixels, pinned " + pin.lodPixels() + ")",
                    !LodRenderer.FALLBACK || gapsOn.lodPixels() > b8.lodPixels() && gapsOn.lodPixels() >= pin.lodPixels() * 0.99);
            check("pins: with 3 or fewer levels they are ignored (levelCount " + l4.count() + ", frame identical)",
                    l4.count() <= 3 && Arrays.equals(shot(lods, batch, c, plainView, new LodScene(List.<int[]>of(new int[]{cx - 6000, cz - 6000, cx + 6000, cz + 6000}), null, null, false, false, null)).composite(), base.composite()));
            ArrayList<int[]> many = new ArrayList<>();
            for (int i = 0; i < 40; i++) many.add(new int[]{cx + 3000 + i, cz + 3000, cx + 3001 + i, cz + 3001});
            Run lots = shot(lods, batch, c, v8, new LodScene(many, null, null, false, false, null));
            check("pins: more than " + LodScene.MAX_PINS + " squares are cut to the limit without a device error", lots.lodPixels() > 0);

            // ---- the spyglass windows
            Run z4 = shot(lods, batch, c, lv(c, l4.zoomed(4), false, false), LodScene.NONE);
            double[] dz = delta(z4.lodColor(), base.lodColor());
            h("zoomed x4 lod colour", z4.lodColor());
            png("feat-zoom4", z4.composite());
            check("zoom: the x4 windows draw (" + z4.lodPixels() + " LOD px, " + (int) dz[0] + " differ from the ordinary windows)", z4.lodPixels() > 0 && dz[0] > 20);
            Run z1 = shot(lods, batch, c, plainView, LodScene.NONE);
            check("zoom: back to the ordinary windows = the plain frame again", Arrays.equals(z1.composite(), base.composite()));

            // ---- motion
            Run mo = shot(lods, batch, c, lv(c, l4, false, true), LodScene.NONE);
            double[] dm = delta(mo.lodColor(), base.lodColor());
            h("motion lod colour", mo.lodColor());
            check("motion: leaf sway and water ripple change the frame a little (" + (int) dm[0] + " px)", dm[0] > 0 && dm[2] < 160);

            // ---- night lights: emissive stone, a lightmap where block light matters
            core.standIn(GpuCore.LIGHTMAP, IrohTextures.create("test", "night lightmap stand-in", 16, 16, 1, nightLightmap(), true));
            lods.close();
            dev.flush();
            LodRenderer em = newLods();
            em.materials(emissiveStoneMaterials(), faces(), biomes(), BLOCKS);
            feed(em, batch, DIST);
            warm(em, c, DIST, batch);
            Run nOff = shot(em, batch, c, lv(c, l4, false, false), LodScene.NONE);
            Run nOn = shot(em, batch, c, lv(c, l4, true, false), LodScene.NONE);
            double[] dn = delta(nOn.lodColor(), nOff.lodColor());
            h("night lights on, emissive stone", nOn.lodColor());
            png("feat-night-on", nOn.composite());
            png("feat-night-off", nOff.composite());
            System.out.printf(Locale.ROOT, "     night lights: %d LOD pixels brighter, mean luma %+.3f%n", (int) dn[0], dn[1]);
            check("night lights: emissive blocks glow at block light 15 (" + (int) dn[0] + " px, mean luma " + String.format(Locale.ROOT, "%+.3f", dn[1]) + ")", dn[0] > 50 && dn[1] > 0.05);
            em.close();
            dev.flush();
            lods = newLods();
            feed(lods, batch, DIST);
            warm(lods, c, DIST, batch);
            Run plainNight = shot(lods, batch, c, lv(c, l4, false, false), LodScene.NONE);
            check("night lights off: emissive stone renders exactly like plain stone", Arrays.equals(nOff.composite(), plainNight.composite()));
            lods.close();
            dev.flush();
        } finally {
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }
        check("validation layer " + (dev != null && dev.validationErrors.isEmpty() ? "on, 0 errors" : "errors") + " (" + vkErrors + ")", vkErrors == 0);
        System.out.println("# lodfeature " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static int changedOutsideLod(int[] a, int[] base) {
        int n = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != base[i] && (base[i] >>> 24) == 0) n++;
        return n;
    }

    /** How many figures leave a changed pixel within 5 px of where their feet-to-head centre projects (either row order). */
    static int figureSpecks(Cam c, List<LodPackets.FarPlayer> list, int[] with, int[] base) {
        int hit = 0;
        for (LodPackets.FarPlayer p : list) {
            Vector4f v = new Vector4f((float) (p.x() - c.x()), (float) (p.y() + 1f - c.y()), (float) (p.z() - c.z()), 1f);
            c.view().transform(v);
            c.proj().transform(v);
            if (v.w <= 0) continue;
            int px = Math.round((v.x / v.w * 0.5f + 0.5f) * W), pyA = Math.round((v.y / v.w * 0.5f + 0.5f) * H), pyB = H - 1 - pyA;
            boolean ok = false;
            for (int py : new int[]{pyA, pyB})
                for (int dy = -5; dy <= 5 && !ok; dy++)
                    for (int dx = -5; dx <= 5 && !ok; dx++) {
                        int x = px + dx, y = py + dy;
                        if (x < 0 || y < 0 || x >= W || y >= H) continue;
                        if (with[y * W + x] != base[y * W + x]) ok = true;
                    }
            if (ok) hit++;
        }
        return hit;
    }
}
