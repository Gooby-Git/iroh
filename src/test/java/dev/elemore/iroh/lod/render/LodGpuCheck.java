// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's GpuLodCheck (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.*;
import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.client.ResidencyBudget;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/**
 * Iroh port M3, offline: Vista's whole Vulkan back end ({@link LodRenderer}) on lavapipe through Iroh's api 4.1, fed a batch
 * recorded from Vista's own seed search ({@link LodBatch}; no game). Checks:
 * <ol>
 *   <li>goldens: the composited frame at two camera poses x two LOD distances (2048 and 4096; full detail 1024, the
 *       Proctor clone bounds), and the same frame twice (determinism);</li>
 *   <li>equivalences: occlusion culling on vs off and depth prefill on vs off give the same image; the GPU's visible set
 *       equals a CPU frustum + Hi-Z reference (borderline float cases counted apart); draw counts equal the CPU count;
 *       no seam pixels at the real-terrain hand-over; LOD fog equals the vanilla linear fog of the given fog state;</li>
 *   <li>memory: everything under owner "vista", inside the 40 % share; a small share steps down the ladder (fewer levels,
 *       less detail) and still draws; zero bytes after owner death;</li>
 *   <li>relative pass costs on lavapipe (mesh / cull / draw / Hi-Z / composite) at 2048 and 4096.</li>
 * </ol>
 * {@code ./gradlew gpuLodTest [-Pgolden=h1,h2,h3,h4]}; last line "# gpulod PASS n/n".
 */
public final class LodGpuCheck {
    static int pass, fail, vkErrors;
    static final int W = 480, H = 270, RD = 192, DETAIL = 1024, BLEND = 32;
    static final float FOV = (float) Math.toRadians(70);
    static final float[] SKY = {0.53f, 0.70f, 0.95f};
    static final List<String> hashes = new ArrayList<>();
    static final String VISTA_GOLDENS = "721766f93617f245a8dee4eec1502123c47660c4ddc2e9ac487663ae757623e5,"
            + "b24faa99fd9e8e8e5d869808981582a43a514f2d135fd3ffcba665c1b8c28798,"
            + "e879a3a752bff7aa726708ea729c44e4e7dd11a1f981022db099783605d68a57,"
            + "b2ca0e9724ef23a9f4a618feaffb0a4f0916e925ab9fdc7d4203bab1b93224e9";
    /**
     * LOD-GAPS: the same frames with the column fallback on (the default). P1 is unchanged; at P2 the fallback fills holes
     * Vista's image had (2048: 388 px sky -> terrain, 4096: 820 px; 0 px terrain -> sky; the rest is terrain drawn by the
     * complete neighbour level instead of a partial one). With -PlodFallback=off Vista's goldens hold bit for bit.
     */
    static final String GAPS_GOLDENS = "721766f93617f245a8dee4eec1502123c47660c4ddc2e9ac487663ae757623e5,"
            + "65f01fbadbc15315f9d256ddec3394d5bd6b5c12a6fd046b33bfd11c4b628b35,"
            + "e879a3a752bff7aa726708ea729c44e4e7dd11a1f981022db099783605d68a57,"
            + "c5e0954fdbfc919aa0deccfd92011f889dd6979b74168917c0640c027f58b16c";
    static Path out;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static final LodBatch.Pose[] POSES = {
            new LodBatch.Pose("P1", 8, 8, 20f, -9f, 28),
            new LodBatch.Pose("P2", 900, -700, 205f, -6f, 40)};

    // ------------------------------------------------------------------------------------------------ test world

    static final int BLOCKS = 7;

    /** Materials.blocks layout: top, side, bottom colour, flags (mesh class, tint, canonical id). */
    static int[] materials() {
        int[] m = new int[BLOCKS * 4];
        int[][] c = {{0, 0, 0}, {0xFF808080, 0xFF808080, 0xFF808080}, {0xFF3B5A86, 0xFF3B5A86, 0xFF3B5A86}, {0xFF55A060, 0xFF3B5A86, 0xFF3B5A86},
                {0xFFA0D8DB, 0xFFA0D8DB, 0xFFA0D8DB}, {0xFFE07040, 0xFFE07040, 0xFFE07040}, {0xFFFFFAFA, 0xFFFFFAFA, 0xFFFFFAFA}};
        for (int b = 1; b < BLOCKS; b++) {
            int cls = b == LodBatch.WATER ? 3 : 1;
            int tint = b == LodBatch.GRASS ? 1 : b == LodBatch.WATER ? 3 : 0;
            m[b * 4] = c[b][0];
            m[b * 4 + 1] = c[b][1];
            m[b * 4 + 2] = c[b][2];
            m[b * 4 + 3] = cls | tint << 2 | b << 16;
        }
        return m;
    }

    /** Sprite (col, row) in the 4 x 4 grid of the 64 x 64 stand-in atlas for a block face. */
    static int sprite(int b, int dir) {
        return switch (b) {
            case LodBatch.STONE -> 0;
            case LodBatch.DIRT -> 1;
            case LodBatch.GRASS -> dir == 3 ? 2 : dir == 2 ? 1 : 3;
            case LodBatch.SAND -> 4;
            case LodBatch.WATER -> 5;
            default -> 6;
        };
    }

    /** Materials.faces layout (FACE_INTS 8 per face): sprite origin / size in 1/65535 of the atlas, tint flags, averages. */
    static int[] faces() {
        int[] f = new int[BLOCKS * 6 * 8];
        for (int b = 1; b < BLOCKS; b++)
            for (int d = 0; d < 6; d++) {
                int s = sprite(b, d), i = (b * 6 + d) * 8;
                int ox = (s % 4) * 16 * 65535 / 64, oy = (s / 4) * 16 * 65535 / 64, sz = 16 * 65535 / 64;
                boolean tinted = b == LodBatch.GRASS && d == 3 || b == LodBatch.WATER;
                f[i] = ox | oy << 16;
                f[i + 1] = sz | sz << 15 | (tinted ? 0x40000000 : 0);
                f[i + 4] = 0xFFFFFFFF;                 // own tint colour
                f[i + 5] = materials()[b * 4 + (d == 3 ? 0 : d == 2 ? 2 : 1)]; // average
                f[i + 6] = tinted ? 1 : 0;             // biome tint applies
                f[i + 7] = b == LodBatch.GRASS && d != 2 && d != 3 ? 1 : 0; // cap side
            }
        return f;
    }

