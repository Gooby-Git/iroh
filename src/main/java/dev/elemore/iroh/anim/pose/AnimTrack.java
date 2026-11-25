package dev.elemore.iroh.anim.pose;

import dev.elemore.iroh.anim.AnimEasing;

/**
 * FWA-2: the scalar timeline of one animated block: {@code f} runs from 0 (the model that is drawn: closed door, unpressed
 * button, ...) to 1 (the toggled state). A track moves {@code from} -> {@code target} over {@code duration} ticks along an
 * easing curve. {@link #retarget} reverses or redirects it mid-way: the new track starts at the current value (no jump) and
 * its duration shrinks with the remaining distance, so flipping a door back after a tenth of its swing takes a tenth of the time.
 */
public record AnimTrack(double from, double target, double startTick, double durationTicks, AnimEasing easing) {

    public static AnimTrack start(double from, double target, double nowTick, double baseTicks, AnimEasing easing) {
        return new AnimTrack(from, target, nowTick, Math.max(1e-6, baseTicks * Math.abs(target - from)), easing);
    }

    public double progress(double nowTick) {
        double p = (nowTick - startTick) / durationTicks;
        return p < 0 ? 0 : p > 1 ? 1 : p;
    }

    public double value(double nowTick) {
        return from + (target - from) * Curves.ease(progress(nowTick), easing);
    }

    public boolean finished(double nowTick) { return nowTick - startTick >= durationTicks; }

    /** {@code baseTicks}: the duration of a full 0 -> 1 swing at the current speed setting. */
    public AnimTrack retarget(double nowTick, double newTarget, double baseTicks) {
        return start(value(nowTick), newTarget, nowTick, baseTicks, easing);
    }
}
