// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.config.FogDecision;
import dev.elemore.iroh.lod.config.LodConfig;

/**
 * FIX-LODVIS: the far fog while Distant Terrain draws. Vanilla's terrain fog ends at the render distance, so the LOD
 * shading (which fogs with the game's fog state) painted every LOD fragment in the fog colour: no far terrain without a
 * shader pack, and fog-coloured albedo (white after the pack's lighting) under a pack in post mode. The old Vista mod
 * moved the game's fog end out to the LOD distance (its FogRendererMixin); this restores that rule
 * ({@link FogDecision#lodFar}) from the fog mixin (net.vulkanmod.mixin.render.PackFogM), Minecraft-free here.
 * <p>
 * Two outputs per terrain fog setup: the fog the GAME uses (moved out only while Iroh's raster picture is the frame:
 * no pack, or a pack in post mode; a pack drawing the world itself keeps its own fog inputs), and the fog Iroh's own LOD
 * shading uses ({@link #lodFog}, also for the composite after a pack without LOD programs). Render thread.
 */
public final class LodFog {
    /** a LOD session is open and drawing (LodHost) */
    private static volatile boolean drawing;
    /** this frame's LOD fog start / end, null = use the game's fog state as captured */
    private static volatile float[] lod;

    private LodFog() {}

    static void drawing(boolean on) {
        drawing = on;
        if (!on) lod = null;
    }

    /** The fog mixin needs to look at the terrain fog at all (a plain volatile read: false while LODs are off). */
    public static boolean wanted() {
        return drawing;
    }

    /**
     * The terrain fog was set up ({@code far} = the rule's result for this camera, null = not vanilla's plain distance
     * fog: fluids, blindness, boss fog, a mod's fog, fog switched off). Returns the fog the game should use instead, or
     * null to leave it (also while a shader pack draws the world this frame: full mode, LodHost.packDrawsWorld).
     */
    public static FogDecision.Fog terrain(FogDecision.Fog far) {
        if (!drawing || far == null) {
            lod = null;
            return null;
        }
        lod = new float[]{far.start(), far.end()};
        return LodHost.packDrawsWorld() ? null : far;
    }

    /** The rule with the current settings ({@link FogDecision#lodFar}). */
    public static FogDecision.Fog far(FogDecision.Mode mode, FogDecision.Fluid fluid, FogDecision.Effect effect, boolean bossWorldFog,
                                      float distance, boolean thickFog, FogDecision.Fog current) {
        LodConfig c = LodConfig.INSTANCE;
        return FogDecision.lodFar(mode, fluid, effect, bossWorldFog, distance, thickFog, current, c.distance, c.fogDistance, LodConfig.FOG_MAX);
    }

    /** start / end for the LOD shading this frame, or null = the captured game fog */
    static float[] lodFog() {
        return lod;
    }
}
