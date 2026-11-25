package dev.elemore.iroh.anim.pose;

import dev.elemore.iroh.anim.AnimEasing;

/**
 * FWA-2: easing curves, written fresh (standard polynomial easings; nothing copied). All map [0,1] to [0,1] with
 * f(0) = 0 and f(1) = 1. DEFAULT is a quintic ease-out (fast start, soft landing), LINEAR is the identity, BOUNCE settles
 * with decaying bounces that never leave [0,1].
 */
public final class Curves {
    private Curves() {}

    public static double ease(double t, AnimEasing e) {
        t = t < 0 ? 0 : t > 1 ? 1 : t;
        return switch (e) {
            case LINEAR -> t;
            case DEFAULT -> 1 - Math.pow(1 - t, 5);
            case BOUNCE -> bounceOut(t);
        };
    }

    private static double bounceOut(double t) {
        final double n = 7.5625, d = 2.75;
        if (t < 1 / d) return n * t * t;
        if (t < 2 / d) { t -= 1.5 / d; return n * t * t + 0.75; }
        if (t < 2.5 / d) { t -= 2.25 / d; return n * t * t + 0.9375; }
        t -= 2.625 / d;
        return n * t * t + 0.984375;
    }
}
