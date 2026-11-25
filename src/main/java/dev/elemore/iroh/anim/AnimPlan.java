package dev.elemore.iroh.anim;

/**
 * FWA-1: what the decider asks the renderer to do for one block-state change. ONE_SHOT: animate {@code from} to {@code to}
 * over {@link #durationTicks}. PERMANENT_START / PERMANENT_STOP: the block joins / leaves the permanent layer.
 */
public record AnimPlan(Type type, AnimKind kind, AnimState from, AnimState to, double durationTicks) {
    public enum Type { ONE_SHOT, PERMANENT_START, PERMANENT_STOP }
}
