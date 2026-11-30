package dev.elemore.iroh.deferred;

import dev.elemore.iroh.api.FrameContext;
import dev.elemore.iroh.api.GpuBuffer;
import dev.elemore.iroh.api.GpuTexture;
import dev.elemore.iroh.api.IndirectPipelineHandle;
import dev.elemore.iroh.api.IrohCompute;
import dev.elemore.iroh.api.IrohTargets;
import dev.elemore.iroh.api.RenderTargetHandle;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.rt.RtFrameData;
import dev.elemore.iroh.rt.RtLookModel;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.VK_COMPARE_OP_ALWAYS;

/**
 * NR-1: the No-RT look passes on Iroh's api 4 layer (owner {@link #OWNER}; GPU time per pass in the api profiler
 * "iroh-deferred sky / mist / grade / view"). Everything is made on first use and reused: per frame one 656-byte look
 * upload into the frame slot's buffer (from a reused direct buffer) and the 128-byte push block (reused); the look block
 * itself ({@link RtLookModel#apply}, which allocates) is recomputed at most every {@link #LOOK_PERIOD_NS} (time of day and
 * weather move slowly). A failure turns the passes off for the session with one log line; the forward picture stays.
 */
final class LookPasses implements AutoCloseable {
    static final String OWNER = "iroh-deferred";
    static final long LOOK_PERIOD_NS = 250_000_000L;
    private static final int LOOK_BYTES = RtFrameData.BYTES + 48, PUSH_BYTES = 128;

