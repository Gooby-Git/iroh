package dev.elemore.iroh.anim.kinds;

/**
 * FWA-4: the colour of redstone dust at a power level, vanilla's own formula ({@code RedStoneWireBlock.COLORS}, checked
 * against the 1.21.1 source: r = f * 0.6 + (f > 0 ? 0.4 : 0.3), g = clamp(f^2 * 0.7 - 0.5), b = clamp(f^2 * 0.6 - 0.7),
 * f = power / 15) evaluated at a fractional power, so the colour of an animating wire is the colour the wire would have
 * at that power. Red never reaches 0, which lets the overlay recover the per-vertex shade from the mesher's colour.
 */
public final class RedstoneTint {
    private RedstoneTint() {}

    /** rgb in 0..1 at {@code power} (0..15, fractional allowed) into out[0..2] */
    public static void rgb(double power, double[] out) {
        float f = (float) (Math.max(0, Math.min(15, power)) / 15.0);
        out[0] = f * 0.6F + (f > 0.0F ? 0.4F : 0.3F);
        out[1] = Math.max(0F, Math.min(1F, f * f * 0.7F - 0.5F));
        out[2] = Math.max(0F, Math.min(1F, f * f * 0.6F - 0.7F));
    }

    /** the animation coordinate of a power level: f = power / 15 */
    public static double fOfPower(int power) {
        return Math.max(0, Math.min(15, power)) / 15.0;
    }

    public static double powerOf(double f) {
        return f * 15.0;
    }
}
