package dev.elemore.iroh.apitest;

import dev.elemore.iroh.api.*;
import dev.elemore.iroh.gpu.Glsl;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.VK10.*;

/**
 * VL-6a (RQ-VDES-a): the api-4 main-depth path with the main depth in the format the GAME would pick, on lavapipe. Iroh's
 * main depth is D24_UNORM_S8_UINT wherever the device offers it (every NVIDIA / Intel profile), D32_SFLOAT on AMD.
 * Per main depth format: a "terrain" fixture fills the stand-in main colour + depth (depth ramp along x, red), then through
 * the PUBLIC api a Vista-style LOD composite joins the main target (pipeline built for {@code mainDepth().format()},
 * LEQUAL, gl_FragDepth 0.5, green) and {@code mainDepthCopy} copies the main depth into a DEPTH32F target. Checks: colour
 * and depth of every pixel against a CPU reference, 0 validation errors. {@code ./gradlew mainDepthRepro}; last line
 * "# maindepth PASS|FAIL n/n".
 */
public final class MainDepthRepro {
    static int pass, fail;
    static final int W = 64, H = 16;
    static final String OWNER = "maindepthrepro";

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static final String VS_FULL = """
            #version 450
            void main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }
            """;
    /** terrain fixture: red, depth ramp (x + 0.5) / W */
    static final String FS_TERRAIN = """
            #version 450
            layout(location = 0) out vec4 o;
            void main() { o = vec4(1.0, 0.0, 0.0, 1.0); gl_FragDepth = gl_FragCoord.x / %d.0; }
            """.formatted(W);
    /** LOD composite (Vista composite.fsh shape): green at depth 0.5, LEQUAL against the scene depth */
    static final String FS_LOD = """
            #version 450
            layout(location = 0) out vec4 o;
            void main() { o = vec4(0.0, 1.0, 0.0, 1.0); gl_FragDepth = 0.5; }
            """;

    static String fmtName(int f) {
        return dev.elemore.iroh.gpu.DepthFormats.name(f);
    }

