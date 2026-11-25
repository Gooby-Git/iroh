// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's ClientLods.zoomLevels (owner code), relicensed into Iroh (card VL-8).

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.data.SectionKey;

import java.util.function.Predicate;

/**
 * Spyglass and other zooms (Vista DESIGN.md section 8b): which level windows to draw with. The zoom is how much narrower
 * the view is than the player's FOV setting; {@link Residency} loads the magnified windows' sections in a cone around the
 * view, and this picks the highest stage whose sections are all resident and meshed, as long as the view stays inside the
 * cone they were loaded for. Otherwise the ordinary windows, which are always loaded. No Minecraft types: the offline
 * check drives it. Render thread.
 */
public final class Zoom {
    private int stage = 1, check;

    /** The stage drawn at the last {@link #levels} call (1 = ordinary windows). */
    public int stage() {
        return stage;
    }

    /** How much narrower the view is than the FOV setting: {@code m11} is the projection's vertical scale (1 / tan(fov / 2)). */
    public static double zoomOf(float m11, double baseFovRadians) {
        return Math.max(1, m11 * Math.tan(baseFovRadians / 2));
    }

    /** Half the view's corner-to-corner angle: the cone that holds everything visible (m00, m11: the projection's scales). */
    public static float diagonal(float m00, float m11) {
        return (float) Math.atan(Math.sqrt(1 / ((double) m00 * m00) + 1 / ((double) m11 * m11)));
    }

    /**
     * Feeds the planner this frame's view and returns the windows to draw with.
     * @param meshed whether a section is resident and has been meshed at least once (the renderer's slot table)
     */
    public Levels levels(Levels lv, Residency res, double zoom, float diag, float lookX, float lookY, float lookZ,
                         double camY, int minY, Predicate<SectionKey> meshed) {
        res.zoom = zoom;
        res.camY = camY;
        res.minY = minY;
        res.fwdX = lookX;
        res.fwdY = lookY;
        res.fwdZ = lookZ;
        res.coneHalf = diag * 2 + 0.01f;
        Residency.ZoomPlan plan = res.zoomPlan;
        if (zoom < Residency.ZOOM_MIN || plan == null) {
            stage = 1;
            return lv;
        }
        double turn = Math.acos(Math.max(-1, Math.min(1, lookX * plan.fwdX() + lookY * plan.fwdY() + lookZ * plan.fwdZ())));
        if (turn > plan.coneHalf() - diag) {
            stage = 1; // turned out of the loaded cone: ordinary detail until the new cone is in
            return lv;
        }
        if (check++ % 3 == 0) {
            int s = 1;
            for (int i = 0; i < plan.stages().length && plan.stages()[i] <= zoom + 1e-3; i++) {
                if (plan.missing()[i]) break; // terrain there whose finer level isn't in the cache (yet): never draw a hole
                boolean all = true;
                for (SectionKey k : plan.keys().get(i))
                    if (!meshed.test(k)) {
                        all = false;
                        break;
                    }
                if (!all) break;
                s = plan.stages()[i];
            }
            stage = s;
        }
        return lv.zoomed(stage);
    }
}
