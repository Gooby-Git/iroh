// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.lod.debug;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** VL-10: command text + dispatch, F3/mem line formats, profile line format, busy fps maths, telemetry adapter. */
class LodDebugTest {
    @Test
    void f3IsEmptyWhenOffAndTwoLinesWhenOn() {
        assertEquals(0, LodDebug.f3Lines(LodDebug.Snapshot.off("x")).length);
        var s = new LodDebug.Snapshot(true, null, 412, 1024, true, 300, 9000, 800, 12, 3, 1, 40, 5, 2, 7, 120, 6);
        String[] l = LodDebug.f3Lines(s);
        assertEquals(2, l.length);
        assertEquals("Distant Terrain: 412 / 1024 MiB (elastic 300)", l[0]);
        assertEquals("  lod up 9000 (800 MiB) ev 12 drop 3 shed 45; ready 6, plan 7 ms", l[1]);
        assertFalse(LodDebug.f3Lines(new LodDebug.Snapshot(true, null, 1, 2, false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))[0].contains("elastic"));
    }

    @Test
    void memLineSaysOffWithoutClient() {
        assertNull(LodDebug.client());
        assertTrue(LodDebug.memLine().startsWith("lod: off ("), LodDebug.memLine());
    }

    @Test
    void profileLineFormatAndParse() {
        String line = LodProfile.line(p -> switch (p) { case "cull" -> 0.05; case "draw" -> 1.2; default -> 0; });
        assertEquals("lod:cull=0.050 lod:draw=1.200", line);
        assertEquals("", LodProfile.line(p -> 0));
        String full = "[iroh-profile] frames=300 cpu ms/frame total=2.1 | api4 vista:mesh=0.210 " + line + " rt:trace=3.000";
        assertEquals(1.2, LodProfile.parse(full, "draw"), 1e-9);
        assertEquals(0.05, LodProfile.parse(full, "cull"), 1e-9);
        assertEquals(-1, LodProfile.parse(full, "composite"));
        assertEquals(-1, LodProfile.parse("api4 xlod:draw=9.0", "draw"), "owner prefix must match whole token");
        assertEquals(1.2, LodProfile.parse("lod:draw=1.200", "draw"), 1e-9, "at line start, no trailing space");
    }

    @Test
    void profileCallsAreNoOpsWithoutGpuCore() {
        LodProfile.begin(LodProfile.DRAW);
        LodProfile.end();
        assertEquals("", LodProfile.line());
    }

    @Test
    void commandsTextAndUnknownIsNull() {
        assertNull(LodDebugCommands.run("nope"));
        assertTrue(LodDebugCommands.run("client").startsWith("Distant Terrain client: off"));
        assertTrue(LodDebugCommands.run("profile").contains("no timings"));
        assertTrue(LodDebugCommands.run("busy").contains("no window yet"));
        assertTrue(LodDebugCommands.run("feature").startsWith("Distant Terrain: off"));
        for (String n : LodDebugCommands.NAMES) assertNotNull(LodDebugCommands.run(n), n);
    }

    @Test
    void brigadierDispatchDeliversText() throws Exception {
        CommandDispatcher<StringBuilder> d = new CommandDispatcher<>();
        d.register(LodDebugCommands.attach(LiteralArgumentBuilder.<StringBuilder>literal("irohlod"), (src, t) -> src.append(t)));
        for (String n : LodDebugCommands.NAMES) {
            StringBuilder out = new StringBuilder();
            assertEquals(1, d.execute("irohlod " + n, out));
            assertEquals(LodDebugCommands.run(n), out.toString());
        }
        assertThrows(Exception.class, () -> d.execute("irohlod bogus", new StringBuilder()));
    }

    @Test
    void busyFpsExcludesLimiterTime() {
        BusyFps b = new BusyFps();
        long t = 1_000_000_000L;
        assertFalse(b.frame(t, 0));
        boolean closed = false;
        // 240 fps cap: 4.1667 ms frames of which 3 ms inside the limiter -> busy 1.1667 ms/frame -> ~857 busy fps
        for (int i = 0; i < 1300 && !closed; i++) {
            t += 4_166_667L;
            closed = b.frame(t, 3_000_000L);
        }
        assertTrue(closed);
        assertEquals(240.0, b.fps(), 0.5);
        assertEquals(857.1, b.busyFps(), 1.5);
        assertTrue(b.line().startsWith("[iroh-busyfps] frames="), b.line());
        // limiter time larger than the interval is clamped, never negative busy time
        BusyFps c = new BusyFps();
        c.frame(1_000_000_000L, 0);
        boolean cc = false;
        long u = 1_000_000_000L;
        while (!cc) { u += 10_000_000L; cc = c.frame(u, 50_000_000L); }
        assertEquals(-1, c.busyFps(), "all time in the limiter: no busy time, reported as -1");
    }

    @Test
    void telemetrySinkFollowsAttach() {
        AtomicReference<Boolean> seen = new AtomicReference<>();
        LodTelemetry.SINK = seen::set;
        try {
            LodTelemetry.publish(true);
            assertEquals(Boolean.TRUE, seen.get());
            assertTrue(LodTelemetry.on());
            LodTelemetry.publish(false);
            assertEquals(Boolean.FALSE, seen.get());
        } finally {
            LodTelemetry.SINK = null;
        }
        LodTelemetry.publish(false); // no sink: no throw
    }
}
