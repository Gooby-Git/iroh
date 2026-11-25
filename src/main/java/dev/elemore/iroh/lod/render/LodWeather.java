// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors (card VL-8).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.GpuTexture;
import dev.elemore.iroh.apiimpl.DynamicTextures;
import dev.elemore.iroh.gpu.GpuCore;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;

/**
 * Tempest's weather maps for Distant Terrain (card VL-8). Tempest publishes them as Iroh dynamic textures
 * ({@code tempest:dynamic/ground}: R dust, G snow, B rain, A ash, 256 x 256 at 32 blocks a texel; {@code tempest:dynamic/data}:
 * a 32 x 1 strip of facts) and only computes them while something consumes them ({@code WeatherTextures.irohConsumers()}).
 * This registers Distant Terrain as that consumer while {@code lod.weatherOnLods} or {@code lod.weatherCurtains} is on, hands
 * the renderer the two textures once both exist (they are created by Tempest's first update), and lets go when the feature
 * turns off or the session closes. No compile-time link to Tempest: textures are found by name. Render thread.
 */
public final class LodWeather implements AutoCloseable {
    public static final ResourceLocation GROUND = ResourceLocation.fromNamespaceAndPath("tempest", "dynamic/ground"),
            DATA = ResourceLocation.fromNamespaceAndPath("tempest", "dynamic/data");
    /** {@link dev.elemore.iroh.gpu.GpuDevice.External} keys the game device resolves to the two textures. */
    public static final String KEY_GROUND = "tempest:ground", KEY_DATA = "tempest:data";

    private boolean consuming;

    /** @return {ground, data} to draw with, or null while Tempest is absent, off, or has not made its textures yet */
    public GpuTexture[] frame(GpuCore core, boolean wanted, boolean tempestInstalled) {
        if (!wanted || !tempestInstalled) {
            release();
            return null;
        }
        if (!consuming) {
            boolean a = DynamicTextures.addConsumer(GROUND, 1), b = DynamicTextures.addConsumer(DATA, 1);
            if (a && b) consuming = true;
            else { // Tempest has not created its handles yet (or only one exists): undo and try next frame
                if (a) DynamicTextures.addConsumer(GROUND, -1);
                if (b) DynamicTextures.addConsumer(DATA, -1);
                return null;
            }
        }
        var tm = Minecraft.getInstance().getTextureManager();
        if (tm.getTexture(GROUND, null) == null || tm.getTexture(DATA, null) == null) return null;
        return new GpuTexture[]{core.externalTexture(KEY_GROUND), core.externalTexture(KEY_DATA)};
    }

    private void release() {
        if (!consuming) return;
        consuming = false;
        DynamicTextures.addConsumer(GROUND, -1);
        DynamicTextures.addConsumer(DATA, -1);
    }

    @Override
    public void close() {
        release();
    }
}
