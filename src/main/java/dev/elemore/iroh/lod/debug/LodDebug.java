// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.debug;

import dev.elemore.iroh.lod.LodFeature;
import dev.elemore.iroh.lod.client.LodClient;

import java.util.Locale;

/**
 * Card VL-10: the one place the debug surfaces read Distant Terrain's state: F3 lines, the {@code -Diroh.memStats} block,
 * the {@code /irohlod} sub-commands. The renderer (VL-6) calls {@link #attach} when it creates its {@link LodClient} and
 * {@link #detach} when it closes it; until then everything reports "off" and costs one volatile read.
 *
 * <p>Formatting is split from reading: {@link Snapshot} holds plain numbers so the line formats are unit-testable
 * without a client, a GPU or a world.
 */
public final class LodDebug {
    private LodDebug() {}

    private static volatile LodClient client;

    public static void attach(LodClient c) {
        client = c;
        LodTelemetry.publish(c != null);
    }

    public static void detach(LodClient c) {
        if (client == c) {
            client = null;
            LodTelemetry.publish(false);
        }
    }

    public static LodClient client() {
        return client;
    }

    /** Plain numbers from one client at one moment. */
    public record Snapshot(boolean on, String offReason, long heldMiB, long limitMiB, boolean elastic, long elasticMiB,
                           long uploaded, long uploadedMiB, long evicted, long dropped, long skipped, long shedEvicted,
                           long relocated, long sheds, int planMs, int candidates, int ready) {
        public static Snapshot off(String why) {
            return new Snapshot(false, why, 0, 0, false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        public static Snapshot of(LodClient c) {
            if (c == null) return off(LodFeature.offReason());
            return new Snapshot(true, null, c.held() >> 20, c.limit() >> 20, c.budget.shrunk(), c.budget.elastic() >> 20,
                    c.uploaded, c.uploadedBytes >> 20, c.evicted, c.dropped, c.skipped, c.shedEvicted, c.relocated, c.sheds,
                    (int) c.residency.lastPlanMs, c.residency.candidates, c.residency.ready.size());
        }
    }

    public static Snapshot snapshot() {
        return Snapshot.of(client);
    }

    /** The F3 right-column lines: none while the feature is not built or has no client (the screen stays as it was). */
    public static String[] f3Lines() {
        return f3Lines(snapshot());
    }

    public static String[] f3Lines(Snapshot s) {
        if (!s.on) return new String[0];
        return new String[]{
                String.format(Locale.ROOT, "Distant Terrain: %d / %d MiB%s", s.heldMiB, s.limitMiB, s.elastic ? " (elastic " + s.elasticMiB + ")" : ""),
                String.format(Locale.ROOT, "  lod up %d (%d MiB) ev %d drop %d shed %d; ready %d, plan %d ms",
                        s.uploaded, s.uploadedMiB, s.evicted, s.dropped, s.shedEvicted + s.relocated, s.ready, s.planMs)};
    }

    /** One line for the {@code [iroh-mem]} block ("lod: ..." as {@link LodClient#stats()}, or why it is off). */
    public static String memLine() {
        LodClient c = client;
        return c == null ? "lod: off (" + LodFeature.offReason() + ")" : c.stats();
    }
}
