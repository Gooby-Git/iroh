// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.IrohTargets;
import dev.elemore.iroh.api.IrohTextures;
import dev.elemore.iroh.api.RenderTargetHandle;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.temporal.TemporalMath;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.stream.IntStream;

/**
 * VL-13: the far-terrain scene of the FSR harness ({@code dev.elemore.iroh.upscaletest.FsrLodMetrics}). Iroh's real LOD
 * renderer ({@link LodDriver} + {@link LodRenderer} + the production {@link Coverage}) on lavapipe, drawing Vista's
 * recorded seed batch under a CPU stand-in of the game's near terrain (block-accurate march of the batch's level-0 ground
 * inside the render distance, a per-block shade so near terrain has block edges like the LODs), in the game's frame
 * order, at any size, with the temporal upscaler's sub-pixel jitter applied as {@code TemporalFrame.gpuProjection} does
 * (P' = T(2jx/W, 2jy/H, 0) P, the near stand-in sampled through the same jittered pixel centres). The main colour and
 * main depth after the LOD composite are read back: exactly what the velocity pass and FSR read in game.
 * Only one scene at a time (GpuCore is a singleton). Render thread = the caller.
 */
public final class LodFsrScene implements AutoCloseable {
    public static final int DISTANCE = 4096, RD = LodGpuCheck.RD, DETAIL = LodGpuCheck.DETAIL, BLEND = LodGpuCheck.BLEND;
    public static final int MIN_SECTION = -4, SECTIONS_TALL = 24;
    static final float FOV = LodGpuCheck.FOV;

    /** Camera: position (feet + eye already added) and look angles in degrees (Vista's pose convention). */
    public record Pose(double x, double y, double z, float yaw, float pitch) {
        public Vector3f fwd() {
            double yw = Math.toRadians(yaw), pt = Math.toRadians(pitch);
            return new Vector3f((float) (-Math.sin(yw) * Math.cos(pt)), (float) Math.sin(pt), (float) (Math.cos(yw) * Math.cos(pt)));
        }

        /** Camera-relative view rotation (what the game's view matrix is: no translation). */
        public Matrix4f view() {
            return new Matrix4f().lookAlong(fwd(), new Vector3f(0, 1, 0));
        }
    }

    /** Main colour (linear 0..1, RGBA) and main depth (Iroh's 1 - near / view distance) after the composite. */
    public record Out(float[] rgba, float[] depth) {}

    public final int w, h;
    final LodBatch batch;
    final HeadlessGpuDevice dev;
    final GpuCore core;
    final RenderTargetHandle mainC, mainD;
    final LodRenderer lods;
    final BatchFeed feed;
    final Coverage cov;
    final LodDriver driver;
    final Set<Long> built = new HashSet<>();
    final int maxTop;
    long frames;
    /** The near stand-in's depth of the last draw (before the LOD composite): 1 where the game would show sky. */
    public float[] lastNearDepth;

    static LodBatch shared;

    /** Loads Vista's recorded seed batch once (-Plodbatch=); false when it is missing. */
    public static boolean load() throws Exception {
        if (shared == null && LodBatch.available()) shared = LodBatch.read(LodBatch.file());
        return shared != null;
    }

    /** Vista's pose P1 over the batch. */
    public static Pose startPose() {
        LodBatch b = shared;
        LodBatch.Pose p = LodGpuCheck.POSES[0];
        int top = Math.max(b.top(0, p.x(), p.z()), b.water(0, p.x(), p.z()));
        return new Pose(p.x(), top + p.above(), p.z(), p.yaw(), p.pitch());
    }

    /** Ground top + {@code above} at (x, z) (flight height for a dolly). */
    public double groundY(double x, double z) {
        return Math.max(batch.top(0, x, z), batch.water(0, x, z));
    }

