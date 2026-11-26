package net.vulkanmod.render.chunk.build.biome;

import net.minecraft.core.Holder;
import net.minecraft.util.LinearCongruentialGenerator;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.vulkanmod.render.chunk.build.RenderRegion;
import org.joml.Vector3f;

public class BiomeData {
    private static final int ZOOM_LENGTH = 4;
    private static final int BIOMES_PER_SECTION = 4 * 4 * 4;
    private static final int SIZE = RenderRegion.SIZE * BIOMES_PER_SECTION;

    /** Filled by {@link #resolve()} on the builder thread (HITCH-1); was 1728 lookups + two arrays on the render thread. */
    Biome[] biomes;
    private final long biomeZoomSeed;

    int secX, secY, secZ;

    // Cached cell offsets
    Vector3f[] offsets;

    /**
     * HITCH-1: the 27 sections' biome containers as captured on the render thread. Safe to read on a builder: the
     * client never mutates a section's biome container in place, it replaces it (LevelChunkSection.read / readBiomes
     * assign a new container), so a captured reference is an immutable snapshot.
     */
    private final PalettedContainerRO<Holder<Biome>>[] sources = newSources();
    private final Biome defaultValue;

    @SuppressWarnings("unchecked")
    private static PalettedContainerRO<Holder<Biome>>[] newSources() {
        return (PalettedContainerRO<Holder<Biome>>[]) new PalettedContainerRO[RenderRegion.SIZE];
    }

    public BiomeData(long biomeZoomSeed, int secX, int secY, int secZ, Biome defaultValue) {
        this.biomeZoomSeed = biomeZoomSeed;
        this.secX = secX;
        this.secY = secY;
        this.secZ = secZ;
        this.defaultValue = defaultValue;
    }

    /** Render thread: remember where section (relative x, y, z) takes its biomes from (null = plains, as before). */
    public void setSource(LevelChunkSection chunkSection, int secX, int secY, int secZ) {
        this.sources[getRelativeSectionIdx(secX, secY, secZ) / BIOMES_PER_SECTION] = chunkSection != null ? chunkSection.getBiomes() : null;
    }

    /** Builder thread, before the first {@link #getBiome}: the per-cell biomes of all 27 sections. Idempotent. */
    public void resolve() {
        if (this.biomes != null) return;
        Biome[] b = new Biome[SIZE];
        this.offsets = new Vector3f[SIZE];
        for (int sx = 0; sx < RenderRegion.WIDTH; sx++)
            for (int sy = 0; sy < RenderRegion.WIDTH; sy++)
                for (int sz = 0; sz < RenderRegion.WIDTH; sz++) {
                    int baseIdx = getRelativeSectionIdx(sx, sy, sz);
                    PalettedContainerRO<Holder<Biome>> src = this.sources[baseIdx / BIOMES_PER_SECTION];
                    for (int x = 0; x < 4; x++)
                        for (int y = 0; y < 4; y++)
                            for (int z = 0; z < 4; z++)
                                b[baseIdx + getRelativeIdx(x, y, z)] = src != null ? src.get(x, y, z).value() : this.defaultValue;
                }
        this.biomes = b;
    }

    public Biome getBiome(int blockX, int blockY, int blockZ) {
        int x = blockX - 2;
        int y = blockY - 2;
        int z = blockZ - 2;

        int zoomX = x >> 2;
        int zoomY = y >> 2;
        int zoomZ = z >> 2;

        float fracZoomX = (x & 3) * 0.25f;
        float fracZoomY = (y & 3) * 0.25f;
        float fracZoomZ = (z & 3) * 0.25f;

        int closestCellIdx = 0;
        double closestDistance = Double.POSITIVE_INFINITY;

        for (int i = 0; i < 8; ++i) {
            boolean dirX = (i & 4) != 0;
            boolean dirY = (i & 2) != 0;
            boolean dirZ = (i & 1) != 0;

            int cellX = dirX ? zoomX + 1 : zoomX;
            int cellY = dirY ? zoomY + 1 : zoomY;
            int cellZ = dirZ ? zoomZ + 1 : zoomZ;

            float fCellX = dirX ? fracZoomX - 1.0f : fracZoomX;
            float fCellY = dirY ? fracZoomY - 1.0f : fracZoomY;
            float fCellZ = dirZ ? fracZoomZ - 1.0f : fracZoomZ;

            int baseSectionIdx = getSectionIdx(cellX >> 2, cellY >> 2, cellZ >> 2);
            int cellIdx = baseSectionIdx + getRelativeIdx(cellX & 3, cellY & 3, cellZ & 3);

            Vector3f offset = getOffset(baseSectionIdx, cellX, cellY, cellZ);
            float distance = Mth.square(fCellX + offset.x()) + Mth.square(fCellY + offset.y()) + Mth.square(fCellZ + offset.z());

            if (closestDistance > distance) {
                closestCellIdx = cellIdx;
                closestDistance = distance;
            }
        }

        return this.biomes[closestCellIdx];
    }

    private int getSectionIdx(int secX, int secY, int secZ) {
        return getRelativeSectionIdx(secX - this.secX, secY - this.secY, secZ - this.secZ);
    }

    private Vector3f getOffset(int baseIndex, int cellX, int cellY, int cellZ) {
        int relCellX = cellX & 3;
        int relCellY = cellY & 3;
        int relCellZ = cellZ & 3;
        int idx = baseIndex + getRelativeIdx(relCellX, relCellY, relCellZ);

        if (this.offsets[idx] == null) {
            this.offsets[idx] = computeCellOffset(this.biomeZoomSeed, cellX, cellY, cellZ);
        }

        return this.offsets[idx];
    }

    private static Vector3f computeCellOffset(long l, int cellX, int cellY, int cellZ) {
        long seed;
        seed = LinearCongruentialGenerator.next(l, cellX);
        seed = LinearCongruentialGenerator.next(seed, cellY);
        seed = LinearCongruentialGenerator.next(seed, cellZ);
        seed = LinearCongruentialGenerator.next(seed, cellX);
        seed = LinearCongruentialGenerator.next(seed, cellY);
        seed = LinearCongruentialGenerator.next(seed, cellZ);

        float xOffset = getFiddle(seed);
        seed = LinearCongruentialGenerator.next(seed, l);
        float yOffset = getFiddle(seed);
        seed = LinearCongruentialGenerator.next(seed, l);
        float zOffset = getFiddle(seed);

        return new Vector3f(xOffset, yOffset, zOffset);
    }

    private static float getFiddle(long l) {
        float d = Math.floorMod(l >> 24, 1024) * (1.0f / 1024.0f);
        return (d - 0.5f) * 0.9f;
    }

    private static int getRelativeSectionIdx(int x, int y, int z) {
        return ((x * RenderRegion.WIDTH * RenderRegion.WIDTH) + (y * RenderRegion.WIDTH) + z) * BIOMES_PER_SECTION;
    }

    private static int getRelativeIdx(int x, int y, int z) {
        return (x * ZOOM_LENGTH * ZOOM_LENGTH) + (y * ZOOM_LENGTH) + z;
    }

}
