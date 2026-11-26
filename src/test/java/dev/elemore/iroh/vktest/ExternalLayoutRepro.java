package dev.elemore.iroh.vktest;

import dev.elemore.iroh.gpu.game.ExternalSampling;
import dev.elemore.iroh.gpu.game.ExternalSampling.Where;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.lwjgl.vulkan.VK12.*;

/**
 * RC-FIX1 (pack clone, Distant Terrain start: "vkUpdateDescriptorSets invalid imageLayout TRANSFER_DST_OPTIMAL", "vkQueueSubmit expects
 * TRANSFER_DST_OPTIMAL, current SHADER_READ_ONLY_OPTIMAL" on the lightmap and Tempest's DynamicTextures). Lavapipe + validation, three
 * frames in flight, six frames; Distant Terrain comes up in frame 1. Per frame, as the game records it:
 * <ol><li>a mod uploads a DynamicTexture ({@code A}: Alex's Caves' own lightmap upload / Tempest's map) through ImageUploadHelper: the
 * upload command buffer U gets the TRANSFER_DST change and the copy; the image is "upload owned" until U is submitted;</li>
 * <li>(LOD up) a compute dispatch outside any pass samples A and a texture never uploaded ({@code B}, UNDEFINED), then a draw inside the
 * api 4 device's own pass samples A again: each through the device's external texture resolve;</li>
 * <li>a vanilla pass binds A through VulkanImage.readOnlyLayout (upload owned: the change goes into U);</li>
 * <li>U's submit puts every upload-owned TRANSFER_DST image back to SHADER_READ_ONLY (ImageUploadHelper.submitCommands); U, then the frame
 * command buffer F, are submitted.</li></ol>
 * The image tracker below mirrors VulkanImage (layout, uploadOwned, frame use). LEGACY resolve = the pre-RC-FIX1 IrohGpuDevice (tracked
 * layout as is, UNDEFINED read as SHADER_READ_ONLY, no transition); FIXED = {@link ExternalSampling#plan}, the rule the game device runs.
 * {@code ./gradlew externalLayoutRepro}: FIXED only, must be validation clean, last line "# extlayout PASS|FAIL". {@code -Plegacy}: the
 * LEGACY recording under its own vkval label: the task FAILS with the in-game VUIDs (the repro of the defect).
 */
public final class ExternalLayoutRepro {
    enum Mode { LEGACY, FIXED }

    static final int SLOTS = 3, FRAMES = 6, LOD_FRAME = 1;
    static final int SRO = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, TDST = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, UNDEF = VK_IMAGE_LAYOUT_UNDEFINED;

    static final String VS = "#version 450\nvoid main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }\n";
    static final String FS = "#version 450\nlayout(set=0,binding=0) uniform sampler2D t;\nlayout(location=0) out vec4 o;\nvoid main() { o = texture(t, vec2(0.5)); }\n";
    static final String CS = "#version 450\nlayout(local_size_x=1) in;\nlayout(set=0,binding=0) uniform sampler2D a;\nlayout(set=0,binding=1) uniform sampler2D b;\n"
            + "layout(set=0,binding=2) buffer O { vec4 v; } o;\nvoid main() { o.v = texelFetch(a, ivec2(0), 0) + texelFetch(b, ivec2(0), 0); }\n";

    static int pass, total;