    public LodFsrScene(int w, int h, Pose start, int transitionMs) throws Exception {
        LodBatch b = shared;
        this.batch = b;
        this.w = w;
        this.h = h;
        dev = new HeadlessGpuDevice(1L << 30, false);
        core = LodGpuCheck.installShare(dev, GpuCore.OWNER_SHARE);
        core.resize(w, h);
        mainC = IrohTargets.create("test", "main colour stand-in", IrohTargets.Format.RGBA8, w, h);
        mainD = IrohTargets.create("test", "main depth stand-in", IrohTargets.Format.DEPTH32F, w, h);
        core.standInMain(mainC, mainD);
        core.standIn(GpuCore.BLOCK_ATLAS, IrohTextures.create("test", "block atlas stand-in", 64, 64, 7, LodGpuCheck.atlas(), false));
        core.standIn(GpuCore.LIGHTMAP, IrohTextures.create("test", "lightmap stand-in", 16, 16, 1, LodGpuCheck.lightmap(), true));
        lods = new LodRenderer(core, -64, LodGpuCheck.TEST_LADDER, LodGpuCheck.BLOCKS, core.ownerShareBytes(), BatchFeed.ALLOW, LodGpuCheck.STAGING);
        lods.materials(LodGpuCheck.materials(), LodGpuCheck.faces(), LodGpuCheck.biomes(), LodGpuCheck.BLOCKS);
        feed = new BatchFeed(lods);
        cov = new Coverage(MIN_SECTION, transitionMs);
        int[] pumps = {0};
        LodDriver.MaterialFeed offer = r -> {
            if (pumps[0]++ == 0)
                for (var e : b.sections.entrySet()) if (e.getKey().level() < levels().count()) feed.offer(e.getKey(), e.getValue(), false);
        };
        driver = new LodDriver(lods, feed, cov, offer);
        int mt = Integer.MIN_VALUE;
        for (var c : b.columns.values()) for (int t : c.top()) mt = Math.max(mt, t);
        maxTop = mt;
        // warm-up: BEFORE_MAIN_PASS only (uploads + meshing of the whole batch), then the real terrain around the start is built
        driver.aim(start.x(), start.z(), levels());
        int n = 0;
        long now = 50_000;
        do {
            core.frameStart();
            driver.beforeMainPass(now, Long.MAX_VALUE);
            dev.flush();
            n++;
        } while ((feed.queued() > 0 || lods.remeshQueued() > 0) && n < 3000);
        for (int i = 0; i < 8; i++) build(start, now - 10_000, 400);
    }

    public Levels levels() {
        return Levels.of(DISTANCE, RD, DETAIL, BLEND);
    }

    /** The section intake of one frame: columns past the render distance unload, up to {@code perFrame} nearest unbuilt build. */
    public void build(Pose c, long now, int perFrame) {
        int ccx = (int) Math.floor(c.x()) >> 4, ccz = (int) Math.floor(c.z()) >> 4;
        for (Iterator<Long> it = built.iterator(); it.hasNext(); ) {
            long k = it.next();
            int cx = (int) (k >> 32), cz = (int) k;
            if (Math.hypot(cx * 16 + 8 - c.x(), cz * 16 + 8 - c.z()) <= RD + 32) continue;
            for (int sy = MIN_SECTION; sy < MIN_SECTION + SECTIONS_TALL; sy++) cov.section(cx, sy, cz, false, now);
            cov.column(cx, cz, false, y -> false);
            it.remove();
        }
        List<long[]> want = new ArrayList<>();
        for (int dz = -RD / 16 - 1; dz <= RD / 16 + 1; dz++)
            for (int dx = -RD / 16 - 1; dx <= RD / 16 + 1; dx++) {
                int cx = ccx + dx, cz = ccz + dz;
                double d = Math.hypot(cx * 16 + 8 - c.x(), cz * 16 + 8 - c.z());
                long key = (long) cx << 32 | (cz & 0xFFFFFFFFL);
                if (d <= RD && !built.contains(key)) want.add(new long[]{key, (long) (d * 1000)});
            }
        want.sort(Comparator.comparingLong(a -> a[1]));
        for (int i = 0; i < Math.min(perFrame, want.size()); i++) {
            long key = want.get(i)[0];
            int cx = (int) (key >> 32), cz = (int) key;
            cov.column(cx, cz, true, y -> false);
            for (int sy = MIN_SECTION; sy < MIN_SECTION + SECTIONS_TALL; sy++) cov.section(cx, sy, cz, true, now);
            built.add(key);
        }
    }

    /** The game's unjittered projection: Iroh's zZeroToOne, infinite far, near 0.05. */
    public Matrix4f projection() {
        return new Matrix4f().perspective(FOV, (float) w / h, 0.05f, Float.POSITIVE_INFINITY, true);
    }

