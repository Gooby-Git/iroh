package dev.elemore.iroh.anim.inst;

import com.google.gson.JsonObject;
import dev.elemore.iroh.anim.AnimKind;
import dev.elemore.iroh.anim.AnimRegistry;
import dev.elemore.iroh.anim.AnimRuntime;
import dev.elemore.iroh.config.IrohOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.buffer.AreaBuffer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.buffer.IndexBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.vulkan.VK10.*;

/**
 * FWA-6: the Minecraft and Vulkan side of the permanent animation layer ({@link InstCore} holds the rules). Hooks:
 * <ul>
 * <li>BuildTask (mesh worker): {@link #scanFor} once per section (one volatile read when off, then a palette check),
 *     {@link #candidateCode} / {@link #light} per block only in sections whose palette holds a candidate;</li>
 * <li>TaskDispatcher.doSectionUpdate: {@link #sectionBuilt} when a build lands;</li>
 * <li>RenderSection.reset: {@link #sectionReset};</li>
 * <li>AnimHooks.onBlockUpdated (ClientLevel.sendBlockUpdated): {@link #blockChanged};</li>
 * <li>WorldRenderer.setupRenderer end: {@link #frame}; WorldRenderer.renderSectionLayer: {@link #drawLayer} after the
 *     layer's terrain; setLevel / allChanged: {@link #reset}.</li>
 * </ul>
 * Inactive (master off, the stock FWA mod present, shader pack FULL mode, ray-traced look, or a failure): workers collect
 * nothing, no block is hidden, nothing is drawn; per frame a few field reads remain. Both kinds off: nothing hidden or drawn,
 * but workers still report candidates (palette check first), so switching a kind on rebuilds only the sections holding one.
 */
public final class InstLayer {
    private InstLayer() {}

    /** workers collect candidates (read once per section build) */
    public static volatile boolean collect;
    /** sections own instances: {@link #drawLayer} has work (plain: render thread) */
    public static boolean live;
    /** set once the world renderer exists; {@link #frame} runs from then on */
    public static boolean armed;

    private static InstCore core;
    private static final InstModels MODELS = new InstModels();
    private static AreaBuffer instances;
    private static GraphicsPipeline pipeline, pipelineVoxel;
    private static boolean failed;
    private static final ByteBuffer PUSH = MemoryUtil.memAlloc(32);
    private static final long T0 = System.nanoTime();
    private static float time, swingScale;
    private static double camX, camY, camZ;
    private static VkCommandBuffer cmd;
    private static GraphicsPipeline bound;
    public static int drawsLastFrame, sectionsLastFrame;

    public static void install() {
        armed = true;
    }

    private static InstCore core() {
        if (core == null)
            core = new InstCore(ENV);
        return core;
    }

    // ------------------------------------------------------------------------------------------------ candidates

    /** cached per Block: InstRules.LANTERN / CHAIN for the block's kind, else -1 */
    private static final ConcurrentHashMap<Block, Integer> KIND = new ConcurrentHashMap<>();

    /** InstRules.CHAIN (upright chain) / LANTERN (hanging lantern) / -1 for anything else. Any thread. */
    public static int candidateCode(BlockState state) {
        Block b = state.getBlock();
        Integer k = KIND.get(b);
        if (k == null) {
            AnimKind kind = AnimRegistry.kindOf(b, BuiltInRegistries.BLOCK.getKey(b).toString());
            k = kind == AnimKind.LANTERN ? InstRules.LANTERN : kind == AnimKind.CHAIN ? InstRules.CHAIN : -1;
            KIND.put(b, k);
        }
        int c = k;
        if (c == InstRules.LANTERN)
            return state.hasProperty(BlockStateProperties.HANGING) && state.getValue(BlockStateProperties.HANGING) ? c : -1;
        if (c == InstRules.CHAIN)
            return state.hasProperty(BlockStateProperties.AXIS) && state.getValue(BlockStateProperties.AXIS) == Direction.Axis.Y ? c : -1;
        return -1;
    }

    private static final java.util.function.Predicate<BlockState> IS_CANDIDATE = s -> candidateCode(s) >= 0;

    /** mesh worker, once per section: a scan to fill, or null (layer off, or no candidate in the section's palette) */
    public static InstScan scanFor(RenderRegion region) {
        if (!collect || region == null || !region.centreMaybeHas(IS_CANDIDATE))
            return null;
        return new InstScan();
    }

    /** mesh worker: the block's light as the flat-lit mesh uses it for faces inside the block */
    public static int light(RenderRegion region, BlockState state, BlockPos pos) {
        return LevelRenderer.getLightColor(region, state, pos);
    }

    // ------------------------------------------------------------------------------------------------ render thread hooks

