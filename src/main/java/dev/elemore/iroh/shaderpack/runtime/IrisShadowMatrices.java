// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/shadows/
//   ShadowMatrices.java (createOrthoMatrix, createBaselineModelViewMatrix, snapModelViewToGrid), shadows/ShadowRenderer.java
//   (getShadowAngle), uniforms/CelestialUniforms.java (isDay), shaderpack/properties/PackShadowDirectives.java (defaults:
//   distance 160, near -100.05, far 156).
// Modified by Iroh contributors (IRIS-2, 2026-11-29): PoseStack/JOML replaced by column-major double[16] (Mat); float
// arithmetic kept where Iris uses floats (the grid snap uses Java float % as Iris, so negative coordinates snap the same).
package dev.elemore.iroh.shaderpack.runtime;

/** Iris' shadow camera: model-view (sun angle, sunPathRotation, grid snap) and orthographic projection. */
public final class IrisShadowMatrices {
    private IrisShadowMatrices() {}

    public static final double DEFAULT_DISTANCE = 160.0, NEAR = -100.05f, FAR = 156.0f;

    /** Iris CelestialUniforms.isDay: sunAngle <= 0.5 */
    public static boolean isDay(double sunAngle) {
        return sunAngle <= 0.5;
    }

    /** Iris shadowAngle: the sun angle, minus 0.5 at night (the moon casts) */
    public static double shadowAngle(double sunAngle) {
        return isDay(sunAngle) ? sunAngle : sunAngle - 0.5;
    }

    /**
     * Rx(90) * Rz(-skyAngle * 360) * Rx(sunPathRotation) * T(snap), applied to camera-relative positions.
     * skyAngle = shadowAngle + 0.75 below 0.25, else shadowAngle - 0.25 (Iris createBaselineModelViewMatrix).
     */
    public static double[] modelView(double shadowAngle, double sunPathRotationDeg, double interval, double camX, double camY, double camZ) {
        float a = (float) shadowAngle;
        float skyAngle = a < 0.25f ? a + 0.75f : a - 0.25f;
        double[] m = rotX(90.0);
        m = Mat.mul(m, rotZ(skyAngle * -360.0f));
        m = Mat.mul(m, rotX((float) sunPathRotationDeg));
        float iv = (float) interval;
        if (Math.abs(iv) != 0.0f) {
            float ox = (float) camX % iv, oy = (float) camY % iv, oz = (float) camZ % iv;
            float half = iv / 2.0f;
            m = Mat.mul(m, Mat.translate(ox - half, oy - half, oz - half));
        }
        return m;
    }

    /** JOML setOrthoSymmetric(2h, 2h, near, far) (GL clip depth -1..1) */
    public static double[] ortho(double halfPlane, double near, double far) {
        float h = (float) halfPlane, n = (float) near, f = (float) far;
        double[] m = new double[16];
        m[0] = 2.0f / (h * 2);
        m[5] = 2.0f / (h * 2);
        m[10] = 2.0f / (n - f);
        m[14] = (f + n) / (n - f);
        m[15] = 1;
        return m;
    }

    private static double[] rotX(double deg) {
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        return new double[]{1, 0, 0, 0, 0, c, s, 0, 0, -s, c, 0, 0, 0, 0, 1};
    }

    private static double[] rotZ(double deg) {
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        return new double[]{c, s, 0, 0, -s, c, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }
}
