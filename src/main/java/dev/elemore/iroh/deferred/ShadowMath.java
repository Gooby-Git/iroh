package dev.elemore.iroh.deferred;

/**
 * NR-2: cascaded sun shadow maths, Minecraft-free (shadowTest checks it on the CPU, the game and shadowReplay run the same
 * code). Conventions: positions are CAMERA-RELATIVE world (what terrain.vsh and the G-buffer reconstruction use), the
 * light vector points TOWARD the sun or moon, matrices are column-major float[16] (GLSL / JOML), shadow clip depth is
 * standard Vulkan 0..1 (0 = nearest to the light; LESS test; no reverse-Z, DECISIONS).
 * <p>
 * Fit (stable CSM): each cascade is the bounding sphere of its view-frustum slice, so its size does not change when the
 * camera turns; the sphere centre is snapped to whole shadow texels in ABSOLUTE world coordinates of the light basis, so
 * the texel grid stays fixed in the world while the camera moves (no edge shimmer). The light basis depends on the light
 * direction only; the direction itself is quantised ({@link #SUN_STEP_DEG}) so the slow sun path does not crawl edges.
 * Framewarp (RT-TIERS section 5, F 5.1): {@code overscan} widens the frustum the slices are fitted to.
 */
public final class ShadowMath {
    private ShadowMath() {}

    public static final int CASCADES = 4;
    /** sun / moon direction step: one shadow update per degree of sky (about 3.3 s of game time) */
    public static final double SUN_STEP_DEG = 1.0;
    /** blocks the light-space box extends toward the light beyond the sphere, so casters above the slice still cast */
    public static final double CASTER_EXTENSION = 192.0;
    /** split blend between the logarithmic and the uniform scheme (practical split) */
    public static final double SPLIT_LAMBDA = 0.8;
    /** near end of cascade 0 (blocks) */
    public static final double FIRST_NEAR = 2.0;

    // ------------------------------------------------------------------------------------------------ light direction

    /**
     * Vanilla's sun at day fraction {@code timeOfDay} (LevelRenderer.renderSky: Ry(-90) Rx(a), sun at +Y): (-sin a, cos a, 0),
     * a = 2 pi t; the moon is opposite. Returns the light that casts: the sun while it is above the horizon, else the moon.
     * The angle is quantised to {@code stepDeg} first. out = {x, y, z} toward the light; returns true for the sun.
     */
    public static boolean lightDir(double timeOfDay, double stepDeg, double[] out) {
        double deg = timeOfDay * 360.0;
        if (stepDeg > 0) deg = Math.floor(deg / stepDeg + 0.5) * stepDeg;
        double a = Math.toRadians(deg);
        double x = -Math.sin(a), y = Math.cos(a);
        boolean sun = y >= 0;
        out[0] = sun ? x : -x;
        out[1] = sun ? y : -y;
        out[2] = 0;
        return sun;
    }

    /**
     * Share of the sky light that the shadow removes (0 = no shadows): {@code share} (sun or moon) faded in over the first
     * {@code 0.12} of elevation (low light: long shadows, weak and grazing) and cut by rain / thunder (overcast).
     */
    public static float strength(double lightY, float share, float rain, float thunder) {
        double h = Math.max(0, Math.min(1, lightY / 0.12));
        double fade = h * h * (3 - 2 * h);
        double overcast = 1 - 0.8 * Math.max(rain, 0.9 * thunder);
        return (float) Math.max(0, share * fade * overcast);
    }

