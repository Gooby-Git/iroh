package dev.elemore.iroh.anim.pose;

/** FWA-2: horizontal facing with Minecraft's axes (north = -z, east = +x), kept free of game classes for the pose tests. */
public enum Facing {
    NORTH(0, -1), EAST(1, 0), SOUTH(0, 1), WEST(-1, 0);

    public final int dx, dz;

    Facing(int dx, int dz) { this.dx = dx; this.dz = dz; }

    /** Viewed from above: north -> east -> south -> west. */
    public Facing clockwise() { return values()[(ordinal() + 1) & 3]; }

    public Facing counterClockwise() { return values()[(ordinal() + 3) & 3]; }

    public Facing opposite() { return values()[(ordinal() + 2) & 3]; }

    public boolean axisZ() { return dx == 0; }
}
