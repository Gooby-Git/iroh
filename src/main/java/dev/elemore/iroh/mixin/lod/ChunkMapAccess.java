// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code, access widener), relicensed into Iroh.

package dev.elemore.iroh.mixin.lod;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** The chunk map's own reader (data upgrade included), which {@code /irohlod import}, the gap sweep and the backlog use. */
@Mixin(ChunkMap.class)
public interface ChunkMapAccess {
    @Invoker("readChunk")
    CompletableFuture<Optional<CompoundTag>> iroh$readChunk(ChunkPos pos);
}
