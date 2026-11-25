// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors (card VL-8).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.GpuTexture;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * What a frame of Distant Terrain draws besides terrain (card VL-8), handed to {@link LodRenderer#scene} by the session once
 * a frame: landmark squares, Tempest's maps, and the far-player figures. Minecraft-free so the offline checks can fill it
 * with fixtures.
 *
 * @param pins          landmark squares {minX, minZ, maxX, maxZ} in blocks (at most {@link #MAX_PINS}); level 3 steps aside inside them
 * @param tempestGround Tempest's ground map (R dust, G snow, B rain, A ash), null when Tempest is not live
 * @param tempestData   Tempest's 32 x 1 strip of facts, null when Tempest is not live
 * @param weather       Tempest's weather on the terrain (snow cover, wet, dust, gloom, lightning light): {@code lod.weatherOnLods}
 * @param curtains      rain / snow / sand / ash curtains in the composite: {@code lod.weatherCurtains}
 * @param figures       far-player figures, null for none
 */
public record LodScene(List<int[]> pins, GpuTexture tempestGround, GpuTexture tempestData, boolean weather, boolean curtains,
                       FigureSource figures) {
    public static final int MAX_PINS = 16;
    public static final LodScene NONE = new LodScene(List.of(), null, null, false, false, null);

    /** Far-player figures, written camera-relative into the renderer's instance buffer ({@value #STRIDE} bytes each). */
    public interface FigureSource {
        int MAX = 256, STRIDE = 48;

        /**
         * @param pixelBlocks blocks one pixel covers per block of distance (figures never shrink below
         *                    {@code lod.farPlayerMinPixels} pixels tall)
         * @return how many figures were written
         */
        int build(ByteBuffer out, double camX, double camY, double camZ, float pixelBlocks);
    }

    /** Both weather textures present and a reason to read them. */
    public boolean weatherLive() {
        return tempestGround != null && tempestData != null;
    }
}
