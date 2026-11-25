package dev.elemore.iroh.lod.seed;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tree canopies over seed terrain (DESIGN.md section 18, S6). Per biome: how much of the ground leaves cover, how high the
 * canopy stands and which leaves it is made of, learned from real chunks in the store (the top block of each column), and
 * guessed from the biome's name until a real chunk of it has been seen. Placed by a position hash, so every level agrees on
 * where trees are. Kept in {@code canopies.json} beside the seed view.
 */
public final class Canopies {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger("Iroh");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int MIN_LEARNED = 256; // columns of a biome before what was seen replaces the guess

    /** Counts per biome name, as learned. */
    static final class Stats {
        long columns, leafy, heightSum;
        Map<String, Integer> leaves = new HashMap<>();
    }

    /** What the generator draws for a biome. */
    public record Canopy(float cover, int height, BlockState leaves, BlockState log) {
        public Canopy(float cover, int height, BlockState leaves) {
            this(cover, height, leaves, logFor(leaves));
        }
    }

    /** The trunk for a leaf block, by name: x_leaves -> x_log, x_stem, x_wood; oak log when the pack has none. */
    static BlockState logFor(BlockState leaves) {
        if (leaves == null) return null;
        var key = BuiltInRegistries.BLOCK.getKey(leaves.getBlock());
        String base = key.getPath().replace("_leaves", "");
        if (base.equals("azalea") || base.equals("flowering_azalea")) base = "oak";
        for (String ns : new String[]{key.getNamespace(), "minecraft"})
            for (String suffix : new String[]{"_log", "_stem", "_wood"}) {
                var rl = net.minecraft.resources.ResourceLocation.tryBuild(ns, base + suffix);
                if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) return BuiltInRegistries.BLOCK.get(rl).defaultBlockState();
            }
        return net.minecraft.world.level.block.Blocks.OAK_LOG.defaultBlockState();
    }

    private final Path file;
    private final Map<String, Stats> stats = new ConcurrentHashMap<>();
    private final Map<String, Canopy> cache = new ConcurrentHashMap<>();
    private volatile boolean dirty;

    public Canopies(Path file) {
        this.file = file;
        try {
            if (Files.exists(file)) {
                Map<String, Stats> m = GSON.fromJson(Files.readString(file), new com.google.gson.reflect.TypeToken<Map<String, Stats>>() {}.getType());
                if (m != null) stats.putAll(m);
            }
        } catch (Exception e) {
            LOG.warn("Distant Terrain: {} unreadable; canopies are learned again", file, e);
        }
    }

    /** The canopy for a biome, or null for open ground. */
    public Canopy of(String biome) {
        Canopy c = cache.get(biome);
        if (c != null) return c.cover() <= 0 ? null : c;
        c = compute(biome);
        cache.put(biome, c);
        return c.cover() <= 0 ? null : c;
    }

    private Canopy compute(String biome) {
        Stats s = stats.get(biome);
        if (s != null && s.columns >= MIN_LEARNED) {
            float cover = (float) s.leafy / s.columns;
            if (cover < 0.02f || s.leaves.isEmpty()) return new Canopy(0, 0, null);
            String leaf = s.leaves.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
            BlockState st = parse(leaf);
            return st == null ? new Canopy(0, 0, null) : new Canopy(cover, (int) Math.max(3, s.heightSum / Math.max(1, s.leafy)), st);
        }
        return guess(biome);
    }

    /** Until a biome has been seen: forests by name. */
    private static Canopy guess(String biome) {
        String n = biome.substring(biome.indexOf(':') + 1);
        float cover;
        int height;
        String leaf = "minecraft:oak_leaves";
        if (n.contains("dark_forest")) { cover = 0.85f; height = 8; leaf = "minecraft:dark_oak_leaves"; }
        else if (n.contains("jungle") || n.contains("rainforest")) { cover = 0.75f; height = 13; leaf = "minecraft:jungle_leaves"; }
        else if (n.contains("cherry")) { cover = 0.5f; height = 8; leaf = "minecraft:cherry_leaves"; }
        else if (n.contains("birch")) { cover = 0.55f; height = 8; leaf = "minecraft:birch_leaves"; }
        else if (n.contains("taiga") || n.contains("spruce") || n.contains("pine") || n.contains("boreal")) { cover = 0.45f; height = 10; leaf = "minecraft:spruce_leaves"; }
        else if (n.contains("mangrove")) { cover = 0.6f; height = 8; leaf = "minecraft:mangrove_leaves"; }
        else if (n.contains("savanna")) { cover = 0.1f; height = 7; leaf = "minecraft:acacia_leaves"; }
        else if (n.contains("swamp")) { cover = 0.3f; height = 7; }
        else if (n.contains("grove") || n.contains("woodland")) { cover = 0.35f; height = 9; leaf = n.contains("grove") ? "minecraft:spruce_leaves" : leaf; }
        else if (n.contains("forest") || n.contains("woods")) { cover = 0.55f; height = 7; }
        else return new Canopy(0, 0, null);
        BlockState st = parse(leaf);
        return st == null ? new Canopy(0, 0, null) : new Canopy(cover, height, st);
    }

    private static BlockState parse(String state) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), state, false).blockState();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether a tree crown covers the cell column centred at (x, z) of size {@code s}: trees stand on a jittered 6-block
     * grid, crowns 5 blocks across; cells of 4 blocks and more take the cover as a probability instead.
     */
    public static boolean leafy(Canopy c, int x, int z, int s) {
        if (s >= 4) return (hash(Math.floorDiv(x, s) * 31 + s, Math.floorDiv(z, s)) & 0xFFFF) < c.cover() * 65536f;
        int gx = Math.floorDiv(x, 6), gz = Math.floorDiv(z, 6);
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++) {
                int h = hash(gx + dx, gz + dz);
                // A tree in that grid cell with the probability that gives the biome's cover (a crown covers ~20 of 36 blocks).
                if ((h & 0xFFFF) >= Math.min(1f, c.cover() * 1.8f) * 65536f) continue;
                int tx = (gx + dx) * 6 + ((h >>> 16) & 3) + 1, tz = (gz + dz) * 6 + ((h >>> 20) & 3) + 1;
                int ddx = x - tx, ddz = z - tz;
                if (ddx * ddx + ddz * ddz <= 6) return true;
            }
        return false;
    }

    /**
     * The tree at a cell column: -1 for none, else (squared distance to the nearest trunk, 0-6) << 1 | 1 when the
     * trunk itself stands in this cell. Cells of 4 blocks and more: cover by probability, distance 2, and a trunk
     * showing under one crown cell in five.
     */
    public static int tree(Canopy c, int x, int z, int s) {
        if (s >= 4) {
            int h = hash(Math.floorDiv(x, s) * 31 + s, Math.floorDiv(z, s));
            if ((h & 0xFFFF) >= c.cover() * 65536f) return -1;
            return 2 << 1 | (((h >>> 16) & 0xFF) < 51 ? 1 : 0);
        }
        int gx = Math.floorDiv(x, 6), gz = Math.floorDiv(z, 6), best = -1;
        boolean trunk = false;
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++) {
                int h = hash(gx + dx, gz + dz);
                if ((h & 0xFFFF) >= Math.min(1f, c.cover() * 1.8f) * 65536f) continue;
                int tx = (gx + dx) * 6 + ((h >>> 16) & 3) + 1, tz = (gz + dz) * 6 + ((h >>> 20) & 3) + 1;
                int ddx = x - tx, ddz = z - tz, d = ddx * ddx + ddz * ddz;
                if (d > 6) continue;
                if (best < 0 || d < best) best = d;
                if (Math.floorDiv(tx, s) == Math.floorDiv(x, s) && Math.floorDiv(tz, s) == Math.floorDiv(z, s)) trunk = true;
            }
        return best < 0 ? -1 : best << 1 | (trunk ? 1 : 0);
    }

    /** Height jitter for a column's crown (0-2). */
    public static int jitter(int x, int z) {
        return (hash(Math.floorDiv(x, 6) + 7, Math.floorDiv(z, 6) - 3) >>> 24) % 3;
    }

    private static int hash(int x, int z) {
        int h = x * 0x27D4EB2D ^ z * 0x165667B1;
        h ^= h >>> 15;
        h *= 0x85EBCA77;
        h ^= h >>> 13;
        h *= 0xC2B2AE3D;
        return h ^ h >>> 16;
    }

    // ------------------------------------------------------------------------------------------------ learning

    /**
     * Learns from one real level-0 column of sections (every y), for the chunks the store has. Top block of each block
     * column: leaves count as canopy, with the ground found under them.
     */
    public void learn(LodStore real, int sx, int sz, int tall) {
        int[][] secs = new int[tall][];
        boolean any = false;
        for (int y = 0; y < tall; y++) {
            SectionKey k = new SectionKey(0, sx, y, sz);
            if (!LodStore.inRange(k)) continue;
            secs[y] = real.get(k);
            any |= secs[y] != null;
        }
        if (!any) return;
        int n = Section.SIZE;
        for (int z = 0; z < n; z++)
            for (int x = 0; x < n; x++) {
                if (!real.hasChunk(sx * 2 + (x >> 4), sz * 2 + (z >> 4))) continue;
                int top = -1, topBlock = 0, biome = 0;
                for (int cy = tall * n - 1; cy >= 0 && top < 0; cy--) {
                    int[] s = secs[cy / n];
                    if (s == null) {
                        cy -= cy % n; // skip the rest of an empty section
                        continue;
                    }
                    int c = s[Section.index(x, cy % n, z)];
                    int b = Cell.block(c);
                    if (b == 0 || BlockClass.open(real.blocks.classOf(b))) continue;
                    top = cy;
                    topBlock = b;
                    biome = Cell.biome(c);
                }
                if (top < 0) continue;
                String bname = real.biomes.nameOf(biome), block = real.blocks.nameOf(topBlock);
                if (bname == null || block == null) continue;
                Stats st = stats.computeIfAbsent(bname, k -> new Stats());
                synchronized (st) {
                    st.columns++;
                    if (block.contains("leaves")) {
                        int ground = top;
                        for (int cy = top - 1; cy >= 0; cy--) {
                            int[] s = secs[cy / n];
                            if (s == null) break;
                            int b = Cell.block(s[Section.index(x, cy % n, z)]);
                            String nm = b == 0 ? null : real.blocks.nameOf(b);
                            if (nm == null || BlockClass.open(real.blocks.classOf(b)) || nm.contains("leaves") || nm.contains("log") || nm.contains("wood")) continue;
                            ground = cy;
                            break;
                        }
                        st.leafy++;
                        st.heightSum += top - ground;
                        int br = block.indexOf('[');
                        st.leaves.merge(br < 0 ? block : block.substring(0, br), 1, Integer::sum);
                    }
                }
                dirty = true;
            }
    }

    /** After a learning round: biomes whose numbers moved recompute their canopy. */
    public void settle() {
        cache.clear();
    }

    public void save() {
        if (!dirty) return;
        dirty = false;
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(stats));
        } catch (Exception e) {
            LOG.warn("Distant Terrain: could not save {}", file, e);
        }
    }

    public int learnedBiomes() {
        int n = 0;
        for (Stats s : stats.values()) if (s.columns >= MIN_LEARNED) n++;
        return n;
    }
}