    private GpuCore core;
    private IndirectPipelineHandle sky, mist, grade, view;
    private GpuBuffer[] lookBufs;
    private RenderTargetHandle depthCopy, colourCopy;
    private final RtFrameData fd = new RtFrameData();
    private final RtLookModel.Inputs in = new RtLookModel.Inputs();
    private float[] post = {0, 0, 0, 0, 1, 1, 0, 0, 1.15f, 0.97f, 16f, 0.20f};
    private final ByteBuffer lookData = MemoryUtil.memAlloc(LOOK_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer push = MemoryUtil.memAlloc(PUSH_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f m = new Matrix4f();
    private long lastLook;
    private boolean dead, skyWorld, closed;
    private int slotWritten = -1;
    private final float[] fogRgb = new float[4];
    /** reused per-frame arguments (no allocation in the frame) */
    private IrohCompute.Binding[][] lookBind;
    private GpuTexture[] noTex, depthTex, colourTex, viewTex;
    private final Runnable copyDepth = () -> core.mainDepthCopy(depthCopy), copyColour = () -> core.mainColorCopy(colourCopy);

    private boolean ready() {
        if (dead || closed) return false;
        if (core != null) return true;
        try {
            core = GpuCore.get();
            IrohTargets.Format c = core.mainColor().format(), d = core.mainDepth().format();
            String vs = DeferredShaders.source("fullscreen.vert");
            sky = core.indirectPipeline(OWNER, "sky", vs, DeferredShaders.source("sky.frag"), 1, 0, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.NONE);
            mist = core.indirectPipeline(OWNER, "mist", vs, DeferredShaders.source("mist.frag"), 1, 1, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.ALPHA);
            grade = core.indirectPipeline(OWNER, "grade", vs, DeferredShaders.source("grade.frag"), 1, 1, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.NONE);
            if (DeferredRuntime.VIEW != 0 && DeferredRuntime.VIEW < DeferredRuntime.VIEW_SHADOW)
                view = core.indirectPipeline(OWNER, "view", vs, DeferredShaders.source("gbview.frag"), 1, 3, PUSH_BYTES, c, d, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.NONE);
            int frames = Math.max(1, core.framesInFlight());
            lookBufs = new GpuBuffer[frames];
            for (int i = 0; i < frames; i++) {
                lookBufs[i] = core.createBuffer(OWNER, "look " + i, LOOK_BYTES, GpuCore.STORAGE);
                if (lookBufs[i] == null) throw new IllegalStateException("look buffer refused: " + core.lastRefusal());
            }
            depthCopy = core.createTarget(OWNER, "No-RT depth copy", IrohTargets.Format.DEPTH32F, 0, 0, 1);
            colourCopy = core.createTarget(OWNER, "No-RT colour copy", c, 0, 0, 1);
            if (depthCopy == null || colourCopy == null) throw new IllegalStateException("targets refused: " + core.lastRefusal());
            lookBind = new IrohCompute.Binding[frames][];
            for (int i = 0; i < frames; i++) lookBind[i] = new IrohCompute.Binding[]{IrohCompute.Binding.read(lookBufs[i])};
            noTex = new GpuTexture[0];
            depthTex = new GpuTexture[]{depthCopy};
            colourTex = new GpuTexture[]{colourCopy};
            if (view != null)
                viewTex = new GpuTexture[]{core.externalTexture("iroh:gbuffer"), core.externalTexture("iroh:gbuffer_translucent"), core.externalTexture("iroh:lightmap")};
            DeferredRuntime.LOG.info("Iroh: No-RT look passes ready (sky, mist, grade{}; main {} / {})", view != null ? ", view" : "", c, d);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        DeferredRuntime.LOG.warn("Iroh: No-RT look passes off for this session ({})", e.toString());
        freeAll();
        return false;
    }

    /** BEFORE_MAIN_PASS: the look block into this frame slot's buffer (no pass is bound). */
    void beforeMainPass(FrameContext c) {
        if (DeferredRuntime.effects() == 0 && (DeferredRuntime.VIEW == 0 || DeferredRuntime.VIEW >= DeferredRuntime.VIEW_SHADOW)) return;
        if (!ready()) return;
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var level = mc.level;
            if (level == null) return;
            long now = System.nanoTime();
            if (now - lastLook >= LOOK_PERIOD_NS || lastLook == 0L) {
                lastLook = now;
                LookInputs.fill(in, level, mc.gameRenderer.getMainCamera(), c.partialTick());
                skyWorld = LookInputs.lookSkyDimension(level);
                post = RtLookModel.apply(fd, in);
                lookData.clear();
                fd.write(lookData);
                for (int i = 0; i < 12; i++) lookData.putFloat(RtFrameData.BYTES + i * 4, post[i]);
                lookData.limit(LOOK_BYTES).position(0);
            }
            int slot = core.frameSlot() % lookBufs.length;
            lookData.position(0).limit(LOOK_BYTES);
            core.upload(lookBufs[slot], 0, lookData);
            slotWritten = slot;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private boolean frameReady() {
        return core != null && !dead && !closed && slotWritten == core.frameSlot() % lookBufs.length;
    }

    private IrohCompute.Binding[] look() {
        return lookBind[slotWritten];
    }

    /** the 128-byte push block (common.glsl P) */
    private ByteBuffer push(FrameContext c, float strength, float fogA, float mode) {
        m.set(c.projectionMatrix()).mul(c.viewMatrix()).invert();
        push.clear();
        m.get(0, push);
        var cam = c.cameraPos();
        push.putFloat(64, (float) cam.x()).putFloat(68, (float) cam.y()).putFloat(72, (float) cam.z()).putFloat(76, strength);
        push.putFloat(80, fogRgb[0]).putFloat(84, fogRgb[1]).putFloat(88, fogRgb[2]).putFloat(92, fogA);
        int w = core.mainColor().width(), h = core.mainColor().height();
        push.putFloat(96, w).putFloat(100, h).putFloat(104, 1f / Math.max(1, w)).putFloat(108, 1f / Math.max(1, h));
        push.putFloat(112, mode).putFloat(116, skyWorld ? 1 : 0).putFloat(120, 0).putFloat(124, 0);
        push.position(0).limit(PUSH_BYTES);
        return push;
    }

    /** AFTER_SKY: the look sky over vanilla's (overworld-like dimensions only). */
    void sky(FrameContext c) {
        if (!frameReady()) return;
        LookInputs.vanillaFog(fogRgb); // this frame's fog colour (FogRenderer.setupColor ran before the sky)
        if ((DeferredRuntime.effects() & DeferredRuntime.E_SKY) == 0 || !skyWorld) return;
        try {
            core.profileBegin(OWNER, "sky");
            core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
            core.draw(sky, look(), noTex, push(c, 1f, 0.22f, 0), 3, 1);
            core.endRendering();
            core.profileEnd(OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** WORLD_END: the mountain mist over the scene (needs the depth copy), then the debug view if asked. */
    void worldEnd(FrameContext c, boolean gbufferFrame) {
        boolean wantMist = (DeferredRuntime.effects() & DeferredRuntime.E_FOG) != 0 && skyWorld && LookInputs.mountainFogWanted();
        boolean wantView = DeferredRuntime.VIEW != 0 && DeferredRuntime.VIEW < DeferredRuntime.VIEW_SHADOW && gbufferFrame && view != null;
        if ((!wantMist && !wantView) || !frameReady()) return;
        try {
            if (wantMist) {
                core.profileBegin(OWNER, "mist");
                core.runOutsideMainPass(copyDepth);
                core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
                core.draw(mist, look(), depthTex, push(c, 1f, 1f, 0), 3, 1);
                core.endRendering();
                core.profileEnd(OWNER);
            }
            if (wantView) {
                core.profileBegin(OWNER, "view");
                core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
                core.draw(view, look(), viewTex, push(c, 1f, 0f, DeferredRuntime.VIEW), 3, 1);
                core.endRendering();
                core.profileEnd(OWNER);
            }
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** BEFORE_HUD: the elemental grade on the display picture (identity outside the elemental regions: skipped there). */
    void grade(FrameContext c) {
        if ((DeferredRuntime.effects() & DeferredRuntime.E_GRADE) == 0 || !frameReady()) return;
        if (post[0] + post[1] + post[2] + post[3] < 0.002f) return; // grade() is the identity there: no copy, no draw
        try {
            core.profileBegin(OWNER, "grade");
            core.runOutsideMainPass(copyColour);
            core.beginRendering(core.mainColor(), core.mainDepth(), false, null, 1f, lookBufs[slotWritten]);
            core.draw(grade, look(), colourTex, push(c, 1f, 0f, 0), 3, 1);
            core.endRendering();
            core.profileEnd(OWNER);
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private void freeAll() {
        if (core != null) core.freeOwner(OWNER);
        sky = mist = grade = view = null;
        lookBufs = null;
        depthCopy = colourCopy = null;
        core = null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        freeAll();
        MemoryUtil.memFree(lookData);
        MemoryUtil.memFree(push);
    }
}
