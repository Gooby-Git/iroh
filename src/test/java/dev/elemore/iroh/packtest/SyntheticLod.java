// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.packtest;

import dev.elemore.iroh.shaderpack.LodPull;
import dev.elemore.iroh.shaderpack.runtime.PackFrameInputs;
import dev.elemore.iroh.shaderpack.runtime.PackLod;
import dev.elemore.iroh.shaderpack.runtime.VkPackBackend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * VL-9 offline LODs: a deterministic far terrain in Iroh's LOD buffer layouts (lod/common.glsl: 24-word section table,
 * page table of 128 pages per section, 1024 quads per page, quads as uvec2, materials / biomes / face tables as uvec4),
 * level-2 sections (128 blocks, 4-block cells) in a ring from 160 to 768 blocks around the synthetic camera: a rolling
 * heightfield with grass, stone slopes, snow tops, glowing columns and water. Opaque lists are count-headed
 * (drawIndirectCount), the water list is a fixed-count one (the T-B path), so both draw forms run.
 */
final class SyntheticLod implements PackLod {

    static final int LEVEL = 2, SPAN = 32 << LEVEL, CELL = 1 << LEVEL, MIN_Y = -64, SY = 1; // section origin y = 64
    static final int GRASS = 1, STONE = 2, WATER = 3, GLOW = 4, SNOW = 5, WATER_TOP = 2; // water surface cell (y 72..76)
    static final double NEAR = 16, FAR = 768 * 1.5 + 1024;
    static final int DISTANCE = 768;

    private final Map<Integer, Long> buffers = new LinkedHashMap<>();
    private final long index;
    private final List<DrawList> opaque = new ArrayList<>(), water = new ArrayList<>();
    final int sections, quads, waterQuads;

    static int rgba(int r, int g, int b) {
        return r | g << 8 | b << 16 | 0xFF << 24;
    }

    static double height(double x, double z) {
        return 72 + 45 * (0.5 + 0.5 * Math.sin(x / 97.0) * Math.cos(z / 131.0)) + 18 * Math.sin((x + 2 * z) / 61.0);
    }

    /** top cell of the column (0..31), -1 = below the section */
    static int top(int wx, int wz) {
        double h = height(wx + CELL * 0.5, wz + CELL * 0.5);
        return Math.max(0, Math.min(31, (int) Math.floor((h - (MIN_Y + SY * SPAN)) / CELL)));
    }

    static int block(int wx, int wz, int t) {
        if (Math.floorMod(wx, 160) < CELL && Math.floorMod(wz, 192) < CELL)
            return GLOW;
        if (t >= 15)
            return SNOW;
        int slope = 0;
        slope = Math.max(slope, Math.abs(t - top(wx + CELL, wz)));
        slope = Math.max(slope, Math.abs(t - top(wx, wz + CELL)));
        return slope >= 2 ? STONE : GRASS;
    }

    static int quad(int u, int v, int s, int w, int h, int dir) {
        return u | v << 5 | s << 10 | (w - 1) << 15 | (h - 1) << 20 | dir << 25;
    }