    static int[] biomes() {
        int[] b = new int[256 * 4];
        int[][] c = {{0xFF5BB04F, 0xFF4F9A3A, 0xFFE2763F}, {0xFF6A9E5A, 0xFF5A8E3A, 0xFFB86A2A}, {0xFF80B497, 0xFF60A17B, 0xFFD6873D}};
        for (int i = 0; i < 3; i++) for (int k = 0; k < 3; k++) b[i * 4 + k] = c[i][k];
        return b;
    }

    /** 64 x 64 RGBA8 atlas with all 7 mip levels: seven 16 x 16 sprites with a little texture. */
    static ByteBuffer atlas() {
        int total = 0;
        for (int l = 0; l < 7; l++) total += (64 >> l) * (64 >> l) * 4;
        ByteBuffer b = ByteBuffer.allocateDirect(total).order(ByteOrder.LITTLE_ENDIAN);
        int[] base = {0xFF7A7A7A, 0xFF4A6C8E, 0xFFB8B8B8, 0xFF4A7C5E, 0xFF9CD3DA, 0xFFFFFFFF, 0xFFF0F0F0, 0xFF000000};
        int[][] lvl = new int[7][];
        lvl[0] = new int[64 * 64];
        for (int y = 0; y < 64; y++)
            for (int x = 0; x < 64; x++) {
                int s = (y / 16) * 4 + x / 16;
                int c = base[Math.min(s, 7)];
                int n = ((x * 7 + y * 13) ^ (x * y)) % 5 - 2; // a fixed pattern
                if (s == 3 && (y % 16) < 4) c = 0xFF4FA060; // grass side: green band over dirt
                int r = clamp((c & 255) + n * 6), g = clamp(((c >> 8) & 255) + n * 6), bl = clamp(((c >> 16) & 255) + n * 6);
                lvl[0][y * 64 + x] = 0xFF000000 | bl << 16 | g << 8 | r;
            }
        for (int l = 1; l < 7; l++) {
            int w = 64 >> l, pw = w * 2;
            lvl[l] = new int[w * w];
            for (int y = 0; y < w; y++)
                for (int x = 0; x < w; x++) {
                    int[] p = {lvl[l - 1][(2 * y) * pw + 2 * x], lvl[l - 1][(2 * y) * pw + 2 * x + 1], lvl[l - 1][(2 * y + 1) * pw + 2 * x], lvl[l - 1][(2 * y + 1) * pw + 2 * x + 1]};
                    int o = 0;
                    for (int ch = 0; ch < 4; ch++) {
                        int sum = 0;
                        for (int q : p) sum += (q >>> (ch * 8)) & 255;
                        o |= ((sum + 2) / 4) << (ch * 8);
                    }
                    lvl[l][y * w + x] = o;
                }
        }
        for (int[] l : lvl) for (int v : l) b.putInt(v);
        return b.flip();
    }

    static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    /** 16 x 16 lightmap stand-in: (block, sky) -> grey, linear. */
    static ByteBuffer lightmap() {
        ByteBuffer b = ByteBuffer.allocateDirect(16 * 16 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int sky = 0; sky < 16; sky++)
            for (int bl = 0; bl < 16; bl++) {
                int v = clamp(40 + Math.max(sky, bl) * 14);
                b.putInt(0xFF000000 | v << 16 | v << 8 | v);
            }
        return b.flip();
    }

    // ------------------------------------------------------------------------------------------------ camera, coverage, main stand-in

    record Cam(double x, double y, double z, Matrix4f proj, Matrix4f view, Vector3f fwd) {}

    static Cam cam(LodBatch b, LodBatch.Pose p) {
        int top = Math.max(b.top(0, p.x(), p.z()), b.water(0, p.x(), p.z()));
        double y = top + p.above();
        double yaw = Math.toRadians(p.yaw()), pitch = Math.toRadians(p.pitch());
        Vector3f fwd = new Vector3f((float) (-Math.sin(yaw) * Math.cos(pitch)), (float) Math.sin(pitch), (float) (Math.cos(yaw) * Math.cos(pitch)));
        Matrix4f view = new Matrix4f().lookAlong(fwd, new Vector3f(0, 1, 0));
        Matrix4f proj = new Matrix4f().perspective(FOV, (float) W / H, 0.05f, Float.POSITIVE_INFINITY, true); // Iroh: zZeroToOne, infinite far
        return new Cam(p.x(), y, p.z(), proj, view, fwd);
    }

    /** The loaded-chunk mask: every section of every chunk whose centre is inside the render distance (all 24 section bits). */
    static int[] mask(Cam c) {
        int[] m = new int[256 * 256 * 2];
        int ccx = (int) Math.floor(c.x) >> 4, ccz = (int) Math.floor(c.z) >> 4;
        for (int dz = -RD / 16 - 1; dz <= RD / 16 + 1; dz++)
            for (int dx = -RD / 16 - 1; dx <= RD / 16 + 1; dx++) {
                int cx = ccx + dx, cz = ccz + dz;
                if (Math.hypot(cx * 16 + 8 - c.x, cz * 16 + 8 - c.z) > RD) continue;
                int i = ((cz & 255) * 256 + (cx & 255)) * 2;
                m[i] = 0x00FFFFFF; // sections 0..23 (y -64 .. 320)
            }
        return m;
    }

    /** coverage.glsl realCoverage for a world point: is the real section drawn there (fade done)? */
    static boolean realHere(Cam c, int[] mask, double wx, double wy, double wz, int minY) {
        int sx = (int) Math.floor(wx / 16), sy = (int) Math.floor(wy / 16), sz = (int) Math.floor(wz / 16);
        double lox = sx * 16 - 1 - c.x, loy = sy * 16 - 1 - c.y, loz = sz * 16 - 1 - c.z;
        double nx = Math.max(Math.max(lox, -(lox + 18)), 0), ny = Math.max(Math.max(loy, -(loy + 18)), 0), nz = Math.max(Math.max(loz, -(loz + 18)), 0);
        if (nx * nx + nz * nz >= RD * RD || ny >= RD) return false;
        int ccx = (int) Math.floor(c.x) >> 4, ccz = (int) Math.floor(c.z) >> 4;
        if (Math.abs(sx - ccx) > Math.min(127, RD / 16 + 2) || Math.abs(sz - ccz) > Math.min(127, RD / 16 + 2)) return false;
        int y = sy - (minY >> 4);
        if (y < 0 || y > 63) return false;
        int word = mask[((sz & 255) * 256 + (sx & 255)) * 2 + (y < 32 ? 0 : 1)];
        return ((word >>> (y & 31)) & 1) != 0;
    }

