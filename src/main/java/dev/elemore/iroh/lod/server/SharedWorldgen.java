// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import net.minecraft.world.level.levelgen.PositionalRandomFactory;

/**
 * Hand-over point for the seed card (VL-4): while it builds a client-side copy of a server's random state it sets
 * {@link #FACTORY} (on its own thread) to the factory the server derived from the seed, and the {@code RandomState} mixin
 * uses it instead of forking one. Empty means "use the game's own", which is every other case.
 */
public final class SharedWorldgen {
    /** Per thread, so a seed worker never changes the game's own random states. */
    public static final ThreadLocal<PositionalRandomFactory> FACTORY = new ThreadLocal<>();

    private SharedWorldgen() {}
}
