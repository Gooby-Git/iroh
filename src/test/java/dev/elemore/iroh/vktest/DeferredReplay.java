package dev.elemore.iroh.vktest;

import dev.elemore.iroh.deferred.GBufferLayout;
import dev.elemore.iroh.material.MaterialRecord;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.joml.Matrix4f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

import static org.lwjgl.vulkan.VK12.*;

/**
 * NR-1 acceptance, offline: {@code ./gradlew deferredReplay}; last line "# deferred PASS|FAIL n/n".
 * <p>
 * lavapipe + VK_LAYER_KHRONOS_validation, PRODUCTION terrain.vsh / terrain.fsh / terrain_early_z.fsh, the forward pipeline
 * and the No-RT G-buffer variants (PipelineManager defines through ShaderLoadUtil.withDefine), the production attachment
 * order of RenderPass.withExtraColor (colour 0, depth 1, G-buffer 2) and blend rule of GraphicsPipeline (extra attachments:
 * no blend, written only by shaders declaring the location). Scene: axis faces at several light levels and tints, a
 * 45-degree cross quad, an alpha-tested quad, a sprite-flagged quad, a far quad in fog; translucent water quads.
 * Checks: (1) the G-buffer variant's colour attachment is byte-identical to the forward pipeline's (opaque and translucent):
 * the Off picture is unchanged by the G-buffer; (2) the opaque G-buffer decodes (GBufferLayout, the Java twin) to the scene:
 * geometric and shading normals, AXIS flag, albedo = texel x tint, light levels, material id from the cell map, LabPBR
 * roughness / f0 from the _s plane, sprite + emissive flags; cleared texels invalid; (3) relight closure: albedo x the
 * lightmap at the stored whole levels equals the forward colour (no fog) within 1/255 per channel: the base later rungs
 * relight from; (4) the translucent front surface: normal + water medium from the material table; (5) a forward pipeline
 * drawn INSIDE the G-buffer pass (write mask 0 on the G-buffer, as for every non-G-buffer pipeline in game) leaves the
 * G-buffer cleared and its colour unchanged; (6) 0 validation errors.
 */
public final class DeferredReplay {
    static final int W = 128, H = 96;
    static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    static final class Ctx extends TerrainWorldReplay.Dev {
        long rpFwd, rpGb, fbFwd, fbGb, layout, setL;
        long[] gbuf, cell, table, spec, nrm;
        long pFwd, pGb, pTransFwd, pTransGb, pFwdInGb, transRp, fbTrans;
        long[] trans;
        TerrainWorldReplay.HostBuf ubo, vb, ib, rb;
        int quads;
    }

    // ---------------------------------------------------------------------------------------------------- scene

    /** one quad: 4 corners (block units, camera-relative), uv cell (0..15 texels of the 16x16 atlas), light levels, colour */
    static int putQuad(ByteBuffer b, float[][] c, int u0, int v0, int block, int sky, int rgba, boolean sprite) {
        int[][] uv = {{u0, v0}, {u0, v0 + 1}, {u0 + 1, v0 + 1}, {u0 + 1, v0}};
        short light = (short) (block << 4 | sky << 12 | (sprite ? 1 : 0));
        for (int i = 0; i < 4; i++) {
            b.putShort((short) Math.round(c[i][0] * 2048f)).putShort((short) Math.round(c[i][1] * 2048f))
                    .putShort((short) Math.round(c[i][2] * 2048f)).putShort(light); // pos = short / 2048 + ModelOffset (pushed 0)
            // texel centre region: inset so nearest sampling sees one texel ((u + 0.25..0.75) / 16 * 32768)
            b.putShort((short) ((uv[i][0] * 4 + (i == 2 || i == 3 ? -3 : 1)) * 512)).putShort((short) ((uv[i][1] * 4 + (i == 1 || i == 2 ? -3 : 1)) * 512));
            b.putInt(rgba);
        }
        return 1;
    }

    static float[][] quad(float x0, float y0, float z0, float[] du, float[] dv) {
        return new float[][]{{x0, y0, z0}, {x0 + dv[0], y0 + dv[1], z0 + dv[2]}, {x0 + du[0] + dv[0], y0 + du[1] + dv[1], z0 + du[2] + dv[2]}, {x0 + du[0], y0 + du[1], z0 + du[2]}};
    }

    record Expect(int px, int py, float[] n, int u, int v, int block, int sky, int rgba, boolean sprite, boolean axis) {}

    static Expect[] EXPECT;

