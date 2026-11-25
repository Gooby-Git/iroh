// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's VkSession / VkFeed (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.FogState;
import dev.elemore.iroh.api.FrameContext;
import dev.elemore.iroh.api.IrohApi;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.lod.client.*;
import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.debug.LodDebug;
import dev.elemore.iroh.lod.seed.SeedLods;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryGuard;
import dev.elemore.iroh.memory.MemoryShares;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.joml.Matrix4f;

/**
 * Distant Terrain for one client level (docs/VISTA-IN-IROH.md 2.5): the store (singleplayer: the integrated server's
 * store for the dimension, through the seed-LOD view when {@code lod.seedLods}), the {@link LodRenderer}, the residency
 * {@link LodClient} reading into the renderer's mapped staging memory, and the {@link LodDriver} that runs a frame. Built
 * INSIDE a frame (FrameStage.BEFORE_MAIN_PASS: creating render targets records their layout transition) by
 * {@link LodHost}, which also calls {@link #beforeMainPass} and {@link #afterOpaque}. Render thread.
 * <p>
 * Memory: MemoryShares' LOD account ({@code MemoryShares.Account.game(Owner.LOD)}) holds the rung's fixed objects and every
 * voxel chunk; the startup rung is {@link ResidencyBudget#pick}ed against the LOD limit (35 % of Iroh's cap,
 * {@code lod.budgetMiB}, driver headroom). Remote servers (protocol v5 client) and client-only capture are later cards:
 * there this session is not created.
 */
public final class LodSession implements AutoCloseable {
    /** Mapped upload-slice ring: several frames of {@code lod.uploadMiBPerFrame} plus read-ahead. */
    public static final long STAGING_BYTES = 32L << 20;
    public static final int MATERIAL_SLOTS = 65536;
    /** Bisect switch: -Diroh.lod.prefill=false skips the depth prefill (must not change the image, only the cost). */
    static final boolean PREFILL = !"false".equals(System.getProperty("iroh.lod.prefill"));

    public final ClientLevel level;
    public final LodDriver driver;
    public final LodClient client;
    private final SeedLods seed;
    private final MaterialPump pump;
    /** The hand-off with real sections (VL-7); fed by Sections.built / reset and the chunk events, drained by the driver. */
    public final Coverage coverage;
    private long lastLevelsKey = Long.MIN_VALUE;
    private Levels levels;

    /** Null when this level has no store this card can open (not singleplayer, or the LOD server half is not running). */
    public static LodSession open(ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        if (server == null || !dev.elemore.iroh.lod.server.LodServer.running()) return null;
        var sl = server.getLevel(level.dimension());
        if (sl == null) return null;
        LodStore real = dev.elemore.iroh.lod.server.LodServer.lods(sl).store;
        return new LodSession(level, real, LodConfig.INSTANCE.seedLods ? SeedLods.open(sl, real) : null);
    }

    private LodSession(ClientLevel level, LodStore real, SeedLods seed) {
        this.level = level;
        this.seed = seed;
        LodStore store = seed != null ? seed.view : real;
        MemoryShares.Account account = MemoryShares.Account.game(MemoryShares.Owner.LOD);
        ResidencyHeap.Gate gate = new ResidencyHeap.Gate() {
            @Override public boolean reserve(long bytes) { return account.reserve(bytes); }
            @Override public void release(long bytes) { account.release(bytes); }
        };
        ResidencyBudget budget = new ResidencyBudget();
        GpuCore core = GpuCore.get();
        long limit = budget.limit(MemoryGuard.BUDGET, LodConfig.INSTANCE.budgetMiB, 0);
        LodRenderer r = null;
        LodClient c = null;
        try {
            r = new LodRenderer(core, level.getMinBuildHeight(), LodRenderer.LADDER, MATERIAL_SLOTS, limit, gate, STAGING_BYTES);
            ResidencySlices slices = new ResidencySlices(r.slicesMemory());
            ResidencyHeap heap = new ResidencyHeap(r.chunkBytes, r.maxChunks(), core.framesInFlight(), r, gate);
            c = new LodClient(store, slices, heap, budget, r, MemoryGuard.BUDGET, () -> LodConfig.INSTANCE.budgetMiB, core.framesInFlight(), true, true);
            this.pump = new MaterialPump(store);
            this.client = c;
            this.coverage = new Coverage(level.getMinSection(), LodConfig.INSTANCE.transitionMs);
            this.driver = new LodDriver(r, LodDriver.Feed.of(c), coverage, pump);
            seedCoverage(level, coverage);
            dev.elemore.iroh.apiimpl.Sections.lodCoverage = coverage;
            LodDebug.attach(c);
        } catch (Throwable e) {
            if (c != null) c.close();
            if (r != null) r.close();
            if (seed != null) seed.close();
            throw e;
        }
        LodHost.LOG.info("Distant Terrain: renderer up for {} (rung {}, {} MiB fixed + voxel heap up to {} x {} MiB; LOD limit {} MiB; {}{})",
                level.dimension().location(), r.rung.name(), r.fixedBytes() >> 20, r.maxChunks(), r.chunkBytes >> 20, limit >> 20,
                seed != null ? "singleplayer store + seed LODs" : "singleplayer store", r.refusals.isEmpty() ? "" : "; refused: " + r.refusals);
    }

