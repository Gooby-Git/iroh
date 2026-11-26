package dev.elemore.iroh.anim.inst;

import dev.elemore.iroh.anim.render.AnimCapture;
import dev.elemore.iroh.anim.render.AnimQuads;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.vulkanmod.render.chunk.buffer.AreaBuffer;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.render.vertex.VertexBuilder;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.IdentityHashMap;

/**
 * FWA-6: one static vertex buffer range per animated block state (hanging lantern, upright chain, ...), baked on the
 * render thread the first time a state is wanted after a world or resource change, with the section mesher's own
 * per-block path ({@link AnimCapture}) against a one-block world: same quads, uv, shade (incl. shade hooks and the RT
 * tint-only rule), FSR-Q7b sprite bit as the mesher writes for that block in open air. The light is NOT in the model
 * (0, sprite bit only): the instance carries the block's light. Vertices are the compressed terrain vertex at block
 * origin (0, 0, 0); per layer one contiguous run.
 *
 * <p>Mesh workers read {@link #idOf} from an immutable published map (no lock); new ids are appended, never moved.
 */
public final class InstModels {
    public static final int LAYERS = TerrainRenderType.VALUES.length;
    /** a model with more quads stays in the static mesh */
    static final int MAX_QUADS = 256;

    private static volatile IdentityHashMap<BlockState, Integer> published = new IdentityHashMap<>();

    private final IdentityHashMap<BlockState, Integer> ids = new IdentityHashMap<>();
    private final IdentityHashMap<BlockState, Boolean> refused = new IdentityHashMap<>();
    private final long[] ranges = new long[InstRecord.MAX_MODELS * LAYERS];
    private int next;
    private AreaBuffer buffer;
    private AnimCapture capture;
    private long scratch;
    private int scratchCap;
    /** largest vertex run of any model (the quad index buffer must cover it) */
    public int maxVertices;

    /** the model id a mesh worker uses for a state (-1: none yet) */
    public static int idOf(BlockState state) {
        Integer id = published.get(state);
        return id == null ? -1 : id;
    }

    public long range(int model, int layer) {
        return model < 0 || model >= next ? 0 : ranges[model * LAYERS + layer];
    }

    public AreaBuffer buffer() {
        return buffer;
    }

    /** render thread: the id of {@code state}'s model, baking and uploading it on first use; -1 = not instanced */
    public int ensure(BlockState state) {
        Integer id = ids.get(state);
        if (id != null)
            return id;
        if (refused.containsKey(state) || next >= InstRecord.MAX_MODELS)
            return -1;
        AnimQuads q;
        try {
            if (capture == null)
                capture = new AnimCapture();
            q = capture.capture(new OneBlock(state), state, OneBlock.AT, -1);
        } catch (RuntimeException e) {
            q = null;
        }
        if (q == null || q.count == 0 || q.count > MAX_QUADS || !opaqueLayers(q)) {
            refused.put(state, Boolean.TRUE);
            return -1;
        }
        int m = next++;
        int bytes = q.count * 4 * 16;
        if (bytes > scratchCap) {
            scratch = scratch == 0 ? MemoryUtil.nmemAlloc(bytes) : MemoryUtil.nmemRealloc(scratch, bytes);
            scratchCap = bytes;
        }
        int[] layerFirst = new int[LAYERS], layerCount = new int[LAYERS];
        int v = write(q, scratch, layerFirst, layerCount);
        if (buffer == null)
            buffer = new AreaBuffer(AreaBuffer.Usage.VERTEX, 4096, 16);
        var seg = buffer.upload(MemoryUtil.memByteBuffer(scratch, v * 16), -1, 0x7F000000L + m);
        int base = seg.getOffset() / 16;
        for (int l = 0; l < LAYERS; l++) {
            ranges[m * LAYERS + l] = layerCount[l] == 0 ? 0 : (long) (base + layerFirst[l]) << 32 | layerCount[l];
            maxVertices = Math.max(maxVertices, layerCount[l]);
        }
        ids.put(state, m);
        IdentityHashMap<BlockState, Integer> p = new IdentityHashMap<>(published);
        p.put(state, m);
        published = p;
        return m;
    }

