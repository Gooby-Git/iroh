package dev.elemore.iroh.deferred;

import dev.elemore.iroh.api.GpuBuffer;
import dev.elemore.iroh.api.GpuTexture;
import dev.elemore.iroh.api.IndirectPipelineHandle;
import dev.elemore.iroh.api.IrohCompute;
import dev.elemore.iroh.api.IrohTargets;
import dev.elemore.iroh.api.RenderTargetHandle;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.VkGpuDevice;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * NR-2: the No-RT shadow resources and the apply pass, Minecraft-free (the game's {@link ShadowFrame} and the lavapipe
 * shadowReplay drive the same object). Owner {@link #OWNER} on api 4: four cascade depth targets (format from
 * DepthFormats.pickShadow, never the main depth's), two main-depth copies (after the opaque terrain / after the entities),
 * one 448-byte shadow block per frame slot, the three draw pipelines of shadow_apply.frag (subtract, multiply, view) built
 * against the main colour / depth formats as the device has them. Casters are drawn by {@link #raster} (raw Vulkan).
 */
public final class ShadowPass implements AutoCloseable {
    public static final String OWNER = "iroh-shadows";
    public static final int BLOCK_BYTES = 448, PUSH_BYTES = 96;

    private final GpuCore core;
    private final VkGpuDevice vk;
    public final ShadowRaster raster;
    public final ShadowSettings.Quality quality;
    public final IrohTargets.Format format;
    public final int size;
    public final RenderTargetHandle[] cascades = new RenderTargetHandle[ShadowMath.CASCADES];
    public final RenderTargetHandle depth0, depth1;
    private final IndirectPipelineHandle sub, mul, view;
    private final GpuBuffer[] blocks;
    private final IrohCompute.Binding[][] bind;
    private final GpuTexture[] tex = new GpuTexture[8];
    private final ByteBuffer block = MemoryUtil.memCalloc(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memCalloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    public final ShadowMath.Cascade[] fit = new ShadowMath.Cascade[ShadowMath.CASCADES];
    public final float[][] viewProj = new float[ShadowMath.CASCADES][];
    public final float[] splits = new float[4];
    private final Matrix4f m = new Matrix4f();
    private int written = -1;
    private boolean closed;

    public ShadowPass(GpuCore core, ShadowSettings.Quality quality, int vkFormat, boolean withView) {
        if (!(core.device instanceof VkGpuDevice d)) throw new IllegalStateException("No-RT shadows need a Vulkan api 4 device");
        this.core = core;
        this.vk = d;
        this.quality = quality;
        this.size = quality.size;
        this.format = IrohTargets.Format.of(vkFormat);
        if (format == null || !format.depth) throw new IllegalArgumentException("shadow format " + vkFormat);
        for (int i = 0; i < fit.length; i++) {
            fit[i] = new ShadowMath.Cascade();
            viewProj[i] = fit[i].viewProj;
        }
        ShadowRaster r = null;
        try {
            // a pass break: creating a target records its UNDEFINED -> GENERAL barrier, and the game builds this pass inside
            // the main render pass (Proctor NR-2 run A: 5 x VUID-vkCmdPipelineBarrier-None-07889 when made in place)
            RenderTargetHandle[] made = new RenderTargetHandle[cascades.length + 2];
            core.runOutsideMainPass(() -> {
                for (int i = 0; i < cascades.length; i++)
                    made[i] = core.createTarget(OWNER, "No-RT shadow cascade " + i, format, size, size, 0);
                made[cascades.length] = core.createTarget(OWNER, "No-RT depth after terrain", IrohTargets.Format.DEPTH32F, 0, 0, 1);
                made[cascades.length + 1] = core.createTarget(OWNER, "No-RT depth after entities", IrohTargets.Format.DEPTH32F, 0, 0, 1);
            });
            for (int i = 0; i < cascades.length; i++) {
                cascades[i] = made[i];
                if (cascades[i] == null) throw new IllegalStateException("cascade refused: " + core.lastRefusal());
            }
            depth0 = made[cascades.length];
            depth1 = made[cascades.length + 1];
            if (depth0 == null || depth1 == null) throw new IllegalStateException("depth copies refused: " + core.lastRefusal());
            IrohTargets.Format c = core.mainColor().format(), dz = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert"), fs = DeferredShaders.source("shadow_apply.frag");
            sub = core.indirectPipeline(OWNER, "shadow subtract", vs, fs, 1, 8, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.SUBTRACT);
            mul = core.indirectPipeline(OWNER, "shadow multiply", vs, fs, 1, 8, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.MULTIPLY);
            view = withView ? core.indirectPipeline(OWNER, "shadow view", vs, fs, 1, 8, PUSH_BYTES, c, dz, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.NONE) : null;
            int frames = Math.max(1, core.framesInFlight());
            blocks = new GpuBuffer[frames];
            bind = new IrohCompute.Binding[frames][];
            for (int i = 0; i < frames; i++) {
                blocks[i] = core.createBuffer(OWNER, "shadow block " + i, BLOCK_BYTES, GpuCore.STORAGE);
                if (blocks[i] == null) throw new IllegalStateException("shadow block refused: " + core.lastRefusal());
                bind[i] = new IrohCompute.Binding[]{IrohCompute.Binding.read(blocks[i])};
            }
            r = new ShadowRaster(d.rawDevice(), vkFormat, frames);
        } catch (RuntimeException | LinkageError e) {
            core.freeOwner(OWNER);
            MemoryUtil.memFree(block);
            MemoryUtil.memFree(push);
            throw e;
        }
        raster = r;
    }

    public long bytes() {
        return core.ownerBytes(OWNER);
    }

    /** the attachment view of cascade {@code c} (depth-only formats: also the sampled view) */
    public long cascadeView(int c) {
        return ((VkGpuDevice.VkImg) core.nativeImage(cascades[c])).view;
    }

    public org.lwjgl.vulkan.VkCommandBuffer commands() {
        return vk.rawCommandBuffer();
    }

    public void rawBound() {
        vk.rawPipelineBound();
    }

    /**
     * Fits the four cascades (ShadowMath.fit) to this camera: {@code cam} absolute, {@code fwd} the unit view direction,
     * slopes from the projection, cascades 0..2 to {@code nearDistance}, cascade 3 to {@code lastFar}.
     */
    public void fitCascades(double[] cam, double[] fwd, double tanX, double tanY, double overscan, double nearDistance, double lastFar, double[] light) {
        ShadowMath.splits(nearDistance, lastFar, splits);
        for (int i = 0; i < fit.length; i++)
            ShadowMath.fit(fit[i], cam, fwd, tanX, tanY, overscan, i == 0 ? ShadowMath.FIRST_NEAR : splits[i - 1], splits[i], light, size);
    }

    /** The shadow block (shadow_apply.frag "Shadow") for this frame slot; upload lands before the frame's GPU work. */
    public void writeBlock(double[] light, float strength, double[] fwd, float fogStart, float fogEnd, int fogShape, float fogAlpha) {
        ByteBuffer b = block;
        b.clear();
        for (int c = 0; c < 4; c++)
            for (int i = 0; i < 16; i++) b.putFloat(c * 64 + i * 4, viewProj[c][i]);
        for (int c = 0; c < 4; c++) {
            int o = 256 + c * 16;
            b.putFloat(o, (float) fit[c].texelWorld).putFloat(o + 4, (float) ShadowMath.receiverBias(fit[c].texelWorld, fit[c].depthRange))
                    .putFloat(o + 8, (float) fit[c].depthRange).putFloat(o + 12, 0);
        }
        b.putFloat(320, (float) light[0]).putFloat(324, (float) light[1]).putFloat(328, (float) light[2]).putFloat(332, strength);
        for (int i = 0; i < 4; i++) b.putFloat(336 + i * 4, splits[i]);
        b.putFloat(352, (float) fwd[0]).putFloat(356, (float) fwd[1]).putFloat(360, (float) fwd[2]).putFloat(364, 0);
        b.putFloat(368, fogStart).putFloat(372, fogEnd).putFloat(376, fogShape).putFloat(380, fogAlpha);
        b.putFloat(384, 0).putFloat(388, 0).putFloat(392, 0).putFloat(396, 0);
        b.putFloat(400, quality.taps).putFloat(404, quality.pcss ? 1 : 0).putFloat(408, size).putFloat(412, 1.5f);
        b.putFloat(416, (float) ShadowMath.NORMAL_OFFSET_BASE).putFloat(420, (float) ShadowMath.NORMAL_OFFSET_SLOPE)
                .putFloat(424, (float) ShadowMath.NORMAL_OFFSET_TAN_MAX).putFloat(428, 0);
        b.position(0).limit(BLOCK_BYTES);
        int slot = Math.floorMod(core.frameSlot(), blocks.length);
        core.upload(blocks[slot], 0, b);
        written = slot;
    }

    /**
     * The apply draws on the main colour (inside the main pass: api 4 joins it): SUBTRACT then MULTIPLY, or the view.
     * {@code gbuffer} = the opaque G-buffer texture (SHADER_READ_ONLY by now), {@code lightmap} the game's lightmap.
     */
    public void apply(Matrix4fc projection, Matrix4fc viewMatrix, boolean debugView, GpuTexture gbuffer, GpuTexture lightmap) {
        if (written != Math.floorMod(core.frameSlot(), blocks.length)) return;
        tex[0] = gbuffer;
        tex[1] = depth0;
        tex[2] = depth1;
        tex[3] = lightmap;
        for (int c = 0; c < 4; c++) tex[4 + c] = cascades[c];
        m.set(projection).mul(viewMatrix).invert();
        push.clear();
        m.get(0, push);
        RenderTargetHandle mc = core.mainColor();
        int w = mc.width(), h = mc.height();
        push.putFloat(64, w).putFloat(68, h).putFloat(72, 1f / Math.max(1, w)).putFloat(76, 1f / Math.max(1, h));
        core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, blocks[written]);
        if (debugView && view != null) {
            draw(view, 2);
        } else {
            draw(sub, 0);
            draw(mul, 1);
        }
        core.endRendering();
    }

    private void draw(IndirectPipelineHandle p, int mode) {
        push.putFloat(80, mode).putFloat(84, 0).putFloat(88, 0).putFloat(92, 0);
        push.position(0).limit(PUSH_BYTES);
        core.draw(p, bind[written], tex, push, 3, 1);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        core.freeOwner(OWNER);
        ShadowRaster r = raster;
        vk.rawDeferFree(r::close);
        MemoryUtil.memFree(block);
        MemoryUtil.memFree(push);
    }
}
