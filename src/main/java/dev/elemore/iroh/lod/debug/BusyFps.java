// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.debug;

/**
 * Card VL-10: the busy-fps hook for Proctor (knowledge/perf.md: with a 240 fps cap the average is capped, so the metric is
 * 1000 / mean(frame interval - time inside the frame limiter)). The render loop calls {@link #frame} once per frame with
 * the nanoTime at the end of the frame and the nanoseconds it spent in {@code RenderSystem.limitDisplayFPS}; Proctor reads
 * {@link #line()} (also logged every 5 s as {@code [iroh-busyfps]} when {@code -Diroh.busyFps=true}). Render thread only;
 * no allocation per frame. Where the call site goes is a NEXT item (the frame loop is not this card's file).
 */
public final class BusyFps {
    public static final boolean ON = Boolean.getBoolean("iroh.busyFps");
    private static final long WINDOW_NS = 5_000_000_000L;

    private long lastEnd, windowStart, intervalNs, limiterNs;
    private int frames;
    private double lastBusyFps = -1, lastFps = -1;
    private int lastFrames;

    public static final BusyFps INSTANCE = new BusyFps();

    /** @return true when this call closed a window (the new values are readable). */
    public boolean frame(long endNs, long limiterSpentNs) {
        long prev = lastEnd;
        lastEnd = endNs;
        if (prev == 0) {
            windowStart = endNs;
            return false;
        }
        intervalNs += endNs - prev;
        limiterNs += Math.max(0, Math.min(limiterSpentNs, endNs - prev));
        frames++;
        if (endNs - windowStart < WINDOW_NS) return false;
        long busy = intervalNs - limiterNs;
        lastBusyFps = busy > 0 ? frames * 1e9 / busy : -1;
        lastFps = intervalNs > 0 ? frames * 1e9 / intervalNs : -1;
        lastFrames = frames;
        windowStart = endNs;
        intervalNs = limiterNs = 0;
        frames = 0;
        return true;
    }

    public double busyFps() {
        return lastBusyFps;
    }

    public double fps() {
        return lastFps;
    }

    /** "[iroh-busyfps] frames=N fps=F busy=B" for the last closed window; "no window yet" before the first. */
    public String line() {
        if (lastFrames == 0) return "[iroh-busyfps] no window yet";
        return String.format(java.util.Locale.ROOT, "[iroh-busyfps] frames=%d fps=%.1f busy=%.1f", lastFrames, lastFps, lastBusyFps);
    }
}
