// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's Materials (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import com.mojang.blaze3d.platform.NativeImage;

import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.IdTable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per Vista block id: average colour of its top, side and bottom textures, mesh class, tint and emissive flag
 * (shaders/common.glsl, Materials); per biome id: grass, foliage and water colours. Built on the render thread
 * from the baked models, extended as the dimension's id table grows, rebuilt on resource reload.
 */
public final class Materials {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("Iroh");
    /** Mesh classes (common.glsl materials[].w bits 0-1). */
    public static final int NONE = 0, OPAQUE = 1, SEE_THROUGH = 2, FLUID = 3;
    public static final int TINT_GRASS = 1, TINT_FOLIAGE = 2, TINT_WATER = 3;
    static final int EMISSIVE = 16, LEAVES = 32, TINT_SIDES = 64, LAVA = 128; // LAVA: shader packs give it their lava look

    /** 4 ints per block id: top, side, bottom colour (RGBA8, red in the low byte), flags. */
    public int[] blocks = new int[0];
    public int[] biomes = new int[0];
    /**
     * Textures, 8 ints per (block id, face) in Vista's face order (-X +X -Y +Y -Z +Z), shaders/common.glsl FaceTex:
     * 0 base sprite origin (u, v as unorm16 of the atlas), 1 base size (du | dv << 15, bit 30 base tinted, bit 31 has
     * overlay), 2 overlay origin, 3 overlay size (du | dv << 16; the overlay is always tinted, like grass sides),
     * 4 tint (RGBA8): the fixed colour of a face tinted with one colour everywhere (birch), or the multiplier on the
     * biome colour for a face that follows it, 5 average colour (leaves use it where the texture is see-through),
     * 6 bit 0: the face follows the block's biome tint (else 4 is its whole tint), 7 spare.
     */
    public int[] faces = new int[0];
    public static final int FACE_INTS = 8;
    static final Direction[] FACE_ORDER = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH};
    public int blockCount, biomeCount;
    private final Map<TextureAtlasSprite, Integer> spriteColours = new IdentityHashMap<>();

    public int meshClass(int block) {
        return block < blockCount ? blocks[block * 4 + 3] & 3 : OPAQUE;
    }

    public int canonical(int block) {
        return block < blockCount ? blocks[block * 4 + 3] >>> 16 : block;
    }

    public boolean tinted(int block) {
        return block < blockCount && (blocks[block * 4 + 3] & 12) != 0;
    }

    /** First id with each look (top, side, bottom colour and flags): the canonical ids. */
    private record Look(int top, int side, int bottom, int flags, int textures) {}
    private final java.util.HashMap<Look, Integer> looks = new java.util.HashMap<>();

    public void clear() {
        blockCount = biomeCount = 0;
        spriteColours.clear();
        looks.clear();
    }

    /** Adds entries for ids added to the tables since the last call. @return true when anything was added */
    public boolean extend(IdTable blockTable, IdTable biomeTable, Registry<Biome> biomeRegistry) {
        boolean changed = false;
        int nb = blockTable.size();
        if (nb > blockCount) {
            if (blocks.length < nb * 4) blocks = java.util.Arrays.copyOf(blocks, Math.max(nb * 4, blocks.length * 2));
            if (faces.length < nb * 6 * FACE_INTS) faces = java.util.Arrays.copyOf(faces, Math.max(nb * 6 * FACE_INTS, faces.length * 2));
            for (int id = blockCount; id < nb; id++) {
                describe(id, blockTable.nameOf(id), blockTable.classOf(id));
                int at = id * 4;
                Look look = new Look(blocks[at], blocks[at + 1], blocks[at + 2], blocks[at + 3] & 0xFFFF,
                        java.util.Arrays.hashCode(java.util.Arrays.copyOfRange(faces, id * 6 * FACE_INTS, (id + 1) * 6 * FACE_INTS)));
                int canonical = looks.computeIfAbsent(look, k -> at / 4);
                blocks[at + 3] = (blocks[at + 3] & 0xFFFF) | canonical << 16;
            }
            blockCount = nb;
            changed = true;
        }
        int nbi = biomeTable.size();
        if (nbi > biomeCount) {
            if (biomes.length < nbi * 4) biomes = java.util.Arrays.copyOf(biomes, Math.max(nbi * 4, 256 * 4));
            for (int id = biomeCount; id < nbi; id++) {
                Biome b = biomeRegistry == null ? null : biomeRegistry.get(ResourceLocation.tryParse(biomeTable.nameOf(id)));
                int grass = b == null ? 0x79C05A : b.getGrassColor(0, 0);
                int foliage = b == null ? 0x59AE30 : b.getFoliageColor();
                int water = b == null ? 0x3F76E4 : b.getWaterColor();
                biomes[id * 4] = rgba(grass);
                biomes[id * 4 + 1] = rgba(foliage);
                biomes[id * 4 + 2] = rgba(water);
            }
            biomeCount = nbi;
            changed = true;
        }
        return changed;
    }

    private void describe(int id, String name, int cls) {
        int at = id * 4;
        BlockState state = null;
        try {
            state = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), name, false).blockState();
        } catch (Exception e) {
            LOG.debug("Distant Terrain: unknown block state {}", name);
        }
        // Invisible blocks (barriers walling dungeons, light, structure void) draw nothing, even in stores that
        // classified them solid before; a waterlogged one is just its water.
        if (state != null && state.getRenderShape() == net.minecraft.world.level.block.RenderShape.INVISIBLE) {
            cls = state.getFluidState().isEmpty() ? BlockClass.AIR : BlockClass.FLUID;
        }
        if (state == null || cls == BlockClass.AIR || cls == BlockClass.DECOR) {
            blocks[at] = blocks[at + 1] = blocks[at + 2] = 0xFF808080;
            blocks[at + 3] = NONE;
            java.util.Arrays.fill(faces, id * 6 * FACE_INTS, (id + 1) * 6 * FACE_INTS, 0);
            return;
        }
        int flags;
        int top, side, bottom;
        if (cls == BlockClass.FLUID) {
            boolean lava = state.getFluidState().is(FluidTags.LAVA);
            TextureAtlasSprite sprite = atlasSprite(lava ? "block/lava_still" : "block/water_still");
            int c = sprite == null ? (lava ? 0xFF1060E0 : 0xFFE0E0E0) : average(sprite);
            top = side = bottom = c;
            for (int f = 0; f < 6; f++) {
                faceTex(id, f, sprite, null, !lava, -1, c); // water is grey, tinted by the biome
                faces[(id * 6 + f) * FACE_INTS + 6] = lava ? 0 : 1;
            }
            flags = lava ? OPAQUE | EMISSIVE | LAVA : FLUID | TINT_WATER << 2 | TINT_SIDES;
        } else {
            boolean opaque = state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            flags = opaque ? OPAQUE : SEE_THROUGH;
            BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            boolean[] tinted = new boolean[3];
            int legacyFixed = Minecraft.getInstance().getBlockColors().getColor(state, null, null, 0);
            // Each face's tint from the block's own colour provider (TintProbe); the block's biome kind is the first
            // face that follows one, upward face first.
            TintProbe.Result[] probe = new TintProbe.Result[6];
            int kind = 0;
            for (int f : new int[]{3, 4, 5, 0, 1, 2}) {
                int ti = faceTex(id, f, model, state);
                if (ti < 0) continue;
                TintProbe.Result r = TintProbe.probe(state, ti);
                if (r == null) { // no provider, or it needs a real level: the old guess by name
                    int k = tintFor(state, name);
                    r = new TintProbe.Result(k, k != 0 ? 0xFFFFFFFF : legacyFixed == -1 ? 0xFFFFFFFF : legacyFixed | 0xFF000000,
                            legacyFixed == -1 ? 0xFFFFFFFF : legacyFixed | 0xFF000000);
                }
                probe[f] = r;
                if (kind == 0 && r.kind() != 0) kind = r.kind();
            }
            // Cap sides (grass, snowy grass, podzol, mycelium, paths, nylium): the side texture is only the top
            // block's edge. A coarse LOD cell is 2-16 blocks tall, so the shader draws it on the cell's top block and
            // the block's underside texture (dirt) below, instead of stacking grass edges down a cliff.
            TextureAtlasSprite up = baseOf[3], down = baseOf[2];
            for (int f : new int[]{0, 1, 4, 5}) {
                TextureAtlasSprite sd = baseOf[f];
                if (sd == null || up == null || down == null || sd == down || sd == up || down == up) continue;
                String sn = sd.contents().name().getPath();
                if (sn.endsWith("_side") || sn.endsWith("_snow") || sn.contains("side_overlay"))
                    faces[(id * 6 + f) * FACE_INTS + 7] = 1;
            }
            for (int f = 0; f < 6; f++) {
                int at4 = (id * 6 + f) * FACE_INTS;
                TintProbe.Result r = probe[f];
                boolean follows = r != null && kind != 0 && r.kind() == kind;
                faces[at4 + 4] = r == null ? 0xFFFFFFFF : rgba(follows ? r.colour() : r.plains());
                faces[at4 + 6] = follows ? 1 : 0;
            }
            top = faceColour(model, state, Direction.UP, tinted, 0);
            side = faceColour(model, state, Direction.NORTH, tinted, 1);
            bottom = faceColour(model, state, Direction.DOWN, tinted, 2);
            // material colours (the untextured fallback): fixed tints baked in, biome tints left to the shader
            int[] slotFace = {3, 4, 2};
            int[] cols = {top, side, bottom};
            for (int i = 0; i < 3; i++) {
                TintProbe.Result r = probe[slotFace[i]];
                if (!tinted[i] || r == null) continue;
                if (kind != 0 && r.kind() == kind) continue; // the shader applies biome colour x multiplier
                cols[i] = multiply(cols[i], r.plains() & 0xFFFFFF);
            }
            top = cols[0];
            side = cols[1];
            bottom = cols[2];
            if (kind != 0) {
                flags |= kind << 2;
                if (probe[4] != null && probe[4].kind() == kind) flags |= TINT_SIDES;
            }
            if (state.getBlock() instanceof LeavesBlock) flags |= LEAVES;
            if (state.getLightEmission() >= 10) flags |= EMISSIVE;
        }
        blocks[at] = top;
        blocks[at + 1] = side;
        blocks[at + 2] = bottom;
        blocks[at + 3] = flags;
    }

    /**
     * The model's quads that show on this side of the block, largest first. Only quads facing {@code dir} count: a
     * quad's cull face says nothing about which way it faces (Round Trees' logs cull their ring caps with the side,
     * so the first quad culled with the north side was a top texture).
     */
    private static List<BakedQuad> facing(BakedModel model, BlockState state, Direction dir) {
        List<BakedQuad> out = new java.util.ArrayList<>();
        for (BakedQuad q : model.getQuads(state, dir, RandomSource.create(42))) if (q.getDirection() == dir) out.add(q);
        for (BakedQuad q : model.getQuads(state, null, RandomSource.create(42))) if (q.getDirection() == dir) out.add(q);
        out.sort((a, b) -> Float.compare(area(b), area(a)));
        return out;
    }

    /** Area of a quad in block units (positions are the first three floats of each eight-int vertex). */
    private static float area(BakedQuad q) {
        int[] v = q.getVertices();
        int stride = v.length / 4;
        float[] p = new float[12];
        for (int i = 0; i < 4; i++)
            for (int k = 0; k < 3; k++) p[i * 3 + k] = Float.intBitsToFloat(v[i * stride + k]);
        float ax = p[6] - p[0], ay = p[7] - p[1], az = p[8] - p[2];
        float bx = p[9] - p[3], by = p[10] - p[4], bz = p[11] - p[5];
        float cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
        return (float) Math.sqrt(cx * cx + cy * cy + cz * cz) * 0.5f;
    }

    /**
     * The face's textures from the model: the largest untinted quad facing that way as base, a tinted one over it as
     * overlay. @return the tint index of the tinted quad drawn on this face, or -1 when nothing on it is tinted
     */
    private int faceTex(int id, int face, BakedModel model, BlockState state) {
        Direction dir = FACE_ORDER[face];
        List<BakedQuad> quads = facing(model, state, dir);
        if (quads.isEmpty()) {
            TextureAtlasSprite p = model.getParticleIcon();
            faceTex(id, face, p, null, false, -1, average(p));
            return -1;
        }
        BakedQuad base = quads.get(0), overlay = null;
        for (BakedQuad q : quads) if (!q.isTinted()) { base = q; break; }
        if (!base.isTinted()) for (BakedQuad q : quads) if (q.isTinted() && q != base) { overlay = q; break; }
        faceTex(id, face, base.getSprite(), overlay == null ? null : overlay.getSprite(), base.isTinted(), -1, average(base.getSprite()));
        return base.isTinted() ? base.getTintIndex() : overlay != null ? overlay.getTintIndex() : -1;
    }

    /** Base sprite of each face of the block being described (for the cap test). */
    private final TextureAtlasSprite[] baseOf = new TextureAtlasSprite[6];

    private void faceTex(int id, int face, TextureAtlasSprite base, TextureAtlasSprite overlay, boolean baseTinted, int fixedTint, int avg) {
        int at = (id * 6 + face) * FACE_INTS;
        baseOf[face] = base;
        if (base == null) {
            java.util.Arrays.fill(faces, at, at + FACE_INTS, 0);
            faces[at + 5] = avg;
            return;
        }
        faces[at] = unorm(base.getU0()) | unorm(base.getV0()) << 16;
        faces[at + 1] = (unorm(base.getU1() - base.getU0()) & 0x7FFF) | (unorm(base.getV1() - base.getV0()) & 0x7FFF) << 15
                | (baseTinted ? 1 << 30 : 0) | (overlay != null ? 1 << 31 : 0);
        faces[at + 2] = overlay == null ? 0 : unorm(overlay.getU0()) | unorm(overlay.getV0()) << 16;
        faces[at + 3] = overlay == null ? 0 : unorm(overlay.getU1() - overlay.getU0()) | unorm(overlay.getV1() - overlay.getV0()) << 16;
        faces[at + 4] = fixedTint == -1 ? 0xFFFFFFFF : rgba(fixedTint);
        faces[at + 5] = avg;
        faces[at + 6] = faces[at + 7] = 0; // 6: 1 when this face follows the block's biome tint (set by describe)
    }

    private static int unorm(float f) {
        return Math.round(Math.max(0f, Math.min(1f, f)) * 65535f) & 0xFFFF;
    }

    /**
     * {@code /vistac tints}: every block in the game (default state), how its faces are tinted and what colour they come
     * out, to {@code vista-tints.txt} in the game folder. Lines marked GREY? have a grey texture with nothing tinting it
     * (they would show grey far away); FALLBACK means the provider failed in the stand-in level and names decided.
     * @return a one-line summary
     */
    public String tintReport() {
        StringBuilder out = new StringBuilder("# block | kind (0 fixed, 1 grass, 2 foliage, 3 water) | face tint (RGB) | plains colour | top texture average | notes\n");
        int blocks = 0, tintedBlocks = 0, fallback = 0, grey = 0;
        for (var block : BuiltInRegistries.BLOCK) {
            BlockState state = block.defaultBlockState();
            String name = BuiltInRegistries.BLOCK.getKey(block).toString();
            blocks++;
            BakedModel model;
            try {
                model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            } catch (RuntimeException e) {
                continue;
            }
            int ti = -1;
            int avg = 0;
            for (Direction d : new Direction[]{Direction.UP, Direction.NORTH}) {
                List<BakedQuad> q = facing(model, state, d);
                if (q.isEmpty()) continue;
                if (avg == 0) avg = average(q.get(0).getSprite());
                for (BakedQuad x : q) if (x.isTinted()) { ti = x.getTintIndex(); break; }
                if (ti >= 0) break;
            }
            if (avg == 0) avg = average(model.getParticleIcon());
            int r = avg & 255, g = avg >> 8 & 255, b = avg >> 16 & 255;
            boolean greyTex = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) < 18;
            String notes = "";
            String kind = "-", tint = "-", plains = "-";
            if (ti >= 0) {
                tintedBlocks++;
                TintProbe.Result p = TintProbe.probe(state, ti);
                if (p == null) {
                    fallback++;
                    notes += " FALLBACK(" + tintFor(state, name) + ")";
                } else {
                    kind = String.valueOf(p.kind());
                    tint = String.format("%06X", p.colour() & 0xFFFFFF);
                    plains = String.format("%06X", p.plains() & 0xFFFFFF);
                }
            } else if (greyTex && (name.contains("leaves") || name.contains("grass") || name.contains("vine") || name.contains("fern"))) {
                grey++;
                notes += " GREY?";
            }
            out.append(name).append(" | ").append(kind).append(" | ").append(tint).append(" | ").append(plains)
                    .append(" | ").append(String.format("%02X%02X%02X", r, g, b)).append(notes).append('\n');
        }
        try {
            java.nio.file.Files.writeString(Minecraft.getInstance().gameDirectory.toPath().resolve("iroh-lod-tints.txt"), out);
        } catch (java.io.IOException e) {
            return "Distant Terrain tints: could not write the report: " + e;
        }
        return "Distant Terrain tints: " + blocks + " blocks, " + tintedBlocks + " tinted, " + fallback + " fell back to names, "
                + grey + " grey and untinted (see iroh-lod-tints.txt)";
    }

    private static int tintFor(BlockState state, String name) {
        String path = name.contains("[") ? name.substring(0, name.indexOf('[')) : name;
        if (path.endsWith("birch_leaves") || path.endsWith("spruce_leaves") || path.endsWith("mangrove_leaves")) return 0;
        if (state.getBlock() instanceof LeavesBlock || path.contains("leaves") || path.contains("vine")) return TINT_FOLIAGE;
        if (path.contains("grass") || path.contains("fern") || path.contains("sugar_cane")) return TINT_GRASS;
        if (path.contains("water") || path.contains("cauldron")) return TINT_WATER;
        return 0;
    }

    private int faceColour(BakedModel model, BlockState state, Direction dir, boolean[] tinted, int slot) {
        List<BakedQuad> quads = facing(model, state, dir);
        if (quads.isEmpty()) quads = model.getQuads(state, null, RandomSource.create(42));
        if (quads.isEmpty()) return average(model.getParticleIcon());
        long r = 0, g = 0, b = 0;
        for (BakedQuad q : quads) {
            int c = average(q.getSprite());
            r += c & 255;
            g += c >> 8 & 255;
            b += c >> 16 & 255;
            if (q.isTinted()) tinted[slot] = true;
        }
        int n = quads.size();
        return (int) (r / n) | (int) (g / n) << 8 | (int) (b / n) << 16 | 0xFF000000;
    }

    private static TextureAtlasSprite atlasSprite(String path) {
        try {
            return Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS)
                    .getSprite(ResourceLocation.withDefaultNamespace(path));
        } catch (Exception e) {
            return null;
        }
    }

    /** Average of the sprite's first frame over its visible pixels, as RGBA8 with red in the low byte. */
    private int average(TextureAtlasSprite sprite) {
        Integer cached = spriteColours.get(sprite);
        if (cached != null) return cached;
        int out = 0xFF808080;
        NativeImage img = sprite.contents().originalImage;
        if (img != null) {
            long r = 0, g = 0, b = 0, n = 0;
            int w = Math.min(sprite.contents().width(), img.getWidth()), h = Math.min(sprite.contents().height(), img.getHeight());
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    int p = img.getPixelRGBA(x, y); // ABGR: red in the low byte
                    int a = p >>> 24;
                    if (a < 16) continue;
                    r += p & 255;
                    g += p >> 8 & 255;
                    b += p >> 16 & 255;
                    n++;
                }
            if (n > 0) out = (int) (r / n) | (int) (g / n) << 8 | (int) (b / n) << 16 | 0xFF000000;
        }
        spriteColours.put(sprite, out);
        return out;
    }

    /** 0xRRGGBB to RGBA8 with red in the low byte. */
    static int rgba(int rgb) {
        return (rgb >> 16 & 255) | (rgb >> 8 & 255) << 8 | (rgb & 255) << 16 | 0xFF000000;
    }

    private static int multiply(int rgbaColour, int rgb) {
        int r = (rgbaColour & 255) * (rgb >> 16 & 255) / 255;
        int g = (rgbaColour >> 8 & 255) * (rgb >> 8 & 255) / 255;
        int b = (rgbaColour >> 16 & 255) * (rgb & 255) / 255;
        return r | g << 8 | b << 16 | 0xFF000000;
    }

    static Registry<Biome> biomeRegistry() {
        var level = Minecraft.getInstance().level;
        return level == null ? null : level.registryAccess().registryOrThrow(Registries.BIOME);
    }
}
