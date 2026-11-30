package dev.elemore.iroh.deferred;

import dev.elemore.iroh.gpu.Glsl;
import dev.elemore.iroh.perf.PipelineStats;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-2: raw Vulkan drawing of shadow casters into the cascade images (api 4 depth targets, GENERAL layout, which is what a
 * render pass here starts and ends in). Game and shadowReplay run this same class on the frame's command buffer.
 * <ul>
 *   <li>terrain: the compressed section vertex (16 B: short4 position + light, ushort2 uv, colour), the area's vertex buffer,
 *       the quads index buffer and the per-area indirect commands (or direct draws on a device without indirect terrain);
 *       opaque layers without a fragment shader, cutout layers alpha-tested against the block atlas;</li>
 *   <li>entities: a captured batch's own vertex buffer (float3 position at 0, float2 uv0 at its offset), alpha 0.1.</li>
 * </ul>
 * Depth: LESS, standard 0..1, cleared to 1; slope-scaled raster bias (dynamic, {@link ShadowMath#RASTER_SLOPE_BIAS}); no
 * culling (single-sided cutout planes cast from both sides). Push block (80 B, both stages): mat4 mvp, vec4 offset (xyz
 * ModelOffset, w cutout). Texture sets: one pool per frame slot, reset when the slot comes round again.
 */
public final class ShadowRaster implements AutoCloseable {
    public static final int PUSH_BYTES = 80, TERRAIN_STRIDE = 16, MAX_SETS = 512;

    private final VkDevice dev;
    public final int depthFormat;
    private final long rpClear, rpLoad, setLayout, layout, sampler, terrainOpaque, terrainCutout;
    private final long vsTerrain, vsEntity, fsCutout;
    private final Map<Integer, Long> entityPipes = new HashMap<>();
    private final Map<Long, long[]> framebuffers = new HashMap<>(); // view -> {fb, size}
    private final long[] pools;
    private final Map<Long, Long>[] sets;
    private final ByteBuffer push = MemoryUtil.memAlloc(PUSH_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private int slot;
    public int setsRefused;
    private boolean closed;

    @SuppressWarnings("unchecked")
    public ShadowRaster(VkDevice dev, int depthFormat, int framesInFlight) {
        this.dev = dev;
        this.depthFormat = depthFormat;
        try (MemoryStack s = stackPush()) {
            rpClear = renderPass(s, true);
            rpLoad = renderPass(s, false);
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(1, s);
            b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            LongBuffer lb = s.mallocLong(1);
            ck(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b), null, lb), "set layout");
            setLayout = lb.get(0);
            VkPushConstantRange.Buffer pr = VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT).offset(0).size(PUSH_BYTES);
            ck(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(setLayout)).pPushConstantRanges(pr), null, lb), "layout");
            layout = lb.get(0);
            ck(vkCreateSampler(dev, VkSamplerCreateInfo.calloc(s).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
            sampler = lb.get(0);
            vsTerrain = module(s, "shadow_terrain.vert", Glsl.VERTEX);
            vsEntity = module(s, "shadow_entity.vert", Glsl.VERTEX);
            fsCutout = module(s, "shadow_cutout.frag", Glsl.FRAGMENT);
            terrainOpaque = pipeline(s, vsTerrain, 0L, TERRAIN_STRIDE, -1, true);
            terrainCutout = pipeline(s, vsTerrain, fsCutout, TERRAIN_STRIDE, -1, true);
            int n = Math.max(1, framesInFlight);
            pools = new long[n];
            sets = new Map[n];
            for (int i = 0; i < n; i++) {
                VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(1, s).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(MAX_SETS);
                ck(vkCreateDescriptorPool(dev, VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(MAX_SETS).pPoolSizes(ps), null, lb), "pool");
                pools[i] = lb.get(0);
                sets[i] = new HashMap<>();
            }
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    private static void ck(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException("No-RT shadows: " + what + " failed (" + r + ")");
    }

    private long module(MemoryStack s, String name, int kind) {
        ByteBuffer code = Glsl.compile("iroh_" + name, DeferredShaders.source(name), kind);
        try {
            LongBuffer lb = s.mallocLong(1);
            ck(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(code), null, lb), "module " + name);
            return lb.get(0);
        } finally {
            MemoryUtil.memFree(code);
        }
    }

    /** depth-only, GENERAL in and out (api 4 targets live in GENERAL); clear to 1 or load */
    private long renderPass(MemoryStack s, boolean clear) {
        VkAttachmentDescription.Buffer a = VkAttachmentDescription.calloc(1, s);
        a.get(0).format(depthFormat).samples(VK_SAMPLE_COUNT_1_BIT).loadOp(clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE).stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                .initialLayout(VK_IMAGE_LAYOUT_GENERAL).finalLayout(VK_IMAGE_LAYOUT_GENERAL);
        VkAttachmentReference ref = VkAttachmentReference.calloc(s).attachment(0).layout(VK_IMAGE_LAYOUT_GENERAL);
        VkSubpassDescription.Buffer sub = VkSubpassDescription.calloc(1, s).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS).pDepthStencilAttachment(ref);
        LongBuffer lb = s.mallocLong(1);
        ck(vkCreateRenderPass(dev, VkRenderPassCreateInfo.calloc(s).sType$Default().pAttachments(a).pSubpasses(sub), null, lb), "render pass");
        return lb.get(0);
    }

    /** uvOffset < 0: the terrain vertex (ivec4 position, uvec2 uv at 8); else float3 position at 0, float2 uv at uvOffset */
    private long pipeline(MemoryStack s, long vs, long fs, int stride, int uvOffset, boolean terrain) {
        VkPipelineShaderStageCreateInfo.Buffer st = VkPipelineShaderStageCreateInfo.calloc(fs != 0 ? 2 : 1, s);
        st.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vs).pName(s.UTF8("main"));
        if (fs != 0) st.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fs).pName(s.UTF8("main"));
        VkVertexInputBindingDescription.Buffer vb = VkVertexInputBindingDescription.calloc(1, s).binding(0).stride(stride).inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
        VkVertexInputAttributeDescription.Buffer va = VkVertexInputAttributeDescription.calloc(2, s);
        if (terrain) {
            va.get(0).location(0).binding(0).format(VK_FORMAT_R16G16B16A16_SINT).offset(0);
            va.get(1).location(1).binding(0).format(VK_FORMAT_R16G16_UINT).offset(8);
        } else {
            va.get(0).location(0).binding(0).format(VK_FORMAT_R32G32B32_SFLOAT).offset(0);
            va.get(1).location(1).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(uvOffset);
        }
        VkGraphicsPipelineCreateInfo.Buffer ci = VkGraphicsPipelineCreateInfo.calloc(1, s).sType$Default()
                .pStages(st)
                .pVertexInputState(VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default().pVertexBindingDescriptions(vb).pVertexAttributeDescriptions(va))
                .pInputAssemblyState(VkPipelineInputAssemblyStateCreateInfo.calloc(s).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST))
                .pViewportState(VkPipelineViewportStateCreateInfo.calloc(s).sType$Default().viewportCount(1).scissorCount(1))
                .pRasterizationState(VkPipelineRasterizationStateCreateInfo.calloc(s).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                        .cullMode(VK_CULL_MODE_NONE).frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE).depthBiasEnable(true).lineWidth(1f))
                .pMultisampleState(VkPipelineMultisampleStateCreateInfo.calloc(s).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT))
                .pDepthStencilState(VkPipelineDepthStencilStateCreateInfo.calloc(s).sType$Default().depthTestEnable(true).depthWriteEnable(true)
                        .depthCompareOp(VK_COMPARE_OP_LESS))
                .pColorBlendState(VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default())
                .pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(s).sType$Default()
                        .pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_DEPTH_BIAS)))
                .layout(layout).renderPass(rpClear).subpass(0);
        LongBuffer lb = s.mallocLong(1);
        long t0 = System.nanoTime();
        ck(vkCreateGraphicsPipelines(dev, VK_NULL_HANDLE, ci, null, lb), "pipeline");
        PipelineStats.created(PipelineStats.Kind.GRAPHICS, System.nanoTime() - t0);
        return lb.get(0);
    }

    // ------------------------------------------------------------------------------------------------ frame

    /** Start of this frame's shadow work in frame slot {@code frameSlot}: that slot's texture sets are free again (fence waited). */
    public void beginFrame(int frameSlot) {
        slot = Math.floorMod(frameSlot, pools.length);
        if (!sets[slot].isEmpty()) {
            vkResetDescriptorPool(dev, pools[slot], 0);
            sets[slot].clear();
        }
    }

    private long framebuffer(long view, int size) {
        long[] f = framebuffers.get(view);
        if (f != null && f[1] == size) return f[0];
        if (f != null) vkDestroyFramebuffer(dev, f[0], null); // a recreated view never reuses a live handle while ours exists
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            ck(vkCreateFramebuffer(dev, VkFramebufferCreateInfo.calloc(s).sType$Default().renderPass(rpClear).pAttachments(s.longs(view))
                    .width(size).height(size).layers(1), null, lb), "framebuffer");
            framebuffers.put(view, new long[]{lb.get(0), size});
            return lb.get(0);
        }
    }

    /** Forget framebuffers (the cascade images were freed or recreated). Call when the GPU no longer uses them. */
    public void dropFramebuffers() {
        for (long[] f : framebuffers.values()) vkDestroyFramebuffer(dev, f[0], null);
        framebuffers.clear();
    }

    /**
     * Global barrier before writing cascades: last frame's shadow reads (fragment shader) and any earlier depth writes
     * finish before this frame's depth tests write. Outside a render pass.
     */
    public static void barrierBeforeWrite(VkCommandBuffer cb) {
        barrier(cb, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
    }

    /** Global barrier after writing cascades: the depth writes are visible to the apply pass's sampling and to later depth passes. */
    public static void barrierAfterWrite(VkCommandBuffer cb) {
        barrier(cb, VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
    }

    private static void barrier(VkCommandBuffer cb, int srcStage, int srcAccess, int dstStage, int dstAccess) {
        try (MemoryStack s = stackPush()) {
            VkMemoryBarrier.Buffer m = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
            vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, m, null, null);
        }
    }

    /** Begins the render pass on one cascade image (its attachment view), viewport = the whole image, slope bias set. */
    public void beginPass(VkCommandBuffer cb, long view, int size, boolean clear) {
        try (MemoryStack s = stackPush()) {
            VkClearValue.Buffer cv = VkClearValue.calloc(1, s);
            cv.get(0).depthStencil().set(1f, 0);
            VkRect2D area = VkRect2D.calloc(s);
            area.extent().set(size, size);
            vkCmdBeginRenderPass(cb, VkRenderPassBeginInfo.calloc(s).sType$Default().renderPass(clear ? rpClear : rpLoad).framebuffer(framebuffer(view, size))
                    .renderArea(area).pClearValues(cv), VK_SUBPASS_CONTENTS_INLINE);
            vkCmdSetViewport(cb, 0, VkViewport.calloc(1, s).x(0).y(0).width(size).height(size).minDepth(0f).maxDepth(1f));
            VkRect2D.Buffer sc = VkRect2D.calloc(1, s);
            sc.get(0).extent().set(size, size);
            vkCmdSetScissor(cb, 0, sc);
            vkCmdSetDepthBias(cb, 0f, 0f, ShadowMath.RASTER_SLOPE_BIAS);
        }
    }

    public void endPass(VkCommandBuffer cb) {
        vkCmdEndRenderPass(cb);
    }

    /** a texture set of this frame slot for {@code view} (sampled in SHADER_READ_ONLY_OPTIMAL); 0 when the pool is full */
    private long set(long view, int imageLayout) {
        Long have = sets[slot].get(view);
        if (have != null) return have;
        if (sets[slot].size() >= MAX_SETS) {
            setsRefused++;
            return 0L;
        }
        try (MemoryStack s = stackPush()) {
            LongBuffer lb = s.mallocLong(1);
            if (vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(s).sType$Default().descriptorPool(pools[slot]).pSetLayouts(s.longs(setLayout)), lb)
                    != VK_SUCCESS) {
                setsRefused++;
                return 0L;
            }
            VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, s).sampler(sampler).imageView(view).imageLayout(imageLayout);
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(1, s).sType$Default().dstSet(lb.get(0)).dstBinding(0)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(ii);
            vkUpdateDescriptorSets(dev, w, null);
            sets[slot].put(view, lb.get(0));
            return lb.get(0);
        }
    }

    /**
     * Binds the terrain pipeline (cutout: alpha-tested against {@code atlasView}, sampled in {@code atlasLayout}: the game's
     * atlas SHADER_READ_ONLY_OPTIMAL, an api 4 target GENERAL).
     * Returns false when a cutout set could not be made (nothing bound).
     */
    public boolean bindTerrain(VkCommandBuffer cb, boolean cutout, long atlasView, int atlasLayout) {
        if (cutout) {
            long set = set(atlasView, atlasLayout);
            if (set == 0L) return false;
            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, terrainCutout);
            try (MemoryStack s = stackPush()) {
                vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, s.longs(set), null);
            }
        } else vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, terrainOpaque);
        return true;
    }

    /** Binds an entity pipeline for a vertex layout and its texture; false when no set (draw skipped). */
    public boolean bindEntity(VkCommandBuffer cb, int stride, int uvOffset, long textureView, int textureLayout) {
        long set = set(textureView, textureLayout);
        if (set == 0L) return false;
        int key = stride << 16 | uvOffset;
        Long p = entityPipes.get(key);
        if (p == null) {
            try (MemoryStack s = stackPush()) {
                p = pipeline(s, vsEntity, fsCutout, stride, uvOffset, false);
            }
            entityPipes.put(key, p);
        }
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, p);
        try (MemoryStack s = stackPush()) {
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, s.longs(set), null);
        }
        return true;
    }

    /** the 80-byte push block: mvp (column-major) and ModelOffset / cutout */
    public void push(VkCommandBuffer cb, float[] mvp, float ox, float oy, float oz, float cutout) {
        for (int i = 0; i < 16; i++) push.putFloat(i * 4, mvp[i]);
        push.putFloat(64, ox).putFloat(68, oy).putFloat(72, oz).putFloat(76, cutout);
        push.position(0).limit(PUSH_BYTES);
        vkCmdPushConstants(cb, layout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, push);
    }

    public static void bindBuffers(VkCommandBuffer cb, long vertexBuffer, long vertexOffset, long indexBuffer, long indexOffset, int indexType) {
        try (MemoryStack s = stackPush()) {
            vkCmdBindVertexBuffers(cb, 0, s.longs(vertexBuffer), s.longs(vertexOffset));
            if (indexBuffer != 0L) vkCmdBindIndexBuffer(cb, indexBuffer, indexOffset, indexType);
        }
    }

    /**
     * Indexed draws from VkDrawIndexedIndirectCommand records: {@code multi} = one vkCmdDrawIndexedIndirect over the copy in
     * {@code indirectBuffer} (needs multiDrawIndirect + drawIndirectFirstInstance); else the host records at {@code records}
     * as direct draws (firstInstance is always allowed there).
     */
    public static void drawIndexed(VkCommandBuffer cb, boolean multi, long indirectBuffer, long indirectOffset, long records, int count, int stride) {
        if (count <= 0) return;
        if (multi) {
            vkCmdDrawIndexedIndirect(cb, indirectBuffer, indirectOffset, count, stride);
            return;
        }
        for (int i = 0; i < count; i++) {
            long p = records + (long) i * stride;
            vkCmdDrawIndexed(cb, MemoryUtil.memGetInt(p), MemoryUtil.memGetInt(p + 4), MemoryUtil.memGetInt(p + 8), MemoryUtil.memGetInt(p + 12),
                    MemoryUtil.memGetInt(p + 16));
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        dropFramebuffers();
        for (Long p : entityPipes.values()) vkDestroyPipeline(dev, p, null);
        entityPipes.clear();
        if (pools != null) for (long p : pools) if (p != 0L) vkDestroyDescriptorPool(dev, p, null);
        for (long h : new long[]{terrainOpaque, terrainCutout})
            if (h != 0L) vkDestroyPipeline(dev, h, null);
        for (long m : new long[]{vsTerrain, vsEntity, fsCutout})
            if (m != 0L) vkDestroyShaderModule(dev, m, null);
        if (sampler != 0L) vkDestroySampler(dev, sampler, null);
        if (layout != 0L) vkDestroyPipelineLayout(dev, layout, null);
        if (setLayout != 0L) vkDestroyDescriptorSetLayout(dev, setLayout, null);
        if (rpClear != 0L) vkDestroyRenderPass(dev, rpClear, null);
        if (rpLoad != 0L) vkDestroyRenderPass(dev, rpLoad, null);
        MemoryUtil.memFree(push);
    }
}
