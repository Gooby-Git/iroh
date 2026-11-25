package dev.elemore.iroh.anim;

import dev.elemore.iroh.config.IrohOptions;
import net.fabricmc.loader.api.FabricLoader;

/**
 * FWA-1: switchboard of the animation layer. Animations run only when the master switch is on, a renderer exists (FWA-3
 * sets {@link #setRendererPresent}) and the original Fancy World Animations mod (id {@code fwa}) is not loaded (two copies
 * would draw every animated block twice). Until FWA-3 no renderer exists, so every hook returns at its first line and the
 * game behaves exactly as without this package.
 */
public final class AnimRuntime {
    private AnimRuntime() {}

    private static volatile boolean rendererPresent;
    private static volatile boolean coexistenceLogged;

    public static void setRendererPresent(boolean present) { rendererPresent = present; }

    /** Pure rule, shared by the test. */
    public static boolean decideActive(boolean masterSwitch, boolean renderer, boolean fwaModLoaded) {
        return masterSwitch && renderer && !fwaModLoaded;
    }

    /** First call per session logs why the layer is off when the stock mod is present. */
    public static boolean fwaLoaded() {
        boolean loaded;
        try {
            loaded = FabricLoader.getInstance().isModLoaded("fwa");
        } catch (Throwable t) {
            return false; // no loader (headless test)
        }
        if (loaded && !coexistenceLogged) {
            coexistenceLogged = true;
            IrohOptions.LOGGER.warn("Fancy World Animations (mod id fwa) is installed: Iroh's own block animations stay off so blocks are not drawn twice. Remove the mod to use Iroh's.");
        }
        return loaded;
    }

    /** The one check every hook makes first. */
    public static boolean active() {
        return rendererPresent && decideActive(IrohOptions.config().animEnabled, rendererPresent, fwaLoaded());
    }
}