    SyntheticLod(VkPackBackend gpu, boolean coverage) {
        List<int[]> secs = new ArrayList<>();
        List<int[]> opaqueQ = new ArrayList<>(), waterQ = new ArrayList<>(); // per section: quads (pairs)
        int maxQuads = 0, total = 0, totalWater = 0;
        for (int sx = -6; sx < 6; sx++)
            for (int sz = -6; sz < 6; sz++) {
                double cx = Math.max(sx * SPAN, Math.min(0, sx * SPAN + SPAN)), cz = Math.max(sz * SPAN, Math.min(0, sz * SPAN + SPAN));
                double near = Math.hypot(cx, cz);
                if (near < 160 || near > DISTANCE)
                    continue;
                List<Integer> q = new ArrayList<>(), wq = new ArrayList<>();
                for (int cu = 0; cu < 32; cu++)
                    for (int cv = 0; cv < 32; cv++) {
                        int wx = sx * SPAN + cu * CELL, wz = sz * SPAN + cv * CELL;
                        int t = top(wx, wz);
                        int b = block(wx, wz, t);
                        int light = b == GLOW ? 0xFF : 0x0F;
                        // top face (+Y, dir 3): local (u, plane, v) = (x cell, y, z cell)
                        q.add(quad(cu, cv, t, 1, 1, 3));
                        q.add(b | light << 16);
                        // sides down to each lower neighbour (-X 0, +X 1, -Z 4, +Z 5)
                        int[][] nb = {{-1, 0, 0}, {1, 0, 1}, {0, -1, 4}, {0, 1, 5}};
                        for (int[] n : nb) {
                            int tn = top(wx + n[0] * CELL, wz + n[1] * CELL);
                            if (tn >= t)
                                continue;
                            int dir = n[2], side = b == GLOW ? GLOW : b == SNOW ? STONE : b;
                            if (dir <= 1) // X faces: local (plane, v, u) = (x cell, y, z cell)
                                q.add(quad(cv, tn + 1, cu, 1, t - tn, dir));
                            else // Z faces: local (u, v, plane) = (x cell, y, z cell)
                                q.add(quad(cu, tn + 1, cv, 1, t - tn, dir));
                            q.add(side | light << 16);
                        }
                        if (t < WATER_TOP) {
                            wq.add(quad(cu, cv, WATER_TOP, 1, 1, 3));
                            wq.add(WATER | 0x0F << 16);
                        }
                    }
                int[] qa = q.stream().mapToInt(Integer::intValue).toArray(), wa = wq.stream().mapToInt(Integer::intValue).toArray();
                secs.add(new int[]{sx, SY, sz, LEVEL});
                opaqueQ.add(qa);
                waterQ.add(wa);
                int n = (qa.length + wa.length) / 2;
                maxQuads = Math.max(maxQuads, n);
                total += qa.length / 2;
                totalWater += wa.length / 2;
            }
        sections = secs.size();
        quads = total;
        waterQuads = totalWater;
        int pagesPer = 128;
        ByteBuffer sec = buf(sections * 24 * 4), pages = buf(sections * pagesPer * 4);
        List<int[]> pageWords = new ArrayList<>();
        ByteBuffer opaqueCmds = buf(16 + sections * 20), waterCmds = buf(sections * 20);
        int page = 0;
        opaqueCmds.putInt(0, sections);
        int waterDraws = 0;
        for (int s = 0; s < sections; s++) {
            int[] k = secs.get(s);
            for (int i = 0; i < 4; i++)
                sec.putInt((s * 24 + i) * 4, k[i]);
            int[] qa = opaqueQ.get(s), wa = waterQ.get(s);
            int n = (qa.length + wa.length) / 2;
            int[] all = new int[n * 2];
            System.arraycopy(qa, 0, all, 0, qa.length);
            System.arraycopy(wa, 0, all, qa.length, wa.length);
            for (int p = 0; p * 1024 < n; p++) {
                pages.putInt((s * pagesPer + p) * 4, page++);
                int[] words = new int[2048];
                System.arraycopy(all, p * 2048, words, 0, Math.min(2048, all.length - p * 2048));
                pageWords.add(words);
            }
            int o = 16 + s * 20;
            opaqueCmds.putInt(o, qa.length / 2 * 6).putInt(o + 4, 1).putInt(o + 8, 0).putInt(o + 12, 0).putInt(o + 16, s);
            if (wa.length > 0) {
                int wo = waterDraws++ * 20;
                waterCmds.putInt(wo, wa.length / 2 * 6).putInt(wo + 4, 1).putInt(wo + 8, qa.length / 2 * 6).putInt(wo + 12, 0).putInt(wo + 16, s);
            }
        }
        ByteBuffer quadBuf = buf(Math.max(1, pageWords.size()) * 2048 * 4);
        for (int p = 0; p < pageWords.size(); p++)
            for (int i = 0; i < 2048; i++)
                quadBuf.putInt((p * 2048 + i) * 4, pageWords.get(p)[i]);
        // materials: x top, y side, z bottom colour; w = class (bits 0-1) | tint kind << 2 | emissive 16 | leaves 32 | side tint 64
        ByteBuffer mat = buf(8 * 16);
        int[][] m = {{0, 0, 0, 0}, {rgba(178, 178, 178), rgba(122, 92, 64), rgba(122, 92, 64), 1 << 2},
                {rgba(118, 118, 122), rgba(104, 104, 108), rgba(96, 96, 100), 0}, {rgba(52, 92, 200), rgba(52, 92, 200), rgba(52, 92, 200), 3},
                {rgba(250, 210, 120), rgba(240, 196, 110), rgba(240, 196, 110), 16}, {rgba(242, 246, 250), rgba(220, 226, 232), rgba(200, 200, 205), 0}};
        for (int i = 0; i < m.length; i++)
            for (int c = 0; c < 4; c++)
                mat.putInt((i * 4 + c) * 4, m[i][c]);
        ByteBuffer biome = buf(16);
        biome.putInt(0, rgba(96, 168, 64)).putInt(4, rgba(72, 148, 48)).putInt(8, rgba(60, 110, 200)).putInt(12, 0);
        // faces: 2 uvec4 per block face: [0] texture rectangle (0 = none: the flat colour), [1] = own colour, average, flags (z bit 0: tinted)
        ByteBuffer faces = buf(8 * 6 * 2 * 16);
        for (int b = 0; b < 8; b++)
            for (int d = 0; d < 6; d++) {
                int o = ((b * 6 + d) * 2 + 1) * 16;
                faces.putInt(o, 0xFFFFFFFF).putInt(o + 4, m[Math.min(b, m.length - 1)][d == 3 ? 0 : 1]).putInt(o + 8, b == GRASS ? 1 : 0);
            }
        buffers.put(LodPull.SECTIONS, gpu.rawBuffer(sec));
        buffers.put(LodPull.PAGES, gpu.rawBuffer(pages));
        buffers.put(LodPull.QUADS, gpu.rawBuffer(quadBuf));
        buffers.put(LodPull.MATERIALS, gpu.rawBuffer(mat));
        buffers.put(LodPull.BIOMES, gpu.rawBuffer(biome));
        buffers.put(LodPull.FACES, gpu.rawBuffer(faces));
        if (coverage) { // vista path: nothing real loaded (all zero), the LODs show everywhere
            buffers.put(LodPull.LOADED, gpu.rawBuffer(buf(256 * 256 * 8)));
            buffers.put(LodPull.FADE, gpu.rawBuffer(buf(256 * 256 * 64 * 2)));
        }
        ByteBuffer idx = buf(maxQuads * 6 * 4);
        for (int q = 0; q < maxQuads; q++) {
            int v = q * 4, o = q * 24;
            idx.putInt(o, v).putInt(o + 4, v + 1).putInt(o + 8, v + 2).putInt(o + 12, v + 2).putInt(o + 16, v + 3).putInt(o + 20, v);
        }
        index = gpu.rawBuffer(idx);
        long oc = gpu.rawBuffer(opaqueCmds), wc = gpu.rawBuffer(waterCmds);
        // two opaque lists over the same commands (first half "early", second half with discard), count-headed
        int half = sections / 2;
        opaque.add(new DrawList(oc, 16, 0, 0, half, 20, true)); // fixed count: no header
        opaque.add(new DrawList(oc, 16 + half * 20L, oc, 0, sections - half, 20, false)); // count header says all; clamped to max
        if (waterDraws > 0)
            water.add(new DrawList(wc, 0, 0, 0, waterDraws, 20, false));
    }

