// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.mixin.lod;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.elemore.iroh.lod.server.SharedWorldgen;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Seed LODs on a dedicated server's client (Vista DESIGN.md section 18, S5): while the client builds its copy of the
 * server's random state, the positional random factory comes from the server (derived from the seed there) instead of being
 * forked from a seed. Untouched for every other random state: the holder is empty unless the seed card sets it.
 */
@Mixin(RandomState.class)
abstract class RandomStateMixin {
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/RandomSource;forkPositional()Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;", ordinal = 0))
    private PositionalRandomFactory iroh$sharedFactory(PositionalRandomFactory original) {
        PositionalRandomFactory shared = SharedWorldgen.FACTORY.get();
        return shared != null ? shared : original;
    }
}