    /**
     * One game frame: section intake ({@code buildPerFrame} columns), BEFORE_MAIN_PASS, the near stand-in, then
     * AFTER_OPAQUE_TERRAIN with the jitter ({@code jx, jy} render pixels, FSR's convention) on the LOD projection.
     * {@code lodJitterSign} 1 = as the game (TemporalFrame.gpuProjection); 0 = LOD unjittered; -1 = wrong sign (checks).
     * {@code ditherFrame} / {@code mipBias}: what LodSession sets on the renderer (0 / 0 = no upscaler).
     */
    public Out frame(Pose p, long now, int buildPerFrame, float jx, float jy, float lodJitterSign, int ditherFrame, float mipBias) {
        build(p, now, buildPerFrame);
        core.frameStart();
        driver.beforeMainPass(now, Long.MAX_VALUE);
        return draw(p, now, jx, jy, lodJitterSign, ditherFrame, mipBias, true);
    }

    /**
     * Another drawing of the CURRENT frame's state (same coverage, same fade clock): the variants and the supersampled
     * reference. A frame of its own for the renderer's per-frame state (uniform slots), no section intake.
     */
    public Out redraw(Pose p, long now, float jx, float jy, float lodJitterSign, int ditherFrame, float mipBias) {
        core.frameStart();
        lods.beginFrame();
        feed.frame();
        lods.prepare();
        return draw(p, now, jx, jy, lodJitterSign, ditherFrame, mipBias, false);
    }

    private Out draw(Pose p, long now, float jx, float jy, float lodJitterSign, int ditherFrame, float mipBias, boolean viaDriver) {
        float nx = TemporalMath.jitterNdcX(jx, w), ny = TemporalMath.jitterNdcY(jy, h);
        Matrix4f near = TemporalMath.jitter(projection(), nx, ny, new Matrix4f());
        Matrix4f lodProj = TemporalMath.jitter(projection(), nx * lodJitterSign, ny * lodJitterSign, new Matrix4f());
        ByteBuffer[] main = standIn(p, near, cov.maskWords());
        lastNearDepth = new float[w * h];
        main[1].asFloatBuffer().get(lastNearDepth);
        IrohTargets.upload(mainC, main[0]);
        IrohTargets.upload(mainD, main[1]);
        LodView v = new LodView(p.x(), p.y(), p.z(), lodProj, p.view(), levels(), 1e9f, 1e9f, 0,
                new float[]{0.70f, 0.80f, 0.95f, 1f}, RD, (now % 3_600_000L) / 1000f, true, true, 1f, 1f, false, true); // water ripples move with the clock
        lods.ditherFrame = ditherFrame;
        lods.mipBias = mipBias;
        if (viaDriver) driver.afterOpaque(v, frames++, now);
        else {
            lods.coverageClock((int) (now & 0xFFFF), cov.transitionMs());
            lods.render(v);
        }
        dev.flush();
        if (!dev.validationErrors.isEmpty()) throw new IllegalStateException("validation: " + dev.validationErrors);
        return new Out(colour(), depth());
    }

    /**
     * The display-size truth of the current frame: {@code n x n} stratified sub-pixel positions, each with its own dither
     * step (so the level and hand-over crossfades integrate to their blend), averaged. Depth = the centre sample's.
     */
    public Out reference(Pose p, long now, int n) {
        float[] acc = new float[w * h * 4];
        float[] depth = null;
        int k = 0;
        for (int sy = 0; sy < n; sy++)
            for (int sx = 0; sx < n; sx++) {
                float jx = (sx + 0.5f) / n - 0.5f, jy = (sy + 0.5f) / n - 0.5f;
                Out o = redraw(p, now, jx, jy, 1f, 1 + k++, 0f);
                for (int i = 0; i < acc.length; i++) acc[i] += o.rgba()[i];
                if (sx == n / 2 && sy == n / 2) depth = o.depth();
            }
        for (int i = 0; i < acc.length; i++) acc[i] /= n * n;
        return new Out(acc, depth);
    }

    float[] colour() {
        ByteBuffer b = IrohTargets.readback(mainC).order(ByteOrder.LITTLE_ENDIAN);
        float[] o = new float[w * h * 4];
        for (int i = 0; i < o.length; i++) o[i] = (b.get(i) & 0xFF) / 255f;
        return o;
    }

    float[] depth() {
        ByteBuffer b = IrohTargets.readback(mainD).order(ByteOrder.LITTLE_ENDIAN);
        float[] o = new float[w * h];
        for (int i = 0; i < o.length; i++) o[i] = b.getFloat(i * 4);
        return o;
    }