    /** One device per format; the main depth stand-in is made like the game's: a device image of that format. */
    static void runFormat(int depthVk, String why) {
        String f = fmtName(depthVk) + " (" + why + ")";
        HeadlessGpuDevice dev = new HeadlessGpuDevice(1L << 30, false);
        long base = dev.allocatedBytes();
        GpuCore core = GpuCore.install(dev);
        core.resize(W, H);
        Object md = null, terrain = null;
        try {
            RenderTargetHandle mc = IrohTargets.create(OWNER, "main colour stand-in", IrohTargets.Format.RGBA8, W, H);
            md = dev.createImage("main depth stand-in " + fmtName(depthVk), W, H, depthVk, true);
            dev.setMainStandIn(core.nativeImage(mc), md);
            // fixture: the game's terrain pass (device level, as Iroh's own renderer draws it: not an api-4 call)
            ByteBuffer vs = Glsl.compile("fixture.vert", VS_FULL, Glsl.VERTEX), fs = Glsl.compile("fixture.frag", FS_TERRAIN, Glsl.FRAGMENT);
            try {
                terrain = dev.createDrawPipeline("terrain fixture", vs, fs, 0, 0, 0, VK_FORMAT_R8G8B8A8_UNORM, depthVk, VK_COMPARE_OP_ALWAYS, true, 0);
            } finally {
                MemoryUtil.memFree(vs);
                MemoryUtil.memFree(fs);
            }
            dev.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            dev.beginRendering(core.nativeImage(mc), md, new float[]{0, 0, 0, 1}, 1f, true);
            dev.draw(terrain, new Object[0], new Object[0], null, 3, 1);
            dev.endRendering();
            dev.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);

            // the consumer side (public api). 1: copy the terrain depth; 2: LOD composite joining the main target; 3: copy again
            float tol = depthVk == VK_FORMAT_D24_UNORM_S8_UINT || depthVk == VK_FORMAT_X8_D24_UNORM_PACK32 ? 2f / (1 << 24) : 0f;
            boolean composited = false;
            try {
                RenderTargetHandle copy = IrohTargets.create(OWNER, "depth copy 1", IrohTargets.Format.DEPTH32F, W, H);
                IrohTargets.mainDepthCopy(copy);
                depthCheck(f + ": mainDepthCopy of the terrain depth into DEPTH32F", IrohTargets.readback(copy), false, tol);
            } catch (RuntimeException e) {
                check(f + ": mainDepthCopy of the terrain depth threw " + e, false);
            }
            try {
                IrohTargets.Format cf = IrohTargets.mainColor().format(), df = IrohTargets.mainDepth().format();
                System.out.println("     " + f + ": main target formats as the api reports them " + cf + " / " + df);
                IndirectPipelineHandle lod = IrohDraw.indirectPipeline(OWNER, "lod composite", VS_FULL, FS_LOD, 0, 0, 0, cf, df,
                        VK_COMPARE_OP_LESS_OR_EQUAL, true, IrohTargets.Blend.NONE);
                IrohTargets.beginRendering(IrohTargets.mainColor(), IrohTargets.mainDepth(), false, null, 1f);
                IrohDraw.draw(lod, new IrohCompute.Binding[0], new GpuTexture[0], null, 3, 1);
                IrohTargets.endRendering();
                composited = true;
                ByteBuffer col = IrohTargets.readback(mc).order(ByteOrder.LITTLE_ENDIAN);
                int badCol = 0, lodPx = 0;
                for (int y = 0; y < H; y++)
                    for (int x = 0; x < W; x++) {
                        boolean lodWins = lodWins(x);
                        if (col.getInt((y * W + x) * 4) != (lodWins ? 0xFF00FF00 : 0xFF0000FF)) badCol++; // RGBA8 LE: A B G R
                        if (lodWins) lodPx++;
                    }
                check(f + ": LOD composite (pipeline for " + cf + "/" + df + ") joined the main target, " + lodPx + " LOD pixels expected: "
                        + badCol + " colour pixels off", badCol == 0);
            } catch (RuntimeException e) {
                check(f + ": LOD composite joining the main target threw " + e, false);
            }
            if (composited)
                try {
                    RenderTargetHandle copy = IrohTargets.create(OWNER, "depth copy 2", IrohTargets.Format.DEPTH32F, W, H);
                    IrohTargets.mainDepthCopy(copy);
                    depthCheck(f + ": mainDepthCopy after the composite (LOD depth 0.5 where it won)", IrohTargets.readback(copy), true, tol);
                } catch (RuntimeException e) {
                    check(f + ": mainDepthCopy after the composite threw " + e, false);
                }
        } finally {
            if (terrain != null) dev.destroyPipeline(terrain);
            if (md != null) dev.destroyImage(md);
            GpuCore.uninstall();
            dev.flush();
            check(f + ": device memory back to its start (" + (dev.allocatedBytes() - base) + " bytes left)", dev.allocatedBytes() == base);
            dev.close();
            int errs = dev.validationErrors.size();
            totalErrors += errs;
            if (HeadlessGpuDevice.VALIDATION) check(f + ": validation (core + sync) errors " + errs, errs == 0);
        }
    }

    static int totalErrors;

    static boolean lodWins(int x) {
        return 0.5f <= (x + 0.5f) / W;
    }

    static void depthCheck(String what, ByteBuffer dep, boolean afterComposite, float tol) {
        dep.order(ByteOrder.LITTLE_ENDIAN);
        int bad = 0;
        float worst = 0;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                float ramp = (x + 0.5f) / W, want = afterComposite && lodWins(x) ? 0.5f : ramp;
                float d = Math.abs(dep.getFloat((y * W + x) * 4) - want);
                worst = Math.max(worst, d);
                if (d > tol) bad++;
            }
        check(what + ": " + bad + " pixels off (worst " + worst + ", tolerance " + tol + ")", bad == 0);
    }

    /** api 4.2: a DEPTH24_STENCIL8 target (where the device has one) is an attachment and a sampled texture (depth-only view). */
    static void sampledTarget(boolean supported) {
        HeadlessGpuDevice dev = new HeadlessGpuDevice(1L << 30, false);
        long base = dev.allocatedBytes();
        GpuCore.install(dev).resize(W, H);
        try {
            if (!supported) {
                boolean refused = false;
                try {
                    IrohTargets.create(OWNER, "d24s8", IrohTargets.Format.DEPTH24_STENCIL8, W, H);
                } catch (UnsupportedOperationException e) {
                    refused = true;
                }
                check("DEPTH24_STENCIL8 target refused where the device has no such depth target", refused);
                return;
            }
            RenderTargetHandle d = IrohTargets.create(OWNER, "d24s8", IrohTargets.Format.DEPTH24_STENCIL8, W, H);
            RenderTargetHandle r = IrohTargets.create(OWNER, "r32f", IrohTargets.Format.R32F, W, H);
            IrohTargets.beginRendering(null, d, true, null, 0.25f);
            IrohTargets.endRendering();
            IndirectPipelineHandle read = IrohDraw.indirectPipeline(OWNER, "read depth", VS_FULL, """
                    #version 450
                    layout(set = 0, binding = 0) uniform sampler2D d;
                    layout(location = 0) out vec4 o;
                    void main() { o = vec4(texelFetch(d, ivec2(gl_FragCoord.xy), 0).r); }
                    """, 0, 1, 0, IrohTargets.Format.R32F, null, VK_COMPARE_OP_ALWAYS, false, IrohTargets.Blend.NONE);
            IrohTargets.beginRendering(r, null, false, null, 1f);
            IrohDraw.draw(read, new IrohCompute.Binding[0], new GpuTexture[]{d}, null, 3, 1);
            IrohTargets.endRendering();
            ByteBuffer px = IrohTargets.readback(r).order(ByteOrder.LITTLE_ENDIAN);
            int bad = 0;
            for (int i = 0; i < W * H; i++) if (Math.abs(px.getFloat(i * 4) - 0.25f) > 2f / (1 << 24)) bad++;
            check("DEPTH24_STENCIL8 target cleared to 0.25 and sampled by an api draw (depth-only view): " + bad + " pixels off", bad == 0);
        } catch (RuntimeException e) {
            check("DEPTH24_STENCIL8 target threw " + e, false);
        } finally {
            GpuCore.uninstall();
            dev.flush();
            check("sampled-target device memory back to its start (" + (dev.allocatedBytes() - base) + " bytes left)", dev.allocatedBytes() == base);
            dev.close();
            int errs = dev.validationErrors.size();
            totalErrors += errs;
            if (HeadlessGpuDevice.VALIDATION) check("sampled-target validation errors " + errs, errs == 0);
        }
    }

    public static void main(String[] args) {
        int pick, pick32;
        boolean[] sup = new boolean[ORDER.length];
        try (HeadlessGpuDevice probe = new HeadlessGpuDevice(1L << 30, false)) {
            pick = probe.gameDepthFormat(true);
            pick32 = probe.gameDepthFormat(false);
            for (int i = 0; i < ORDER.length; i++) sup[i] = probe.supportsDepthTarget(ORDER[i]);
        }
        // hw-matrix copies this line per profile (depth.txt): the format Iroh's main depth gets there
        System.out.println("# maindepth-format " + fmtName(pick) + " (D32F-first order: " + fmtName(pick32) + ")");
        runFormat(pick, "game pick");
        for (int i = 0; i < ORDER.length; i++) {
            if (ORDER[i] == pick) continue;
            if (sup[i]) runFormat(ORDER[i], "forced");
            else System.out.println("     skip forced " + fmtName(ORDER[i]) + ": not a depth target on this device");
        }
        sampledTarget(sup[0]);
        System.out.println("# vkval mainDepthRepro errors=" + totalErrors + (HeadlessGpuDevice.VALIDATION ? "" : " (validation off)"));
        System.out.println("# maindepth " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail) + " main depth " + fmtName(pick));
        System.exit(fail == 0 ? 0 : 1);
    }

    /** the game's 24-bit-first candidate order (DepthFormats.ORDER_24) */
    static final int[] ORDER = dev.elemore.iroh.gpu.DepthFormats.ORDER_24;
}
