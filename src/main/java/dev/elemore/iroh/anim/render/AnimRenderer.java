package dev.elemore.iroh.anim.render;

import dev.elemore.iroh.anim.AnimEasing;
import dev.elemore.iroh.anim.AnimHooks;
import dev.elemore.iroh.anim.AnimPlan;
import dev.elemore.iroh.anim.AnimRuntime;
import dev.elemore.iroh.anim.AnimSectionMask;
import dev.elemore.iroh.config.IrohOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.render.vertex.VertexBuilder;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.buffer.IndexBuffer;
import net.vulkanmod.vulkan.memory.buffer.IndirectBuffer;
import net.vulkanmod.vulkan.memory.buffer.VertexBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * FWA-3: the Minecraft side of the block-animation overlay. Render thread only.
 *
 * <p>Hooks (each a plain static field test, so an idle frame costs one read of {@link #live} and nothing else):
 * <ul>
 * <li>{@link AnimHooks} sink: a one-shot plan captures the NEW state's quads with the mesher's own path
 *     ({@link AnimCapture}) and starts / retargets the overlay entry;</li>
 * <li>{@code WorldRenderer.setupRenderer} end: {@link #frame()} advances every animation and writes this frame's vertices;</li>
 * <li>{@code WorldRenderer.renderSectionLayer}: {@link #drawLayer} draws a layer's overlay right after that layer's terrain,
 *     with the terrain pipeline (same shader, fog, lightmap, alpha cut-out as the static mesh);</li>
 * <li>{@code WorldRenderer.collectPackTerrain} (shader pack FULL mode, raster terrain off): {@link #collectPack} hands the
 *     overlay to the frame executor as indexed-indirect "wide-terrain" batches over Iroh's vertex ring, for the gbuffers
 *     AND the shadow pass, with the block's pack id in the vertex (mc_Entity) as the static mesh has it;</li>
 * <li>{@code TaskDispatcher.doSectionUpdate}: {@link #sectionBuilt} tells the overlay which mask a landed build used.</li>
 * </ul>
 * RT (FWA-PLAN 4.5, owner 2026-11-25 option a): a block hidden for its animation is absent from the BLAS for that time.
 */
public final class AnimRenderer {
    private AnimRenderer() {}

    /** an animation is alive: {@link #frame()} has work (plain field: render thread only) */
    public static boolean live;
    /** {@link #frame()} wrote vertices this frame */
    public static boolean drawPending;
    /** entries wait for a section build: TaskDispatcher calls {@link #sectionBuilt} */
    public static boolean watching;

    private static AnimOverlay overlay;
    private static AnimCapture capture;
    private static final ByteBuffer PUSH = MemoryUtil.memAlloc(12);
    private static long cmdScratch;
    private static int cmdScratchBytes;
    private static ByteBuffer cmdView;

    /** Called once when the world renderer is created: the animation layer goes live (AnimRuntime gate). */
    public static void install() {
        AnimHooks.setSink(AnimRenderer::accept);
        AnimRuntime.setRendererPresent(true);
    }

    static AnimOverlay overlay() {
        if (overlay == null) {
            var fmt = PipelineManager.terrainVertexFormat;
            boolean wide = fmt == CustomVertexFormat.PACK_WIDE_TERRAIN;
            VertexBuilder vb = wide ? new dev.elemore.iroh.shaderpack.mesh.WideVertexBuilder()
                    : fmt == CustomVertexFormat.COMPRESSED_TERRAIN ? new VertexBuilder.CompressedVertexBuilder() : new VertexBuilder.DefaultVertexBuilder();
            overlay = new AnimOverlay(vb, fmt.getVertexSize(), wide, AnimRenderer::remesh);
        }
        return overlay;
    }

    /** ticks (20 per second) on the render clock: smooth whatever the server tick rate */
    static double now() {
        return System.nanoTime() / 50_000_000.0;
    }

    private static void remesh(int x, int y, int z) {
        WorldRenderer wr = WorldRenderer.getInstance();
        if (wr != null)
            wr.animRemesh(x >> 4, y >> 4, z >> 4);
    }

    static void accept(BlockPos pos, List<AnimPlan> plans) {
        for (AnimPlan p : plans) {
            if (p.type() == AnimPlan.Type.ONE_SHOT) {
                startOneShot(pos, p);
                continue;
            }
            // PERMANENT_START / STOP: the instanced layer of FWA-6. The end portal frame's eye also has a one-shot (FWA-4).
            if (p.kind() == dev.elemore.iroh.anim.AnimKind.END_FRAME) {
                var cam = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
                double dx = pos.getX() + 0.5 - cam.x, dy = pos.getY() + 0.5 - cam.y, dz = pos.getZ() + 0.5 - cam.z;
                AnimPlan os = dev.elemore.iroh.anim.kinds.StateKinds.oneShotOf(p,
                        dev.elemore.iroh.anim.AnimSettings.of(IrohOptions.config()), dx * dx + dy * dy + dz * dz);
                if (os != null)
                    startOneShot(pos, os);
            }
        }
    }

    /** the block state a captured {@link dev.elemore.iroh.anim.AnimState} stands for (its block's default state, then its properties) */
    private static BlockState stateOf(dev.elemore.iroh.anim.AnimState s) {
        Block b = BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse(s.blockId()));
        BlockState st = b.defaultBlockState();
        for (net.minecraft.world.level.block.state.properties.Property<?> p : st.getProperties()) {
            String v = s.props().get(p.getName());
            if (v != null)
                st = withValue(st, p, v);
        }
        return st;
    }

    private static <T extends Comparable<T>> BlockState withValue(BlockState st, net.minecraft.world.level.block.state.properties.Property<T> p, String v) {
        return p.getValue(v).map(x -> st.setValue(p, x)).orElse(st);
    }

    private static void startOneShot(BlockPos pos, AnimPlan plan) {
        AnimOverlay o = overlay();
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null || !AnimParts.drawable(plan.kind())) {
            o.cancel(pos.getX(), pos.getY(), pos.getZ(), now());
            return;
        }
        BlockState state = level.getBlockState(pos); // sendBlockUpdated runs after the chunk holds the new state
        AnimParts parts = new AnimParts();
        AnimQuads quads = null;
        try {
            if (parts.set(plan.kind(), plan.from(), plan.to())) {
                if (capture == null)
                    capture = new AnimCapture();
                AnimQuads nq = capture.capture(level, state, pos, blockId(state.getBlock()));
                // FWA-4: parts that only the old model has (a book leaving a shelf, flames going out) come from its capture
                AnimQuads oq = nq != null && parts.usesOld() ? capture.capture(level, stateOf(plan.from()), pos, nq.blockId) : null;
                quads = nq == null ? null : parts.assemble(nq, oq);
            }
        } catch (RuntimeException e) {
            IrohOptions.LOGGER.debug("Iroh anim: capture failed at {}: {}", pos, e.toString());
            quads = null;
        }
        if (quads == null || quads.count == 0 || quads.count > 1024) {
            o.cancel(pos.getX(), pos.getY(), pos.getZ(), now());
            return;
        }
        AnimEasing easing;
        try {
            easing = AnimEasing.valueOf(IrohOptions.config().animEasing);
        } catch (RuntimeException e) {
            easing = AnimEasing.DEFAULT;
        }
        o.start(pos.getX(), pos.getY(), pos.getZ(), quads, parts, plan.durationTicks(), easing, now());
        live = o.live();
        watching = o.waiting > 0;
    }

    private static int blockId(Block b) {
        return dev.elemore.iroh.shaderpack.runtime.PackStartup.blockId(b, () -> BuiltInRegistries.BLOCK.getKey(b).toString());
    }

    /** End of WorldRenderer.setupRenderer, only while {@link #live}. */
    public static void frame() {
        AnimOverlay o = overlay;
        if (o == null) {
            live = false;
            return;
        }
        o.frame(now());
        boolean any = false;
        for (AnimBatch b : o.batches)
            any |= b.vertices > 0;
        drawPending = any;
        live = o.live();
        watching = o.waiting > 0;
    }

    /** TaskDispatcher: a section build was uploaded; {@code bits} = the mask it was built with. */
    public static void sectionBuilt(int originX, int originY, int originZ, long[] bits) {
        AnimOverlay o = overlay;
        if (o != null)
            o.onSectionBuilt(originX, originY, originZ, bits);
    }

    /** World change: drop every animation and every hidden block. */
    public static void reset() {
        if (overlay != null)
            overlay.clear();
        AnimSectionMask.clear();
        live = drawPending = watching = false;
    }

    /**
     * Raster: right after layer {@code t}'s terrain (inside renderSectionLayer, render type state set, MVP applied, cut-out
     * uniform set). Per-area terrain pipeline, one indexed draw per animated block with its section's model offset
     * (= DrawBuffers.updateChunkAreaOrigin with the section as the area), base instance 0.
     */
    public static void drawLayer(TerrainRenderType t, double camX, double camY, double camZ) {
        AnimOverlay o = overlay;
        if (o == null)
            return;
        AnimBatch b = o.batches[t.ordinal()];
        if (b.vertices == 0)
            return;
        VkCommandBuffer cmd = Renderer.getCommandBuffer();
        if (cmd == null)
            return;
        Renderer renderer = Renderer.getInstance();
        GraphicsPipeline pipeline = PipelineManager.getTerrainShader(t);
        renderer.bindGraphicsPipeline(pipeline);
        VTextureSelector.bindShaderTextures(pipeline);
        renderer.uploadAndBindUBOs(pipeline);
        VertexBuffer vb = Renderer.getDrawer().getVertexBuffer();
        int vs = b.vertexSize();
        vb.copyBuffer(b.data(), b.bytes, (int) ((vb.getUsedBytes() + vs - 1) / vs * vs));
        var aib = Renderer.getDrawer().getQuadsIndexBuffer();
        int maxRun = 0;
        for (int r = 0; r < b.runs; r++)
            maxRun = Math.max(maxRun, b.runVertices[r]);
        aib.checkCapacity(maxRun);
        IndexBuffer ib = aib.getIndexBuffer(); // re-read after checkCapacity (it may have been replaced)
        try (org.lwjgl.system.MemoryStack s = org.lwjgl.system.MemoryStack.stackPush()) {
            nvkCmdBindVertexBuffers(cmd, 0, 1, s.npointer(vb.getId()), s.npointer(vb.getOffset()));
        }
        Renderer.getDrawer().bindIndexBuffer(cmd, ib, ib.indexType.value);
        float po = DrawBuffers.POS_OFFSET;
        for (int r = 0; r < b.runs; r++) {
            PUSH.putFloat(0, (float) (b.runX[r] + po - camX));
            PUSH.putFloat(4, (float) (b.runY[r] + po - camY));
            PUSH.putFloat(8, (float) (b.runZ[r] + po - camZ));
            vkCmdPushConstants(cmd, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, PUSH);
            vkCmdDrawIndexed(cmd, b.runVertices[r] / 4 * 6, 1, 0, b.runFirst[r], 0);
        }
    }

    /**
     * Shader pack FULL mode (raster terrain is skipped): this frame's overlay as executor geometry. Per animated block and
     * layer one indexed-indirect batch over Iroh's vertex ring ("wide-terrain": the section mesher's 36-byte vertex with
     * the block's pack id), origin = its section minus the camera, for the main passes and, when the executor draws a
     * shadow list this frame, again as "shadow:" + class so the moving block casts its shadow.
     */
    public static void collectPack(List<dev.elemore.iroh.shaderpack.runtime.PackFrameInputs.Geometry> out, IndirectBuffer ib,
                                   double camX, double camY, double camZ, boolean shadow) {
        AnimOverlay o = overlay;
        if (o == null || PipelineManager.terrainVertexFormat != CustomVertexFormat.PACK_WIDE_TERRAIN)
            return;
        var drawer = Renderer.getDrawer();
        var aib = drawer.getQuadsIndexBuffer();
        for (AnimBatch b : o.batches) {
            if (b.vertices == 0)
                continue;
            int maxRun = 0;
            for (int r = 0; r < b.runs; r++)
                maxRun = Math.max(maxRun, b.runVertices[r]);
            aib.checkCapacity(maxRun);
            IndexBuffer quads = aib.getIndexBuffer();
            VertexBuffer vb = drawer.getVertexBuffer();
            int vs = b.vertexSize();
            vb.copyBuffer(b.data(), b.bytes, (int) ((vb.getUsedBytes() + vs - 1) / vs * vs));
            int base = (int) (vb.getOffset() / vs); // the executor binds the buffer at 0: vertexOffset in whole vertices
            int stride = DrawBuffers.packCommandStride();
            int need = b.runs * stride;
            if (cmdScratchBytes < need) {
                cmdScratch = cmdScratch == 0 ? MemoryUtil.nmemAlloc(need) : MemoryUtil.nmemRealloc(cmdScratch, need);
                cmdScratchBytes = need;
                cmdView = MemoryUtil.memByteBuffer(cmdScratch, need);
            }
            MemoryUtil.memSet(cmdScratch, 0, need);
            for (int r = 0; r < b.runs; r++) {
                long c = cmdScratch + (long) r * stride;
                MemoryUtil.memPutInt(c, b.runVertices[r] / 4 * 6); // indexCount
                MemoryUtil.memPutInt(c + 4, 1);                      // instanceCount
                MemoryUtil.memPutInt(c + 8, 0);                      // firstIndex
                MemoryUtil.memPutInt(c + 12, base + b.runFirst[r]); // vertexOffset
                MemoryUtil.memPutInt(c + 16, 0);                     // firstInstance: section offset 0 from the origin
            }
            cmdView.clear().limit(need);
            ib.recordCopyCmd(cmdView);
            long first = ib.getOffset();
            String cls = packClass(TerrainRenderType.VALUES[b.layer]);
            for (int r = 0; r < b.runs; r++) {
                double[] origin = {b.runX[r] - camX, b.runY[r] - camY, b.runZ[r] - camZ};
                var ind = new dev.elemore.iroh.shaderpack.runtime.PackFrameInputs.Indirect(vb.getId(), quads.getId(), quads.indexType.value,
                        ib.getId(), first + (long) r * stride, 1, stride);
                out.add(new dev.elemore.iroh.shaderpack.runtime.PackFrameInputs.Geometry(cls, "wide-terrain", null, 0, origin, ind));
                if (shadow)
                    out.add(new dev.elemore.iroh.shaderpack.runtime.PackFrameInputs.Geometry("shadow:" + cls, "wide-terrain", null, 0, origin, ind));
            }
        }
    }

    /** = WorldRenderer.packClass (the executor's geometry class of a terrain layer) */
    static String packClass(TerrainRenderType t) {
        return switch (t) {
            case SOLID -> "terrain_solid";
            case CUTOUT_MIPPED -> "terrain_cutout_mipped";
            case CUTOUT -> "terrain_cutout";
            case TRANSLUCENT, TRIPWIRE -> "terrain_translucent";
        };
    }

    /** debug line (IrohDebug / F3 later): animations alive, remesh requests and landings */
    public static String stats() {
        AnimOverlay o = overlay;
        return o == null ? "anim: off" : "anim: live " + o.count() + " started " + o.started + " remesh " + o.remeshRequests
                + "/" + o.remeshLanded + " finished " + o.finished + " refused " + o.refused;
    }
}
