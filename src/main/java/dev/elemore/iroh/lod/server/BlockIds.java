// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.IdTable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.concurrent.ConcurrentHashMap;

/** Minecraft block states and biomes to a dimension's LOD ids, cached so the per-block path is one map lookup. */
public final class BlockIds {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private final IdTable blocks, biomes;
    private final ConcurrentHashMap<BlockState, Integer> stateIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Holder<Biome>, Integer> biomeIds = new ConcurrentHashMap<>();

    public BlockIds(IdTable blocks, IdTable biomes) {
        this.blocks = blocks;
        this.biomes = biomes;
    }

    /** Class of each block state by registry id, -1 until the server thread has looked at it. */
    private static volatile byte[] classes;

    /**
     * Server start. Classifying all of the pack's 600k block states up front took 5.6 s, so states are classified
     * the first time the server thread copies a chunk section that holds them ({@link #classifyPalette}); workers
     * then only read this table. Collision shapes can run a mod's own code, which belongs on the server thread.
     */
    public static void reset() {
        byte[] c = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        java.util.Arrays.fill(c, (byte) -1);
        classes = c;
    }

    /** Client-only mode without an integrated server: make sure the table exists (never clears one in use). */
    public static void ensureReady() {
        if (classes == null) reset();
    }

    /** True when a section's palette holds a state not classified yet. Any thread. */
    public static boolean needsClass(PalettedContainer<BlockState> states) {
        byte[] c = classes;
        return states.maybeHas(s -> {
            int id = Block.BLOCK_STATE_REGISTRY.getId(s);
            return id < 0 || id >= c.length || c[id] < 0;
        });
    }

    /** Server thread: classifies the states in a section's palette (the palette only, not its 4096 blocks). */
    public static void classifyPalette(PalettedContainer<BlockState> states) {
        if (states.maybeHas(s -> {
            ensure(s);
            return false;
        })) states.getAll(BlockIds::ensure); // a global palette answers maybeHas without visiting entries
        if (needsClass(states)) states.getAll(BlockIds::ensure);
    }

    /** Classifies one state if needed. Server thread (or a caller that knows the state's mod is thread-safe). */
    public static void classifyState(BlockState s) {
        ensure(s);
    }

    public static boolean isClassified(BlockState s) {
        byte[] c = classes;
        int id = Block.BLOCK_STATE_REGISTRY.getId(s);
        return c != null && id >= 0 && id < c.length && c[id] >= 0;
    }

    private static void ensure(BlockState s) {
        byte[] c = classes;
        int id = Block.BLOCK_STATE_REGISTRY.getId(s);
        if (id >= 0 && id < c.length && c[id] < 0) c[id] = (byte) classify(s);
    }

    private static int classOf(BlockState s) {
        byte[] c = classes;
        int id = Block.BLOCK_STATE_REGISTRY.getId(s);
        if (c == null || id < 0 || id >= c.length) return BlockClass.SOLID;
        if (c[id] < 0) {
            // Not reached through capture or import (both classify first); classify here rather than store a guess.
            LOG.warn("Distant Terrain: block state {} reached a worker unclassified", s);
            c[id] = (byte) classify(s);
        }
        return c[id];
    }

    public int block(BlockState state) {
        Integer id = stateIds.get(state);
        if (id != null) return id;
        return stateIds.computeIfAbsent(state, s -> blocks.idOf(BlockStateParser.serialize(s), classOf(s)));
    }

    public int biome(Holder<Biome> biome) {
        Integer id = biomeIds.get(biome);
        if (id != null) return id;
        return biomeIds.computeIfAbsent(biome, b -> biomes.idOf(b.unwrapKey().map(k -> k.location().toString()).orElse("unknown"), 0));
    }

    /** {@link BlockClass} of a state; see that class for what each one means. */
    static int classify(BlockState s) {
        if (s.isAir()) return BlockClass.AIR;
        if (s.getRenderShape() == net.minecraft.world.level.block.RenderShape.INVISIBLE && !s.is(Blocks.MOVING_PISTON)) {
            return s.getFluidState().isEmpty() ? BlockClass.AIR : BlockClass.FLUID; // barriers, light, structure void
        }
        if (s.getBlock() instanceof LiquidBlock) return BlockClass.FLUID;
        if (s.getBlock() instanceof SnowLayerBlock || s.is(Blocks.POWDER_SNOW)) return BlockClass.SOLID;
        boolean noBody = s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
        if (noBody && !s.getFluidState().isEmpty()) return BlockClass.FLUID;
        return noBody ? BlockClass.DECOR : BlockClass.SOLID;
    }
}
