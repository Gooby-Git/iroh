package dev.elemore.iroh.boot;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/**
 * Fabric preLaunch: runs before Minecraft's classes load, so before LWJGL's {@code MemoryStack} class initialises
 * (it reads {@code Configuration.STACK_SIZE} once into a static final).
 */
public final class IrohPreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        // integration/lod: fabric.mod.json is environment "*" (the LOD server side); LWJGL is a client library
        if (net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType() != net.fabricmc.api.EnvType.CLIENT) return;
        StackSize.ensure();
    }
}
