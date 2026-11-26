package dev.elemore.iroh.tier;

/**
 * Hot swap between tiers. The ONLY side effects are the two runtime seams below: the shader pack path on/off
 * (the pack runtime's setEnabled) and Iroh's RT on/off (RtFrameHooks.applyLook). Nothing here touches the swapchain, the
 * chunk renderer or a resource reload, and the interface has no method that could (tierTest spies the seams and scans
 * this package's source for those names). Pack and RT are mutually exclusive (MainPassArbiter rule 8), so the leaving
 * side is switched off before the arriving side is switched on.
 */
public final class TierSwitch {
    private TierSwitch() {}

    public interface Seams {
        /** shader pack path on/off */
        void pack(boolean on);

        /** Iroh RT on/off for {@code tier}; returns null when applied now, else "restart"/"failed" (RtFrameHooks.applyLook). */
        String rt(boolean on, RenderTier tier);
    }

    /** @return null when the swap is fully applied now, else the note the options row shows (e.g. "restart") */
    public static String apply(RenderTier from, RenderTier to, Seams s) {
        if (from == to) return null;
        boolean wasPack = from == RenderTier.GLSL, wasRt = from.rt();
        boolean wantPack = to == RenderTier.GLSL, wantRt = to.rt();
        String note = null;
        if (wasRt && !wantRt) s.rt(false, to);
        if (wasPack && !wantPack) s.pack(false);
        if (wantPack && !wasPack) s.pack(true);
        if (wantRt) note = s.rt(true, to); // also on RT -> RT: the session sees the new tier through RtSwitch
        return note;
    }
}