    static Vector3f ray(Cam c, int px, int py) {
        Matrix4f inv = new Matrix4f(c.proj).mul(c.view).invert();
        Vector4f p = new Vector4f((px + 0.5f) / W * 2 - 1, (py + 0.5f) / H * 2 - 1, 0.5f, 1f);
        inv.transform(p);
        return new Vector3f(p.x / p.w, p.y / p.w, p.z / p.w).normalize();
    }

    /** CPU march: first hit of the ray with the batch's level-0 ground (block accurate), or -1. {@code real}: only where the real terrain is drawn. */
    static double march(LodBatch b, Cam c, int[] mask, Vector3f d, double maxDist, boolean real, boolean lodLevels, Levels lv) {
        for (double t = 0.3; t < maxDist; t += 0.25) {
            double x = c.x + d.x * t, y = c.y + d.y * t, z = c.z + d.z * t;
            if (y < b.minY) return t;
            int level = 0;
            if (lodLevels) {
                double hd = Math.hypot(x - c.x, z - c.z);
                while (level + 1 < lv.count() && hd > lv.end()[level]) level++;
            }
            int top = lodLevels ? b.cellTop(level, x, z) : b.top(0, x, z);
            if (top == Integer.MIN_VALUE) continue;
            if (y < top) {
                if (real && !realHere(c, mask, x, y, z, b.minY)) return -1;
                return t;
            }
            if (real && Math.hypot(x - c.x, z - c.z) > RD + 24) return -1;
        }
        return -1;
    }