    static void check(String what, boolean ok) {
        total++;
        if (ok) pass++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    /** VulkanImage's tracked state. */
    static final class Img {
        final long image, view;
        int layout = UNDEF;
        boolean uploadOwned;
        long frameUse = -1;
        Img(long[] iv) { image = iv[0]; view = iv[1]; }
    }

    static long serial;
    static VkCommandBuffer U, F;
    static final List<Img> touched = new ArrayList<>();

    static void transition(MemoryStack s, VkCommandBuffer c, Img i, int to) {
        if (i.layout == to) return;
        TerrainIndirectRepro.barrier(s, c, i.image, i.layout, to, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, i.layout == UNDEF ? 0 : VK_ACCESS_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        i.layout = to;
        if (c == U) { // VulkanImage.noteRecordedIn
            i.uploadOwned = true;
            if (!touched.contains(i)) touched.add(i);
        } else {
            i.uploadOwned = false;
            i.frameUse = serial;
        }
    }

    /** IrohGpuDevice.resolveExternal: the layout the descriptor gets. */
    static int resolve(MemoryStack s, Mode m, Img i, boolean inRendering, boolean rendererPass) {
        if (m == Mode.LEGACY) return i.layout == UNDEF ? SRO : i.layout;
        Where w = ExternalSampling.plan(i.layout, i.uploadOwned, i.frameUse == serial, inRendering, rendererPass);
        switch (w) {
            case NONE -> i.frameUse = serial;
            case UPLOAD_BUFFER -> { transition(s, U, i, SRO); i.frameUse = serial; }
            case FRAME_OUTSIDE_PASS -> transition(s, F, i, SRO);
            default -> throw new IllegalStateException("this recording never reaches " + w);
        }
        return i.layout;
    }

    /** VulkanImage.readOnlyLayout with the renderer's pass bound (vanilla draw binding the lightmap). */
    static int vanillaBind(MemoryStack s, Img i) {
        if (i.layout != SRO) {
            if (i.uploadOwned || i.frameUse != serial) transition(s, U, i, SRO);
            else throw new IllegalStateException("pass-break path not modelled");
        }
        i.frameUse = serial;
        return i.layout;
    }

    public static void main(String[] a) {
        String icd = System.getenv("VK_DRIVER_FILES");
        if (icd == null || !icd.toLowerCase().contains("lvp")) throw new IllegalStateException("refusing to run: VK_DRIVER_FILES must point at lavapipe");
        Mode mode = Boolean.getBoolean("extlayout.legacy") ? Mode.LEGACY : Mode.FIXED;

        // the decision table (every branch, including the two this recording does not reach)
        check("SHADER_READ_ONLY: nothing to record", ExternalSampling.plan(SRO, true, true, true, true) == Where.NONE);
        check("pending upload (upload owned): into the upload buffer, in or out of a pass", ExternalSampling.plan(TDST, true, false, false, false) == Where.UPLOAD_BUFFER
                && ExternalSampling.plan(TDST, true, true, true, true) == Where.UPLOAD_BUFFER);
        check("device pass, not used this frame: upload buffer", ExternalSampling.plan(UNDEF, false, false, true, false) == Where.UPLOAD_BUFFER);
        check("device pass, used this frame: cannot (no pass break inside the device's pass)", ExternalSampling.plan(TDST, false, true, true, true) == Where.CANNOT);
        check("no pass anywhere: frame buffer now", ExternalSampling.plan(UNDEF, false, true, false, false) == Where.FRAME_OUTSIDE_PASS);
        check("renderer pass bound, device outside its pass: VulkanImage.readOnlyLayout rules", ExternalSampling.plan(TDST, false, true, false, true) == Where.RENDERER_RULES);

        int errors;
        try (MemoryStack s = MemoryStack.stackPush()) {
            Float16Repro.init(s);
            int before = Float16Repro.ERRORS.size();
            run(s, mode);
            List<String> mine = Float16Repro.ERRORS.subList(before, Float16Repro.ERRORS.size());
            for (String e : mine.subList(0, Math.min(mine.size(), 12)))
                System.out.println("    ! " + mode + ": " + e.substring(0, Math.min(220, e.length())).replace("\n", " "));
            errors = mine.size();
        }
        System.out.println("case " + mode + ": validation errors=" + errors);
        if (mode == Mode.LEGACY) {
            System.out.println("# extlayout-legacy " + (errors > 0 ? "REPRODUCED" : "NOT-REPRODUCED") + " errors=" + errors + " (expected > 0; the task fails on them)");
            System.exit(errors > 0 ? 0 : 1);
        }
        check("FIXED: 3 frames in flight, LOD up mid-run, DynamicTexture uploaded each frame: 0 validation errors", errors == 0);
        System.out.println("# extlayout " + (pass == total ? "PASS" : "FAIL") + " " + pass + "/" + total);
        System.exit(pass == total ? 0 : 1);
    }

    static ByteBuffer spv(String glsl, int kind) {
        return ImageSyncRepro.spv(glsl, kind);
    }

    static void run(MemoryStack outer, Mode mode) {
        VkPhysicalDevice phys = Float16Repro.phys;
        Deque<Runnable> undo = new ArrayDeque<>();
        ByteBuffer vsCode = spv(VS, Shaderc.shaderc_vertex_shader), fsCode = spv(FS, Shaderc.shaderc_fragment_shader), csCode = spv(CS, Shaderc.shaderc_compute_shader);
        try (MemoryStack s = outer.push()) {
            VkDeviceQueueCreateInfo.Buffer q = VkDeviceQueueCreateInfo.calloc(1, s).sType$Default().queueFamilyIndex(0).pQueuePriorities(s.floats(1f));
            PointerBuffer pp = s.mallocPointer(1);
            VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(q);
            TerrainIndirectRepro.ck(vkCreateDevice(phys, dci, null, pp), "vkCreateDevice");
            VkDevice dev = new VkDevice(pp.get(0), phys, dci);
            undo.push(() -> vkDestroyDevice(dev, null));
            vkGetDeviceQueue(dev, 0, 0, pp);
            VkQueue queue = new VkQueue(pp.get(0), dev);
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
            vkGetPhysicalDeviceMemoryProperties(phys, mp);
            LongBuffer lb = s.mallocLong(1);

            ByteBuffer texels = MemoryUtil.memCalloc(16 * 16 * 4);
            while (texels.hasRemaining()) texels.put((byte) 0x80);
            texels.flip();
            long stage = TerrainIndirectRepro.buffer(s, dev, mp, texels, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, undo);
            MemoryUtil.memFree(texels);
            ByteBuffer zero = MemoryUtil.memCalloc(16);
            long out = TerrainIndirectRepro.buffer(s, dev, mp, zero, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, undo);
            MemoryUtil.memFree(zero);
            Img A = new Img(TerrainIndirectRepro.image(s, dev, mp, 16, 16, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, undo));
            Img B = new Img(TerrainIndirectRepro.image(s, dev, mp, 16, 16, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, undo));
            long[] target = TerrainIndirectRepro.image(s, dev, mp, 8, 8, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, undo);
            TerrainIndirectRepro.ck(vkCreateSampler(dev, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE), null, lb), "sampler");
            long sampler = lb.get(0);
            undo.push(() -> vkDestroySampler(dev, sampler, null));

            // set layouts: graphics (1 sampler, fragment), compute (2 samplers + 1 storage buffer)
            VkDescriptorSetLayoutBinding.Buffer gb = VkDescriptorSetLayoutBinding.calloc(1, s);
            gb.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            TerrainIndirectRepro.ck(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(gb), null, lb), "gdsl");
            long gdsl = lb.get(0);
            undo.push(() -> vkDestroyDescriptorSetLayout(dev, gdsl, null));
            VkDescriptorSetLayoutBinding.Buffer cb = VkDescriptorSetLayoutBinding.calloc(3, s);
            cb.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            cb.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            cb.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            TerrainIndirectRepro.ck(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(cb), null, lb), "cdsl");
            long cdsl = lb.get(0);
            undo.push(() -> vkDestroyDescriptorSetLayout(dev, cdsl, null));
            long[] dpool = new long[SLOTS];
            for (int i = 0; i < SLOTS; i++) {
                VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, s);
                ps.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(16);
                ps.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(4);
                TerrainIndirectRepro.ck(vkCreateDescriptorPool(dev, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(8).pPoolSizes(ps), null, lb), "dpool");
                long p = lb.get(0);
                dpool[i] = p;
                undo.push(() -> vkDestroyDescriptorPool(dev, p, null));
            }

