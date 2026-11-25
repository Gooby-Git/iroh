// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Iroh's common ("main") entrypoint: the Distant Terrain server half. The jar is {@code environment "*"} so a dedicated
 * server can run it, which means this class and everything it reaches must never touch a client, GLFW, Vulkan or
 * {@code net.vulkanmod} class (the headless boot check {@code lodServerBootTest} proves it). It only hooks Fabric API's
 * lifecycle, networking and command events; whether the half actually runs is decided when a server starts
 * ({@link LodServer}). Never throws: a missing Fabric API module means the half stays off with one log line.
 */
public final class LodMain implements ModInitializer {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final String[] NEEDS = {"fabric-lifecycle-events-v1", "fabric-networking-api-v1", "fabric-command-api-v2"};

    @Override
    public void onInitialize() {
        try {
            for (String m : NEEDS) {
                if (!FabricLoader.getInstance().isModLoaded(m)) {
                    LOG.warn("Distant Terrain server half: off (Fabric API module {} is missing; install Fabric API)", m);
                    return;
                }
            }
            SeedParts.install();
            LodServer.register();
            net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> LodCommand.register(dispatcher));
        } catch (Throwable t) {
            LOG.warn("Distant Terrain server half: off (setup failed: {})", t.toString());
        }
    }
}
