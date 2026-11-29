package dev.elemore.iroh.shaderpack.runtime;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Startup-only pack decisions (P3-6). FULL mode needs the 36-byte section vertex format from the first section
 * meshed, so it is read ONCE from the JVM properties ({@code -Diroh.pack.enabled=true -Diroh.pack.mode=full});
 * IrohDebug answers "restart" for a runtime change. Without both properties nothing here changes anything: the
 * format stays the 16-byte compressed one and the mesher never touches the pack classes.
 */
public final class PackStartup {

    /**
     * INT-4 (MainPassArbiter rule 8): not with the Look RAY_TRACED: RT reads the 16-byte terrain arena in place as its
     * BLAS input, and the pack path stays off then anyway.
     */
    public static final boolean FULL = decideFull(System.getProperty(PackSwitches.ENABLED), System.getProperty(PackSwitches.MODE),
            configWantsPack(), rayTracedLook());

    /**
     * IRIS-1: FULL is how Iris runs a pack (the pack's own shadow and gbuffers programs draw the world); post mode (the
     * pack's deferred/composite/final over Iroh's raster picture) leaves Complementary with "barely any effects": no
     * terrain lighting, no shadows, no materials. So a pack chosen in Iroh's options (iroh.json at level GLSL) starts
     * FULL. {@code -Diroh.pack.mode=post} keeps the old post-only path; {@code -Diroh.pack.enabled=true} without a mode
     * stays post as before (debug launches). A pack switched on later in the session runs post until a restart.
     */
    public static boolean decideFull(String enabledProp, String modeProp, boolean configPack, boolean rayTraced) {
        if (rayTraced)
            return false;
        if ("post".equals(modeProp))
            return false;
        if (isOn(enabledProp))
            return "full".equals(modeProp);
        return configPack && (modeProp == null || "full".equals(modeProp));
    }

    /** IRIS-1: post mode's flat-material clears describe Navidson's colortex4/6 only */
    public static boolean navidsonLayout(String packName) {
        return packName != null && packName.toLowerCase(java.util.Locale.ROOT).startsWith("navidson");
    }

    private static boolean rayTracedLook() {
        try {
            return dev.elemore.iroh.rt.game.RtSwitch.lookRayTraced();
        } catch (Throwable t) { // offline tools: no game config
            return false;
        }
    }

    private static boolean configWantsPack() {
        try {
            return dev.elemore.iroh.shaderpack.ui.PackSelection.startupWantedFromGame();
        } catch (Throwable t) {
            return false;
        }
    }

    private PackStartup() {}

    static boolean isOn(String v) {
        return "true".equals(v) || "on".equals(v) || "1".equals(v);
    }

    /**
     * mc_Entity.x per block for the mesher: filled when the pack has loaded (PackRuntimeImpl), -1 before that
     * (sections meshed before the load are rebuilt once the ids exist). Keyed by registry id string.
     */
    public static volatile Map<String, Integer> blockIds = Map.of();
    private static final Map<Object, Integer> CACHE = new ConcurrentHashMap<>();
    private static volatile Map<String, Integer> cacheFor = Map.of();

    /** block id for a Block object (cached; {@code name} supplies the registry id on a miss) */
    public static int blockId(Object block, java.util.function.Supplier<String> name) {
        Map<String, Integer> ids = blockIds;
        if (ids.isEmpty())
            return -1;
        if (cacheFor != ids) {
            CACHE.clear();
            cacheFor = ids;
        }
        Integer v = CACHE.get(block);
        if (v == null) {
            v = ids.getOrDefault(name.get(), -1);
            CACHE.put(block, v);
        }
        return v;
    }
}
