// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.net.NetServer;
import dev.elemore.iroh.lod.seed.WorldgenBundle;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

/**
 * Plugs the seed card's server pieces into the server half through the VL-3 hooks: the structure pass and the biome grid
 * as {@link LodServer.Part}s, and the worldgen bundle and biome requests as {@link NetServer.SeedHooks}. One call, once.
 */
public final class SeedParts {
    private static boolean installed;

    private SeedParts() {}

    public static synchronized void install() {
        if (installed) return;
        installed = true;
        LodServer.addPart(new LodServer.Part() {
            @Override public void start(MinecraftServer server) {
                StructurePass.start();
                BiomeGrid.start();
            }

            @Override public void tick(MinecraftServer server, long tick) {
                StructurePass.tick(server, tick);
                BiomeGrid.tick(tick);
            }

            @Override public void stop() {
                StructurePass.stop();
                BiomeGrid.stop();
            }
        });
        NetServer.setSeedHooks(new NetServer.SeedHooks() {
            @Override public byte[] bundle(ServerLevel level) {
                return WorldgenBundle.build(level);
            }

            @Override public List<byte[]> sealAndSplit(byte[] plain, int partBytes) {
                return WorldgenBundle.split(WorldgenBundle.seal(plain), partBytes);
            }

            @Override public void biomeRequest(ServerLevel level, ServerPlayer player, String dim, long[] regions) {
                if (LodServer.running()) BiomeGrid.of(level).request(player, dim, regions);
            }
        });
    }
}
