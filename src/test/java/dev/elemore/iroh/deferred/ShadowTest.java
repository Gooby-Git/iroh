package dev.elemore.iroh.deferred;

import dev.elemore.iroh.gpu.DepthFormats;

import java.util.Random;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-2 unit checks, no GPU: {@code ./gradlew shadowTest}; last line "# shadow-unit PASS|FAIL n/n".
 * Cascade fit (every corner of every slice inside its box, any camera orientation, far from the origin, overscan), texel
 * snapping (texel grid fixed in the world under camera motion and rotation; radius invariant), light direction (quantised,
 * vanilla's sun path), bias (no self-shadowing of tilted planes on a CPU shadow map with the PCF footprint; casters still
 * shadow), the caster box test vs brute force and per-cascade cull counts, the shadow format fallback, the settings rows.
 * Negative controls: fitting without snapping and sampling without bias must FAIL the same checks.
 */
public final class ShadowTest {
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) {
        splits();
        fitContains();
        stability();
        lightDirection();
        bias();
        cull();
        formats();
        settings();
        System.out.println("# shadow-unit " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        if (fail != 0) System.exit(1);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** unit view direction from yaw / pitch (degrees; MC convention irrelevant here, any unit vector) */
    static double[] dir(double yawDeg, double pitchDeg) {
        double y = Math.toRadians(yawDeg), p = Math.toRadians(pitchDeg);
        return new double[]{-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p)};
    }

    /** right / up of a view direction (world up hint, pitch < 90) */
    static double[][] viewBasis(double[] f) {
        double[] r = norm(new double[]{f[2], 0, -f[0]});
        if (Math.abs(f[1]) > 0.999) r = new double[]{1, 0, 0};
        double[] u = cross(r, f);
        return new double[][]{r, u};
    }

    static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    static double[] norm(double[] a) {
        double l = Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        return new double[]{a[0] / l, a[1] / l, a[2] / l};
    }

    static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    /** the 8 camera-relative corners of the slice [n, f] */
    static double[][] corners(double[] fwd, double tanX, double tanY, double n, double f) {
        double[][] rb = viewBasis(fwd);
        double[][] out = new double[8][];
        int i = 0;
        for (double z : new double[]{n, f})
            for (int sx = -1; sx <= 1; sx += 2)
                for (int sy = -1; sy <= 1; sy += 2) {
                    double x = sx * tanX * z, y = sy * tanY * z;
                    out[i++] = new double[]{fwd[0] * z + rb[0][0] * x + rb[1][0] * y, fwd[1] * z + rb[0][1] * x + rb[1][1] * y,
                            fwd[2] * z + rb[0][2] * x + rb[1][2] * y};
                }
        return out;
    }

    static final double TAN_Y = Math.tan(Math.toRadians(35)), TAN_X = TAN_Y * 16 / 9.0;

    // ------------------------------------------------------------------------------------------------ splits

    static void splits() {
        float[] s = new float[4];
        ShadowMath.splits(128, 512, s);
        check("splits for 128 / 512: " + java.util.Arrays.toString(s) + " increasing, cascade 2 ends at 128, cascade 3 at 512",
                s[0] > ShadowMath.FIRST_NEAR && s[0] < s[1] && s[1] < s[2] && s[2] == 128f && s[3] == 512f);
        check("splits close to the spec's 16 / 48 / 128 (within 25%)", Math.abs(s[0] - 16) < 4 && Math.abs(s[1] - 48) < 12);
        ShadowMath.splits(64, 32, s);
        check("cascade 3 at least 1.5x cascade 2 (" + s[3] + ")", s[3] >= 96f);
    }

    // ------------------------------------------------------------------------------------------------ fit

    static void fitContains() {
        Random r = new Random(7);
        ShadowMath.Cascade c = new ShadowMath.Cascade();
        double[] light = new double[3], p = new double[3];
        float[] sp = new float[4];
        ShadowMath.splits(128, 512, sp);
        int bad = 0, cases = 0;
        double worstZ = 0;
        for (int t = 0; t < 400; t++) {
            double[] cam = {r.nextGaussian() * 1e6, r.nextDouble() * 300 - 64, r.nextGaussian() * 1e6};
            double[] fwd = dir(r.nextDouble() * 360, r.nextDouble() * 178 - 89);
            ShadowMath.lightDir(r.nextDouble(), ShadowMath.SUN_STEP_DEG, light);
            double os = t % 4 == 3 ? 1.25 : 1.0;
            for (int k = 0; k < 4; k++) {
                double n = k == 0 ? ShadowMath.FIRST_NEAR : sp[k - 1], f = sp[k];
                ShadowMath.fit(c, cam, fwd, TAN_X, TAN_Y, os, n, f, light, 2048);
                for (double[] q : corners(fwd, TAN_X * os, TAN_Y * os, n, f)) {
                    ShadowMath.project(c.viewProj, q[0], q[1], q[2], p);
                    cases++;
                    // the snap moves the centre by under one texel: allow that much at the box edge
                    double slack = 2.0 / 2048;
                    if (Math.abs(p[0]) > 1 + slack || Math.abs(p[1]) > 1 + slack || p[2] < 0 || p[2] > 1) bad++;
                    worstZ = Math.max(worstZ, p[2]);
                }
            }
        }
        check("every slice corner inside its cascade box (" + cases + " corners, 400 cameras up to 1e6 blocks out, overscan 1.25): "
                + bad + " outside", bad == 0);
        // a caster CASTER_EXTENSION blocks toward the light from the slice still lands in depth >= 0
        double[] cam = {1000.5, 70, -2000.25}, fwd = dir(30, 10);
        ShadowMath.lightDir(0.05, 1, light);
        ShadowMath.fit(c, cam, fwd, TAN_X, TAN_Y, 1, 2, 16, light, 2048);
        double[] top = {c.center[0] + light[0] * (c.radius + ShadowMath.CASTER_EXTENSION * 0.99),
                c.center[1] + light[1] * (c.radius + ShadowMath.CASTER_EXTENSION * 0.99),
                c.center[2] + light[2] * (c.radius + ShadowMath.CASTER_EXTENSION * 0.99)};
        ShadowMath.project(c.viewProj, top[0], top[1], top[2], p);
        check("a caster up to " + (int) ShadowMath.CASTER_EXTENSION + " blocks toward the light keeps depth in 0..1 (" + String.format("%.4f", p[2]) + ")",
                p[2] >= 0 && p[2] < 0.02);
        ShadowMath.fit(c, cam, fwd, TAN_X, TAN_Y, 1.3, 2, 16, light, 2048);
        double rOs = c.radius;
        ShadowMath.fit(c, cam, fwd, TAN_X, TAN_Y, 1.0, 2, 16, light, 2048);
        check("overscan 1.3 widens the cascade (" + rOs + " > " + c.radius + "): framewarp borders get shadows", rOs > c.radius);
    }

    // ------------------------------------------------------------------------------------------------ stability

    /** world position (absolute, light basis u / v) of texel (0, 0)'s corner: must stay on the grid of texelWorld */
    static double[] gridPhase(ShadowMath.Cascade c, double[] cam, double[] light) {
        double[] right = new double[3], up = new double[3], fwd = new double[3];
        ShadowMath.basis(light, right, up, fwd);
        double u = dot(new double[]{cam[0] + c.center[0], cam[1] + c.center[1], cam[2] + c.center[2]}, right) - c.radius;
        double v = dot(new double[]{cam[0] + c.center[0], cam[1] + c.center[1], cam[2] + c.center[2]}, up) - c.radius;
        double t = c.texelWorld;
        return new double[]{Math.abs(u / t - Math.rint(u / t)), Math.abs(v / t - Math.rint(v / t))};
    }

    static int unstable(boolean snap) {
        ShadowMath.SNAP = snap;
        try {
            Random r = new Random(11);
            ShadowMath.Cascade c = new ShadowMath.Cascade();
            double[] light = new double[3];
            ShadowMath.lightDir(0.07, ShadowMath.SUN_STEP_DEG, light);
            int off = 0;
            double[] cam = {12345.678, 71.62, -9876.5};
            double radius0 = -1;
            for (int step = 0; step < 300; step++) {
                cam[0] += r.nextDouble() * 0.37;
                cam[1] += r.nextDouble() * 0.05 - 0.025;
                cam[2] += r.nextDouble() * 0.29;
                double[] fwd = dir(step * 1.7, 20 * Math.sin(step * 0.05));
                for (int k = 0; k < 3; k++) {
                    double n = new double[]{2, 15, 43}[k], f = new double[]{15, 43, 128}[k];
                    ShadowMath.fit(c, cam, fwd, TAN_X, TAN_Y, 1, n, f, light, 2048);
                    double[] ph = gridPhase(c, cam, light);
                    if (ph[0] > 1e-4 || ph[1] > 1e-4) off++;
                    if (k == 2) {
                        if (radius0 < 0) radius0 = c.radius;
                        else if (c.radius != radius0) off += 1000;
                    }
                }
            }
            return off;
        } finally {
            ShadowMath.SNAP = true;
        }
    }

    static void stability() {
        int on = unstable(true), offCtl = unstable(false);
        check("texel grid fixed in the world while the camera moves and turns (300 frames x 3 cascades): " + on + " frames off the grid, radius constant",
                on == 0);
        check("negative control: without snapping the same walk is off the grid (" + offCtl + " frames)", offCtl > 100);
    }

    // ------------------------------------------------------------------------------------------------ light

    static void lightDirection() {
        double[] l = new double[3];
        boolean sun = ShadowMath.lightDir(0.0, 1, l);
        check("noon: the sun straight up", sun && Math.abs(l[1] - 1) < 1e-9);
        sun = ShadowMath.lightDir(0.2, 1, l);
        check("afternoon: the sun toward -X (it sets in the west), y > 0", sun && l[0] < 0 && l[1] > 0 && l[2] == 0);
        sun = ShadowMath.lightDir(0.5, 1, l);
        check("midnight: the moon casts, straight up", !sun && Math.abs(l[1] - 1) < 1e-9);
        double[] a = new double[3], b = new double[3];
        ShadowMath.lightDir(0.10, 1, a);
        ShadowMath.lightDir(0.10 + 0.4 / 360, 1, b);
        check("direction quantised to 1 degree (0.4 degree of sky later: same light)", a[0] == b[0] && a[1] == b[1]);
        check("strength fades to 0 at the horizon and drops in rain",
                ShadowMath.strength(0.0, 0.55f, 0, 0) == 0f && ShadowMath.strength(1.0, 0.55f, 0, 0) == 0.55f
                        && ShadowMath.strength(1.0, 0.55f, 1, 0) < 0.12f && ShadowMath.strength(0.06, 0.55f, 0, 0) < 0.55f);
        double[] r = new double[3], u = new double[3], f = new double[3];
        int bad = 0;
        for (int i = 0; i < 360; i++) {
            ShadowMath.lightDir(i / 360.0, 1, l);
            ShadowMath.basis(l, r, u, f);
            if (Math.abs(dot(r, u)) > 1e-9 || Math.abs(dot(r, f)) > 1e-9 || Math.abs(dot(u, f)) > 1e-9 || Math.abs(dot(f, l) + 1) > 1e-9) bad++;
        }
        check("light basis orthonormal along the whole sun path", bad == 0);
    }

    // ------------------------------------------------------------------------------------------------ bias

    /**
     * CPU shadow map of a plane through the origin with normal n (light-space ortho, texel t, depth range R): texel (i, j)
     * stores the plane's depth along the light at the texel centre + the raster slope bias; returns how many receiver
     * points on the plane (normal offset + receiver bias applied) see a stored depth nearer than themselves within the
     * PCF footprint ({@code kernel} texels) = self-shadow (acne).
     */
    static int acne(double tiltDeg, double t, double range, double kernel, boolean withBias) {
        // light along -z (fwd = +z down the light); plane normal tilted by tiltDeg from the light vector toward +x
        double th = Math.toRadians(tiltDeg);
        double nx = Math.sin(th), nz = -Math.cos(th); // n . (toward light = -z) = cos th
        // plane n . p = 0: depth z(x, y) = -nx x / nz
        double dzdx = -nx / nz; // world depth per world x
        double slopeBias = withBias ? ShadowMath.RASTER_SLOPE_BIAS * Math.abs(dzdx) * t / range : 0; // depth units per texel slope
        double rb = withBias ? ShadowMath.receiverBias(t, range) : 0;
        double off = withBias ? ShadowMath.normalOffset(t, Math.cos(th)) : 0;
        Random rnd = new Random(3);
        int bad = 0;
        for (int s = 0; s < 4000; s++) {
            double x = (rnd.nextDouble() - 0.5) * 200 * t, y = (rnd.nextDouble() - 0.5) * 200 * t;
            double z = dzdx * x;
            // offset along the normal (toward the light side: -n points away? n faces the light: n . (-z) > 0)
            double qx = x + nx * off, qz = z + nz * off;
            double recv = qz / range - rb;
            boolean shadowed = false;
            for (double ku = -kernel; ku <= kernel && !shadowed; ku += 0.5) {
                double sx = qx + ku * t;
                double cx = (Math.floor(sx / t) + 0.5) * t;
                double stored = dzdx * cx / range + slopeBias;
                if (recv > stored + 1e-12) shadowed = true;
            }
            if (shadowed) bad++;
        }
        return bad;
    }

    static void bias() {
        double t = 32.0 / 2048, range = 32 + ShadowMath.CASTER_EXTENSION; // cascade 0: radius ~16
        int worst = 0;
        StringBuilder sb = new StringBuilder();
        for (int tilt = 0; tilt <= 75; tilt += 5) {
            int a = acne(tilt, t, range, 1.5, true);
            worst = Math.max(worst, a);
            if (a > 0) sb.append(" ").append(tilt).append("deg:").append(a);
        }
        check("no self-shadowing of planes tilted 0..75 degrees from the light (PCF footprint 1.5 texels, cascade 0)" + sb, worst == 0);
        double t3 = 1024.0 / 2048, range3 = 1024 + ShadowMath.CASTER_EXTENSION;
        int far = 0;
        for (int tilt = 0; tilt <= 75; tilt += 15) far = Math.max(far, acne(tilt, t3, range3, 1.5, true));
        check("same in cascade 3 (texel 0.5 block)", far == 0);
        int ctl = acne(60, t, range, 1.5, false);
        check("negative control: no bias at 60 degrees self-shadows (" + ctl + " of 4000 points)", ctl > 400);
        // a 1-block cube on the ground at 45 degrees: the ground half a block behind it (away from the light) stays shadowed
        double th = Math.toRadians(45);
        double lx = Math.sin(th), ly = Math.cos(th); // toward the light, in x / y
        // light from +x: the shadow side is -x; receiver at x = -0.5 (cube spans 0..1, height 1), ground normal +y
        double off = ShadowMath.normalOffset(t, ly);
        double rx = -0.5, ry = off;
        // walk the ray toward the light: does it pass through the cube?
        boolean hit = false;
        for (double s = 0; s < 4; s += 0.001) {
            double px = rx + lx * s, py = ry + ly * s;
            if (px >= 0 && px <= 1 && py >= 0 && py <= 1) hit = true;
        }
        check("normal offset " + String.format("%.3f", off) + " block at 45 degrees keeps the cube's shadow (no light leak)", hit && off < 0.1);
    }

    // ------------------------------------------------------------------------------------------------ cull

    static void cull() {
        Random r = new Random(5);
        ShadowMath.Cascade c = new ShadowMath.Cascade();
        double[] light = new double[3], p = new double[3];
        int missed = 0, extra = 0, tests = 0;
        for (int t = 0; t < 60; t++) {
            double[] cam = {r.nextDouble() * 1000, 64 + r.nextDouble() * 40, r.nextDouble() * 1000};
            ShadowMath.lightDir(r.nextDouble() * 0.5 - 0.25, 1, light);
            ShadowMath.fit(c, cam, dir(r.nextDouble() * 360, r.nextDouble() * 60 - 30), TAN_X, TAN_Y, 1, 2, 16 + r.nextDouble() * 100, light, 2048);
            for (int s = 0; s < 400; s++) {
                double cx = (r.nextDouble() - 0.5) * 400, cy = (r.nextDouble() - 0.5) * 200, cz = (r.nextDouble() - 0.5) * 400;
                boolean box = ShadowMath.touches(c.viewProj, cx, cy, cz, 8, 8, 8);
                // brute force: a dense point grid of the section (any point inside the light box?)
                boolean any = false;
                for (int i = 0; i <= 8 && !any; i++)
                    for (int j = 0; j <= 8 && !any; j++)
                        for (int k = 0; k <= 8 && !any; k++) {
                            ShadowMath.project(c.viewProj, cx - 8 + i * 2, cy - 8 + j * 2, cz - 8 + k * 2, p);
                            any = Math.abs(p[0]) <= 1 && Math.abs(p[1]) <= 1 && p[2] >= 0 && p[2] <= 1;
                        }
                tests++;
                if (any && !box) missed++;
                if (!any && box) extra++;
            }
        }
        check("caster box test never drops a section with geometry in the cascade (" + tests + " boxes): " + missed + " missed, " + extra
                + " conservative extras", missed == 0 && extra < tests / 20);
        // counts on a flat world: RD 8 grid of sections (y 0..7) around the camera, noon sun, camera looking north
        double[] cam = {0.5, 70, 0.5};
        ShadowMath.lightDir(0, 1, light);
        float[] sp = new float[4];
        ShadowMath.splits(128, 512, sp);
        int[] counts = new int[4];
        int total = 0;
        for (int sx = -8; sx <= 8; sx++)
            for (int sz = -8; sz <= 8; sz++)
                for (int sy = 0; sy < 8; sy++) {
                    total++;
                    double cx = sx * 16 + 8 - cam[0], cy = sy * 16 + 8 - cam[1], cz = sz * 16 + 8 - cam[2];
                    for (int k = 0; k < 4; k++) {
                        ShadowMath.fit(c, cam, dir(180, 0), TAN_X, TAN_Y, 1, k == 0 ? 2 : sp[k - 1], sp[k], light, 2048);
                        if (ShadowMath.touches(c.viewProj, cx, cy, cz, 8, 8, 8)) counts[k]++;
                    }
                }
        // noon: the light box is a vertical column of radius r: sections whose xz footprint meets the circle's square
        check("per-cascade cull counts on an RD 8 grid at noon " + java.util.Arrays.toString(counts) + " of " + total
                        + ": growing with the cascade, cascade 0 at most 4x4 columns",
                counts[0] > 0 && counts[0] <= 8 * 16 && counts[0] < counts[1] && counts[1] < counts[2] && counts[2] <= counts[3] && counts[3] <= total);
    }

    // ------------------------------------------------------------------------------------------------ formats / settings

    static void formats() {
        check("shadow format: D32F when offered", DepthFormats.pickShadow(f -> true) == VK_FORMAT_D32_SFLOAT);
        check("shadow format: X8_D24 without D32F", DepthFormats.pickShadow(f -> f != VK_FORMAT_D32_SFLOAT) == VK_FORMAT_X8_D24_UNORM_PACK32);
        check("shadow format: D16 as the last fallback", DepthFormats.pickShadow(f -> f == VK_FORMAT_D16_UNORM) == VK_FORMAT_D16_UNORM);
        check("shadow format: none -> 0 (shadows off, the tier keeps running)", DepthFormats.pickShadow(f -> false) == 0);
        check("shadow format never a stencil format (D24S8 main depth on NVIDIA/Intel is not reused)",
                java.util.Arrays.stream(DepthFormats.SHADOW_ORDER).noneMatch(f -> f == VK_FORMAT_D24_UNORM_S8_UINT || f == VK_FORMAT_D32_SFLOAT_S8_UINT));
    }

    static void settings() {
        check("quality parse: default MEDIUM, case-insensitive",
                ShadowSettings.Quality.parse(null) == ShadowSettings.Quality.MEDIUM && ShadowSettings.Quality.parse("high") == ShadowSettings.Quality.HIGH
                        && ShadowSettings.Quality.parse("junk") == ShadowSettings.Quality.MEDIUM);
        check("distance clamps and steps (10 -> 64, 999 -> 256, 140 -> 128)",
                ShadowSettings.distance(10) == 64 && ShadowSettings.distance(999) == 256 && ShadowSettings.distance(140) == 128);
        check("cascade 3 reaches Distant Terrain (512) with LODs on", ShadowSettings.lastFar(128, true, 192) == 512);
        check("MEDIUM D32F cascades = 64 MiB", ShadowSettings.bytes(ShadowSettings.Quality.MEDIUM, 4) == 64L << 20);
        check("only HIGH runs PCSS", ShadowSettings.Quality.HIGH.pcss && !ShadowSettings.Quality.MEDIUM.pcss);
    }
}
