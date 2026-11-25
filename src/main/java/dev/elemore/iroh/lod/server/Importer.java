// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.threads.LodThreads;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import com.mojang.serialization.Codec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * {@code /irohlod import}: builds LODs for every chunk already saved in a dimension's region files, without loading
 * the chunks. Reads go through the chunk map's own reader (data upgrade included), parsing and ingest run on the
 * workers, and at most {@link #IN_FLIGHT} chunks are held at once so memory stays flat on big worlds.
 */
public final class Importer implements Runnable {
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final int IN_FLIGHT = 32;
    private static final long REPORT_MS = 5000;
    private static final Map<Object, Importer> RUNNING = new ConcurrentHashMap<>();

    private final LevelLods lods;
    private final ServerLevel level;
    private final CommandSourceStack source;
    private final boolean force;
    private final Semaphore slots = new Semaphore(IN_FLIGHT);
    private final AtomicLong done = new AtomicLong(), skipped = new AtomicLong(), unfinished = new AtomicLong();
    private volatile boolean cancelled;
    private final Codec<PalettedContainer<BlockState>> blockCodec;
    private final Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec;
    private int regions, regionsDone;

    private Importer(ServerLevel level, CommandSourceStack source, boolean force) {
        this.level = level;
        this.lods = LodServer.lods(level);
        this.source = source;
        this.force = force;
        this.blockCodec = PalettedContainer.codecRW(Block.BLOCK_STATE_REGISTRY, BlockState.CODEC,
                PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());
        Registry<Biome> biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        this.biomeCodec = PalettedContainer.codecRO(biomes.asHolderIdMap(), biomes.holderByNameCodec(),
                PalettedContainer.Strategy.SECTION_BIOMES, biomes.getHolderOrThrow(Biomes.PLAINS));
    }

    /** @return false when an import of this dimension is already running */
    public static boolean start(ServerLevel level, CommandSourceStack source, boolean force) {
        Importer imp = new Importer(level, source, force);
        if (RUNNING.putIfAbsent(level.dimension(), imp) != null) return false;
        Thread t = LodThreads.thread(imp, "import-" + level.dimension().location().getPath(), LodThreads.LOW);
        t.start();
        return true;
    }

    public static Importer running(ServerLevel level) {
        return RUNNING.get(level.dimension());
    }

    static void cancelAll() {
        RUNNING.values().forEach(i -> i.cancelled = true);
    }

    public String progress() {
        return regionsDone + "/" + regions + " regions, " + done.get() + " chunks imported, " + skipped.get() + " already had LODs, "
                + unfinished.get() + " not fully generated";
    }

    @Override
    public void run() {
        long start = System.currentTimeMillis(), lastReport = start;
        try {
            List<int[]> files = regionFiles(regionDir(level));
            regions = files.size();
            tell("Distant Terrain import of " + level.dimension().location() + ": " + regions + " region files", ChatFormatting.GRAY);
            for (int[] r : files) {
                for (int i = 0; i < 1024 && !cancelled; i++) {
                    int cx = r[0] * 32 + (i & 31), cz = r[1] * 32 + (i >> 5);
                    importChunk(cx, cz);
                    long now = System.currentTimeMillis();
                    if (now - lastReport > REPORT_MS) {
                        lastReport = now;
                        tell("Distant Terrain import: " + progress(), ChatFormatting.GRAY);
                    }
                }
                if (cancelled) break;
                regionsDone++;
            }
            slots.acquire(IN_FLIGHT); // wait for the last ingests
            slots.release(IN_FLIGHT);
            if (!cancelled) {
                lods.cascade(true);
                lods.store.flush();
                tell("Distant Terrain import finished in " + (System.currentTimeMillis() - start) / 1000 + " s: " + progress(), ChatFormatting.GREEN);
            }
        } catch (Exception e) {
            LOG.error("Distant Terrain: import of {} failed", level.dimension().location(), e);
            tell("Distant Terrain import failed: " + e, ChatFormatting.RED);
        } finally {
            RUNNING.remove(level.dimension());
        }
    }

    private void importChunk(int cx, int cz) throws InterruptedException {
        if (!force && lods.hasChunk(cx, cz)) {
            skipped.incrementAndGet();
            return;
        }
        Optional<CompoundTag> tag = Importer.read(level, new ChunkPos(cx, cz)).join();
        if (tag.isEmpty()) return;
        if (ChunkSerializer.getChunkTypeFromTag(tag.get()) != ChunkType.LEVELCHUNK) {
            unfinished.incrementAndGet();
            return;
        }
        ChunkSnapshot snap = fromTag(cx, cz, tag.get());
        slots.acquire();
        LodServer.submit(lods, snap, () -> {
            done.incrementAndGet();
            slots.release();
        });
    }

    /** Snapshot of a saved chunk tag (the backlog of chunks unloaded while the workers were behind). */
    static ChunkSnapshot snapshotOf(ServerLevel level, LevelLods lods, int cx, int cz, CompoundTag tag) {
        Importer parser = new Importer(level, null, false);
        return parser.fromTag(cx, cz, tag);
    }

    /** A reusable parser of saved chunk tags for one level (the gap sweep). */
    static Importer parser(ServerLevel level) {
        return new Importer(level, null, false);
    }

    ChunkSnapshot parse(int cx, int cz, CompoundTag tag) {
        return fromTag(cx, cz, tag);
    }

    /** The chunk map's reader: the saved chunk's NBT with data upgrade applied, empty when nothing is saved. */
    static java.util.concurrent.CompletableFuture<Optional<CompoundTag>> read(ServerLevel level, ChunkPos pos) {
        return ((dev.elemore.iroh.mixin.lod.ChunkMapAccess) level.getChunkSource().chunkMap).iroh$readChunk(pos);
    }

    static Path regionDir(ServerLevel level) {
        return DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT)).resolve("region");
    }

    @SuppressWarnings("unchecked")
    private ChunkSnapshot fromTag(int cx, int cz, CompoundTag tag) {
        int n = level.getSectionsCount(), minSection = level.getMinSection();
        PalettedContainer<BlockState>[] states = new PalettedContainer[n];
        int[][] biomes = new int[n][];
        byte[][] sky = new byte[n][], light = new byte[n][];
        ListTag sections = tag.getList(ChunkSerializer.SECTIONS_TAG, Tag.TAG_COMPOUND);
        for (int s = 0; s < sections.size(); s++) {
            CompoundTag sec = sections.getCompound(s);
            int i = sec.getByte("Y") - minSection;
            if (i < 0 || i >= n) continue;
            if (sec.contains("block_states", Tag.TAG_COMPOUND)) {
                PalettedContainer<BlockState> c = blockCodec.parse(NbtOps.INSTANCE, sec.getCompound("block_states")).result().orElse(null);
                if (c != null && c.maybeHas(st -> !st.isAir())) {
                    if (BlockIds.needsClass(c)) level.getServer().submit(() -> BlockIds.classifyPalette(c)).join();
                    states[i] = c;
                }
            }
            if (sec.contains("biomes", Tag.TAG_COMPOUND)) {
                PalettedContainerRO<Holder<Biome>> b = biomeCodec.parse(NbtOps.INSTANCE, sec.getCompound("biomes")).result().orElse(null);
                if (b != null) {
                    int[] out = new int[64];
                    for (int y = 0; y < 4; y++)
                        for (int z = 0; z < 4; z++)
                            for (int x = 0; x < 4; x++) out[y << 4 | z << 2 | x] = lods.ids.biome(b.get(x, y, z));
                    biomes[i] = out;
                }
            }
            if (sec.contains(ChunkSerializer.SKY_LIGHT_TAG, Tag.TAG_BYTE_ARRAY)) sky[i] = sec.getByteArray(ChunkSerializer.SKY_LIGHT_TAG);
            if (sec.contains(ChunkSerializer.BLOCK_LIGHT_TAG, Tag.TAG_BYTE_ARRAY)) light[i] = sec.getByteArray(ChunkSerializer.BLOCK_LIGHT_TAG);
        }
        return new ChunkSnapshot(cx, cz, states, biomes, sky, light, level.dimensionType().hasSkyLight());
    }

    static List<int[]> regionFiles(Path dir) throws IOException {
        List<int[]> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                String[] parts = p.getFileName().toString().split("\\.");
                if (parts.length != 4 || !parts[0].equals("r") || !parts[3].equals("mca")) return;
                try {
                    out.add(new int[]{Integer.parseInt(parts[1]), Integer.parseInt(parts[2])});
                } catch (NumberFormatException ignored) {
                }
            });
        }
        // Nearest the world origin first, so the useful area fills in before the far edges.
        out.sort((a, b) -> Long.compare((long) a[0] * a[0] + (long) a[1] * a[1], (long) b[0] * b[0] + (long) b[1] * b[1]));
        return out;
    }

    private void tell(String text, ChatFormatting colour) {
        LOG.info(text);
        level.getServer().execute(() -> source.sendSystemMessage(Component.literal(text).withStyle(colour)));
    }
}
