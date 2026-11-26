package dev.elemore.iroh.tier;

/**
 * Which tiers can be picked right now (hardware first, then the ladder). Pure: the caller passes what the device offers.
 * <ul>
 * <li>LOW..CRAZY need ray query + acceleration structures; without them they are disabled with {@link #NEEDS_RT}.</li>
 * <li>NO_RT needs only Vulkan 1.2, which every Iroh device has: never hardware-gated.</li>
 * <li>A tier whose rung has not landed ({@link RenderTier#implemented}) is "in development" and selectable only with
 *   {@code -Diroh.dev=true}.</li>
 * </ul>
 */
public final class TierGate {
    private TierGate() {}

    public static final String NEEDS_RT = "Needs a GPU with Vulkan ray query and acceleration structures";
    public static final String IN_DEVELOPMENT = "In development: not available yet";
    public static final String DEV_PROPERTY = "iroh.dev";

    /** {@code -Diroh.dev=true}. */
    public static boolean devMode() {
        return Boolean.getBoolean(DEV_PROPERTY);
    }

    /** null = selectable, else the English reason shown as the tooltip of the greyed choice. */
    public static String reason(RenderTier t, boolean rayQuerySupported, boolean dev) {
        if (t.needsRayQuery && !rayQuerySupported) return NEEDS_RT;
        if (!t.implemented && !dev) return IN_DEVELOPMENT;
        return null;
    }

    public static boolean selectable(RenderTier t, boolean rayQuerySupported, boolean dev) {
        return reason(t, rayQuerySupported, dev) == null;
    }
}
