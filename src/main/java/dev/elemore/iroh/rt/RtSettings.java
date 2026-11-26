package dev.elemore.iroh.rt;

import dev.elemore.iroh.tier.RenderTier;
import dev.elemore.iroh.tier.TierGate;
import dev.elemore.iroh.tier.TierMigration;

import java.util.Map;

/**
 * RT settings: the render tier and a development gate. RT is ACTIVE only when the tier is LOW..CRAZY
 * ({@link RenderTier#rt}), the device supports it, and (until RT ships) a dev gate is set ({@code -Diroh.rt=true} or
 * {@code -Diroh.dev=true}). Everything else leaves the RT core inert: no device features requested, no listeners, no
 * allocations (RtSeamTest proves it).
 * TIER-0: the selection is the ONE {@code renderTier} setting (config/iroh.json key {@code renderTier}, property
 * {@code iroh.rt.tier}). {@link RtLook} and {@link RtPreset} are derived views ({@link #look()}, {@link #preset()}); the
 * old dev flags {@code iroh.rt.look} / {@code iroh.rt.preset} still work and map through TierMigration.
 */
public record RtSettings(RenderTier tier, boolean devGate) {
    public static final RtSettings DEFAULT = new RtSettings(RenderTier.OFF, false);

    /** RAY_TRACED for LOW..CRAZY, else NAVIDSON (the pack look); kept for the arbiter's vocabulary. */
    public RtLook look() {
        return tier.rt() ? RtLook.RAY_TRACED : RtLook.NAVIDSON;
    }

    /** The tuning table of the tier (CRAZY = the designed path-traced preset); MEDIUM when the tier is not RT. */
    public RtPreset preset() {
        return switch (tier) {
            case LOW -> RtPreset.LOW;
            case HIGH -> RtPreset.HIGH;
            case CRAZY -> RtPreset.PATH_TRACED;
            default -> RtPreset.MEDIUM;
        };
    }

    /**
     * From string properties (system properties or config): iroh.rt.tier; else the legacy dev flags iroh.rt.look
     * (RAY_TRACED) + iroh.rt.preset; gate = iroh.rt or iroh.dev. Bad values -> defaults.
     */
    public static RtSettings from(Map<?, ?> p) {
        RenderTier t = RenderTier.parse(str(p.get("iroh.rt.tier")));
        if (t == null) {
            Object l = p.get("iroh.rt.look");
            if (l != null && l.toString().trim().equalsIgnoreCase("RAY_TRACED"))
                t = TierMigration.preset(str(p.get("iroh.rt.preset")), new java.util.ArrayList<>());
        }
        boolean gate = "true".equals(String.valueOf(p.get("iroh.rt"))) || "true".equals(String.valueOf(p.get(TierGate.DEV_PROPERTY)));
        return new RtSettings(t == null ? RenderTier.OFF : t, gate);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    public boolean active(RtCapabilities caps) {
        return devGate && tier.rt() && caps != null && caps.supported();
    }
}
