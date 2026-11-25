// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.net.NetServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** {@code /irohlod import [force]} and {@code /irohlod status}, operators only. Both say so when the server half is off. */
public final class LodCommand {
    private static final Logger LOG = LogManager.getLogger("Iroh");

    private LodCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        var root = Commands.literal("irohlod").requires(s -> s.hasPermission(2))
                .then(Commands.literal("import")
                        .executes(c -> startImport(c, false))
                        .then(Commands.literal("force").executes(c -> startImport(c, true))))
                .then(Commands.literal("status").executes(LodCommand::status));
        dev.elemore.iroh.lod.debug.LodDebugCommands.attach(root, (src, text) -> src.sendSuccess(() -> Component.literal(text), false)); // VL-10
        d.register(root);
    }

    private static boolean off(CommandContext<CommandSourceStack> c) {
        if (LodServer.running()) return false;
        c.getSource().sendFailure(Component.literal("Distant Terrain server half is off: " + LodServer.offReason()));
        return true;
    }

    private static int startImport(CommandContext<CommandSourceStack> c, boolean force) {
        if (off(c)) return 0;
        ServerLevel level = c.getSource().getLevel();
        if (!Importer.start(level, c.getSource(), force)) {
            c.getSource().sendFailure(Component.literal("Distant Terrain: an import of this dimension is already running: " + Importer.running(level).progress()));
            return 0;
        }
        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> c) {
        if (off(c)) return 0;
        ServerLevel level = c.getSource().getLevel();
        LevelLods lods = LodServer.lods(level);
        StringBuilder sb = new StringBuilder("Distant Terrain " + level.dimension().location() + ": ");
        sb.append(lods.store.isNative() ? "[native store] " : "[Java store] ");
        for (int l = 0; l <= Section.MAX_LEVEL; l++) sb.append("L").append(l).append(' ').append(lods.store.regions(l).size()).append(" files  ");
        sb.append("\nchunks ingested this session ").append(lods.ingested).append(", parents rebuilt ").append(lods.rebuilt)
                .append(", waiting: ").append(lods.dirtyChunks.size()).append(" changed chunks, ").append(lods.dirtySections()).append(" parents, ")
                .append(lods.store.heldCount()).append(" sections held, worker queue ").append(LodServer.queueDepth());
        Importer imp = Importer.running(level);
        if (imp != null) sb.append("\nimport: ").append(imp.progress());
        sb.append("\nvisited regions: ").append(Visited.of(level).regionCount()).append(", streaming sessions ").append(NetServer.sessions());
        String text = sb.toString();
        LOG.info(text);
        c.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }
}