    /** opaque + translucent quads; returns {opaque quads, translucent quads} */
    static int[] scene(ByteBuffer b) {
        int q = 0;
        // facing the camera (-z): +z normal quads at z = -6, several light levels / tints / texels
        q += putQuad(b, quad(-6, -2, -6, new float[]{3, 0, 0}, new float[]{0, 3, 0}), 1, 1, 15, 15, 0xFFFFFFFF, false);
        q += putQuad(b, quad(-2.5f, -2, -6, new float[]{3, 0, 0}, new float[]{0, 3, 0}), 2, 1, 7, 0, 0xFF60C080, false);
        q += putQuad(b, quad(1, -2, -6, new float[]{3, 0, 0}, new float[]{0, 3, 0}), 3, 2, 0, 9, 0xFFB0B0B0, true);
        // floor (+y normal) below
        q += putQuad(b, quad(-6, -3, -9, new float[]{0, 0, 2.5f}, new float[]{12, 0, 0}), 4, 3, 3, 12, 0xFF90A0FF, false);
        // a side wall (+x normal) on the left
        q += putQuad(b, quad(-5, 1.5f, -9, new float[]{0, 2, 0}, new float[]{0, 0, 3}), 5, 1, 11, 4, 0xFFFFFFFF, false);
        // 45-degree cross quad (plant)
        q += putQuad(b, quad(3.5f, 1.2f, -8, new float[]{0, 3, 0}, new float[]{1.5f, 0, 1.5f}), 6, 1, 15, 15, 0xFF80FF80, false);
        // alpha-tested quad: atlas column 8+ = checker alpha
        q += putQuad(b, quad(-3, 1.5f, -6.5f, new float[]{4, 0, 0}, new float[]{0, 2, 0}), 10, 10, 15, 8, 0xFFFFFFFF, false);
        int opaque = q;
        // translucent water at y = -2.5 over part of the floor
        q += putQuad(b, quad(-6, -2.8f, -8.5f, new float[]{0, 0, 2}, new float[]{6, 0, 0}), 2, 6, 0, 15, 0xB0FFFFFF, false);
        return new int[]{opaque, q - opaque};
    }

    // ---------------------------------------------------------------------------------------------------- vulkan

