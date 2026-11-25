// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.net.LodPackets;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongFunction;

/**
 * The places worth keeping sharp in the distance: the server config's own list plus whatever providers are registered
 * (the public LodApi, a later card, hands this to owner mods; Iroh itself reads no other mod's files). A provider is
 * asked for the Overworld's landmarks given the world seed and may be called often; it must be cheap.
 */
public final class Landmarks {
    private static final CopyOnWriteArrayList<LongFunction<List<LodServerConfig.Landmark>>> PROVIDERS = new CopyOnWriteArrayList<>();

    private Landmarks() {}

    public static void addProvider(LongFunction<List<LodServerConfig.Landmark>> provider) {
        PROVIDERS.add(provider);
    }

    public static void removeProvider(LongFunction<List<LodServerConfig.Landmark>> provider) {
        PROVIDERS.remove(provider);
    }

    public static List<LodPackets.Landmark> overworld(long seed) {
        List<LodPackets.Landmark> out = new ArrayList<>();
        for (LodServerConfig.Landmark l : LodServerConfig.landmarks()) out.add(new LodPackets.Landmark(l.name(), l.x(), l.z(), l.radius()));
        for (var p : PROVIDERS) {
            try {
                for (LodServerConfig.Landmark l : p.apply(seed))
                    if (l.radius() > 0) out.add(new LodPackets.Landmark(l.name(), l.x(), l.z(), Math.min(l.radius(), 1024)));
            } catch (RuntimeException e) {
                // a bad provider must not take streaming down
            }
        }
        return out.size() > 256 ? out.subList(0, 256) : out;
    }
}