    /** Orthonormal light basis: right, up, fwd (fwd = direction the light travels = -light). Depends on the light only. */
    public static void basis(double[] light, double[] right, double[] up, double[] fwd) {
        fwd[0] = -light[0];
        fwd[1] = -light[1];
        fwd[2] = -light[2];
        // the sun turns around the Z axis: +Z is never parallel to it; anything else falls back to +X
        double hx = 0, hy = 0, hz = 1;
        if (Math.abs(light[2]) > 0.99) {
            hx = 1;
            hz = 0;
        }
        // right = normalize(hint x fwd), up = fwd x right
        double rx = hy * fwd[2] - hz * fwd[1], ry = hz * fwd[0] - hx * fwd[2], rz = hx * fwd[1] - hy * fwd[0];
        double rl = Math.sqrt(rx * rx + ry * ry + rz * rz);
        right[0] = rx / rl;
        right[1] = ry / rl;
        right[2] = rz / rl;
        up[0] = fwd[1] * right[2] - fwd[2] * right[1];
        up[1] = fwd[2] * right[0] - fwd[0] * right[2];
        up[2] = fwd[0] * right[1] - fwd[1] * right[0];
    }

    // ------------------------------------------------------------------------------------------------ splits / spheres

    /**
     * Far distance of each cascade along the view axis: cascades 0..2 split [{@link #FIRST_NEAR}, {@code nearFar}] by the
     * practical scheme, cascade 3 ends at {@code lastFar} (>= nearFar: the Distant Terrain cascade).
     */
    public static void splits(double nearFar, double lastFar, float[] out) {
        double n = FIRST_NEAR, f = Math.max(nearFar, n * 4);
        for (int i = 1; i <= 3; i++) {
            double log = n * Math.pow(f / n, i / 3.0), uni = n + (f - n) * i / 3.0;
            out[i - 1] = (float) (SPLIT_LAMBDA * log + (1 - SPLIT_LAMBDA) * uni);
        }
        out[2] = (float) f;
        out[3] = (float) Math.max(lastFar, f * 1.5);
    }

    /**
     * Smallest sphere holding the view-frustum slice [n, f] (tanX, tanY = half-extent slopes): {centre distance on the
     * view axis, radius}. Rotation-invariant by construction: only n, f and the slopes enter.
     */
    public static double[] sliceSphere(double n, double f, double tanX, double tanY) {
        double k2 = tanX * tanX + tanY * tanY;
        double zc = Math.min(f, 0.5 * (n + f) * (1 + k2));
        double rFar = Math.sqrt((f - zc) * (f - zc) + f * f * k2), rNear = Math.sqrt((zc - n) * (zc - n) + n * n * k2);
        return new double[]{zc, Math.max(rFar, rNear)};
    }

    /** shadowTest negative control only: false fits without texel snapping (must fail the stability check) */
    static boolean SNAP = true;

    /** One fitted cascade (reused objects: no allocation per frame). */
    public static final class Cascade {
        /** camera-relative world -> shadow clip (x, y in -1..1, z in 0..1) */
        public final float[] viewProj = new float[16];
        public double radius, texelWorld, depthRange, near, far;
        /** snapped sphere centre, camera-relative */
        public final double[] center = new double[3];
    }

