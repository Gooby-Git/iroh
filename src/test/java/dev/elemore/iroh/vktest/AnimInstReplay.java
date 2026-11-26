package dev.elemore.iroh.vktest;

import dev.elemore.iroh.anim.inst.InstCore;
import dev.elemore.iroh.anim.inst.InstModels;
import dev.elemore.iroh.anim.inst.InstRecord;
import dev.elemore.iroh.anim.inst.InstRules;
import dev.elemore.iroh.anim.inst.InstScan;
import dev.elemore.iroh.anim.render.AnimQuads;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.VertexBuilder;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.*;

import static org.lwjgl.vulkan.VK12.*;

/**
 * FWA-6 acceptance on lavapipe + VK_LAYER_KHRONOS_validation: ./gradlew animInstReplay [-Pvalidate=gpuav] ; last line
 * "# animinstreplay PASS|FAIL|SKIP n/n". Nothing is launched.
 *
 * <p>Production pieces: {@code anim_inst.vsh} + {@code terrain.fsh} from the resources, model vertices written by
 * {@link InstModels#write}, instance records from {@link InstCore} (the game's life cycle, fed the scan a mesh worker
 * writes), draws from {@link InstCore#plan} with the game's push-constant layout and draw arguments
 * (InstLayer's sink). The vanilla lantern / chain models are read from the Minecraft client jar at test time
 * (AnimReplay's baker).
 * <ol>
 * <li>un-swung = static: a hanging lantern, and a chain with a lantern under it, drawn by the instanced layer with the
 *     swing scale 0 (any time), and with phase 0 at time 0 (full amplitude), are SHA-identical to the static section
 *     mesh holding the same blocks (both texel modes);</li>
 * <li>negative controls: the swung block (time 0.4 s) differs; a wrong instance light differs; a wrong local position
 *     differs;</li>
 * <li>draw count: three sections own instances, two are visible: exactly the visible sections' model runs are drawn;</li>
 * <li>0 validation errors;</li>
 * <li>the per-frame CPU path (settings, camera, refresh, plan, push-constant writes) allocates 0 B per idle frame
 *     (ThreadMXBean, &lt; 16 KB over 20 000 frames).</li>
 * </ol>
 */