    /** a build of {@code section} landed; {@code scan} = its candidates (null: none) */
    public static void sectionBuilt(RenderSection section, InstScan scan) {
        if (core == null && scan == null)
            return;
        InstCore.Sec s = core().sectionBuilt(section, section.xOffset(), section.yOffset(), section.zOffset(), scan);
        section.animInst = s;
        live = core.anyDrawable();
    }

    /** RenderSection.reset (relocation in the grid): its list and hidden blocks go */
    public static void sectionReset(RenderSection section) {
        Object s = section.animInst;
        section.animInst = null;
        if (core != null && s instanceof InstCore.Sec sec)
            core.sectionReset(sec);
        live = core != null && core.anyDrawable();
    }

    /** ClientLevel.sendBlockUpdated (the level already holds the new state) */
    public static void blockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (core == null || !collect)
            return;
        int oc = candidateCode(oldState), nc = candidateCode(newState);
        if (oc < 0 && nc < 0 && core.sectionCount() == 0)
            return;
        core.blockChanged(pos.getX(), pos.getY(), pos.getZ(), oc, nc, newState);
    }

    /** world change, grid rebuild, resource reload: drop everything (sections rebuild and report again) */
    public static void reset() {
        if (core != null)
            core.clear();
        MODELS.clear();
        if (instances != null) {
            instances.freeBuffer();
            instances = null;
        }
        live = false;
    }

    /** end of WorldRenderer.setupRenderer: settings, radius, parameter refresh; the swing clock */
    public static void frame(double cx, double cy, double cz) {
        var c = IrohOptions.config();
        boolean act = !failed && AnimRuntime.active() && PipelineManager.terrainVertexFormat == CustomVertexFormat.COMPRESSED_TERRAIN
                && !dev.elemore.iroh.shaderpack.runtime.PackStartup.FULL && !dev.elemore.iroh.rt.game.RtSwitch.lookRayTraced();
        InstCore k = core();
        boolean wasCollecting = k.collecting();
        k.camera(cx, cy, cz);
        k.configure(act, c.animLantern, c.animChain, Math.max(8, Math.min(128, c.animPermanentDistance)));
        boolean now = k.collecting();
        if (now != collect)
            collect = now;
        if (now && !wasCollecting) // turned on (also the first world frame: its first builds may have started before): sections report again
            ENV.remeshAll();
        k.frame(8);
        live = k.anyDrawable();
        if (!live)
            return;
        camX = cx;
        camY = cy;
        camZ = cz;
        time = (float) (((System.nanoTime() - T0) / 1e9) % InstRules.TIME_WRAP);
        float scale = Math.max(0, c.animSwingIntensity) / 100f;
        ClientLevel level = Minecraft.getInstance().level;
        if (c.animSwingWeather && level != null)
            scale *= 1f + level.getRainLevel(1f) + level.getThunderLevel(1f);
        swingScale = scale;
    }

    // ------------------------------------------------------------------------------------------------ drawing

    private static GraphicsPipeline pipeline(boolean voxel) {
        GraphicsPipeline p = voxel ? pipelineVoxel : pipeline;
        if (p != null)
            return p;
        Pipeline.Builder b = new Pipeline.Builder(CustomVertexFormat.COMPRESSED_TERRAIN, "anim_inst");
        JsonObject config = ShaderLoadUtil.getJsonConfig("basic", "anim_inst");
        b.parseBindings(config);
        b.setInstanceInput(1);
        ShaderLoadUtil.loadShaders(b, config, "anim_inst", "basic", voxel ? PipelineManager.VOXEL_SPRITES_DEFINE : null);
        p = b.createGraphicsPipeline();
        if (voxel) pipelineVoxel = p;
        else pipeline = p;
        return p;
    }

    /**
     * WorldRenderer.renderSectionLayer, right after layer {@code t}'s terrain (render type state, MVP, cut-out uniform
     * set): one instanced draw per model run of every visible section that owns instances.
     */
    public static void drawLayer(TerrainRenderType t, double cx, double cy, double cz) {
        InstCore k = core;
        AreaBuffer inst = instances, models = MODELS.buffer();
        if (k == null || inst == null || models == null || failed)
            return;
        VkCommandBuffer c = Renderer.getCommandBuffer();
        if (c == null)
            return;
        WorldRenderer wr = WorldRenderer.getInstance();
        if (wr == null)
            return;
        visibleFrame = wr.getLastFrame();
        GraphicsPipeline p;
        try {
            p = pipeline(t != TerrainRenderType.TRANSLUCENT && PipelineManager.spriteFrame());
        } catch (RuntimeException e) {
            fail("pipeline: " + e);
            return;
        }
        cmd = c;
        bound = p;
        boundReady = false;
        camX = cx;
        camY = cy;
        camZ = cz;
        drawsLastFrame = k.plan(t.ordinal(), VISIBLE, SINK);
        sectionsLastFrame = k.sectionsLastPlan;
        cmd = null;
        bound = null;
    }

    private static short visibleFrame;
    private static boolean boundReady;

    private static final InstCore.Visibility VISIBLE = owner -> owner instanceof RenderSection s && s.lastVisibleFrame == visibleFrame;

    private static final InstCore.DrawSink SINK = (ox, oy, oz, firstVertex, vertexCount, firstInstance, instanceCount) -> {
        VkCommandBuffer c = cmd;
        GraphicsPipeline p = bound;
        if (!boundReady) {
            Renderer renderer = Renderer.getInstance();
            renderer.bindGraphicsPipeline(p);
            VTextureSelector.bindShaderTextures(p);
            renderer.uploadAndBindUBOs(p);
            var aib = Renderer.getDrawer().getQuadsIndexBuffer();
            aib.checkCapacity(Math.max(4, MODELS.maxVertices));
            IndexBuffer ib = aib.getIndexBuffer(); // re-read after checkCapacity (it may have been replaced)
            Renderer.getDrawer().bindIndexBuffer(c, ib, ib.indexType.value);
            try (MemoryStack s = MemoryStack.stackPush()) {
                vkCmdBindVertexBuffers(c, 0, s.longs(MODELS.buffer().getId(), instances.getId()), s.longs(0L, 0L));
            }
            boundReady = true;
        }
        float po = DrawBuffers.POS_OFFSET;
        PUSH.putFloat(0, (float) (ox + po - camX));
        PUSH.putFloat(4, (float) (oy + po - camY));
        PUSH.putFloat(8, (float) (oz + po - camZ));
        PUSH.putFloat(12, time);
        PUSH.putFloat(16, swingScale);
        PUSH.putFloat(20, core.radius());
        PUSH.putFloat(24, 1f / 8f);
        PUSH.putFloat(28, 0f);
        vkCmdPushConstants(c, p.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, PUSH);
        vkCmdDrawIndexed(c, vertexCount / 4 * 6, instanceCount, 0, firstVertex, firstInstance);
    };

    private static void fail(String why) {
        if (!failed)
            IrohOptions.LOGGER.warn("Iroh anim: the swinging lantern/chain layer is off for this session ({}); lanterns and chains stay static", why);
        failed = true;
    }

    /** debug line */
    public static String stats() {
        InstCore k = core;
        return k == null ? "animInst: off" : "animInst: " + (collect ? "on" : "off") + " sections " + k.sectionCount() + " lists " + k.drawableCount()
                + " instances " + k.instanceCount() + " models " + MODELS.count() + " draws " + drawsLastFrame + " in " + sectionsLastFrame
                + " remesh " + k.remeshes + " uploads " + k.uploads;
    }

    // ------------------------------------------------------------------------------------------------ the game's Env

    private static final BlockPos.MutableBlockPos MPOS = new BlockPos.MutableBlockPos();

    private static final InstCore.Env ENV = new InstCore.Env() {
        @Override
        public int code(int x, int y, int z) {
            ClientLevel level = Minecraft.getInstance().level;
            if (level == null)
                return InstRules.AIR;
            BlockState st = level.getBlockState(MPOS.set(x, y, z));
            int c = candidateCode(st);
            if (c >= 0)
                return c;
            if (st.isAir())
                return InstRules.AIR;
            return st.getCollisionShape(level, MPOS).isEmpty() ? InstRules.AIR : InstRules.SOLID;
        }

        @Override
        public void remesh(int ox, int oy, int oz) {
            WorldRenderer wr = WorldRenderer.getInstance();
            if (wr != null)
                wr.animRemeshLazy(ox >> 4, oy >> 4, oz >> 4);
        }

        @Override
        public void remeshAll() {
            WorldRenderer wr = WorldRenderer.getInstance();
            if (wr != null)
                wr.animRemeshAll();
        }

        @Override
        public int upload(long owner, long ptr, int count, int old) {
            if (instances == null)
                instances = new AreaBuffer(AreaBuffer.Usage.VERTEX, 4096, InstRecord.BYTES);
            var seg = instances.upload(MemoryUtil.memByteBuffer(ptr, count * InstRecord.BYTES), old, owner);
            return seg.getOffset() / InstRecord.BYTES;
        }

        @Override
        public void free(long owner, int handle) {
            if (instances != null)
                instances.freeOwnedDeferred(handle, owner);
        }

        @Override
        public int ensureModel(Object state) {
            if (!(state instanceof BlockState st))
                return -1;
            try {
                return MODELS.ensure(st);
            } catch (RuntimeException e) {
                fail("model: " + e);
                return -1;
            }
        }

        @Override
        public long modelRange(int model, int layer) {
            return MODELS.range(model, layer);
        }
    };
}