            VkAttachmentDescription.Buffer at = VkAttachmentDescription.calloc(1, s);
            at.get(0).format(VK_FORMAT_R8G8B8A8_UNORM).samples(VK_SAMPLE_COUNT_1_BIT).loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED).finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            VkSubpassDescription.Buffer sp = VkSubpassDescription.calloc(1, s).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS).colorAttachmentCount(1)
                .pColorAttachments(VkAttachmentReference.calloc(1, s).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL));
            // several passes per frame on one colour target: order their attachment writes (else syncval flags the harness, not the subject)
            VkSubpassDependency.Buffer dep = VkSubpassDependency.calloc(1, s);
            dep.get(0).srcSubpass(VK_SUBPASS_EXTERNAL).dstSubpass(0).srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT).dstStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            TerrainIndirectRepro.ck(vkCreateRenderPass(dev, VkRenderPassCreateInfo.calloc(s).sType$Default().pAttachments(at).pSubpasses(sp).pDependencies(dep), null, lb), "renderpass");
            long rp = lb.get(0);
            undo.push(() -> vkDestroyRenderPass(dev, rp, null));
            TerrainIndirectRepro.ck(vkCreateFramebuffer(dev, VkFramebufferCreateInfo.calloc(s).sType$Default().renderPass(rp).pAttachments(s.longs(target[1])).width(8).height(8).layers(1), null, lb), "fb");
            long fbuf = lb.get(0);
            undo.push(() -> vkDestroyFramebuffer(dev, fbuf, null));
            TerrainIndirectRepro.ck(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(gdsl)), null, lb), "glayout");
            long glayout = lb.get(0);
            undo.push(() -> vkDestroyPipelineLayout(dev, glayout, null));
            TerrainIndirectRepro.ck(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(cdsl)), null, lb), "clayout");
            long clayout = lb.get(0);
            undo.push(() -> vkDestroyPipelineLayout(dev, clayout, null));
            long vsm = TerrainIndirectRepro.module(s, dev, vsCode), fsm = TerrainIndirectRepro.module(s, dev, fsCode), csm = TerrainIndirectRepro.module(s, dev, csCode);
            undo.push(() -> { vkDestroyShaderModule(dev, vsm, null); vkDestroyShaderModule(dev, fsm, null); vkDestroyShaderModule(dev, csm, null); });
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
            st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vsm).pName(s.UTF8("main"));
            st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fsm).pName(s.UTF8("main"));
            VkViewport.Buffer vp = VkViewport.calloc(1, s).width(8).height(8).maxDepth(1f);
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.get(0).extent().set(8, 8);
            VkGraphicsPipelineCreateInfo.Buffer gp = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pStages(st)
                .pVertexInputState(VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default())
                .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).pViewports(vp).scissorCount(1).pScissors(sc))
                .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE)
                    .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).lineWidth(1f))
                .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(0xF)))
                .layout(glayout).renderPass(rp).subpass(0);
            TerrainIndirectRepro.ck(vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, gp, null, lb), "gpipeline");
            long gpipe = lb.get(0);
            undo.push(() -> vkDestroyPipeline(dev, gpipe, null));
            VkComputePipelineCreateInfo.Buffer cp = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(clayout);
            cp.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(csm).pName(s.UTF8("main"));
            TerrainIndirectRepro.ck(vkCreateComputePipelines(dev, VK_NULL_HANDLE, cp, null, lb), "cpipeline");
            long cpipe = lb.get(0);
            undo.push(() -> vkDestroyPipeline(dev, cpipe, null));

            TerrainIndirectRepro.ck(vkCreateCommandPool(dev, VkCommandPoolCreateInfo.calloc(s).sType$Default().queueFamilyIndex(0)
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, lb), "pool");
            long pool = lb.get(0);
            undo.push(() -> vkDestroyCommandPool(dev, pool, null));
            PointerBuffer cbs = s.mallocPointer(2 * SLOTS);
            TerrainIndirectRepro.ck(vkAllocateCommandBuffers(dev, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(pool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(2 * SLOTS), cbs), "cbs");
            long[] fence = new long[SLOTS];
            for (int i = 0; i < SLOTS; i++) {
                TerrainIndirectRepro.ck(vkCreateFence(dev, VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT), null, lb), "fence");
                long f = lb.get(0);
                fence[i] = f;
                undo.push(() -> vkDestroyFence(dev, f, null));
            }

            for (int frame = 0; frame < FRAMES; frame++) {
                try (MemoryStack fs = s.push()) {
                    int slot = frame % SLOTS;
                    TerrainIndirectRepro.ck(vkWaitForFences(dev, fs.longs(fence[slot]), true, Long.MAX_VALUE), "wait");
                    vkResetFences(dev, fs.longs(fence[slot]));
                    vkResetDescriptorPool(dev, dpool[slot], 0);
                    U = new VkCommandBuffer(cbs.get(2 * slot), dev);
                    F = new VkCommandBuffer(cbs.get(2 * slot + 1), dev);
                    for (VkCommandBuffer c : new VkCommandBuffer[]{U, F})
                        TerrainIndirectRepro.ck(vkBeginCommandBuffer(c, VkCommandBufferBeginInfo.calloc(fs).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin");
                    serial++;

                    // 1. a mod's DynamicTexture upload (ImageUploadHelper.queueCopy): layout change + copy in U
                    transition(fs, U, A, TDST);
                    VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, fs);
                    r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    r.get(0).imageExtent().set(16, 16, 1);
                    vkCmdCopyBufferToImage(U, stage, A.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, r);

                    VkClearValue.Buffer clear = VkClearValue.calloc(1, fs);
                    VkRenderPassBeginInfo rb = VkRenderPassBeginInfo.calloc(fs).sType$Default().renderPass(rp).framebuffer(fbuf).pClearValues(clear);
                    rb.renderArea().extent().set(8, 8);
                    if (frame >= LOD_FRAME) {
                        // 2a. LOD compute outside any pass, sampling A and B (the device resolves both before binding)
                        int la = resolve(fs, mode, A, false, false), lbb = resolve(fs, mode, B, false, false);
                        long set = allocSet(fs, dev, dpool[slot], cdsl);
                        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(3, fs);
                        w.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                            .pImageInfo(VkDescriptorImageInfo.calloc(1, fs).sampler(sampler).imageView(A.view).imageLayout(la));
                        w.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                            .pImageInfo(VkDescriptorImageInfo.calloc(1, fs).sampler(sampler).imageView(B.view).imageLayout(lbb));
                        w.get(2).sType$Default().dstSet(set).dstBinding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                            .pBufferInfo(VkDescriptorBufferInfo.calloc(1, fs).buffer(out).offset(0).range(VK_WHOLE_SIZE));
                        vkUpdateDescriptorSets(dev, w, null);
                        // the storage output is rewritten every frame (frames overlap on the queue)
                        VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, fs).sType$Default().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
                        vkCmdPipelineBarrier(F, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, mb, null, null);
                        vkCmdBindPipeline(F, VK_PIPELINE_BIND_POINT_COMPUTE, cpipe);
                        vkCmdBindDescriptorSets(F, VK_PIPELINE_BIND_POINT_COMPUTE, clayout, 0, fs.longs(set), null);
                        vkCmdDispatch(F, 1, 1, 1);
                        // 2b. LOD draw inside the device's own pass, sampling A
                        vkCmdBeginRenderPass(F, rb, VK_SUBPASS_CONTENTS_INLINE);
                        drawSampling(fs, dev, dpool[slot], gdsl, sampler, A.view, resolve(fs, mode, A, true, false), gpipe, glayout);
                        vkCmdEndRenderPass(F);
                    }
                    // 3. vanilla pass binding A (VulkanImage.readOnlyLayout while the renderer's pass is bound)
                    vkCmdBeginRenderPass(F, rb, VK_SUBPASS_CONTENTS_INLINE);
                    drawSampling(fs, dev, dpool[slot], gdsl, sampler, A.view, vanillaBind(fs, A), gpipe, glayout);
                    vkCmdEndRenderPass(F);

                    // 4. ImageUploadHelper.submitCommands: upload-owned TRANSFER_DST images back to SHADER_READ_ONLY, U then F
                    for (Img i : touched)
                        if (i.uploadOwned && i.layout == TDST) transition(fs, U, i, SRO);
                    for (Img i : touched) i.uploadOwned = false;
                    touched.clear();
                    TerrainIndirectRepro.ck(vkEndCommandBuffer(U), "endU");
                    TerrainIndirectRepro.ck(vkEndCommandBuffer(F), "endF");
                    TerrainIndirectRepro.ck(vkQueueSubmit(queue, VkSubmitInfo.calloc(1, fs).sType$Default().pCommandBuffers(fs.pointers(U)), VK_NULL_HANDLE), "submitU");
                    TerrainIndirectRepro.ck(vkQueueSubmit(queue, VkSubmitInfo.calloc(1, fs).sType$Default().pCommandBuffers(fs.pointers(F)), fence[slot]), "submitF");
                }
            }
            TerrainIndirectRepro.ck(vkQueueWaitIdle(queue), "waitIdle");
            vkDeviceWaitIdle(dev);
        } finally {
            while (!undo.isEmpty()) undo.pop().run();
            MemoryUtil.memFree(vsCode);
            MemoryUtil.memFree(fsCode);
            MemoryUtil.memFree(csCode);
        }
    }

    static long allocSet(MemoryStack s, VkDevice dev, long pool, long dsl) {
        LongBuffer lb = s.mallocLong(1);
        TerrainIndirectRepro.ck(vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pool).pSetLayouts(s.longs(dsl)), lb), "dset");
        return lb.get(0);
    }

    static void drawSampling(MemoryStack s, VkDevice dev, long pool, long dsl, long sampler, long view, int layout, long pipe, long pipeLayout) {
        long set = allocSet(s, dev, pool, dsl);
        VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, s);
        w.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
            .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(sampler).imageView(view).imageLayout(layout));
        vkUpdateDescriptorSets(dev, w, null);
        vkCmdBindPipeline(F, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
        vkCmdBindDescriptorSets(F, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeLayout, 0, s.longs(set), null);
        vkCmdDraw(F, 3, 1, 0, 0);
    }
}
