package dev.elemore.iroh.anim.pose;

/**
 * FWA-2: a rigid transform in block-local coordinates (0..1 per axis, y up): rotate by {@code degrees} about the unit axis
 * (kx,ky,kz) through the pivot (right-handed), then translate by (tx,ty,tz). Applied to the model of the state that is
 * drawn (the "default" state of each kind); the renderer (FWA-3) bakes it into the quads.
 */
public record AnimPose(double px, double py, double pz, double kx, double ky, double kz, double degrees,
                       double tx, double ty, double tz) {
    public static final AnimPose IDENTITY = new AnimPose(0, 0, 0, 0, 1, 0, 0, 0, 0, 0);

    public static AnimPose rotation(double[] pivot, double[] axis, double degrees) {
        return new AnimPose(pivot[0], pivot[1], pivot[2], axis[0], axis[1], axis[2], degrees, 0, 0, 0);
    }

    public static AnimPose translation(double x, double y, double z) {
        return new AnimPose(0, 0, 0, 0, 1, 0, 0, x, y, z);
    }

    /** Transforms (x,y,z) into out[0..2]. */
    public void apply(double x, double y, double z, double[] out) {
        double vx = x - px, vy = y - py, vz = z - pz;
        double r = Math.toRadians(degrees), c = Math.cos(r), s = Math.sin(r);
        double d = kx * vx + ky * vy + kz * vz;
        // Rodrigues: v c + (k x v) s + k (k.v)(1 - c)
        double cx = ky * vz - kz * vy, cy = kz * vx - kx * vz, cz = kx * vy - ky * vx;
        out[0] = vx * c + cx * s + kx * d * (1 - c) + px + tx;
        out[1] = vy * c + cy * s + ky * d * (1 - c) + py + ty;
        out[2] = vz * c + cz * s + kz * d * (1 - c) + pz + tz;
    }
}
