// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.temporal;

import dev.elemore.iroh.perf.PipelineStats;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * P4-8 (owner rescope 2026-11-25: "The only one that should get true FSR is our native vulkan shaders. Use a basic upscaling
 * method for GLSL shaders"): the shader-pack upscale. One compute dispatch per frame: Catmull-Rom bicubic (separable
 * weights, 4x4 clamped texelFetch taps, Iroh's own shader, no vendor code) from the render-size picture to a display-size
 * RGBA8 storage image. No jitter, no history, no motion vectors. Raw Vulkan over a {@link VkDevice} (like VelocityPass), so
 * the lavapipe harness ({@code packUpscaleTest}) runs the exact code the game runs.
 * <p>Layouts: {@code srcView} SHADER_READ_ONLY_OPTIMAL (game) or GENERAL (pack images in the harness), {@code dstView} GENERAL. One descriptor set per frame in flight,
 * rewritten only in that frame's slot (its previous use has completed when the slot comes round).
 */
public final class BicubicPass {
    public static final String SHADER = """
            #version 450
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
            layout(binding = 0) uniform sampler2D src;
            layout(binding = 1, rgba8) uniform writeonly image2D dst;
            layout(push_constant) uniform Size { vec4 size; } pc; // in w, h, out w, h

            vec4 cr(float t) {
                return vec4(t * (-0.5 + t * (1.0 - 0.5 * t)), 1.0 + t * t * (-2.5 + 1.5 * t),
                            t * (0.5 + t * (2.0 - 1.5 * t)), t * t * (-0.5 + 0.5 * t));
            }

            void main() {
                ivec2 o = ivec2(gl_GlobalInvocationID.xy);
                if (o.x >= int(pc.size.z) || o.y >= int(pc.size.w))
                    return;
                // output pixel centre -> input texel space (centres at integer + 0.5)
                vec2 p = (vec2(o) + 0.5) * (pc.size.xy / pc.size.zw) - 0.5;
                vec2 f = floor(p);
                vec2 t = p - f;
                ivec2 base = ivec2(f) - 1, hi = ivec2(pc.size.xy) - 1;
                vec4 wx = cr(t.x), wy = cr(t.y);
                vec3 acc = vec3(0.0);
                for (int j = 0; j < 4; j++) {
                    vec3 row = vec3(0.0);
                    for (int i = 0; i < 4; i++)
                        row += wx[i] * texelFetch(src, clamp(base + ivec2(i, j), ivec2(0), hi), 0).rgb;
                    acc += wy[j] * row;
                }
                imageStore(dst, o, vec4(clamp(acc, 0.0, 1.0), 1.0));
            }
            """;

    /** Catmull-Rom weights of the taps at -1, 0, 1, 2 for a fraction t in [0, 1) (CPU twin of the shader's cr()) */
    public static double[] weights(double t) {
        return new double[]{t * (-0.5 + t * (1.0 - 0.5 * t)), 1.0 + t * t * (-2.5 + 1.5 * t), t * (0.5 + t * (2.0 - 1.5 * t)),
                t * t * (-0.5 + 0.5 * t)};
    }

    private final VkDevice device;
    private final int frames;
    private final long setLayout, pipelineLayout, pool, sampler, pipeline;
    private final long[] sets;

    public BicubicPass(VkDevice device, int frames) {
        this.device = device;
        this.frames = Math.max(1, frames);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, stack);
            b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            LongBuffer pl = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, pl), "descriptor set layout");
            setLayout = pl.get(0);
            VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout))
                    .pPushConstantRanges(pcr), null, pl), "pipeline layout");
            pipelineLayout = pl.get(0);
            VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, stack);
            ps.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(this.frames);
            ps.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(this.frames);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(this.frames).pPoolSizes(ps), null, pl), "descriptor pool");
            pool = pl.get(0);
            LongBuffer layouts = stack.mallocLong(this.frames);
            for (int i = 0; i < this.frames; i++)
                layouts.put(i, setLayout);
            LongBuffer out = stack.mallocLong(this.frames);
            check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool).pSetLayouts(layouts), out), "descriptor sets");
            sets = new long[this.frames];
            for (int i = 0; i < this.frames; i++)
                sets[i] = out.get(i);
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, pl), "sampler");
            sampler = pl.get(0);
            SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShader("iroh_bicubic.comp", SHADER, SPIRVUtils.ShaderKind.COMPUTE_SHADER);
            check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv.bytecode()), null, pl), "shader module");
            long module = pl.get(0);
            try {
                VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, stack);
                ci.get(0).sType$Default().stage(VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default()
                        .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))).layout(pipelineLayout);
                long t0 = System.nanoTime();
                check(vkCreateComputePipelines(device, VK_NULL_HANDLE, ci, null, pl), "compute pipeline");
                PipelineStats.created(PipelineStats.Kind.COMPUTE, System.nanoTime() - t0);
                pipeline = pl.get(0);
            } finally {
                vkDestroyShaderModule(device, module, null);
                spirv.free();
            }
        }
    }

    /** records the dispatch (no barriers: the caller makes src readable in {@code srcLayout} and dst writable in GENERAL) */
    public void record(VkCommandBuffer cmd, int frame, long srcView, int srcLayout, long dstView, int inW, int inH, int outW, int outH) {
        long set = sets[Math.floorMod(frame, frames)];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(2, stack);
            VkDescriptorImageInfo.Buffer si = VkDescriptorImageInfo.calloc(1, stack).sampler(sampler).imageView(srcView)
                    .imageLayout(srcLayout);
            w.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(si);
            VkDescriptorImageInfo.Buffer di = VkDescriptorImageInfo.calloc(1, stack).imageView(dstView).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            w.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(di);
            vkUpdateDescriptorSets(device, w, null);
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
            vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.floats(inW, inH, outW, outH));
            vkCmdDispatch(cmd, (outW + 7) / 8, (outH + 7) / 8, 1);
        }
    }

    /** with the GPU idle (or from a deferred frame op) */
    public void destroy() {
        vkDestroyPipeline(device, pipeline, null);
        vkDestroySampler(device, sampler, null);
        vkDestroyDescriptorPool(device, pool, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(device, setLayout, null);
    }

    private static void check(int r, String what) {
        if (r != VK_SUCCESS)
            throw new IllegalStateException("Iroh bicubic pass: " + what + " failed: " + r);
    }
}
