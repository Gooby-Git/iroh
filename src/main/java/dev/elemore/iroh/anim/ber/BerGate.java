package dev.elemore.iroh.anim.ber;

import dev.elemore.iroh.anim.AnimCompat;
import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimRuntime;
import dev.elemore.iroh.config.IrohOptions;
import net.fabricmc.loader.api.FabricLoader;
import net.vulkanmod.config.Config;

/**
 * FWA-5: the gate and the shared state of the block-entity-renderer hooks. Each hook asks its feature first; off (setting,
 * master switch, stock fwa mod present, or enhancedblockentities drawing the entity itself, see {@link AnimCompat#ebeBypasses}) means the hook returns
 * the vanilla value untouched. Nothing here allocates per call.
 */
public final class BerGate {
    private BerGate() {}

    public static final String EBE_ID = "enhancedblockentities";

    private static boolean ebeChecked, ebeLoaded;
    private static String lastEase = "DEFAULT";
    private static AnimEasing parsed = AnimEasing.DEFAULT;

    /** Pure rule shared by the test. */
    public static boolean decide(boolean master, boolean feature, boolean fwaLoaded, boolean ebeLoaded, boolean ebeAffected) {
        return master && feature && !fwaLoaded && !(ebeLoaded && ebeAffected);
    }

    static boolean ebe() {
        if (!ebeChecked) {
            ebeChecked = true;
            try { ebeLoaded = FabricLoader.getInstance().isModLoaded(EBE_ID); } catch (Throwable t) { ebeLoaded = false; }
            if (ebeLoaded) IrohOptions.LOGGER.info("enhancedblockentities is installed: it draws shulker lids and bells from its own override, so Iroh's shulker and bell animations stay off; chest lids still ease (it reads them through ChestLidController) and the lectern book still animates.");
        }
        return ebeLoaded;
    }

    public static boolean chest() { Config c = IrohOptions.config(); return decide(c.animEnabled, c.animChest, AnimRuntime.fwaLoaded(), ebe(), AnimCompat.ebeBypasses(AnimKind.CHEST)); }
    public static boolean shulker() { Config c = IrohOptions.config(); return decide(c.animEnabled, c.animShulker, AnimRuntime.fwaLoaded(), ebe(), AnimCompat.ebeBypasses(AnimKind.SHULKER)); }
    public static boolean bell() { Config c = IrohOptions.config(); return decide(c.animEnabled, c.animBell, AnimRuntime.fwaLoaded(), ebe(), AnimCompat.ebeBypasses(AnimKind.BELL)); }
    public static boolean lectern() { Config c = IrohOptions.config(); return decide(c.animEnabled, c.animLectern, AnimRuntime.fwaLoaded(), ebe(), AnimCompat.ebeBypasses(AnimKind.LECTERN)); }

    public static int speed() { return IrohOptions.config().animSpeed; }

    public static AnimEasing easing() {
        String s = IrohOptions.config().animEasing;
        if (s != lastEase) {
            lastEase = s;
            try { parsed = AnimEasing.valueOf(s); } catch (RuntimeException x) { parsed = AnimEasing.DEFAULT; }
        }
        return parsed;
    }

    /** Gate-inclusive hooks: the mixins call only these; the vanilla argument comes back unchanged when the gate is off. */
    public static float chestOpenness(float original, boolean opening) {
        return chest() ? BerMath.chestOpenness(original, opening, easing()) : original;
    }

    public static float shulkerProgress(float progress, double timeTicks, int x, int y, int z) {
        if (!(progress >= 0.8f) || !shulker()) return progress;
        return progress - BerMath.shulkerBobPx(progress, timeTicks, BerMath.posPhase(x, y, z), speed()) / 8f;
    }

    public static float bellSin(float sin, float ticks) {
        return bell() ? sin * BerMath.bellEnvelope(ticks) : sin;
    }

    /** Head of the lectern render: sets {@link #lecternFlip2} (NaN = vanilla). */
    public static void lecternPrepare(long posKey, int page, double now) {
        lecternFlip2 = Float.NaN;
        if (!lectern()) return;
        float p = LecternPages.progress(posKey, page, now, speed());
        if (p >= 0f) lecternFlip2 = BerMath.flipArgForK(BerMath.flutterK(p));
    }

    public static void lecternClear() { lecternFlip2 = Float.NaN; }

    public static float lecternFlip(float vanilla) { return lecternFlip2 == lecternFlip2 ? lecternFlip2 : vanilla; }

    /** Render-thread scratch of the lectern hook: flip arguments chosen at the head of render, read by the setupAnim arg hooks. */
    static float lecternFlip2 = Float.NaN;
}
