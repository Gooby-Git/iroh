// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's VkDriver (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.Levels;
import dev.elemore.iroh.lod.client.LodClient;
import dev.elemore.iroh.lod.debug.LodProfile;

/**
 * One Distant Terrain frame in the game's order with no Minecraft types, so the offline frame test runs exactly what the
 * game runs:
 * <ol>
 *   <li>{@link #beforeMainPass} (FrameStage.BEFORE_MAIN_PASS): coverage fades that ended are promoted, material tables
 *       follow the store's ids, {@link LodRenderer#beginFrame}, the residency client's frame (evictions; ready slices
 *       copied by the GPU out of the mapped staging into their heap spans, at most {@code lod.uploadMiBPerFrame}), then
 *       {@link LodRenderer#prepare} (section-table scatter, meshing).</li>
 *   <li>{@link #afterOpaque} (FrameStage.AFTER_OPAQUE_TERRAIN): this frame's coverage writes and the fade clock, then
 *       {@link LodRenderer#render}. Once per frame index (the pack can render the world twice a frame).</li>
 * </ol>
 * Render thread. Exceptions go to the caller (the session switches Distant Terrain off after the first one).
 */
public final class LodDriver implements AutoCloseable {
    /** The hand-off with real sections (card VL-7 implements it; until then nothing is hidden: the composite's depth test only). */
    public interface CoverageFeed {
        default void promote(long nowMs) {}

        default int transitionMs() { return 400; }

        default int[] takeMaskPairs(int max) { return EMPTY; }

        default int[] takeFadePairs(int max) { return EMPTY; }

        int[] EMPTY = new int[0];
        CoverageFeed NONE = new CoverageFeed() {};
    }

    /** Material tables for the store's block / biome ids (game: {@link Materials} from the baked models). */
    public interface MaterialFeed {
        void pump(LodRenderer r);

        MaterialFeed NONE = r -> {};
    }

    /** Where sections come from (game: the residency {@link LodClient}; offline checks: a recorded batch). */
    public interface Feed extends AutoCloseable {
        void frame(double camX, double camZ, Levels effective, long uploadBytes, long nowMs);

        /** RQ-VL5-a: the memory-pressure window step the feed is in (1 = none). */
        default int detailDiv() {
            return 1;
        }

        @Override
        void close();

        static Feed of(LodClient c) {
            return new Feed() {
                @Override public void frame(double x, double z, Levels lv, long bytes, long now) { c.frame(x, z, lv, bytes, now); }
                @Override public int detailDiv() { return c.detailDiv(); }
                @Override public void close() { c.close(); }
            };
        }
    }

    public final LodRenderer renderer;
    public final Feed feed;
    private final CoverageFeed coverage;
    private final MaterialFeed materials;
    private double camX = Double.NaN, camZ;
    private Levels levels;
    private long lastFrame = Long.MIN_VALUE;
    public long frames, renders;

    public LodDriver(LodRenderer renderer, Feed feed, CoverageFeed coverage, MaterialFeed materials) {
        this.renderer = renderer;
        this.feed = feed;
        this.coverage = coverage == null ? CoverageFeed.NONE : coverage;
        this.materials = materials == null ? MaterialFeed.NONE : materials;
    }

    /** The camera and level windows of the frame being set up (the game: from the last world render). */
    public void aim(double x, double z, Levels lv) {
        camX = x;
        camZ = z;
        levels = lv;
    }

    public void beforeMainPass(long nowMs, long uploadBytes) {
        frames++;
        coverage.promote(nowMs);
        materials.pump(renderer);
        renderer.beginFrame();
        LodProfile.begin(LodProfile.UPLOAD);
        try {
            renderer.pressureDiv = feed.detailDiv();
            if (levels != null && !Double.isNaN(camX)) feed.frame(camX, camZ, renderer.effective(levels), uploadBytes, nowMs);
            renderer.prepare();
        } finally {
            LodProfile.end();
        }
    }

    /** @return false when this frame index was rendered already */
    public boolean afterOpaque(LodView v, long frameIndex, long nowMs) {
        return afterOpaque(v, frameIndex, nowMs, v.levels());
    }

    /**
     * @param base the ordinary (unzoomed) level windows: what the residency feed loads for. {@code v.levels()} is what is
     *             drawn, which a spyglass magnifies (VL-8: {@link dev.elemore.iroh.lod.client.Zoom})
     */
    public boolean afterOpaque(LodView v, long frameIndex, long nowMs, Levels base) {
        if (frameIndex == lastFrame) return false;
        lastFrame = frameIndex;
        aim(v.camX(), v.camZ(), base);
        renderer.zoomed = v.levels() != base; // LOD-GAPS: magnified windows draw strictly (Zoom waits until all are in)
        renderer.coverageClock((int) (nowMs & 0xFFFF), coverage.transitionMs());
        if (!renderer.holding())
            renderer.coverageWrites(coverage.takeMaskPairs(LodRenderer.COVERAGE_PAIRS), coverage.takeFadePairs(LodRenderer.COVERAGE_PAIRS));
        renderer.render(v);
        renders++;
        return true;
    }

    /** The feed first (the client: its thread, its slices and heap chunks), then every GPU object of the renderer. */
    @Override
    public void close() {
        try {
            feed.close();
        } finally {
            renderer.close();
        }
    }
}
