// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's Pins (owner code), relicensed into Iroh (card VL-8).

package dev.elemore.iroh.lod.client;

import dev.elemore.iroh.lod.net.LodPackets;

import java.util.List;

/**
 * Landmark squares (docs/VISTA-IN-IROH.md section 14), Overworld only: kept at level 2 or finer, loaded first and never
 * evicted; level 3 steps aside inside them (lod.fsh), so no doubled terrain. Singleplayer reads the server's list at session
 * start; a remote server's {@link LodPackets.Landmarks} packet fills the same holder.
 */
public final class LodPins {
    public static final int MAX = 16;
    /** World-space squares {minX, minZ, maxX, maxZ}, at most {@link #MAX}. */
    private static volatile List<int[]> remote = List.of();

    private LodPins() {}

    public static List<int[]> squares(List<LodPackets.Landmark> landmarks) {
        return landmarks.stream().limit(MAX)
                .map(l -> new int[]{l.x() - l.radius(), l.z() - l.radius(), l.x() + l.radius(), l.z() + l.radius()}).toList();
    }

    /** The squares a remote server sent (empty until it does, and after a disconnect). */
    public static List<int[]> remote() {
        return remote;
    }

    public static void setRemote(List<LodPackets.Landmark> landmarks) {
        remote = squares(landmarks);
    }

    public static void clearRemote() {
        remote = List.of();
    }
}