    /** Main colour + depth standing in for the game's frame at AFTER_OPAQUE_TERRAIN: real terrain inside the render distance, sky beyond. */
    static ByteBuffer[] mainStandIn(LodBatch b, Cam c, int[] mask) {
        ByteBuffer col = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.LITTLE_ENDIAN), dep = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int py = 0; py < H; py++)
            for (int px = 0; px < W; px++) {
                Vector3f d = ray(c, px, py);
                double t = march(b, c, mask, d, RD * 1.6, true, false, null);
                if (t < 0) {
                    col.putInt(rgba(SKY[0], SKY[1], SKY[2]));
                    dep.putFloat(1f);
                } else {
                    double wy = c.y + d.y * t;
                    float shade = (float) (0.55 + 0.35 * Math.max(0, Math.min(1, (wy - 40) / 120)));
                    col.putInt(rgba(0.30f * shade, 0.62f * shade, 0.28f * shade));
                    double w = t * d.dot(c.fwd);
                    dep.putFloat((float) (1 - 0.05 / w)); // Iroh's main depth: 1 - near / view distance
                }
            }
        return new ByteBuffer[]{col.flip(), dep.flip()};
    }

    static int rgba(float r, float g, float b) {
        return 0xFF000000 | Math.round(b * 255) << 16 | Math.round(g * 255) << 8 | Math.round(r * 255);
    }

    // ------------------------------------------------------------------------------------------------ frames

    static HeadlessGpuDevice dev;
    static GpuCore core;
    static RenderTargetHandle mainC, mainD;

    static LodView view(Cam c, int distance, boolean occlusion, boolean prefill, float fogStart, float fogEnd) {
        return new LodView(c.x, c.y, c.z, c.proj, c.view, Levels.of(distance, RD, DETAIL, BLEND), fogStart, fogEnd, 0,
                new float[]{0.70f, 0.80f, 0.95f, 1f}, RD, 12.5f, occlusion, prefill, 1f, 1f, false, false);
    }

    /** The feed of the renderer under test (one at a time). */
    static BatchFeed feed;

    static void frame(LodRenderer lods, LodView v, ByteBuffer[] main) {
        core.frameStart();
        lods.beginFrame();
        feed.frame();
        lods.prepare();
        IrohTargets.upload(mainC, main[0]);
        IrohTargets.upload(mainD, main[1]);
        lods.render(v);
        dev.flush();
    }

    static int[] pixels(RenderTargetHandle t) {
        ByteBuffer b = IrohTargets.readback(t).order(ByteOrder.LITTLE_ENDIAN);
        int[] o = new int[W * H];
        for (int i = 0; i < o.length; i++) o[i] = b.getInt(i * 4);
        return o;
    }

    static float[] floats(RenderTargetHandle t) {
        ByteBuffer b = IrohTargets.readback(t).order(ByteOrder.LITTLE_ENDIAN);
        float[] o = new float[W * H];
        for (int i = 0; i < o.length; i++) o[i] = b.getFloat(i * 4);
        return o;
    }

    static int[] ints(GpuBuffer b, long off, int n) {
        ByteBuffer r = dev.readBuffer(core.nativeBuffer(b), off, n * 4);
        int[] o = new int[n];
        for (int i = 0; i < n; i++) o[i] = r.getInt(i * 4);
        return o;
    }

    static int listCount(GpuBuffer b) {
        int s = 0;
        for (int v : ints(b, 0, 40)) s += v;
        return s;
    }

    static String sha(int[] px) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer b = ByteBuffer.allocate(px.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : px) b.putInt(v);
        md.update(b.array());
        StringBuilder s = new StringBuilder();
        for (byte x : md.digest()) s.append(String.format("%02x", x));
        return s.toString();
    }

    static void png(String name, int[] px) throws Exception {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                int v = px[(H - 1 - y) * W + x]; // row 0 is the bottom (GL orientation, like Iroh's scene target)
                img.setRGB(x, y, (v & 255) << 16 | ((v >> 8) & 255) << 8 | ((v >> 16) & 255));
            }
        ImageIO.write(img, "png", out.resolve(name + ".png").toFile());
    }

    static int diff(int[] a, int[] b) {
        int n = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) n++;
        return n;
    }

    // ------------------------------------------------------------------------------------------------ CPU references

    /** cull.comp's candidate + occlusion tests in Java floats; returns {visible, borderline} per slot. */
    static int[] cpuVisible(int[] sec, int slot, Cam c, LodView v, Levels lv, int[] mask, float[] hiz, int[][] dims, int minY, boolean[] border) {
        return cpuVisible(sec, slot, c, v, lv, mask, hiz, dims, minY, border, null);
    }

    /** @param st LOD-GAPS: the renderer's column table as the GPU holds it (LevelChoice.cull's fallback part), null = off */
    static int[] cpuVisible(int[] sec, int slot, Cam c, LodView v, Levels lv, int[] mask, float[] hiz, int[][] dims, int minY, boolean[] border,
                            LevelChoice.States st) {
        int base = slot * 24;
        int flags = sec[base + 5];
        if ((flags & 3) != 3) return null;
        int level = sec[base + 3];
        int bx = (int) Math.floor(c.x), by = (int) Math.floor(c.y), bz = (int) Math.floor(c.z);
        float fx = (float) (c.x - bx), fy = (float) (c.y - by), fz = (float) (c.z - bz);
        float span = 32 << level;
        int si = 32 << level;
        float[] lo = {(sec[base] * si - bx) - fx, (minY + sec[base + 1] * si - by) - fy, (sec[base + 2] * si - bz) - fz};
        float[] hi = {lo[0] + span, lo[1] + span, lo[2] + span};
        boolean cand = level < lv.count() || st != null;
        boolean edge = false;
        if (cand) {
            float nx = Math.max(Math.max(lo[0], -hi[0]), 0), nz = Math.max(Math.max(lo[2], -hi[2]), 0);
            float dmin = (float) Math.sqrt(nx * nx + nz * nz);
            float ax = Math.max(Math.abs(lo[0]), Math.abs(hi[0])), az = Math.max(Math.abs(lo[2]), Math.abs(hi[2]));
            float dmax = (float) Math.sqrt(ax * ax + az * az);
            float from = level == 0 ? 0 : lv.start()[level] - lv.band() * 0.5f;
            float to = level == lv.count() - 1 ? lv.end()[level] : lv.end()[level] + lv.band() * 0.5f;
            cand = level < lv.count() && !(dmax < from || dmin > to);
            if (Math.abs(dmax - from) < 0.01f || Math.abs(dmin - to) < 0.01f) edge = true;
            if (st != null) cand |= LevelChoice.cull(lv, level, sec[base], sec[base + 2], dmin, dmax, false, st, true)[1];
        }
        if (cand && level == 0) {
            float ax = Math.max(Math.abs(lo[0]), Math.abs(hi[0])) + 1, ay = Math.max(Math.abs(lo[1]), Math.abs(hi[1])) + 1, az = Math.max(Math.abs(lo[2]), Math.abs(hi[2])) + 1;
            if (ax * ax + az * az < (float) RD * RD && ay < RD) {
                boolean all = true;
                int cx = sec[base] * 2, cz = sec[base + 2] * 2, sy = sec[base + 1];
                for (int k = 0; k < 8 && all; k++) all = sectionDrawn(c, mask, cx + (k & 1), sy * 2 + ((k >> 1) & 1), cz + (k >> 2));
                if (all) cand = false;
            }
        }
        Matrix4f vp = new Matrix4f(c.proj).mul(c.view);
        Vector4f p = new Vector4f();
        for (int i = 0; i < 4 && cand; i++) {
            vp.frustumPlane(i, p);
            float qx = p.x >= 0 ? hi[0] : lo[0], qy = p.y >= 0 ? hi[1] : lo[1], qz = p.z >= 0 ? hi[2] : lo[2];
            float dd = p.x * qx + p.y * qy + p.z * qz + p.w;
            if (dd < 0) cand = false;
            if (Math.abs(dd) < 1e-3f * span) edge = true;
        }
        boolean visible = cand;
        if (cand && v.occlusion()) {
            float[] mn = {1e9f, 1e9f}, mx = {-1e9f, -1e9f};
            float nearest = 1e30f;
            boolean straddle = false;
            for (int i = 0; i < 8; i++) {
                Vector4f q = new Vector4f((i & 1) != 0 ? hi[0] : lo[0], (i & 2) != 0 ? hi[1] : lo[1], (i & 4) != 0 ? hi[2] : lo[2], 1f);
                vp.transform(q);
                if (q.w < 0.5f) { straddle = true; if (Math.abs(q.w - 0.5f) < 1e-3f) edge = true; break; }
                mn[0] = Math.min(mn[0], q.x / q.w);
                mn[1] = Math.min(mn[1], q.y / q.w);
                mx[0] = Math.max(mx[0], q.x / q.w);
                mx[1] = Math.max(mx[1], q.y / q.w);
                nearest = Math.min(nearest, q.w);
            }
            if (!straddle) {
                float u0x = Math.max(0, Math.min(1, mn[0] * 0.5f + 0.5f)), u0y = Math.max(0, Math.min(1, mn[1] * 0.5f + 0.5f));
                float u1x = Math.max(0, Math.min(1, mx[0] * 0.5f + 0.5f)), u1y = Math.max(0, Math.min(1, mx[1] * 0.5f + 0.5f));
                float pxw = (u1x - u0x) * W, pxh = (u1y - u0y) * H;
                double lg = Math.log(Math.max(Math.max(pxw, pxh), 1f)) / Math.log(2);
                if (Math.abs(lg - Math.rint(lg)) < 1e-4) edge = true;
                int lvl = Math.max(0, Math.min(dims.length - 1, (int) Math.ceil(lg)));
                int[] d = dims[lvl];
                int p0x = Math.min((int) Math.floor(u0x * W) >> lvl, d[0] - 1), p0y = Math.min((int) Math.floor(u0y * H) >> lvl, d[1] - 1);
                int p1x = Math.min((int) Math.floor(Math.min(u1x * W, W - 1f)) >> lvl, d[0] - 1), p1y = Math.min((int) Math.floor(Math.min(u1y * H, H - 1f)) >> lvl, d[1] - 1);
                float far = 0;
                for (int y = p0y; y <= p1y; y++) for (int x = p0x; x <= p1x; x++) far = Math.max(far, hiz[d[2] + y * d[0] + x]);
                float thr = far * 1.001f + 0.5f;
                if (Math.abs(nearest - thr) < 1e-3f * Math.max(1, nearest)) edge = true;
                visible = !(nearest > thr);
            }
        }
        border[0] = edge;
        return new int[]{visible ? 1 : 0, cand ? 1 : 0};
    }

    static boolean sectionDrawn(Cam c, int[] mask, int cx, int sy, int cz) {
        int ccx = (int) Math.floor(c.x) >> 4, ccz = (int) Math.floor(c.z) >> 4, lr = Math.min(127, RD / 16 + 2);
        if (Math.abs(cx - ccx) > lr || Math.abs(cz - ccz) > lr || sy < 0 || sy > 63) return false;
        int word = mask[((cz & 255) * 256 + (cx & 255)) * 2 + (sy < 32 ? 0 : 1)];
        return ((word >>> (sy & 31)) & 1) != 0;
    }

    // ------------------------------------------------------------------------------------------------ main

    record Run(int[] composite, int[] lodColor, float[] lodDepth, Map<String, Double> costs) {
        /** A LOD fragment landed here (the colour target is cleared to alpha 0; the prefill writes depth only). */
        boolean lod(int i) {
            return (lodColor[i] >>> 24) != 0;
        }

        int lodPixels() {
            int n = 0;
            for (int i = 0; i < lodColor.length; i++) if (lod(i)) n++;
            return n;
        }
    }

    static final String[] PASSES = {"mesh", "cull A", "draw A", "hiz", "cull B", "draw B", "composite"};

    static Map<String, double[]> marks() {
        Map<String, double[]> m = new LinkedHashMap<>();
        for (String p : PASSES) m.put(p, core.profileMean(LodRenderer.OWNER, p));
        return m;
    }

    static Map<String, Double> since(Map<String, double[]> before) {
        Map<String, Double> o = new LinkedHashMap<>();
        for (String p : PASSES) {
            double[] a = before.get(p), b = core.profileMean(LodRenderer.OWNER, p);
            double n = b[1] - a[1];
            o.put(p, n <= 0 ? 0 : (b[0] * b[1] - a[0] * a[1]) / n);
        }
        return o;
    }

    static Run render(LodRenderer lods, Cam c, int distance, boolean occlusion, boolean prefill, float fogStart, float fogEnd, int frames, LodBatch b) {
        int[] mask = mask(c);
        lods.coverage(mask, null);
        ByteBuffer[] main = mainStandIn(b, c, mask);
        LodView v = view(c, distance, occlusion, prefill, fogStart, fogEnd);
        Map<String, double[]> before = marks();
        for (int i = 0; i < frames; i++) frame(lods, v, main);
        core.frameStart(); // fold the last frame's timestamps
        Map<String, Double> costs = since(before);
        return new Run(pixels(mainC), pixels(lods.targets()[0]), floats(lods.targets()[1]), costs);
    }

    static void feed(LodRenderer lods, LodBatch b, int distance) {
        int levels = Levels.of(distance, RD, DETAIL, BLEND).count();
        for (var e : b.sections.entrySet()) if (e.getKey().level() < levels) feed.offer(e.getKey(), e.getValue(), false);
    }

    static Map<String, Double> warm(LodRenderer lods, Cam c, int distance, LodBatch b) {
        int[] mask = mask(c);
        lods.coverage(mask, null);
        ByteBuffer[] main = mainStandIn(b, c, mask);
        LodView v = view(c, distance, true, true, 1e9f, 1e9f);
        Map<String, double[]> before = marks();
        int frames = 0;
        long t0 = System.nanoTime();
        while ((feed.queued() > 0 || lods.remeshQueued() > 0) && frames < 2000) {
            frame(lods, v, main);
            frames++;
        }
        core.frameStart();
        System.out.printf(Locale.ROOT, "     warm-up: %d frames, %d sections resident, %.1f s%n", frames, lods.resident(), (System.nanoTime() - t0) / 1e9);
        return since(before);
    }

    static final List<ResidencyBudget.Rung> TEST_LADDER = List.of(
            new ResidencyBudget.Rung("test-full", 16384, 96L << 20, 128L << 20, 4096, 64, 5, 1),
            new ResidencyBudget.Rung("test-half", 8192, 40L << 20, 48L << 20, 2048, 32, 2, 2),
            new ResidencyBudget.Rung("test-min", 4096, 16L << 20, 24L << 20, 1024, 16, 1, 2));
    static final long STAGING = 16L << 20;

    static LodRenderer newLods() {
        LodRenderer l = new LodRenderer(core, -64, TEST_LADDER, BLOCKS, core.ownerShareBytes(), BatchFeed.ALLOW, STAGING);
        l.materials(materials(), faces(), biomes(), BLOCKS);
        feed = new BatchFeed(l);
        return l;
    }

    static void install(double share) throws Exception {
        dev = new HeadlessGpuDevice(1L << 30, false);
        core = installShare(dev, share);
        core.resize(W, H);
        mainC = IrohTargets.create("test", "main colour stand-in", IrohTargets.Format.RGBA8, W, H);
        mainD = IrohTargets.create("test", "main depth stand-in", IrohTargets.Format.DEPTH32F, W, H);
        core.standInMain(mainC, mainD);
        GpuTexture at = IrohTextures.create("test", "block atlas stand-in", 64, 64, 7, atlas(), false);
        GpuTexture lm = IrohTextures.create("test", "lightmap stand-in", 16, 16, 1, lightmap(), true);
        core.standIn(GpuCore.BLOCK_ATLAS, at);
        core.standIn(GpuCore.LIGHTMAP, lm);
    }

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(System.getProperty("seed", "12345"));
        out = Path.of(System.getProperty("iroh.lod.gpuOut", "build/lodgpu"));
        Files.createDirectories(out);
        if (!LodBatch.available()) {
            System.out.println("SKIP Vista's recorded seed batch is missing: " + LodBatch.file() + " (-Plodbatch=<file>)");
            System.out.println("# lodgpu SKIP (no batch)");
            System.exit(0);
        }
        LodBatch batch = LodBatch.read(LodBatch.file());
        int[] perLevel = new int[5];
        for (SectionKey k : batch.sections.keySet()) perLevel[k.level()]++;
        System.out.println("     batch seed " + seed + ": " + batch.sections.size() + " sections (per level " + Arrays.toString(perLevel) + "), "
                + batch.columns.size() + " columns");
        check("seed batch made from Vista's seed search (sections at every level of a 4096 window)", perLevel[0] > 0 && perLevel[1] > 0 && perLevel[2] > 0);

        // ================================================================ main run: share 0.40
        install(GpuCore.OWNER_SHARE);
        long baseline = dev.allocatedBytes();
        try {
            LodRenderer lods = newLods();
            check("all " + 14 + " Vista programs generated from the GL sources compile and build (rung " + lods.rung.name() + ")", true);
            Cam c1 = cam(batch, POSES[0]), c2 = cam(batch, POSES[1]);
            Map<String, Map<String, Double>> costs = new LinkedHashMap<>();
            for (int distance : new int[]{2048, 4096}) {
                if (distance == 4096) { // the farther level's sections join
                    feed.close();
                    lods.close();
                    dev.flush();
                    lods = newLods();
                }
                feed(lods, batch, distance);
                Map<String, Double> warm = warm(lods, c1, distance, batch);
                Run r1 = render(lods, c1, distance, true, true, 1e9f, 1e9f, 4, batch);
                Run r2 = render(lods, c2, distance, true, true, 1e9f, 1e9f, 4, batch);
                Map<String, Double> cost = new LinkedHashMap<>(r1.costs());
                cost.put("mesh", warm.get("mesh"));
                costs.put(distance + "", cost);
                for (Object[] pr : new Object[][]{{"P1", r1}, {"P2", r2}}) {
                    Run r = (Run) pr[1];
                    String h = sha(r.composite());
                    hashes.add(h);
                    png("composite-" + pr[0] + "-" + distance, r.composite());
                    png("lod-" + pr[0] + "-" + distance, r.lodColor());
                    int lodPx = r.lodPixels();
                    System.out.println("     " + pr[0] + " @ " + distance + ": composite sha256 " + h + ", LOD pixels " + lodPx);
                    check(pr[0] + " @ " + distance + ": LODs drawn (" + lodPx + " of " + W * H + " pixels)", lodPx > W * H / 50);
                }
                if (distance == 2048) {
                    // determinism: the same pose again
                    Run again = render(lods, c1, distance, true, true, 1e9f, 1e9f, 4, batch);
                    check("determinism: P1 @ 2048 rendered again is bit-identical (" + diff(again.composite(), r1.composite()) + " pixels differ)",
                            Arrays.equals(again.composite(), r1.composite()));
                    equivalences(lods, batch, c1, distance, r1);
                    equivalences(lods, batch, c2, distance, r2);
                    fogChecks(lods, batch, c1, distance);
                }
                if (distance == 4096) {
                    Levels lv = Levels.of(4096, RD, DETAIL, BLEND);
                    check("4096 window has " + lv.count() + " levels (cascade L0-L" + (lv.count() - 1) + ")", lv.count() == 3);
                }
            }
            // memory
            long held = core.ownerBytes(LodRenderer.OWNER), share = core.ownerShareBytes();
            System.out.println("     memory: vista holds " + (held >> 20) + " MiB in " + core.ownerResources(LodRenderer.OWNER) + " objects (share "
                    + (share >> 20) + " MiB; device " + (dev.allocatedBytes() >> 20) + " MiB)");
            check("memory: every Vista object is owner \"vista\" and inside its share", held > 0 && held <= share
                    && core.ownerResources(LodRenderer.OWNER) + core.ownerResources("test") == core.liveResources());
            int freed = core.freeOwner(LodRenderer.OWNER);
            core.freeOwner("test");
            dev.flush();
            check("owner death: " + freed + " Vista objects freed, device memory back to the baseline (" + (dev.allocatedBytes() - baseline) + " bytes left)",
                    core.ownerBytes(LodRenderer.OWNER) == 0 && dev.allocatedBytes() - baseline <= 0);
            System.out.println("     pass costs on lavapipe (ms, relative only; mesh = mean over warm-up frames):");
            for (var e : costs.entrySet()) {
                StringBuilder s = new StringBuilder("       distance " + e.getKey() + ":");
                for (var p : e.getValue().entrySet()) s.append(String.format(Locale.ROOT, " %s=%.2f", p.getKey(), p.getValue()));
                System.out.println(s);
            }
            check("pass costs measured for both distances (GPU timestamps through IrohProfile)", costs.values().stream()
                    .allMatch(m -> m.get("draw A") > 0 && m.get("cull B") > 0 && m.get("composite") > 0));
        } finally {
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }

        // ================================================================ the ladder: a small share
        try {
            ladder(batch);
        } finally {
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }

        // Vista iroh-port's recorded goldens for the v3 batch (IROH-PORT.md 9 / 11.5): P1@2048, P2@2048, P1@4096, P2@4096
        String golden = System.getProperty("golden", "").isEmpty() ? (LodRenderer.FALLBACK ? GAPS_GOLDENS : VISTA_GOLDENS) : System.getProperty("golden");
        if (!golden.isEmpty()) {
            String[] g = golden.split(",");
            String whose = LodRenderer.FALLBACK ? "LOD-GAPS (Vista's + filled holes)" : "Vista iroh-port's";
            for (int i = 0; i < Math.min(g.length, hashes.size()); i++) check("golden " + (i + 1) + " equals " + whose + " " + g[i].substring(0, 12), g[i].equals(hashes.get(i)));
        }
        System.out.println("     goldens (P1@2048, P2@2048, P1@4096, P2@4096): " + String.join(",", hashes));
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + vkErrors + " errors", HeadlessGpuDevice.VALIDATION && vkErrors == 0);
        System.out.println("# lodgpu " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static void ladder(LodBatch batch) throws Exception {
        dev = new HeadlessGpuDevice(1L << 30, false);
        long baseline = dev.allocatedBytes();
        GpuCore small = installShare(dev, 0.12);
        core = small;
        core.resize(W, H);
        mainC = IrohTargets.create("test", "main colour stand-in", IrohTargets.Format.RGBA8, W, H);
        mainD = IrohTargets.create("test", "main depth stand-in", IrohTargets.Format.DEPTH32F, W, H);
        core.standInMain(mainC, mainD);
        core.standIn(GpuCore.BLOCK_ATLAS, IrohTextures.create("test", "block atlas stand-in", 64, 64, 7, atlas(), false));
        core.standIn(GpuCore.LIGHTMAP, IrohTextures.create("test", "lightmap stand-in", 16, 16, 1, lightmap(), true));
        LodRenderer lods = newLods();
        Levels lv = Levels.of(4096, RD, DETAIL, BLEND), eff = lods.effective(lv);
        System.out.println("     ladder: share " + (core.ownerShareBytes() >> 20) + " MiB -> rung " + lods.rung.name() + " (refused: " + lods.refusals + ")");
        check("ladder: a 12 % share refuses the full rung and steps down (" + lods.rung.name() + ": " + eff.count() + " of " + lv.count()
                + " levels, full detail " + (int) eff.end()[0] + " instead of " + (int) lv.end()[0] + ")", !lods.rung.name().equals("test-full")
                && eff.count() < lv.count() && !lods.refusals.isEmpty());
        Cam c = cam(batch, POSES[0]);
        feed(lods, batch, 4096);
        warm(lods, c, 4096, batch);
        Run r = render(lods, c, 4096, true, true, 1e9f, 1e9f, 3, batch);
        int lodPx = r.lodPixels();
        png("composite-ladder-P1-4096", r.composite());
        check("ladder: the lower rung still draws LODs (" + lodPx + " pixels) inside its share (" + (core.ownerBytes(LodRenderer.OWNER) >> 20) + " of "
                + (core.ownerShareBytes() >> 20) + " MiB)", lodPx > 0 && core.ownerBytes(LodRenderer.OWNER) <= core.ownerShareBytes());
        core.freeOwner(LodRenderer.OWNER);
        core.freeOwner("test");
        dev.flush();
        check("ladder: owner death returns all device memory (" + (dev.allocatedBytes() - baseline) + " bytes left)", dev.allocatedBytes() - baseline <= 0);
    }

    /** GpuCore.install uses the default share; tests set the installed core's share through its field (test only). */
    static GpuCore installShare(HeadlessGpuDevice d, double share) throws Exception {
        var f = GpuCore.class.getDeclaredField("instance");
        f.setAccessible(true);
        GpuCore c = new GpuCore(d, share);
        f.set(null, c);
        return c;
    }

    // ------------------------------------------------------------------------------------------------ equivalences

    static void equivalences(LodRenderer lods, LodBatch b, Cam c, int distance, Run base) throws Exception {
        String tag = (c == null ? "" : (c.x == 8 ? "P1" : "P2")) + " @ " + distance;
        Run noCull = render(lods, c, distance, false, true, 1e9f, 1e9f, 4, b);
        int[] listsNoCull = {listCount(lods.lists()[0]) + listCount(lods.lists()[1]), listCount(lods.lists()[2]) + listCount(lods.lists()[3])};
        lods.referenceCull(view(c, distance, false, true, 1e9f, 1e9f));
        dev.flush();
        int refCount = listCount(lods.lists()[4]) + listCount(lods.lists()[5]);
        check(tag + ": occlusion culling on vs off: same image (" + diff(base.composite(), noCull.composite()) + " pixels differ)",
                Arrays.equals(base.composite(), noCull.composite()));
        check(tag + ": without occlusion A + B draw every reference command once (" + (listsNoCull[0] + listsNoCull[1]) + " vs " + refCount + ")",
                listsNoCull[0] + listsNoCull[1] == refCount);
        Run noFill = render(lods, c, distance, true, false, 1e9f, 1e9f, 4, b);
        check(tag + ": depth prefill on vs off: same image (" + diff(base.composite(), noFill.composite()) + " pixels differ)",
                Arrays.equals(base.composite(), noFill.composite()));
        // with occlusion again, then the visible set against the CPU reference
        Run on = render(lods, c, distance, true, true, 1e9f, 1e9f, 4, b);
        int culled = listCount(lods.lists()[0]) + listCount(lods.lists()[1]) + listCount(lods.lists()[2]) + listCount(lods.lists()[3]);
        int high = lods.slots().highSlot();
        int[] sec = ints(lods.lists()[7], 0, high * 24);
        int[][] dims = lods.hizDims();
        int texels = dims[dims.length - 1][2] + dims[dims.length - 1][0] * dims[dims.length - 1][1];
        ByteBuffer hb = dev.readBuffer(core.nativeBuffer(lods.lists()[8]), 0, texels * 4);
        float[] hiz = new float[texels];
        for (int i = 0; i < texels; i++) hiz[i] = hb.getFloat(i * 4);
        LodView v = view(c, distance, true, true, 1e9f, 1e9f);
        Levels lv = lods.effective(v.levels());
        int[] mask = mask(c);
        int same = 0, hard = 0, borderline = 0, visible = 0, candidates = 0, expectedPushes = 0;
        boolean[] border = new boolean[1];
        for (int s = 0; s < high; s++) {
            int[] r = cpuVisible(sec, s, c, v, lv, mask, hiz, dims, b.minY, border, lods.fallbackOn() ? lods.columns::state : null);
            if (r == null) continue;
            int gpu = sec[s * 24 + 21] & 1;
            if (r[1] == 1) {
                candidates++;
                int bx = (int) Math.floor(c.x), by = (int) Math.floor(c.y), bz = (int) Math.floor(c.z);
                int si = 32 << sec[s * 24 + 3];
                float[] lo = {(sec[s * 24] * si - bx) - (float) (c.x - bx), (b.minY + sec[s * 24 + 1] * si - by) - (float) (c.y - by), (sec[s * 24 + 2] * si - bz) - (float) (c.z - bz)};
                for (int d = 0; d < 6; d++) {
                    int a = d >> 1;
                    boolean facing = (d & 1) == 1 ? lo[a] < 0 : lo[a] + si > 0;
                    if (facing && sec[s * 24 + 13 + d] - sec[s * 24 + 12 + d] > 0) expectedPushes++;
                }
            }
            if (gpu == 1) visible++;
            if (gpu == r[0]) same++;
            else if (border[0]) borderline++;
            else hard++;
        }
        System.out.printf(Locale.ROOT, "     %s: %d candidates, GPU visible %d, CPU agrees on %d, borderline %d, mismatches %d; draws with occlusion %d of %d%n",
                tag, candidates, visible, same, borderline, hard, culled, refCount);
        check(tag + ": visible set equals the CPU frustum + Hi-Z reference (" + hard + " mismatches beyond float borderline, " + borderline + " borderline)",
                hard == 0 && borderline <= Math.max(2, candidates / 200));
        check(tag + ": draw count equals the CPU count of facing groups of candidates (" + refCount + " vs " + expectedPushes + ")",
                Math.abs(refCount - expectedPushes) <= borderline);
        check(tag + ": occlusion culling draws no more than the reference (" + culled + " <= " + refCount + ")", culled <= refCount);
        // no seam at the hand-over: sky in the composite where the CPU finds terrain (real or LOD) all around
        float[] ld = on.lodDepth();
        int seam = 0, ring = 0, seamEdge = 0, cracks = 0;
        int skyPx = rgba(SKY[0], SKY[1], SKY[2]);
        for (int py = 1; py < H - 1; py++)
            for (int px = 1; px < W - 1; px++) {
                Vector3f d = ray(c, px, py);
                double t = march(b, c, mask, d, RD + 96, false, true, lv);
                if (t < 0) continue;
                double hd = Math.hypot(d.x * t, d.z * t);
                if (hd < RD - 24 || hd > RD + 64) continue;
                boolean all = true;
                for (int k = 0; k < 8 && all; k++) {
                    int qx = px + (k % 3) - 1, qy = py + (k / 3) - 1;
                    all = march(b, c, mask, ray(c, qx, qy), RD + 128, false, true, lv) >= 0;
                }
                if (!all) continue;
                ring++;
                if (on.composite()[py * W + px] == skyPx) {
                    // borderline: the hit sits within half a block of a real-section edge or of the real radius, where this
                    // CPU stand-in (doubles, the march point) and the shader (floats, the fragment a hair inside its face)
                    // may put the point in different real sections
                    double wx = c.x + d.x * t, wy = c.y + d.y * t, wz = c.z + d.z * t;
                    double ex = Math.min(Math.floorMod((long) Math.floor(wx * 64), 1024) / 64.0, 16 - Math.floorMod((long) Math.floor(wx * 64), 1024) / 64.0);
                    double ez = Math.min(Math.floorMod((long) Math.floor(wz * 64), 1024) / 64.0, 16 - Math.floorMod((long) Math.floor(wz * 64), 1024) / 64.0);
                    double ey = Math.min(Math.floorMod((long) Math.floor(wy * 64), 1024) / 64.0, 16 - Math.floorMod((long) Math.floor(wy * 64), 1024) / 64.0);
                    boolean edge = Math.min(ex, Math.min(ey, ez)) < 0.75 || Math.abs(hd - RD) < 1.5;
                    if (seam + seamEdge < 8) System.out.printf(Locale.ROOT, "     seam pixel %d,%d: CPU hit at %.1f (horizontal %.1f), section-edge distance %.2f, %s%n",
                            px, py, t, hd, Math.min(ex, Math.min(ey, ez)), edge ? "borderline" : "HARD");
                    boolean crack = false;
                    if (!edge) {
                        SectionKey k0 = new SectionKey(0, Math.floorDiv((int) Math.floor(wx), 32), Math.floorDiv((int) Math.floor(wy) - b.minY, 32), Math.floorDiv((int) Math.floor(wz), 32));
                        Integer slot = lods.slots().slot(k0);
                        System.out.printf(Locale.ROOT, "       world %.2f %.2f %.2f realHere %b, L0 section %s slot %s flags %s vis %s, top %d%n", wx, wy, wz,
                                realHere(c, mask, wx, wy, wz, b.minY), k0, slot, slot == null ? "-" : Integer.toHexString(sec[slot * 24 + 5]),
                                slot == null ? "-" : sec[slot * 24 + 21], b.top(0, wx, wz));
                        // real terrain does not cover the point and its LOD section is resident, meshed and visible: the
                        // pixel falls between two LOD quads (a T-junction of the greedy mesh, the same mesh GL draws),
                        // not a real/LOD hand-over gap
                        crack = !realHere(c, mask, wx, wy, wz, b.minY) && slot != null && (sec[slot * 24 + 5] & 3) == 3 && (sec[slot * 24 + 21] & 1) == 1;
                    }
                    if (crack) cracks++;
                    else if (edge) seamEdge++;
                    else seam++;
                }
            }
        check(tag + ": no seam pixels at the real-terrain hand-over (" + seam + " sky pixels among " + ring + " where terrain must show; "
                + seamEdge + " at a real-section edge, borderline; " + cracks + " LOD mesh T-junction pixels away from the hand-over)",
                ring > 0 && seam == 0 && seamEdge <= ring / 500 && cracks <= ring / 1000);
    }

    static void fogChecks(LodRenderer lods, LodBatch b, Cam c, int distance) throws Exception {
        float fs = 300, fe = 1100;
        Run clear = render(lods, c, distance, true, true, 1e9f, 1e9f, 3, b);
        Run fog = render(lods, c, distance, true, true, fs, fe, 3, b);
        float[] fc = {0.70f, 0.80f, 0.95f};
        int checked = 0, bad = 0, maxErr = 0;
        Levels lv = Levels.of(distance, RD, DETAIL, BLEND);
        int[] mask = mask(c);
        for (int py = 0; py < H; py++)
            for (int px = 0; px < W; px++) {
                int i = py * W + px;
                float ld = clear.lodDepth()[i];
                if (!clear.lod(i) || !fog.lod(i) || fog.lodDepth()[i] != ld) continue;
                Vector3f d = ray(c, px, py);
                double t = march(b, c, mask, d, distance, false, true, lv);
                if (t < 0) continue;
                double wy = c.y + d.y * t;
                double hd = Math.hypot(d.x * t, d.z * t);
                int lvl = 0;
                while (lvl + 1 < lv.count() && hd > lv.end()[lvl] - lv.band()) lvl++;
                boolean wet = false; // the ray crosses water anywhere before the hit (water draws without depth, blended)
                for (double tt = 1; tt <= t && !wet; tt += 0.5) {
                    double qx = c.x + d.x * tt, qy = c.y + d.y * tt, qz = c.z + d.z * tt, qh = Math.hypot(d.x * tt, d.z * tt);
                    int ql = 0;
                    while (ql + 1 < lv.count() && qh > lv.end()[ql] - lv.band()) ql++;
                    for (int l = Math.max(0, ql - 1); l <= Math.min(lv.count() - 1, ql + 1) && !wet; l++)
                        wet = b.water(l, qx, qz) > qy - (1 << l);
                }
                if (wet) continue; // water blends two layers (fogged at two distances): skip
                double viewZ = 4.0 / ld;
                double dist = viewZ / d.dot(c.fwd);
                double fv = dist <= fs ? 0 : dist < fe ? smooth(fs, fe, dist) : 1;
                int c0 = clear.lodColor()[i], c1 = fog.lodColor()[i];
                int err = 0;
                for (int ch = 0; ch < 3; ch++) {
                    double want = ((c0 >> (ch * 8)) & 255) / 255.0 * (1 - fv) + fc[ch] * fv;
                    err = Math.max(err, Math.abs(((c1 >> (ch * 8)) & 255) - (int) Math.round(want * 255)));
                }
                checked++;
                if (err > 3 && bad < 4) System.out.printf(Locale.ROOT, "     fog pixel %d,%d: dist %.1f fv %.3f clear %08x fog %08x level %d%n", px, py, dist, fv, c0, c1, lvl);
                maxErr = Math.max(maxErr, err);
                if (err > 3) bad++;
            }
        check("fog: LOD colours follow vanilla linear fog of the fog state (start " + (int) fs + ", end " + (int) fe + "): " + bad + " of " + checked
                + " pixels off by > 3/255 (max " + maxErr + ")", checked > 1000 && bad <= checked / 500);
        // hand-over continuity: fog fully on before the hand-over, every LOD pixel is the fog colour
        Run full = render(lods, c, distance, true, true, 0, RD * 0.9f, 3, b);
        int off = 0, lodPx = 0;
        int want = rgba(fc[0], fc[1], fc[2]);
        for (int i = 0; i < W * H; i++) {
            if (!full.lod(i)) continue;
            int cc = full.lodColor()[i];
            lodPx++;
            for (int ch = 0; ch < 3; ch++)
                if (Math.abs(((cc >> (ch * 8)) & 255) - ((want >> (ch * 8)) & 255)) > 2) { off++; break; }
        }
        check("fog: past a fog end inside the render distance every LOD pixel is exactly the fog colour (" + off + " of " + lodPx + " differ)",
                lodPx > 0 && off == 0);
    }

    static double smooth(double e0, double e1, double x) {
        double t = Math.max(0, Math.min(1, (x - e0) / (e1 - e0)));
        return t * t * (3 - 2 * t);
    }
}