    /**
     * Stops every thread that reads the store or writes the mapped staging (the residency reader, the seed planner and
     * workers) and waits for them. Any thread: the integrated server's stop runs it BEFORE the LOD server closes the
     * stores, world unload BEFORE Iroh frees the staging. The GPU side is closed later on the render thread ({@link #close}).
     */
    public void stopReaders() {
        client.stopReading();
        if (seed != null) seed.close();
    }

    /** Every GPU object is still Iroh's (world unload / a failed hook frees owner iroh-lod). */
    public boolean alive() {
        return driver.renderer.alive();
    }

    /** Resource reload: atlas coordinates and colours change, every material entry is rebuilt. */
    public void reloadMaterials() {
        pump.reload();
    }

    /** Sections the renderer built before this session existed (a start retry, a dimension change): their LODs step aside at once. */
    private static void seedCoverage(ClientLevel level, Coverage cov) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        int r = mc.options.getEffectiveRenderDistance() + 3, pcx = mc.player.chunkPosition().x, pcz = mc.player.chunkPosition().z;
        for (int dz = -r; dz <= r; dz++)
            for (int dx = -r; dx <= r; dx++)
                if (level.getChunkSource().hasChunk(pcx + dx, pcz + dz)) chunkLoaded(level, cov, pcx + dx, pcz + dz);
    }

    /** A client chunk load: which of its sections are already built (Fabric ClientChunkEvents, render thread). */
    static void chunkLoaded(ClientLevel level, Coverage cov, int cx, int cz) {
        int max = level.getMaxSection();
        cov.column(cx, cz, true, sy -> sy < max && dev.elemore.iroh.apiimpl.Sections.isBuilt(cx, sy, cz));
    }

    public void beforeMainPass(long nowMs) {
        coverage.transitionMs = LodConfig.INSTANCE.transitionMs;
        driver.beforeMainPass(nowMs, (long) LodConfig.INSTANCE.uploadMiBPerFrame << 20);
    }

    public void afterOpaque(FrameContext ctx, long nowMs) {
        Minecraft mc = Minecraft.getInstance();
        LodConfig cfg = LodConfig.INSTANCE;
        int rd = mc.options.getEffectiveRenderDistance() * 16;
        long key = ((long) cfg.distance << 40) ^ ((long) rd << 24) ^ ((long) cfg.detailDistance << 8) ^ cfg.blendWidth;
        if (levels == null || key != lastLevelsKey) {
            levels = Levels.of(cfg.distance, rd, cfg.detailDistance, cfg.blendWidth);
            lastLevelsKey = key;
        }
        var cam = ctx.cameraPos();
        if (seed != null) seed.aim(cam.x(), cam.z(), cfg.distance, cfg.detailDistance, rd);
        FogState fog = IrohApi.fogState();
        // the frame's GPU projection: jittered like near terrain while the temporal upscaler jitters (FSR sees far terrain move with it)
        Matrix4f proj = new Matrix4f(dev.elemore.iroh.temporal.TemporalFrame.gpuProjection(ctx.projectionMatrix()));
        LodView v = new LodView(cam.x(), cam.y(), cam.z(), proj, new Matrix4f(ctx.viewMatrix()), levels,
                fog.start(), fog.end(), fog.shape(), new float[]{fog.red(), fog.green(), fog.blue(), fog.alpha()}, rd,
                (System.nanoTime() / 1_000_000L % 3_600_000L) / 1000f, cfg.occlusionCulling, PREFILL,
                cfg.brightness / 100f, cfg.saturation / 100f, cfg.nightLights, cfg.motion);
        driver.afterOpaque(v, ctx.frameIndex(), nowMs);
    }

    public String stats() {
        return driver.renderer.stats() + "; " + client.stats();
    }

    @Override
    public void close() {
        if (dev.elemore.iroh.apiimpl.Sections.lodCoverage == coverage) dev.elemore.iroh.apiimpl.Sections.lodCoverage = null;
        LodDebug.detach(client);
        client.stopReading();
        try {
            driver.close();
        } finally {
            if (seed != null) seed.close();
        }
    }

    /** Material tables following the store's id tables (Vista's VkFeed rule: only new ids, a full rewrite after a reload). */
    static final class MaterialPump implements LodDriver.MaterialFeed {
        private final LodStore store;
        private final Materials materials = new Materials();
        private boolean full = true;

        MaterialPump(LodStore store) {
            this.store = store;
        }

        void reload() {
            materials.clear();
            full = true;
        }

        @Override
        public void pump(LodRenderer r) {
            if (materials.extend(store.blocks, store.biomes, Materials.biomeRegistry()) || full) {
                r.materials(materials.blocks, materials.faces, materials.biomes, materials.blockCount, materials.biomeCount, full);
                full = false;
            }
        }
    }
}
