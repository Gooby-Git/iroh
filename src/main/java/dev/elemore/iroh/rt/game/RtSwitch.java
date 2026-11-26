package dev.elemore.iroh.rt.game;

import dev.elemore.iroh.rt.RtSettings;
import dev.elemore.iroh.tier.RenderTier;

/**
 * P5-2: THE one guard of the RT game adapter. Every hook Iroh's renderer calls for RT starts with a read of {@link #ON}
 * (a static volatile boolean) and returns at once when it is false, so with RT off nothing below runs, allocates or
 * registers (integrationInertTest pins each call site and each hook's first statement; RtSeamTest proves it offline).
 * <p>
 * Decision order (no game state, so it can run before the Vulkan device exists):
 * {@link #requestedAtLaunch} = dev gate {@code -Diroh.rt=true} AND look RAY_TRACED (system property {@code iroh.rt.look}
 * or iroh.json {@code renderTier}, see {@link #configTier}); the device hook then enables the RT features only if requested
 * AND the device has them; {@link #ON} becomes true only after the device was created with them and no RT step failed.
 * A failure anywhere calls {@link #fallBack}: ON false, one log line (fault seam {@code -Diroh.test.failInit=rt}), raster.
 */
public final class RtSwitch {
    private RtSwitch() {}

    /** RT is running this session. Read first in every hook. */
    public static volatile boolean ON;
    /** iroh.json {@code renderTier} (set by IrohOptions.load before device creation; null = not set). */
    public static volatile String configTier;
    /** The settings resolved at launch (null until {@link #requestedAtLaunch} ran). */
    private static volatile RtSettings launch;

    /**
     * INT-4: what this build does with RT when it runs (the Look row, the log and the self-check say it; the in-game RT
     * passes are not wired yet: only the adapter: device features, memory owner, BLAS queue, TLAS, lifecycle).
     */
    public static final String STAGE = "acceleration structures only in this build";

    public static RtSettings settings() {
        RtSettings s = launch;
        if (s == null) {
            java.util.Map<Object, Object> p = new java.util.HashMap<>(System.getProperties());
            // the launch properties (iroh.rt.tier, or the old dev flags iroh.rt.look/preset) win over iroh.json
            if (!p.containsKey("iroh.rt.tier") && !p.containsKey("iroh.rt.look") && configTier != null) p.put("iroh.rt.tier", configTier);
            launch = s = RtSettings.from(p);
        }
        return s;
    }

    /**
     * TIER-0 (was INT-4 setConfigLook): iroh.json's {@code renderTier} (IrohOptions.load, before device creation). Drops
     * the cached launch settings so an earlier caller (e.g. pack switches applied before the config was read) cannot
     * freeze the decision without it.
     */
    public static void setConfigTier(String tier) {
        configTier = tier;
        launch = null;
    }

    /**
     * INT-4 (MainPassArbiter rule 8): the configured tier is LOW..CRAZY (launch property, else iroh.json), with or
     * without the dev gate or the hardware. Then the shader pack path stays off: the tier picks one.
     */
    public static boolean lookRayTraced() {
        RenderTier now = tierNow;
        return (now != null ? now : settings().tier()).rt();
    }

    /** the tier row's choice once it was changed in this session (null = the launch tier) */
    private static volatile RenderTier tierNow;

    /** INT-4: the tier row changed at runtime (RtFrameHooks.applyLook): rule 8 follows the row from now on */
    static void lookChanged(boolean rt) {
        RenderTier t = tierNow != null ? tierNow : settings().tier();
        if (rt != t.rt()) tierNow = rt ? RenderTier.LOW : RenderTier.OFF; // direct callers (tests) of applyLook(boolean)
    }

    /** TIER-0: the tier row changed at runtime (TierSwitch): the session's tier, read by RT passes and rule 8. */
    public static void tierChanged(RenderTier t) {
        tierNow = t;
    }

    /** The tier in force this session: the row's choice, else the launch tier. */
    public static RenderTier tier() {
        RenderTier now = tierNow;
        return now != null ? now : settings().tier();
    }

    /** Before device creation: may RT features be requested? (dev gate + look; capabilities are checked by the device hook) */
    public static boolean requestedAtLaunch() {
        RtSettings s = settings();
        return s.devGate() && s.tier().rt();
    }

    /** Any RT failure: RT off for the session, one line, the frame continues on raster. Returns the logged line. */
    public static String fallBack(String step, Throwable t) {
        ON = false;
        return RtFailures.record(step, t);
    }

    /** Tests only. */
    public static void resetForTest() {
        tierNow = null;
        ON = false;
        configTier = null;
        launch = null;
    }
}