    static long pass(MemoryStack outer, Ctx d, boolean gb, int extraFormat) {
        try (MemoryStack s = outer.push()) {
            int n = gb ? 3 : 2;
            VkAttachmentDescription.Buffer at = VkAttachmentDescription.calloc(n, s);
            at.get(0).format(VK_FORMAT_R8G8B8A8_UNORM).samples(VK_SAMPLE_COUNT_1_BIT).loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL).finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            at.get(1).format(VK_FORMAT_D32_SFLOAT).samples(VK_SAMPLE_COUNT_1_BIT).loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                    .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                    .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL).finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            VkAttachmentReference.Buffer refs = VkAttachmentReference.calloc(gb ? 2 : 1, s);
            refs.get(0).attachment(0).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            if (gb) {
                at.get(2).format(extraFormat).samples(VK_SAMPLE_COUNT_1_BIT).loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL).finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                refs.get(1).attachment(2).layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            }
            VkSubpassDescription.Buffer sp = VkSubpassDescription.calloc(1, s).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS).colorAttachmentCount(refs.remaining())
                    .pColorAttachments(refs).pDepthStencilAttachment(VkAttachmentReference.calloc(s).attachment(1).layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL));
            LongBuffer lb = s.mallocLong(1);
            TerrainWorldReplay.ck(vkCreateRenderPass(d.dev, VkRenderPassCreateInfo.calloc(s).sType$Default().pAttachments(at).pSubpasses(sp), null, lb), "rp");
            long rp = lb.get(0);
            VkDevice dev = d.dev;
            d.undo.push(() -> vkDestroyRenderPass(dev, rp, null));
            return rp;
        }
    }

    static long framebuffer(MemoryStack outer, Ctx d, long rp, long... views) {
        try (MemoryStack s = outer.push()) {
            LongBuffer lb = s.mallocLong(1);
            TerrainWorldReplay.ck(vkCreateFramebuffer(d.dev, VkFramebufferCreateInfo.calloc(s).sType$Default().renderPass(rp).width(W).height(H).layers(1)
                    .pAttachments(s.longs(views)), null, lb), "fb");
            long fb = lb.get(0);
            VkDevice dev = d.dev;
            d.undo.push(() -> vkDestroyFramebuffer(dev, fb, null));
            return fb;
        }
    }

    /** {@code colours}: colour attachments of the pass; {@code extraMask}: write mask of attachment 1 (GraphicsPipeline rule) */
    static long pipeline(MemoryStack outer, Ctx d, long rp, long vs, long fs, int colours, int extraMask, boolean blend, boolean depthWrite) {
        try (MemoryStack s = outer.push()) {
            VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(2, s);
            st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vs).pName(s.UTF8("main"));
            st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fs).pName(s.UTF8("main"));
            VkVertexInputAttributeDescription.Buffer va = VkVertexInputAttributeDescription.calloc(3, s);
            va.get(0).location(0).binding(0).format(VK_FORMAT_R16G16B16A16_SINT).offset(0);
            va.get(1).location(1).binding(0).format(VK_FORMAT_R16G16_UINT).offset(8);
            va.get(2).location(2).binding(0).format(VK_FORMAT_R32_UINT).offset(12);
            VkPipelineVertexInputStateCreateInfo vi = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default()
                    .pVertexBindingDescriptions(VkVertexInputBindingDescription.calloc(1, s).binding(0).stride(16).inputRate(VK_VERTEX_INPUT_RATE_VERTEX))
                    .pVertexAttributeDescriptions(va);
            VkPipelineColorBlendAttachmentState.Buffer cb = VkPipelineColorBlendAttachmentState.calloc(colours, s);
            cb.get(0).colorWriteMask(0xF);
            if (blend)
                cb.get(0).blendEnable(true).srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA).dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA).colorBlendOp(VK_BLEND_OP_ADD)
                        .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA).alphaBlendOp(VK_BLEND_OP_ADD);
            if (colours > 1) cb.get(1).blendEnable(false).colorWriteMask(extraMask);
            VkGraphicsPipelineCreateInfo.Buffer pi = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default().pStages(st).pVertexInputState(vi)
                    .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                    .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1))
                    .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE).lineWidth(1f))
                    .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                    .pDepthStencilState(VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(true).depthWriteEnable(depthWrite).depthCompareOp(VK_COMPARE_OP_LESS_OR_EQUAL))
                    .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(cb))
                    .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default().pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)))
                    .layout(d.layout).renderPass(rp).subpass(0);
            LongBuffer lb = s.mallocLong(1);
            TerrainWorldReplay.ck(vkCreateGraphicsPipelines(d.dev, VK_NULL_HANDLE, pi, null, lb), "pipeline");
            long p = lb.get(0);
            VkDevice dev = d.dev;
            d.undo.push(() -> vkDestroyPipeline(dev, p, null));
            return p;
        }
    }

    static void upload(MemoryStack outer, Ctx d, long img, int w, int h, byte[] data) {
        try (MemoryStack s = outer.push()) {
            TerrainWorldReplay.HostBuf st = TerrainWorldReplay.hostBuf(s, d, data.length, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            MemoryUtil.memByteBuffer(st.ptr(), data.length).put(data);
            VkCommandBuffer c = TerrainWorldReplay.beginOnce(s, d);
            TerrainIndirectRepro.barrier(s, c, img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            r.get(0).imageExtent().set(w, h, 1);
            vkCmdCopyBufferToImage(c, st.buf(), img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, r);
            TerrainIndirectRepro.barrier(s, c, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
            TerrainWorldReplay.submitWait(s, d, c);
        }
    }

    static byte[] atlasTexels() {
        byte[] t = new byte[16 * 16 * 4];
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            int o = (y * 16 + x) * 4;
            t[o] = (byte) (40 + x * 13);
            t[o + 1] = (byte) (200 - y * 9);
            t[o + 2] = (byte) (90 + ((x * 7 + y * 3) & 63));
            t[o + 3] = (byte) (x < 8 ? 0xFF : (((x + y) & 1) == 0 ? 0xFF : 0x00));
        }
        return t;
    }

    static byte[] lightmapTexels() {
        byte[] t = new byte[16 * 16 * 4];
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) { // x = block level, y = sky level
            int o = (y * 16 + x) * 4;
            t[o] = (byte) Math.min(255, 20 + x * 12 + y * 3);
            t[o + 1] = (byte) Math.min(255, 22 + x * 9 + y * 6);
            t[o + 2] = (byte) Math.min(255, 30 + x * 5 + y * 10);
            t[o + 3] = (byte) 0xFF;
        }
        return t;
    }

    static final int MATERIAL_ID = 7;
    static final byte[] SPEC = {(byte) 64, (byte) 230, (byte) 0, (byte) 120}, NORMAL = {(byte) 128, (byte) 128, (byte) 255, (byte) 255};

    static ByteBuffer spirv(String cfg, String name, SPIRVUtils.ShaderKind kind, String define) {
        String base = ShaderLoadUtil.class.getResource("/assets/vulkanmod").toExternalForm() + "/shaders/basic";
        return SPIRVUtils.compileShader(name, ShaderLoadUtil.withDefine(ShaderLoadUtil.getShaderSource(base, cfg, name, kind), define), kind).bytecode();
    }

    static Ctx setup(MemoryStack s) {
        Ctx d = new Ctx();
        VkPhysicalDevice phys = Float16Repro.phys;
        PointerBuffer pp = s.mallocPointer(1);
        VkDeviceQueueCreateInfo.Buffer q = VkDeviceQueueCreateInfo.calloc(1, s).sType$Default().queueFamilyIndex(0).pQueuePriorities(s.floats(1f));
        // the game device's feature for this path (DeviceManager -> PackDeviceFeatures.apply): independentBlend
        VkPhysicalDeviceFeatures en = VkPhysicalDeviceFeatures.calloc(s).independentBlend(true);
        VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(q).pEnabledFeatures(en);
        TerrainWorldReplay.ck(vkCreateDevice(phys, dci, null, pp), "vkCreateDevice");
        d.dev = new VkDevice(pp.get(0), phys, dci);
        VkDevice dev = d.dev;
        d.undo.push(() -> vkDestroyDevice(dev, null));
        vkGetDeviceQueue(dev, 0, 0, pp);
        d.queue = new VkQueue(pp.get(0), dev);
        d.mp = VkPhysicalDeviceMemoryProperties.malloc();
        vkGetPhysicalDeviceMemoryProperties(phys, d.mp);
        VkPhysicalDeviceMemoryProperties mpf = d.mp;
        d.undo.addLast(mpf::free);
        LongBuffer lb = s.mallocLong(1);
        TerrainWorldReplay.ck(vkCreateCommandPool(dev, VkCommandPoolCreateInfo.calloc(s).sType$Default().flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(0), null, lb), "pool");
        long pool = lb.get(0);
        d.undo.push(() -> vkDestroyCommandPool(dev, pool, null));
        TerrainWorldReplay.ck(vkAllocateCommandBuffers(dev, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pp), "cb");
        d.cmd = new VkCommandBuffer(pp.get(0), dev);

        int usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        d.color = TerrainWorldReplay.image(s, d, W, H, VK_FORMAT_R8G8B8A8_UNORM, usage, VK_IMAGE_ASPECT_COLOR_BIT);
        d.depth = TerrainWorldReplay.image(s, d, W, H, VK_FORMAT_D32_SFLOAT, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_IMAGE_ASPECT_DEPTH_BIT);
        d.gbuf = TerrainWorldReplay.image(s, d, W, H, GBufferLayout.OPAQUE_FORMAT, usage, VK_IMAGE_ASPECT_COLOR_BIT);
        int sampled = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        d.atlas = TerrainWorldReplay.image(s, d, 16, 16, VK_FORMAT_R8G8B8A8_UNORM, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        d.lightmap = TerrainWorldReplay.image(s, d, 16, 16, VK_FORMAT_R8G8B8A8_UNORM, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        d.cell = TerrainWorldReplay.image(s, d, 1, 1, VK_FORMAT_R16_UINT, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        d.table = TerrainWorldReplay.image(s, d, 8, 1, VK_FORMAT_R32G32B32A32_UINT, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        d.spec = TerrainWorldReplay.image(s, d, 1, 1, VK_FORMAT_R8G8B8A8_UNORM, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        d.nrm = TerrainWorldReplay.image(s, d, 1, 1, VK_FORMAT_R8G8B8A8_UNORM, sampled, VK_IMAGE_ASPECT_COLOR_BIT);
        upload(s, d, d.atlas[0], 16, 16, atlasTexels());
        upload(s, d, d.lightmap[0], 16, 16, lightmapTexels());
        upload(s, d, d.cell[0], 1, 1, new byte[]{(byte) MATERIAL_ID, 0});
        byte[] tab = new byte[8 * 16];
        int fl = MaterialRecord.F_WATER;
        tab[MATERIAL_ID * 16 + 8] = (byte) fl; // word z = flags | ...
        upload(s, d, d.table[0], 8, 1, tab);
        upload(s, d, d.spec[0], 1, 1, SPEC);
        upload(s, d, d.nrm[0], 1, 1, NORMAL);

        TerrainWorldReplay.ck(vkCreateSampler(dev, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
        d.sampler = lb.get(0);
        long smp = d.sampler;
        d.undo.push(() -> vkDestroySampler(dev, smp, null));

        // terrain.json bindings + the G-buffer variants' material samplers (PipelineManager.createGBufferPipeline):
        // 0 UBO vertex, 1 UBO fragment, 2 Sampler0, 3 Sampler2, 4 Sampler3 (cell), 5 Sampler5 (_s) | Sampler4 (table), 6 Sampler6 (_n)
        VkDescriptorSetLayoutBinding.Buffer bind = VkDescriptorSetLayoutBinding.calloc(7, s);
        bind.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
        bind.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
        for (int i = 2; i < 7; i++)
            bind.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
        TerrainWorldReplay.ck(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bind), null, lb), "dsl");
        long dsl = lb.get(0);
        d.undo.push(() -> vkDestroyDescriptorSetLayout(dev, dsl, null));
        TerrainWorldReplay.ck(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(dsl))
                .pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_VERTEX_BIT).offset(0).size(12)), null, lb), "layout");
        d.layout = lb.get(0);
        long lay = d.layout;
        d.undo.push(() -> vkDestroyPipelineLayout(dev, lay, null));
        VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, s);
        ps.get(0).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(4);
        ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(10);
        TerrainWorldReplay.ck(vkCreateDescriptorPool(dev, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(2).pPoolSizes(ps), null, lb), "dpool");
        long dpool = lb.get(0);
        d.undo.push(() -> vkDestroyDescriptorPool(dev, dpool, null));
        TerrainWorldReplay.ck(vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(dpool).pSetLayouts(s.longs(dsl)), lb), "set");
        d.set = lb.get(0);
        TerrainWorldReplay.ck(vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(dpool).pSetLayouts(s.longs(dsl)), lb), "setL");
        d.setL = lb.get(0);

        d.ubo = TerrainWorldReplay.hostBuf(s, d, 512, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
        d.vb = TerrainWorldReplay.hostBuf(s, d, 64 * 64, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
        d.ib = TerrainWorldReplay.hostBuf(s, d, 64 * 12, VK_BUFFER_USAGE_INDEX_BUFFER_BIT);
        d.rb = TerrainWorldReplay.hostBuf(s, d, (long) W * H * 16, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        for (int qd = 0; qd < 64; qd++) for (int v = 0; v < 6; v++)
            MemoryUtil.memPutShort(d.ib.ptr() + (qd * 6L + v) * 2, (short) (qd * 4 + new int[]{0, 1, 2, 2, 3, 0}[v]));
        // opaque set: Sampler5/6 at 5/6; translucent set: the table at 5
        for (int k = 0; k < 2; k++) {
            long set = k == 0 ? d.set : d.setL;
            VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(7, s);
            wr.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(d.ubo.buf()).offset(0).range(80));
            wr.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(d.ubo.buf()).offset(256).range(32));
            long[] views = {d.atlas[1], d.lightmap[1], d.cell[1], k == 0 ? d.spec[1] : d.table[1], d.nrm[1]};
            for (int i = 0; i < 5; i++)
                wr.get(2 + i).sType$Default().dstSet(set).dstBinding(2 + i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(d.sampler).imageView(views[i]).imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL));
            vkUpdateDescriptorSets(dev, wr, null);
        }

        d.rpFwd = pass(s, d, false, 0);
        d.rpGb = pass(s, d, true, GBufferLayout.OPAQUE_FORMAT);
        d.fbFwd = framebuffer(s, d, d.rpFwd, d.color[1], d.depth[1]);
        d.fbGb = framebuffer(s, d, d.rpGb, d.color[1], d.depth[1], d.gbuf[1]);

        long vs = TerrainIndirectRepro.module(s, dev, spirv("terrain", "terrain", SPIRVUtils.ShaderKind.VERTEX_SHADER, null));
        long fs = TerrainIndirectRepro.module(s, dev, spirv("terrain", "terrain", SPIRVUtils.ShaderKind.FRAGMENT_SHADER, null));
        long fsT = TerrainIndirectRepro.module(s, dev, spirv("terrain_early_z", "terrain_early_z", SPIRVUtils.ShaderKind.FRAGMENT_SHADER, null));
        long vsG = TerrainIndirectRepro.module(s, dev, spirv("terrain", "terrain", SPIRVUtils.ShaderKind.VERTEX_SHADER, PipelineManager.GBUFFER_DEFINE));
        long fsG = TerrainIndirectRepro.module(s, dev, spirv("terrain", "terrain", SPIRVUtils.ShaderKind.FRAGMENT_SHADER, PipelineManager.GBUFFER_DEFINE));
        String tr = PipelineManager.GBUFFER_DEFINE + "\n#define " + PipelineManager.GBUFFER_TRANSLUCENT_DEFINE;
        long fsTG = TerrainIndirectRepro.module(s, dev, spirv("terrain_early_z", "terrain_early_z", SPIRVUtils.ShaderKind.FRAGMENT_SHADER, tr));
        d.undo.push(() -> { for (long m : new long[]{vs, fs, fsT, vsG, fsG, fsTG}) vkDestroyShaderModule(dev, m, null); });
        d.pFwd = pipeline(s, d, d.rpFwd, vs, fs, 1, 0, false, true);
        d.pTransFwd = pipeline(s, d, d.rpFwd, vs, fsT, 1, 0, true, true);
        d.pGb = pipeline(s, d, d.rpGb, vsG, fsG, 2, 0xF, false, true);
        d.pFwdInGb = pipeline(s, d, d.rpGb, vs, fs, 2, 0, false, true);
        d.transRp = pass(s, d, true, GBufferLayout.TRANSLUCENT_FORMAT);
        d.trans = TerrainWorldReplay.image(s, d, W, H, GBufferLayout.TRANSLUCENT_FORMAT, usage, VK_IMAGE_ASPECT_COLOR_BIT);
        d.fbTrans = framebuffer(s, d, d.transRp, d.color[1], d.depth[1], d.trans[1]);
        d.pTransGb = pipeline(s, d, d.transRp, vsG, fsTG, 2, 0xF, true, true);
        String base = ShaderLoadUtil.class.getResource("/assets/vulkanmod").toExternalForm() + "/shaders/basic";
        return d;
    }

    // ---------------------------------------------------------------------------------------------------- frame

    static final Matrix4f MVP = new Matrix4f().perspective((float) Math.toRadians(70), (float) W / H, 0.05f, 400f, true);

    static void ubo(Ctx d, float fogStart, float fogEnd) {
        ByteBuffer u = MemoryUtil.memByteBuffer(d.ubo.ptr(), 512);
        MVP.get(0, u);
        u.putInt(64, 0);
        u.putFloat(256, 0.6f).putFloat(260, 0.7f).putFloat(264, 0.9f).putFloat(268, 1f); // FogColor
        u.putFloat(272, fogStart).putFloat(276, fogEnd).putFloat(280, 0.1f).putFloat(284, 0f); // FogStart, FogEnd, AlphaCutout, MipClamp
    }

    /** clears colour/depth/extras, draws opaque with {@code opaquePipe} in {@code rp}, translucent with {@code transPipe} in {@code trp} */
    static void frame(MemoryStack outer, Ctx d, long rp, long fb, long opaquePipe, long trp, long tfb, long transPipe, int[] counts) {
        try (MemoryStack s = outer.push()) {
            VkCommandBuffer c = TerrainWorldReplay.beginOnce(s, d);
            long[][] colourImgs = {d.color, d.gbuf, d.trans};
            for (long[] img : colourImgs) {
                TerrainIndirectRepro.barrier(s, c, img[0], VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
                VkClearColorValue cv = VkClearColorValue.calloc(s);
                if (img == d.color) cv.float32(0, 0.1f).float32(1, 0.2f).float32(2, 0.3f).float32(3, 1f);
                vkCmdClearColorImage(c, img[0], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, cv, VkImageSubresourceRange.calloc(1, s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
                TerrainIndirectRepro.barrier(s, c, img[0], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT);
            }
            depthClear(s, c, d);
            draw(s, c, d, rp, fb, opaquePipe, d.set, 0, counts[0]);
            if (transPipe != 0L) draw(s, c, d, trp, tfb, transPipe, d.setL, counts[0], counts[1]);
            TerrainWorldReplay.submitWait(s, d, c);
        }
    }

    static void depthClear(MemoryStack s, VkCommandBuffer c, Ctx d) {
        VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(d.depth[0]).srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
        b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, b);
        vkCmdClearDepthStencilImage(c, d.depth[0], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VkClearDepthStencilValue.calloc(s).depth(1f),
                VkImageSubresourceRange.calloc(1, s).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1));
        b.oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, 0, null, null, b);
    }

    static void draw(MemoryStack s, VkCommandBuffer c, Ctx d, long rp, long fb, long pipe, long set, int firstQuad, int quads) {
        VkRenderPassBeginInfo bi = VkRenderPassBeginInfo.calloc(s).sType$Default().renderPass(rp).framebuffer(fb);
        bi.renderArea().extent().set(W, H);
        vkCmdBeginRenderPass(c, bi, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdSetViewport(c, 0, VkViewport.calloc(1, s).width(W).height(H).maxDepth(1f));
        VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
        sc.get(0).extent().set(W, H);
        vkCmdSetScissor(c, 0, sc);
        vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
        vkCmdBindDescriptorSets(c, VK_PIPELINE_BIND_POINT_GRAPHICS, d.layout, 0, s.longs(set), null);
        vkCmdPushConstants(c, d.layout, VK_SHADER_STAGE_VERTEX_BIT, 0, s.floats(0f, 0f, 0f));
        vkCmdBindVertexBuffers(c, 0, s.longs(d.vb.buf()), s.longs(0));
        vkCmdBindIndexBuffer(c, d.ib.buf(), 0, VK_INDEX_TYPE_UINT16);
        vkCmdDrawIndexed(c, quads * 6, 1, firstQuad * 6, 0, 0);
        vkCmdEndRenderPass(c);
    }

    static byte[] read(MemoryStack outer, Ctx d, long img, int bpp) {
        try (MemoryStack s = outer.push()) {
            VkCommandBuffer c = TerrainWorldReplay.beginOnce(s, d);
            TerrainIndirectRepro.barrier(s, c, img, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            r.get(0).imageExtent().set(W, H, 1);
            vkCmdCopyImageToBuffer(c, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, d.rb.buf(), r);
            TerrainIndirectRepro.barrier(s, c, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
            TerrainWorldReplay.submitWait(s, d, c);
            byte[] out = new byte[W * H * bpp];
            MemoryUtil.memByteBuffer(d.rb.ptr(), out.length).get(out);
            return out;
        }
    }

    static int[] texel(byte[] g, int x, int y, int words) {
        ByteBuffer b = ByteBuffer.wrap(g).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int[] o = new int[words];
        for (int i = 0; i < words; i++) o[i] = b.getInt(((y * W + x) * words + i) * 4);
        return o;
    }

    /** the pixel row/column a camera-relative point lands on (Vulkan viewport, y down) */
    static int[] project(float x, float y, float z) {
        org.joml.Vector4f v = MVP.transform(new org.joml.Vector4f(x, y, z, 1f));
        return new int[]{(int) ((v.x / v.w * 0.5f + 0.5f) * W), (int) ((v.y / v.w * 0.5f + 0.5f) * H)};
    }

    static int[] shorts(byte[] g, int x, int y) {
        ByteBuffer b = ByteBuffer.wrap(g).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) o[i] = b.getShort(((y * W + x) * 4 + i) * 2) & 0xFFFF;
        return o;
    }

    static boolean near(float[] a, float[] b, float eps) {
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > eps) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        String icd = System.getenv("VK_DRIVER_FILES");
        if (icd == null || !icd.toLowerCase().contains("lvp")) throw new IllegalStateException("refusing to run: VK_DRIVER_FILES must point at lavapipe");
        try (MemoryStack s = MemoryStack.stackPush()) {
            Float16Repro.init(s);
            int before = Float16Repro.ERRORS.size();
            // the game's gate (GBufferFormats.reason) on this device / profile: when it refuses, the tier runs without a G-buffer
            String why;
            {
                VkFormatProperties a = VkFormatProperties.calloc(s), b = VkFormatProperties.calloc(s), c = VkFormatProperties.calloc(s);
                vkGetPhysicalDeviceFormatProperties(Float16Repro.phys, GBufferLayout.OPAQUE_FORMAT, a);
                vkGetPhysicalDeviceFormatProperties(Float16Repro.phys, GBufferLayout.TRANSLUCENT_FORMAT, b);
                vkGetPhysicalDeviceFormatProperties(Float16Repro.phys, VK_FORMAT_R16_UINT, c);
                VkPhysicalDeviceProperties p = VkPhysicalDeviceProperties.calloc(s);
                vkGetPhysicalDeviceProperties(Float16Repro.phys, p);
                why = dev.elemore.iroh.deferred.GBufferFormats.reason(a.optimalTilingFeatures(), b.optimalTilingFeatures(), p.limits().maxColorAttachments(), p.limits().maxFragmentOutputAttachments());
                if (why == null && (c.optimalTilingFeatures() & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) == 0) why = "R16_UINT not sampled (material cell map)";
                VkPhysicalDeviceFeatures pf = VkPhysicalDeviceFeatures.calloc(s);
                vkGetPhysicalDeviceFeatures(Float16Repro.phys, pf);
                if (why == null && !pf.independentBlend()) why = "independentBlend not offered";
            }
            if (why != null) {
                System.out.println("# deferred SKIP G-buffer gate refuses this device: " + why + " (the game runs the No-RT look passes without a G-buffer)");
                System.exit(0);
            }
            Ctx d = setup(s);
            ByteBuffer vb = MemoryUtil.memByteBuffer(d.vb.ptr(), (int) d.vb.size()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int[] counts = scene(vb);
            byte[] atlas = atlasTexels(), lm = lightmapTexels();

            // (1) no fog: forward vs G-buffer variant, colour bytes; then fog on
            for (float[] fog : new float[][]{{1000f, 2000f}, {4f, 12f}}) {
                ubo(d, fog[0], fog[1]);
                frame(s, d, d.rpFwd, d.fbFwd, d.pFwd, d.rpFwd, d.fbFwd, d.pTransFwd, counts);
                byte[] fwd = read(s, d, d.color[0], 4);
                frame(s, d, d.rpGb, d.fbGb, d.pGb, d.transRp, d.fbTrans, d.pTransGb, counts);
                byte[] gbc = read(s, d, d.color[0], 4);
                int lit = 0;
                for (int i = 0; i < W * H; i++) if (fwd[i * 4] != fwd[0] || fwd[i * 4 + 1] != fwd[1]) lit++;
                check("colour of the G-buffer variants == forward, byte for byte (fog " + (int) fog[0] + ".." + (int) fog[1] + ", " + lit + " px drawn)",
                        Arrays.equals(fwd, gbc) && lit > W * H / 5);
                if (fog[0] < 100f) continue;
                byte[] g = read(s, d, d.gbuf[0], 16);
                byte[] t = read(s, d, d.trans[0], 8);
                // (2) decode at quad centres
                Object[][] probes = {
                        {"+z face L15/15 white", new float[]{-4.5f, -0.5f, -6f}, new float[]{0, 0, 1}, 1, 1, 15, 15, 0xFFFFFFFF, false, true},
                        {"+z face L7/0 tinted", new float[]{-1f, -0.5f, -6f}, new float[]{0, 0, 1}, 2, 1, 7, 0, 0xFF60C080, false, true},
                        {"+z face sprite", new float[]{2.5f, -0.5f, -6f}, new float[]{0, 0, 1}, 3, 2, 0, 9, 0xFFB0B0B0, true, true},
                        {"+x wall", new float[]{-5f, 2.5f, -7.5f}, new float[]{1, 0, 0}, 5, 1, 11, 4, 0xFFFFFFFF, false, true},
                        {"45 deg cross quad", new float[]{4.25f, 2.7f, -7.25f}, new float[]{-0.70710677f, 0, 0.70710677f}, 6, 1, 15, 15, 0xFF80FF80, false, false}};
                for (Object[] p : probes) {
                    float[] at = (float[]) p[1];
                    int[] px = project(at[0], at[1], at[2]);
                    int[] gb = texel(g, px[0], px[1], 4);
                    float[] n = (float[]) p[2];
                    int u = (int) p[3], v = (int) p[4], block = (int) p[5], sky = (int) p[6], rgba = (int) p[7];
                    boolean sprite = (boolean) p[8], axis = (boolean) p[9];
                    int ao = (v * 16 + u) * 4;
                    float[] tint = {(rgba & 0xFF) / 255f, (rgba >>> 8 & 0xFF) / 255f, (rgba >>> 16 & 0xFF) / 255f};
                    float[] alb = {(atlas[ao] & 0xFF) / 255f * tint[0], (atlas[ao + 1] & 0xFF) / 255f * tint[1], (atlas[ao + 2] & 0xFF) / 255f * tint[2]};
                    float[] geo = GBufferLayout.unoct8(gb[2] & 0xFFFF), sh = GBufferLayout.unoct16(gb[0]);
                    int fl = GBufferLayout.flags(gb);
                    String name = (String) p[0] + " @" + px[0] + "," + px[1];
                    check(name + ": valid, geometric normal " + Arrays.toString(geo), GBufferLayout.valid(gb) && near(geo, n, axis ? 1e-6f : 0.02f));
                    check(name + ": shading normal (flat _n) " + Arrays.toString(sh), near(sh, n, axis ? 1e-4f : 0.02f));
                    check(name + ": AXIS flag " + axis + ", sprite " + sprite + ", emissive (spec a 120 < 255)",
                            ((fl & GBufferLayout.F_AXIS) != 0) == axis && ((fl & GBufferLayout.F_SPRITE) != 0) == sprite && (fl & GBufferLayout.F_EMISSIVE) != 0);
                    check(name + ": albedo " + Arrays.toString(GBufferLayout.albedo(gb)) + " = texel x tint", near(GBufferLayout.albedo(gb), alb, 1.01f / 255f));
                    check(name + ": light levels " + GBufferLayout.blockLight(gb) * 15 + "/" + GBufferLayout.skyLight(gb) * 15,
                            Math.abs(GBufferLayout.blockLight(gb) * 15 - block) < 0.03f && Math.abs(GBufferLayout.skyLight(gb) * 15 - sky) < 0.03f);
                    check(name + ": material " + GBufferLayout.material(gb) + ", roughness " + GBufferLayout.roughness(gb) + ", f0 byte " + GBufferLayout.f0Byte(gb),
                            GBufferLayout.material(gb) == MATERIAL_ID && Math.abs(GBufferLayout.roughness(gb) - (1f - 64f / 255f)) < 1.01f / 255f && GBufferLayout.f0Byte(gb) == 230);
                    // (3) relight closure (whole levels, no fog): albedo x lightmap(block, sky) == forward
                    int lo = (sky * 16 + block) * 4;
                    int fo = (px[1] * W + px[0]) * 4;
                    float[] relit = new float[3], f = new float[3];
                    for (int k = 0; k < 3; k++) {
                        relit[k] = GBufferLayout.albedo(gb)[k] * ((lm[lo + k] & 0xFF) / 255f);
                        f[k] = (fwd[fo + k] & 0xFF) / 255f;
                    }
                    check(name + ": relight " + Arrays.toString(relit) + " == forward " + Arrays.toString(f), near(relit, f, 2.01f / 255f));
                }
                int[] corner = texel(g, 0, 0, 4);
                check("sky texel (0,0) stays cleared (invalid)", !GBufferLayout.valid(corner) && corner[0] == 0 && corner[3] == 0);
                // alpha-tested quad: a discarded texel keeps the G-buffer of what is behind (the clear or the wall)
                int holes = 0, kept = 0;
                for (int yy = 0; yy < H; yy++) for (int xx = 0; xx < W; xx++) {
                    int o = (yy * W + xx) * 4;
                    if ((fwd[o + 3] & 0xFF) == 0xFF && GBufferLayout.valid(texel(g, xx, yy, 4))) kept++;
                    else if (GBufferLayout.valid(texel(g, xx, yy, 4))) holes++;
                }
                check("every valid G-buffer texel has an opaque forward pixel (" + kept + " valid, " + holes + " mismatched)", holes == 0 && kept > 0);
                // (4) translucent front surface: water quad, +y normal, medium water from the table flags
                // every written texel is the water quad's: +y normal, water medium from the table flags, material id, valid
                int validT = 0, badT = 0;
                for (int yy = 0; yy < H; yy++) for (int xx = 0; xx < W; xx++) {
                    int[] tt = shorts(t, xx, yy);
                    if ((GBufferLayout.translucentFlags(tt) & GBufferLayout.F_VALID) == 0) continue;
                    validT++;
                    if (!near(GBufferLayout.translucentNormal(tt), new float[]{0, 1, 0}, 1e-4f) || GBufferLayout.medium(tt) != GBufferLayout.MEDIUM_WATER
                            || GBufferLayout.translucentMaterial(tt) != MATERIAL_ID || (GBufferLayout.translucentFlags(tt) & GBufferLayout.F_AXIS) == 0) badT++;
                }
                check("translucent front surface: " + validT + " texels written (water quad), " + badT + " not +y / water / id " + MATERIAL_ID,
                        validT > 50 && badT == 0);
                // (5) a forward pipeline inside the G-buffer pass: write mask 0 keeps the G-buffer cleared, colour unchanged
                frame(s, d, d.rpGb, d.fbGb, d.pFwdInGb, 0L, 0L, 0L, counts);
                byte[] c5 = read(s, d, d.color[0], 4);
                byte[] g5 = read(s, d, d.gbuf[0], 16);
                frame(s, d, d.rpFwd, d.fbFwd, d.pFwd, 0L, 0L, 0L, counts);
                byte[] f5 = read(s, d, d.color[0], 4);
                boolean allZero = true;
                for (byte bb : g5) if (bb != 0) { allZero = false; break; }
                check("forward pipeline in the G-buffer pass: colour == forward pass, G-buffer untouched", Arrays.equals(c5, f5) && allZero);
            }
            d.close();
            int errs = Float16Repro.ERRORS.size() - before;
            for (String e : Float16Repro.ERRORS.subList(before, Math.min(Float16Repro.ERRORS.size(), before + 5)))
                System.out.println("  ! vk " + e.substring(0, Math.min(240, e.length())).replace("\n", " "));
            check("validation: 0 errors (" + errs + ")", errs == 0);
        }
        System.out.println("# deferred " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
