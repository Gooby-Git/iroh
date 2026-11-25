// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.debug;

import java.util.function.Consumer;

/**
 * Adapter point for the Telemetry overlay (TEL-1, branch card/TEL-1, not on integration/lod). Telemetry's
 * {@code TelemetryHooks.lodOn} is a plain volatile boolean; once TEL-1 is merged, one line wires it:
 * {@code LodTelemetry.SINK = v -> TelemetryHooks.lodOn = v;}. {@link LodDebug#attach}/{@code detach} publish the state
 * (true while a LOD client exists), so the overlay's "LOD on/off" tracks the renderer with no polling.
 */
public final class LodTelemetry {
    private LodTelemetry() {}

    /** Set once at start-up by the merge that has both; null until then. */
    public static volatile Consumer<Boolean> SINK;
    private static volatile boolean last;

    public static boolean on() {
        return last;
    }

    static void publish(boolean on) {
        last = on;
        Consumer<Boolean> s = SINK;
        if (s != null) s.accept(on);
    }
}