    /** Near-terrain stand-in through the given (jittered) projection: block-accurate, per-block shade, sky beyond. */
    ByteBuffer[] standIn(Pose p, Matrix4f proj, int[] mask) {
        Matrix4f inv = new Matrix4f(proj).mul(p.view()).invert();
        LodGpuCheck.Cam c = new LodGpuCheck.Cam(p.x(), p.y(), p.z(), proj, p.view(), p.fwd());
        int[] col = new int[w * h];
        float[] dep = new float[w * h];
        int skyPx = LodGpuCheck.rgba(LodGpuCheck.SKY[0], LodGpuCheck.SKY[1], LodGpuCheck.SKY[2]);
        Vector3f fwd = p.fwd();
        IntStream.range(0, h).parallel().forEach(py -> {
            for (int px = 0; px < w; px++) {
                Vector4f q = new Vector4f((px + 0.5f) / w * 2 - 1, (py + 0.5f) / h * 2 - 1, 0.5f, 1f);
                inv.transform(q);
                Vector3f d = new Vector3f(q.x / q.w, q.y / q.w, q.z / q.w).normalize();
                double t = march(c, mask, d);
                int i = py * w + px;
                if (t < 0) {
                    col[i] = skyPx;
                    dep[i] = 1f;
                    continue;
                }
                double wx = p.x() + d.x * t, wy = p.y() + d.y * t, wz = p.z() + d.z * t;
                int bx = (int) Math.floor(wx), by = (int) Math.floor(wy - 1e-4), bz = (int) Math.floor(wz);
                int hsh = (bx * 73856093) ^ (by * 19349663) ^ (bz * 83492791);
                float shade = (float) (0.55 + 0.35 * Math.max(0, Math.min(1, (wy - 40) / 120))) * (0.80f + 0.30f * ((hsh >>> 8 & 255) / 255f));
                col[i] = LodGpuCheck.rgba(Math.min(1, 0.30f * shade), Math.min(1, 0.62f * shade), Math.min(1, 0.28f * shade));
                dep[i] = (float) (1 - 0.05 / (t * d.dot(fwd)));
            }
        });
        ByteBuffer cb = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN), db = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < w * h; i++) {
            cb.putInt(col[i]);
            db.putFloat(dep[i]);
        }
        return new ByteBuffer[]{cb.flip(), db.flip()};
    }

    /** LodGpuCheck.march for the real terrain with a sky early-out (an upward ray above every column top hits nothing). */
    double march(LodGpuCheck.Cam c, int[] mask, Vector3f d) {
        for (double t = 0.3; t < RD * 1.6; t += 0.25) {
            double x = c.x() + d.x * t, y = c.y() + d.y * t, z = c.z() + d.z * t;
            if (d.y >= 0 && y > maxTop + 1) return -1;
            if (y < batch.minY) return t;
            int top = batch.top(0, x, z);
            if (top == Integer.MIN_VALUE) continue;
            if (y < top) return LodGpuCheck.realHere(c, mask, x, y, z, batch.minY) ? t : -1;
            if (Math.hypot(x - c.x(), z - c.z()) > RD + 24) return -1;
        }
        return -1;
    }

    /** Per pixel centre (unjittered): 0 = no real terrain (LOD or sky), 1 = real terrain, 2 = real terrain whose section is fading in. */
    public byte[] realClass(Pose p) {
        Matrix4f inv = new Matrix4f(projection()).mul(p.view()).invert();
        LodGpuCheck.Cam c = new LodGpuCheck.Cam(p.x(), p.y(), p.z(), projection(), p.view(), p.fwd());
        int[] mask = cov.maskWords();
        byte[] o = new byte[w * h];
        IntStream.range(0, h).parallel().forEach(py -> {
            for (int px = 0; px < w; px++) {
                Vector4f q = new Vector4f((px + 0.5f) / w * 2 - 1, (py + 0.5f) / h * 2 - 1, 0.5f, 1f);
                inv.transform(q);
                Vector3f d = new Vector3f(q.x / q.w, q.y / q.w, q.z / q.w).normalize();
                double t = march(c, mask, d);
                if (t < 0) continue;
                double wx = p.x() + d.x * t, wy = p.y() + d.y * t - 0.01, wz = p.z() + d.z * t;
                int sx = (int) Math.floor(wx / 16), sy = (int) Math.floor(wy / 16), sz = (int) Math.floor(wz / 16);
                o[py * w + px] = (byte) (cov.fadeAt(sx, sy, sz) != 0 ? 2 : 1);
            }
        });
        return o;
    }

    public int validationErrors() {
        return dev.validationErrors.size();
    }

    public long deviceBytes() {
        return dev.allocatedBytes();
    }

    @Override
    public void close() {
        try {
            driver.close();
        } finally {
            core.freeOwner("test");
            dev.flush();
            GpuCore.uninstall();
            dev.close();
        }
    }
}
