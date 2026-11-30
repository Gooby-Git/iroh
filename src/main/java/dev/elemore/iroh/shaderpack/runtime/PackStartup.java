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
     * mc_Entity.x per block STATE for the mesher: the pack's id maps once the pack has loaded (PackRuntimeImpl), null
     * before that (sections meshed before the load carry -1 and are rebuilt once the ids exist). IRIS-4b: keyed by
     * block state with Iris' property filters (PackIdMaps.block(name, prop)); was by registry name only.
     */
    public static volatile PackIdMaps blockIds;
    private static final Map<Object, Integer> CACHE = new ConcurrentHashMap<>();
    private static volatile PackIdMaps cacheFor;

    /**
     * block id for a block state object (cached per state; {@code name} supplies the registry id and {@code prop} a
     * property's value by name, null when the block has none, on a miss). MC-side callers use PackBlockStates.id.
     */
    public static int blockId(Object state, java.util.function.Supplier<String> name,
                              java.util.function.Function<String, String> prop) {
        PackIdMaps ids = blockIds;
        if (ids == null)
            return -1;
        if (cacheFor != ids) {
            CACHE.clear();
            cacheFor = ids;
        }
        Integer v = CACHE.get(state);
        if (v == null) {
            v = ids.block(name.get(), prop);
            CACHE.put(state, v);
        }
        return v;
    }
}
