// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.api;

import dev.elemore.iroh.lod.server.LodServerConfig;
import dev.elemore.iroh.lod.server.Landmarks;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

/**
 * Distant Terrain's public API for owner mods (VL-11). A mod that knows where its big structures stand registers a
 * landmark provider; Distant Terrain keeps those squares sharp in the distance. Iroh reads no other mod's files.
 * Static methods only; a mod links to this by MethodHandles so it works with Iroh absent.
 */
public final class IrohLods {
    private IrohLods() {}

    /** A square to keep sharp: centre block x/z and half-size in blocks (clamped to 1024; radius <= 0 is ignored). */
    public record Landmark(String name, int x, int z, int radius) {}

    /**
     * Registers a provider asked for the Overworld's landmarks given the world seed. It may be called often and from a
     * server thread: keep it cheap and never block. An exception from it is swallowed (streaming must not break).
     * Returns the handle to pass to {@link #removeLandmarkProvider}.
     */
    public static LongFunction<List<Landmark>> addLandmarkProvider(LongFunction<List<Landmark>> provider) {
        LongFunction<List<LodServerConfig.Landmark>> inner = seed -> {
            List<LodServerConfig.Landmark> out = new ArrayList<>();
            List<Landmark> got = provider.apply(seed);
            if (got != null) for (Landmark l : got) if (l != null) out.add(new LodServerConfig.Landmark(l.name(), l.x(), l.z(), l.radius()));
            return out;
        };
        synchronized (WRAPPED) { WRAPPED.put(provider, inner); }
        Landmarks.addProvider(inner);
        return provider;
    }

    public static void removeLandmarkProvider(LongFunction<List<Landmark>> provider) {
        LongFunction<List<LodServerConfig.Landmark>> inner;
        synchronized (WRAPPED) { inner = WRAPPED.remove(provider); }
        if (inner != null) Landmarks.removeProvider(inner);
    }

    private static final java.util.IdentityHashMap<Object, LongFunction<List<LodServerConfig.Landmark>>> WRAPPED = new java.util.IdentityHashMap<>();
}