    /**
     * Fits {@code out} to the slice [n, f] of the camera frustum. cam = absolute camera position (texel snapping),
     * viewFwd = unit view direction, tanX / tanY = the projection's half-extent slopes (times {@code overscan}).
     */
    public static void fit(Cascade out, double[] cam, double[] viewFwd, double tanX, double tanY, double overscan, double n, double f,
                           double[] light, int res) {
        double[] s = sliceSphere(n, f, tanX * overscan, tanY * overscan);
        // whole 1/16 blocks: radius (and so the texel size) does not jitter with float noise in the slopes
        double r = Math.ceil(s[1] * 16.0) / 16.0;
        double[] right = new double[3], up = new double[3], fwd = new double[3];
        basis(light, right, up, fwd);
        double cx = viewFwd[0] * s[0], cy = viewFwd[1] * s[0], cz = viewFwd[2] * s[0];
        double texel = 2 * r / res;
        double u = (cam[0] + cx) * right[0] + (cam[1] + cy) * right[1] + (cam[2] + cz) * right[2];
        double v = (cam[0] + cx) * up[0] + (cam[1] + cy) * up[1] + (cam[2] + cz) * up[2];
        double du = SNAP ? Math.floor(u / texel) * texel - u : 0, dv = SNAP ? Math.floor(v / texel) * texel - v : 0;
        cx += right[0] * du + up[0] * dv;
        cy += right[1] * du + up[1] * dv;
        cz += right[2] * du + up[2] * dv;
        double range = 2 * r + CASTER_EXTENSION;
        double d0 = cx * fwd[0] + cy * fwd[1] + cz * fwd[2] - r - CASTER_EXTENSION;
        double cr = cx * right[0] + cy * right[1] + cz * right[2], cu = cx * up[0] + cy * up[1] + cz * up[2];
        float[] m = out.viewProj;
        // rows: x = (p.right - cr) / r, y = (p.up - cu) / r, z = (p.fwd - d0) / range
        m[0] = (float) (right[0] / r);
        m[4] = (float) (right[1] / r);
        m[8] = (float) (right[2] / r);
        m[12] = (float) (-cr / r);
        m[1] = (float) (up[0] / r);
        m[5] = (float) (up[1] / r);
        m[9] = (float) (up[2] / r);
        m[13] = (float) (-cu / r);
        m[2] = (float) (fwd[0] / range);
        m[6] = (float) (fwd[1] / range);
        m[10] = (float) (fwd[2] / range);
        m[14] = (float) (-d0 / range);
        m[3] = m[7] = m[11] = 0;
        m[15] = 1;
        out.radius = r;
        out.texelWorld = texel;
        out.depthRange = range;
        out.near = n;
        out.far = f;
        out.center[0] = cx;
        out.center[1] = cy;
        out.center[2] = cz;
    }

    /** {x, y, z} of camera-relative p in a cascade's clip space */
    public static double[] project(float[] m, double x, double y, double z, double[] out) {
        out[0] = m[0] * x + m[4] * y + m[8] * z + m[12];
        out[1] = m[1] * x + m[5] * y + m[9] * z + m[13];
        out[2] = m[2] * x + m[6] * y + m[10] * z + m[14];
        return out;
    }

    // ------------------------------------------------------------------------------------------------ culling

    /**
     * Conservative box test for casters: does the axis box (camera-relative centre, half extents) touch the cascade's
     * light-space box (x, y in -1..1, z in 0..1)? Interval arithmetic on the three clip rows (exact for an ortho box).
     */
    public static boolean touches(float[] m, double cx, double cy, double cz, double hx, double hy, double hz) {
        for (int row = 0; row < 3; row++) {
            double c = m[row] * cx + m[4 + row] * cy + m[8 + row] * cz + m[12 + row];
            double e = Math.abs(m[row]) * hx + Math.abs(m[4 + row]) * hy + Math.abs(m[8 + row]) * hz;
            double lo = row == 2 ? 0 : -1;
            if (c + e < lo || c - e > 1) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------------ bias

    /** raster slope-scaled depth bias (vkCmdSetDepthBias slope factor, in depth units per depth slope) */
    public static final float RASTER_SLOPE_BIAS = 1.5f;
    /** receiver constant bias, in shadow texels of world distance along the light */
    public static final double RECEIVER_BIAS_TEXELS = 0.75;
    /** receiver normal offset: base and per unit of tan(angle to the light), in shadow texels; tan clamped */
    public static final double NORMAL_OFFSET_BASE = 1.0, NORMAL_OFFSET_SLOPE = 1.0, NORMAL_OFFSET_TAN_MAX = 4.0;

    /** world distance the receiver point moves along its normal before the lookup */
    public static double normalOffset(double texelWorld, double nDotL) {
        double c = Math.max(1e-3, Math.min(1, Math.abs(nDotL)));
        double tan = Math.min(NORMAL_OFFSET_TAN_MAX, Math.sqrt(1 - c * c) / c);
        return texelWorld * (NORMAL_OFFSET_BASE + NORMAL_OFFSET_SLOPE * tan);
    }

    /** receiver depth bias in clip depth units */
    public static double receiverBias(double texelWorld, double depthRange) {
        return RECEIVER_BIAS_TEXELS * texelWorld / depthRange;
    }
}