public final class AnimInstReplay {
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok " : "FAIL ") + what);
        if (ok) pass++;
        else fail++;
    }

    static final int SX = AnimReplay.SX, SY = AnimReplay.SY, SZ = AnimReplay.SZ;
    static final int LAYER = TerrainWorldReplay.L_CUTOUT_MIPPED;
    static long instLayout, instPipe;

    // ------------------------------------------------------------------------------------------------ models

    record Model(int first, int count) {}

    /** a block state's model baked at block origin, written as InstModels writes it, into the model buffer at vertex {@code at} */
    static Model model(long buf, int at, String block, Map<String, String> props) throws Exception {
        AnimQuads q = AnimReplay.capture(AnimReplay.bake(block, props), 0, 0, 0, LAYER);
        int[] first = new int[InstModels.LAYERS], count = new int[InstModels.LAYERS];
        InstModels.write(q, buf + at * 16L, first, count);
        return new Model(at + first[LAYER], count[LAYER]);
    }

    // ------------------------------------------------------------------------------------------------ the core, game style

    /** InstCore.Env over the replay's buffers and a small world (codes by position) */
    static final class Env implements InstCore.Env {
        final Map<Long, Integer> world = new HashMap<>();
        final long instPtr;
        int next;
        Model[] models;

        Env(long instPtr, Model... models) {
            this.instPtr = instPtr;
            this.models = models;
        }

        static long k(int x, int y, int z) { return ((long) x & 0x1FFFFF) << 42 | ((long) z & 0x1FFFFF) << 21 | ((long) y & 0x1FFFFF); }

        public int code(int x, int y, int z) { return world.getOrDefault(k(x, y, z), InstRules.AIR); }

        public void remesh(int ox, int oy, int oz) {}

        public void remeshAll() {}

        public int upload(long owner, long ptr, int count, int old) { // append (frees are not reused in the replay)
            MemoryUtil.memCopy(ptr, instPtr + next * 16L, count * 16L);
            int h = next;
            next += count;
            return h;
        }

        public void free(long owner, int handle) {}

        public int ensureModel(Object state) { return (Integer) state; }

        public long modelRange(int model, int layer) {
            return layer != LAYER || model >= models.length ? 0 : (long) models[model].first << 32 | models[model].count;
        }
    }

    /** a landed build of the section at (ox, oy, oz) whose candidates are all masked (the instanced steady state) */
    static InstCore.Sec land(InstCore core, Env env, Object owner, int ox, int oy, int oz, int light) {
        InstScan scan = new InstScan();
        for (var e : env.world.entrySet()) {
            long k = e.getKey();
            int x = (int) (k >> 42) << 11 >> 11, z = (int) (k >> 21 & 0x1FFFFF) << 11 >> 11, y = (int) (k & 0x1FFFFF) << 11 >> 11;
            int c = e.getValue();
            if ((c != InstRules.CHAIN && c != InstRules.LANTERN) || (x & ~15) != ox || (y & ~15) != oy || (z & ~15) != oz) continue;
            int m = c == InstRules.LANTERN ? 0 : 1;
            scan.add((x & 15) | (z & 15) << 4 | (y & 15) << 8, c, m, light, true, m);
        }
        return core.sectionBuilt(owner, ox, oy, oz, scan);
    }

    // ------------------------------------------------------------------------------------------------ drawing

    static long pipelineInst(MemoryStack outer, TerrainWorldReplay.Dev d, long vs, long fs) {
        try (MemoryStack s = outer.push()) {
            LongBuffer lb = s.mallocLong(1);
            VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_VERTEX_BIT).offset(0).size(32);
            int r = vkCreatePipelineLayout(d.dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(d.dsl)).pPushConstantRanges(pcr), null, lb);
            if (r != VK_SUCCESS) throw new IllegalStateException("layout " + r);
            instLayout = lb.get(0);
            long lay = instLayout;
            VkDevice dev = d.dev;
            d.undo.push(() -> vkDestroyPipelineLayout(dev, lay, null));
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
            st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vs).pName(s.UTF8("main"));
            st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fs).pName(s.UTF8("main"));
            // GraphicsPipeline with Pipeline.Builder.setInstanceInput(1): the vertex format's 3 attributes, then binding 1
            VkVertexInputAttributeDescription.Buffer attr = VkVertexInputAttributeDescription.calloc(4, s);
            attr.get(0).location(0).binding(0).format(VK_FORMAT_R16G16B16A16_SINT).offset(0);
            attr.get(1).location(1).binding(0).format(VK_FORMAT_R16G16_UINT).offset(8);
            attr.get(2).location(2).binding(0).format(VK_FORMAT_R32_UINT).offset(12);
            attr.get(3).location(3).binding(1).format(VK_FORMAT_R32G32B32A32_UINT).offset(0);
            VkVertexInputBindingDescription.Buffer bd = VkVertexInputBindingDescription.calloc(2, s);
            bd.get(0).binding(0).stride(16).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
            bd.get(1).binding(1).stride(16).inputRate(VK_VERTEX_INPUT_RATE_INSTANCE);
            VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default()
                    .pVertexBindingDescriptions(bd).pVertexAttributeDescriptions(attr);
            VkViewport.Buffer vp = VkViewport.calloc(1, s).width(TerrainWorldReplay.W).height(TerrainWorldReplay.H).maxDepth(1f);
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.get(0).extent().set(TerrainWorldReplay.W, TerrainWorldReplay.H);
            VkPipelineColorBlendAttachmentState.Buffer cba = VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(0xF);
            VkGraphicsPipelineCreateInfo.Buffer gp = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pStages(st).pVertexInputState(vi)
                    .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                    .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).pViewports(vp).scissorCount(1).pScissors(sc))
                    .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                            .cullMode(TerrainWorldReplay.CULL_MODE).frontFace(TerrainWorldReplay.FRONT_FACE).lineWidth(1f))
                    .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                    .pDepthStencilState(VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(true).depthWriteEnable(true)
                            .depthCompareOp(TerrainWorldReplay.DEPTH_COMPARE))
                    .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(cba))
                    .layout(instLayout).renderPass(d.rp).subpass(0);
            r = vkCreateGraphicsPipelines(d.dev, VK_NULL_HANDLE, gp, null, lb);
            if (r != VK_SUCCESS) throw new IllegalStateException("pipeline " + r);
            long p = lb.get(0);
            d.undo.push(() -> vkDestroyPipeline(dev, p, null));
            return p;
        }
    }

    /** TerrainWorldReplay.bindUbos with the instanced pipeline's layout (sets are bound per pipeline layout, as the game's uploadAndBindUBOs does) */
    static void bindUbosInst(MemoryStack s, TerrainWorldReplay.Dev d, TerrainWorldReplay.Frame fr, int layer) {
        long p = d.ubo.ptr() + fr.uboOffset;
        fr.mvp.get(MemoryUtil.memByteBuffer(p, 64));
        MemoryUtil.memPutInt(p + 64, 0);
        long q = p + 256;
        MemoryUtil.memPutFloat(q + 16, 1e6f);
        MemoryUtil.memPutFloat(q + 20, 2e6f);
        MemoryUtil.memPutFloat(q + 24, TerrainWorldReplay.ALPHA_CUTOUT[layer]);
        vkCmdBindDescriptorSets(d.cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, instLayout, 0, s.longs(d.set), s.ints(fr.uboOffset, fr.uboOffset + 256));
        fr.uboOffset += 512;
    }

    /** push constants as InstLayer's sink writes them (32 bytes) */
    static void push(ByteBuffer b, int ox, int oy, int oz, double cx, double cy, double cz, float time, float scale, float radius) {
        float po = TerrainWorldReplay.POS_BASE;
        b.putFloat(0, (float) (ox + po - cx));
        b.putFloat(4, (float) (oy + po - cy));
        b.putFloat(8, (float) (oz + po - cz));
        b.putFloat(12, time);
        b.putFloat(16, scale);
        b.putFloat(20, radius);
        b.putFloat(24, 1f / 8f);
        b.putFloat(28, 0f);
    }

    /** one image: the static section mesh, then (optionally) the instanced draws of {@code core}'s plan */
    static byte[] image(MemoryStack outer, TerrainWorldReplay.Dev d, long[] mesh, InstCore core, long modelBuf, long instBuf,
                        float time, float scale, InstCore.Visibility vis, int[] drawsOut) {
        try (MemoryStack s = outer.push()) {
            TerrainWorldReplay.Frame fr = new TerrainWorldReplay.Frame();
            double cx = AnimReplay.CX, cy = AnimReplay.CY, cz = AnimReplay.CZ;
            double dx = 8.5 - (cx - SX), dz = 8.5 - (cz - SZ);
            float yaw = (float) Math.atan2(-dx, dz) + (float) Math.PI;
            fr.mvp = new Matrix4f().perspective((float) Math.toRadians(70), 1f, 0.05f, 1200f, true).rotateX(AnimReplay.PITCH).rotateY(yaw);
            fr.uboOffset = 0;
            TerrainWorldReplay.Counts c = new TerrainWorldReplay.Counts();
            VkCommandBuffer cmd = TerrainWorldReplay.beginOnce(s, d);
            VkClearValue.Buffer clear = VkClearValue.calloc(2, s);
            clear.get(0).color().float32(3, 1f);
            clear.get(1).depthStencil().depth(1f);
            VkRenderPassBeginInfo rb = VkRenderPassBeginInfo.calloc(s).sType$Default().renderPass(d.rp).framebuffer(d.fb).pClearValues(clear);
            rb.renderArea().extent().set(TerrainWorldReplay.W, TerrainWorldReplay.H);
            vkCmdBeginRenderPass(cmd, rb, VK_SUBPASS_CONTENTS_INLINE);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, d.pipeOldOpaque);
            vkCmdBindIndexBuffer(cmd, d.quadsIdx.buf(), 0, VK_INDEX_TYPE_UINT16);
            float po = TerrainWorldReplay.POS_BASE;
            nvkCmdBindVertexBuffers(cmd, 0, 1, s.npointer(mesh[0]), s.npointer(0));
            TerrainWorldReplay.push(s, d, SX + po - cx, SY + po - cy, SZ + po - cz, c);
            TerrainWorldReplay.bindUbos(s, d, fr, LAYER, c);
            if (mesh[1] > 0) vkCmdDrawIndexed(cmd, (int) mesh[1] * 6, 1, 0, 0, 0);
            if (core != null) { // = InstLayer.drawLayer + its sink
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, instPipe);
                bindUbosInst(s, d, fr, LAYER); // uploadAndBindUBOs for the instanced pipeline (its own layout: 32-byte push range)
                vkCmdBindVertexBuffers(cmd, 0, s.longs(modelBuf, instBuf), s.longs(0, 0));
                ByteBuffer pc = s.malloc(32);
                int[] draws = {0};
                core.plan(LAYER, vis, (ox, oy, oz, fv, vc, fi, ic) -> {
                    push(pc, ox, oy, oz, cx, cy, cz, time, scale, 64);
                    vkCmdPushConstants(cmd, instLayout, VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
                    vkCmdDrawIndexed(cmd, vc / 4 * 6, ic, 0, fv, fi);
                    draws[0]++;
                });
                if (drawsOut != null) drawsOut[0] = draws[0];
            }
            vkCmdEndRenderPass(cmd);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            r.get(0).imageExtent().set(TerrainWorldReplay.W, TerrainWorldReplay.H, 1);
            vkCmdCopyImageToBuffer(cmd, d.color[0], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, d.readback.buf(), r);
            VkBufferMemoryBarrier.Buffer hb = VkBufferMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).buffer(d.readback.buf()).size(VK_WHOLE_SIZE);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, hb, null);
            TerrainWorldReplay.submitWait(s, d, cmd);
            byte[] px = new byte[TerrainWorldReplay.W * TerrainWorldReplay.H * 4];
            MemoryUtil.memByteBuffer(d.readback.ptr(), px.length).get(px);
            return px;
        }
    }

    /** -Panim.dump=dir: PNGs of the static and swung images (for a look by eye) */
    static void dump(String name, byte[] px) {
        String dir = System.getProperty("anim.dump");
        if (dir == null) return;
        try {
            var img = new java.awt.image.BufferedImage(TerrainWorldReplay.W, TerrainWorldReplay.H, java.awt.image.BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < TerrainWorldReplay.H; y++)
                for (int x = 0; x < TerrainWorldReplay.W; x++) {
                    int i = (y * TerrainWorldReplay.W + x) * 4;
                    img.setRGB(x, y, (px[i] & 0xFF) << 16 | (px[i + 1] & 0xFF) << 8 | (px[i + 2] & 0xFF));
                }
            javax.imageio.ImageIO.write(img, "png", new java.io.File(dir, name.replaceAll("[^A-Za-z0-9]+", "_") + ".png"));
        } catch (Exception e) {
            System.out.println("  dump failed: " + e);
        }
    }

    // ------------------------------------------------------------------------------------------------ scenes

    static Map<String, String> hanging() { return AnimReplay.props("hanging", "true", "waterlogged", "false"); }

    static Map<String, String> chainY() { return AnimReplay.props("axis", "y", "waterlogged", "false"); }

    static void scenes(MemoryStack s, TerrainWorldReplay.Dev d, boolean flat) throws Exception {
        String tag = flat ? "flat texel: " : "";
        List<float[]> fp = new ArrayList<>(), fu = new ArrayList<>();
        List<Integer> fc = new ArrayList<>();
        AnimReplay.floor(fp, fu, fc);
        long[] floorOnly = AnimReplay.mesh(s, d, fp, fu, fc);
        TerrainWorldReplay.HostBuf modelBuf = TerrainWorldReplay.hostBuf(s, d, 64L * 1024, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        TerrainWorldReplay.HostBuf instBuf = TerrainWorldReplay.hostBuf(s, d, 64L * 1024, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        Model lantern = model(modelBuf.ptr(), 0, "lantern", hanging());
        Model chain = model(modelBuf.ptr(), lantern.first() + lantern.count() + 8, "chain", chainY());
        int light = AnimReplay.LIGHT;
        InstCore.Visibility all = o -> true;

        // (1) lone hanging lantern at (8, 65, 8), hanging from a block at (8, 66, 8) that the scene does not draw
        for (int sc = 0; sc < 2; sc++) {
            String name = sc == 0 ? "hanging lantern" : "chain + lantern under it";
            List<float[]> p = new ArrayList<>(fp), u = new ArrayList<>(fu);
            List<Integer> col = new ArrayList<>(fc);
            AnimReplay.staticModel(AnimReplay.bake("lantern", hanging()), 8, 65, 8, p, u, col);
            if (sc == 1) AnimReplay.staticModel(AnimReplay.bake("chain", chainY()), 8, 66, 8, p, u, col);
            long[] ref = AnimReplay.mesh(s, d, p, u, col);
            byte[] refImg = image(s, d, ref, null, 0, 0, 0, 0, all, null);
            int px = TerrainWorldReplay.diffPixels(image(s, d, floorOnly, null, 0, 0, 0, 0, all, null), refImg);
            Env env = new Env(instBuf.ptr(), lantern, chain);
            env.world.put(Env.k(8, 67, 8), InstRules.SOLID);
            env.world.put(Env.k(8, 65, 8), InstRules.LANTERN);
            if (sc == 1) {
                env.world.put(Env.k(8, 67, 8), InstRules.AIR);
                env.world.put(Env.k(8, 66, 8), InstRules.CHAIN);
            }
            InstCore core = new InstCore(env);
            core.camera(AnimReplay.CX, AnimReplay.CY, AnimReplay.CZ);
            core.configure(true, true, true, 64);
            InstCore.Sec sec = land(core, env, "s", SX, SY, SZ, light);
            int[] dr = {0};
            byte[] img0 = image(s, d, floorOnly, core, modelBuf.buf(), instBuf.buf(), 123.4f, 0f, all, dr);
            check(tag + name + ": instanced with swing scale 0 (time 123.4 s) == static section mesh, SHA-identical (" + px + " px of block, "
                    + TerrainWorldReplay.diffPixels(refImg, img0) + " px differ, " + dr[0] + " draws)", Arrays.equals(TerrainWorldReplay.sha(refImg), TerrainWorldReplay.sha(img0)) && px > 50);
            // phase 0 at time 0, full amplitude: rewrite the records' phase (the core derives it from the position)
            int n = sec.instances(), h = sec.handle();
            int[] keep = new int[n];
            for (int i = 0; i < n; i++) {
                long a = instBuf.ptr() + (h + i) * 16L + 8;
                keep[i] = MemoryUtil.memGetInt(a);
                MemoryUtil.memPutInt(a, InstRecord.word2(0, InstRules.BASE_AMPLITUDE));
            }
            byte[] imgP = image(s, d, floorOnly, core, modelBuf.buf(), instBuf.buf(), 0f, 1f, all, null);
            check(tag + name + ": phase 0 at time 0 (full amplitude, scale 1) == static mesh, SHA-identical",
                    Arrays.equals(TerrainWorldReplay.sha(refImg), TerrainWorldReplay.sha(imgP)));
            byte[] imgS = image(s, d, floorOnly, core, modelBuf.buf(), instBuf.buf(), 0.4f, 3f, all, null);
            int sw = TerrainWorldReplay.diffPixels(refImg, imgS);
            dump(tag + name + " static", refImg);
            dump(tag + name + " swung", imgS);
            check(tag + name + ": negative control: swung (time 0.4 s, scale 3) differs (" + sw + " px)", sw > 20);
            for (int i = 0; i < n; i++) MemoryUtil.memPutInt(instBuf.ptr() + (h + i) * 16L + 8, keep[i]);
            if (!flat) {
                // wrong light: the instance's light reaches the lightmap lookup
                long a1 = instBuf.ptr() + h * 16L + 4;
                int w1 = MemoryUtil.memGetInt(a1);
                MemoryUtil.memPutInt(a1, w1 & 0xFFFF0000 | InstCore.lightShort(15 << 4 | 15 << 20));
                int lp = TerrainWorldReplay.diffPixels(refImg, image(s, d, floorOnly, core, modelBuf.buf(), instBuf.buf(), 0f, 0f, all, null));
                MemoryUtil.memPutInt(a1, w1);
                check(tag + name + ": negative control: a different instance light differs (" + lp + " px)", lp > 20);
                long a0 = instBuf.ptr() + h * 16L;
                int w0 = MemoryUtil.memGetInt(a0);
                MemoryUtil.memPutInt(a0, w0 & ~0xF | ((w0 & 0xF) + 1 & 0xF));
                int pp = TerrainWorldReplay.diffPixels(refImg, image(s, d, floorOnly, core, modelBuf.buf(), instBuf.buf(), 0f, 0f, all, null));
                MemoryUtil.memPutInt(a0, w0);
                check(tag + name + ": negative control: local x one block off differs (" + pp + " px)", pp > 50);
            }
        }

        // (3) draw count: three sections own a lantern each, two are visible this frame
        Env env = new Env(instBuf.ptr() + 32L * 1024, lantern, chain);
        int[][] origins = {{SX, SY, SZ}, {SX + 16, SY, SZ}, {SX, SY, SZ + 16}};
        for (int[] o : origins) env.world.put(Env.k(o[0] + 8, o[1] + 1, o[2] + 8), InstRules.LANTERN);
        env.world.put(Env.k(SX + 8, SY + 2, SZ + 8), InstRules.CHAIN); // the first section: a chain above it (second model run)
        InstCore core = new InstCore(env);
        core.camera(AnimReplay.CX, AnimReplay.CY, AnimReplay.CZ);
        core.configure(true, true, true, 64);
        for (int[] o : origins) land(core, env, "s" + o[0] + "," + o[2], o[0], o[1], o[2], light);
        Set<Object> visible = Set.of("s" + SX + "," + SZ, "s" + (SX + 16) + "," + SZ);
        int[] dr = {0};
        TerrainWorldReplay.HostBuf inst2 = TerrainWorldReplay.hostBuf(s, d, 32L * 1024, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        MemoryUtil.memCopy(instBuf.ptr() + 32L * 1024, inst2.ptr(), 32L * 1024);
        image(s, d, floorOnly, core, modelBuf.buf(), inst2.buf(), 1f, 1f, visible::contains, dr);
        check(tag + "draw count: 3 sections own instances, 2 visible -> " + dr[0] + " draws in " + core.sectionsLastPlan
                + " sections (first: lantern + chain runs, second: lantern)", dr[0] == 3 && core.sectionsLastPlan == 2);
        image(s, d, floorOnly, core, modelBuf.buf(), inst2.buf(), 1f, 1f, o -> false, dr);
        check(tag + "draw count: none visible -> 0 draws", dr[0] == 0);
    }

    /** the game's per-frame CPU path with instances in range and none animating new: 0 B per frame */
    static void allocation() {
        long instMem = MemoryUtil.nmemAlloc(256L * 1024);
        Env env = new Env(instMem, new Model(0, 80), new Model(96, 16));
        for (int sx = 0; sx < 6; sx++)
            for (int sz = 0; sz < 6; sz++) {
                env.world.put(Env.k(sx * 16 + 8, 65, sz * 16 + 8), InstRules.LANTERN);
                env.world.put(Env.k(sx * 16 + 8, 66, sz * 16 + 8), InstRules.CHAIN);
            }
        InstCore core = new InstCore(env);
        core.camera(40, 70, 40);
        core.configure(true, true, true, 128);
        for (int sx = 0; sx < 6; sx++)
            for (int sz = 0; sz < 6; sz++) land(core, env, "s" + sx + sz, sx * 16, 64, sz * 16, AnimReplay.LIGHT);
        ByteBuffer pc = MemoryUtil.memAlloc(32);
        int[] draws = {0};
        InstCore.Visibility vis = o -> true;
        InstCore.DrawSink sink = (ox, oy, oz, fv, vc, fi, ic) -> {
            push(pc, ox, oy, oz, 40, 70, 40, 1f, 1f, 128);
            draws[0] += vc / 4 * 6 > 0 ? 1 : 0;
        };
        for (int i = 0; i < 2000; i++) {
            core.camera(40, 70, 40);
            core.configure(true, true, true, 128);
            core.frame(8);
            core.plan(LAYER, vis, sink);
        }
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().getId();
        draws[0] = 0;
        long a0 = mx.getThreadAllocatedBytes(tid);
        for (int i = 0; i < 20000; i++) {
            core.camera(40 + (i & 3) * 0.1, 70, 40);
            core.configure(true, true, true, 128);
            core.frame(8);
            core.plan(LAYER, vis, sink);
        }
        long a1 = mx.getThreadAllocatedBytes(tid);
        check("idle frames with " + core.drawableCount() + " instanced sections (" + core.drawsLastPlan + " draws/frame): " + (a1 - a0)
                + " B allocated over 20000 frames (< 16 KB)", a1 - a0 < 16 * 1024 && core.drawsLastPlan == 72);
        MemoryUtil.memFree(pc);
        MemoryUtil.nmemFree(instMem);
    }

    public static void main(String[] args) throws Exception {
        String icd = System.getenv("VK_DRIVER_FILES");
        if (icd == null || !icd.toLowerCase().contains("lvp")) throw new IllegalStateException("refusing to run: VK_DRIVER_FILES must point at lavapipe");
        allocation();
        String base = ShaderLoadUtil.class.getResource("/assets/vulkanmod").toExternalForm() + "/shaders/basic";
        ByteBuffer[] code = {
                TerrainWorldReplay.spirv(base, "terrain", "terrain", SPIRVUtils.ShaderKind.VERTEX_SHADER),
                TerrainWorldReplay.spirv(base, "terrain_world", "terrain_world", SPIRVUtils.ShaderKind.VERTEX_SHADER),
                TerrainWorldReplay.spirv(base, "terrain", "terrain", SPIRVUtils.ShaderKind.FRAGMENT_SHADER),
                TerrainWorldReplay.spirv(base, "terrain_early_z", "terrain_early_z", SPIRVUtils.ShaderKind.FRAGMENT_SHADER)};
        ByteBuffer instVs = TerrainWorldReplay.spirv(base, "anim_inst", "anim_inst", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        try (MemoryStack s = MemoryStack.stackPush()) {
            Float16Repro.init(s);
            TerrainWorldReplay.Dev d = TerrainWorldReplay.device(s, Float16Repro.phys, code, 0);
            if (d.dev == null) {
                System.out.println("# animinstreplay SKIP tier=" + d.tier);
                System.exit(0);
            }
            int before = Float16Repro.ERRORS.size();
            long vs = TerrainIndirectRepro.module(s, d.dev, instVs), fs = TerrainIndirectRepro.module(s, d.dev, code[2]);
            VkDevice dev = d.dev;
            d.undo.push(() -> { vkDestroyShaderModule(dev, vs, null); vkDestroyShaderModule(dev, fs, null); });
            instPipe = pipelineInst(s, d, vs, fs);
            for (boolean flat : new boolean[]{false, true}) {
                AnimReplay.flatTexel = flat;
                scenes(s, d, flat);
            }
            d.close();
            int errs = Float16Repro.ERRORS.size() - before;
            for (String e : Float16Repro.ERRORS.subList(before, Math.min(Float16Repro.ERRORS.size(), before + 5)))
                System.out.println("  ! vk " + e.substring(0, Math.min(240, e.length())).replace("\n", " "));
            check("validation (" + TerrainWorldReplay.MODE + "): 0 errors (" + errs + ")", errs == 0);
        }
        System.out.println("# animinstreplay " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
