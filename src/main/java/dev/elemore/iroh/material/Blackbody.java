package dev.elemore.iroh.material;

/**
 * NR-4: calibrated blackbody colour for HDR emission. Own fit: Planck's law integrated against the CIE 1931 colour matching
 * functions in the Wyman, Sloan and Shirley multi-lobe analytic form (2013, public formulae), converted to linear sRGB
 * (Rec.709 primaries, D65) and normalised to a maximum channel of 1. Valid 1000 K to 12000 K; a fire at 1900 K comes out
 * orange, a sea lantern at 7500 K blue-white.
 */
public final class Blackbody {
    private Blackbody() {}

    private static double g(double x, double mu, double s1, double s2) {
        double t = (x - mu) / (x < mu ? s1 : s2);
        return Math.exp(-0.5 * t * t);
    }

    /** Linear sRGB of a blackbody at {@code kelvin}, max channel 1 (chromaticity only: the brightness is the level). */
    public static void rgb(double kelvin, float[] out) {
        double k = Math.max(1000.0, Math.min(12000.0, kelvin));
        double cx = 0, cy = 0, cz = 0;
        for (int nm = 380; nm <= 780; nm += 5) {
            double x = 1.056 * g(nm, 599.8, 37.9, 31.0) + 0.362 * g(nm, 442.0, 16.0, 26.7) - 0.065 * g(nm, 501.1, 20.4, 26.2);
            double y = 0.821 * g(nm, 568.8, 46.9, 40.5) + 0.286 * g(nm, 530.9, 16.3, 31.1);
            double z = 1.217 * g(nm, 437.0, 11.8, 36.0) + 0.681 * g(nm, 459.0, 26.0, 13.8);
            double l = nm * 1e-9;
            double planck = 1.0 / (Math.pow(l, 5) * (Math.exp(1.4388e-2 / (l * k)) - 1.0));
            cx += planck * x; cy += planck * y; cz += planck * z;
        }
        double r = 3.2406 * cx - 1.5372 * cy - 0.4986 * cz;
        double gg = -0.9689 * cx + 1.8758 * cy + 0.0415 * cz;
        double b = 0.0557 * cx - 0.2040 * cy + 1.0570 * cz;
        r = Math.max(r, 0); gg = Math.max(gg, 0); b = Math.max(b, 0);
        double m = Math.max(r, Math.max(gg, Math.max(b, 1e-30)));
        out[0] = (float) (r / m); out[1] = (float) (gg / m); out[2] = (float) (b / m);
    }
}
