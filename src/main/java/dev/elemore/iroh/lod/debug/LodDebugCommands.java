// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.debug;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.elemore.iroh.lod.LodFeature;

import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Card VL-10: debug sub-commands of {@code /irohlod} (operators; {@code import} and {@code status} stay in
 * {@code LodCommand}): {@code client} (residency + budget line), {@code profile} (GPU pass timings), {@code busy}
 * (busy-fps window), {@code feature} (why it is on or off). The text is produced by {@link #run}, which is pure, so the
 * commands are unit-testable; {@link #attach} only binds it to Brigadier for any source type.
 */
public final class LodDebugCommands {
    public static final String[] NAMES = {"client", "profile", "busy", "feature"};

    private LodDebugCommands() {}

    /** Text for sub-command {@code name}, or null when it is not one of ours. */
    public static String run(String name) {
        return switch (name) {
            case "client" -> LodDebug.client() == null ? "Distant Terrain client: off (" + LodFeature.offReason() + ")" : LodDebug.memLine();
            case "profile" -> {
                String l = LodProfile.line();
                yield l.isEmpty() ? "Distant Terrain GPU passes: no timings yet (needs -Diroh.profile-capable device and the renderer on)" : "Distant Terrain GPU passes (ms): " + l;
            }
            case "busy" -> BusyFps.INSTANCE.line();
            case "feature" -> "Distant Terrain: " + (LodFeature.active() ? "on" : "off (" + LodFeature.offReason() + ")")
                    + "; telemetry flag " + (LodTelemetry.on() ? "on" : "off");
            default -> null;
        };
    }

    /** Adds the sub-commands to {@code root}; {@code reply} delivers the text to the source. */
    public static <S> LiteralArgumentBuilder<S> attach(LiteralArgumentBuilder<S> root, BiConsumer<S, String> reply) {
        for (String n : NAMES) {
            Supplier<String> text = () -> run(n);
            root.then(LiteralArgumentBuilder.<S>literal(n).executes(c -> {
                reply.accept(c.getSource(), text.get());
                return 1;
            }));
        }
        return root;
    }
}