    private static ByteBuffer buf(int bytes) {
        return ByteBuffer.allocateDirect(Math.max(16, bytes)).order(ByteOrder.LITTLE_ENDIAN);
    }

    @Override
    public Map<Integer, Long> buffers() {
        return buffers;
    }

    @Override
    public long indexBuffer() {
        return index;
    }

    @Override
    public List<DrawList> opaque() {
        return opaque;
    }

    @Override
    public List<DrawList> water() {
        return water;
    }

    /** the scene's inputs plus these LODs and their frame values ({@code lod == null}: the same scene without LODs) */
    static PackFrameInputs with(PackFrameInputs base, PackLod lod) {
        Map<String, double[]> u = new HashMap<>(base.uniforms());
        double[] cam = u.get("cameraPosition"), proj = u.get("gbufferProjection");
        double[] planes = PackLod.planes(proj);
        PackLod.frameUniforms(u, new PackLod.Frame(cam[0], cam[1], cam[2], MIN_Y, NEAR, FAR, DISTANCE, proj, u.get("gbufferPreviousProjection"),
                new float[]{0, 0, 0, 0, 0}, new float[]{4096, 4096, 4096, 4096, 4096}, 3, 1f, 0, (int) Math.floor(cam[0]) >> 4,
                (int) Math.floor(cam[2]) >> 4, 0f, 0, 300f, planes[0], planes[1]));
        return new PackFrameInputs() {
            public int width() { return base.width(); }
            public int height() { return base.height(); }
            public Map<String, double[]> uniforms() { return u; }
            public Set<String> suppliedImages() { return base.suppliedImages(); }
            public float[] image(String n) { return base.image(n); }
            public int[] extent(String n) { return base.extent(n); }
            public String startStage() { return base.startStage(); }
            public double frameSeconds() { return base.frameSeconds(); }
            public List<Geometry> geometry() { return base.geometry(); }
            public long geometryVersion() { return base.geometryVersion(); }
            public Set<String> geometryTextures() { return base.geometryTextures(); }
            public PackLod lod() { return lod; }
        };
    }
}