    private static boolean opaqueLayers(AnimQuads q) {
        for (int k = 0; k < q.count; k++) {
            int l = q.layer[k];
            if (l == TerrainRenderType.TRANSLUCENT.ordinal() || l == TerrainRenderType.TRIPWIRE.ordinal())
                return false;
        }
        return true;
    }

    /**
     * The model's vertices as the mesher writes them (CompressedVertexBuilder), at block origin, grouped by layer; light 0
     * but the FSR-Q7b sprite bit. Returns the vertex count. Shared with the tests (animInstReplay).
     */
    public static int write(AnimQuads q, long ptr, int[] layerFirst, int[] layerCount) {
        VertexBuilder.CompressedVertexBuilder vb = new VertexBuilder.CompressedVertexBuilder();
        int v = 0;
        for (int l = 0; l < LAYERS; l++) {
            layerFirst[l] = v;
            for (int k = 0; k < q.count; k++) {
                if (q.layer[k] != l) continue;
                for (int i = 0; i < 4; i++) {
                    int j = k * 4 + i;
                    int spriteOnly = q.light[j] & VertexBuilder.CompressedVertexBuilder.SPRITE_LIGHT_BIT;
                    vb.vertex(ptr + v * 16L, (q.baseX - (int) Math.floor(q.baseX)) + q.pos[j * 3], (q.baseY - (int) Math.floor(q.baseY)) + q.pos[j * 3 + 1],
                            (q.baseZ - (int) Math.floor(q.baseZ)) + q.pos[j * 3 + 2], q.color[j], q.uv[j * 2], q.uv[j * 2 + 1], spriteOnly, q.packedNormal[k]);
                    v++;
                }
            }
            layerCount[l] = v - layerFirst[l];
        }
        return v;
    }

    /** world change or resource reload: every model is baked again on demand (ids restart) */
    public void clear() {
        ids.clear();
        refused.clear();
        published = new IdentityHashMap<>();
        java.util.Arrays.fill(ranges, 0, Math.max(0, next) * LAYERS, 0);
        next = 0;
        maxVertices = 0;
        if (buffer != null) {
            buffer.freeBuffer(); // retired: frames in flight may still read it
            buffer = null;
        }
        capture = null; // the light pipelines follow the AO option
    }

    public int count() {
        return next;
    }

    /**
     * The block alone at {@link #AT} in open air, in the live level's dimension (shade, height): what the mesher sees
     * for a lantern hanging in a room's air, minus neighbours (no AO from walls).
     */
    static final class OneBlock implements BlockAndTintGetter {
        static final BlockPos AT = new BlockPos(0, 64, 0);
        private final BlockState state;

        OneBlock(BlockState state) {
            this.state = state;
        }

        private static net.minecraft.client.multiplayer.ClientLevel level() {
            return Minecraft.getInstance().level;
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            var l = level();
            if (l != null)
                return l.getShade(direction, shade);
            if (!shade) return 1f;
            return switch (direction) {
                case DOWN -> 0.5f;
                case UP -> 1f;
                case NORTH, SOUTH -> 0.8f;
                default -> 0.6f;
            };
        }

        @Override
        public LevelLightEngine getLightEngine() {
            var l = level();
            return l == null ? null : l.getLightEngine();
        }

        @Override
        public int getBrightness(LightLayer layer, BlockPos pos) {
            return layer == LightLayer.SKY ? 15 : AT.equals(pos) ? state.getLightEmission() : 0;
        }

        @Override
        public int getRawBrightness(BlockPos pos, int darken) {
            return Math.max(15 - darken, getBrightness(LightLayer.BLOCK, pos));
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return 0xFFFFFF;
        }

        @Nullable
        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return AT.equals(pos) ? state : Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return AT.equals(pos) ? state.getFluidState() : Fluids.EMPTY.defaultFluidState();
        }

        @Override
        public int getHeight() {
            var l = level();
            return l == null ? 384 : l.getHeight();
        }

        @Override
        public int getMinBuildHeight() {
            var l = level();
            return l == null ? -64 : l.getMinBuildHeight();
        }
    }
}
