package dev.elemore.iroh.anim.ber;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.pose.Curves;

/**
 * FWA-5: the pure maths of the four block-entity-renderer hooks (chest lid, shulker bob, bell tail, lectern page flutter).
 * No Minecraft types, no allocation. Written fresh from the vanilla renderers' behaviour (decompiled constants are noted
 * per function); every function returns exactly vanilla's value at the ends of its range so a hook can never pop.
 */
public final class BerMath {
    private BerMath() {}

    /**
     * Chest lid. Vanilla {@code ChestLidController.getOpenness} is the linear lerp of the per-tick openness (0.1 per tick);
     * the chest renderer then maps it through {@code 1 - (1 - o)^3}. Returning {@code 1 - cbrt(1 - x)} cancels that cube so
     * the drawn lid fraction is exactly {@code x}, the chosen curve of the linear openness. Opening follows the curve,
     * closing is its mirror, so a reversal mid-way continues from the current angle. 0 and 1 map to themselves.
     */
    public static float chestOpenness(float o, boolean opening, AnimEasing e) {
        if (!(o > 0f) || !(o < 1f)) return o;
        double x = opening ? Curves.ease(o, e) : 1.0 - Curves.ease(1.0 - o, e);
        return (float) (1.0 - Math.cbrt(1.0 - x));
    }

    /** Smoothstep of t clamped to [0,1]. */
    public static float smooth(float t) {
        t = t < 0f ? 0f : t > 1f ? 1f : t;
        return t * t * (3f - 2f * t);
    }

    /**
     * Shulker lid bob in model pixels (added to the lid's y). Zero until the lid is 80 percent open, ramping in smoothly
     * with the vanilla progress itself (so it needs no per-box state and cannot pop at the start or at closing).
     */
    public static float shulkerBobPx(float progress, double timeTicks, float phase, int speedPercent) {
        float ramp = smooth((progress - 0.8f) * 5f);
        if (ramp == 0f) return 0f;
        return (float) (0.35 * ramp * Math.sin(timeTicks * 0.1 * speedPercent * 0.01 + phase));
    }

    /** Stable per-position phase in [0, 2pi) so neighbouring shulkers do not bob in lock step. */
    public static float posPhase(int x, int y, int z) {
        return ((x * 31 + z * 17 + y * 7) & 63) * 0.0981748f;
    }

    /**
     * Bell swing envelope over the tick count of a hit. Vanilla swings for 50 ticks with amplitude sin(t/pi)/(4 + t/3) and
     * then cuts to zero (a visible snap of about 0.6 degrees); this keeps 1 up to tick 40 (vanilla exactly) and fades to 0
     * at tick 50 so the cut lands on a still bell.
     */
    public static float bellEnvelope(float ticks) {
        return 1f - smooth((ticks - 40f) * 0.1f);
    }

    /** Book model flip argument whose page angle factor is k (inverse of vanilla's clamp(frac(g + 0.25) * 1.6 - 0.3, 0, 1)). */
    public static float flipArgForK(float k) {
        return (k + 0.3f) / 1.6f - 0.25f;
    }

    /** Page flutter amount k in [0, peak] over progress p in [0,1]; 0 at both ends (identical to the vanilla resting page). */
    public static float flutterK(float p) {
        if (!(p > 0f) || !(p < 1f)) return 0f;
        return 0.9f * (float) Math.sin(Math.PI * p);
    }
}
