// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.temporal;

import dev.elemore.iroh.diag.FeatureFailures;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;

import static org.lwjgl.vulkan.VK10.*;

/**
 * P4-8 (owner rescope 2026-11-25): the upscaler while a shader pack runs. Never temporal (no jitter, no motion vectors, no
 * FSR); {@link BicubicPass} into a display-size RGBA8 storage scratch, then a copy into the display colour (which has no
 * STORAGE usage on every device). Any failure falls back to the bilinear blit for the session with ONE log line.
 */
public final class PackBicubicAdapter implements UpscalerAdapter {
    public static final PackBicubicAdapter INSTANCE = new PackBicubicAdapter();

    private BicubicPass pass;
    private VulkanImage scratch;
    private boolean failed;

    private PackBicubicAdapter() {}

    @Override public String name() { return "bicubic (shader packs)"; }
    @Override public boolean temporal() { return false; }
    @Override public boolean wantsVelocity() { return false; }

    @Override
    public void dispatch(VkCommandBuffer cmd, MemoryStack stack, Inputs in) {
        VulkanImage src = in.colour(), out = in.output();
        if (failed || src.width == out.width && src.height == out.height) {
            Bilinear.INSTANCE.dispatch(cmd, stack, in);
            return;
        }
        try {
            if (pass == null) {
                FeatureFailures.inject("bicubic"); // INT-2 test seam
                pass = new BicubicPass(Vulkan.getVkDevice(), Renderer.getFramesNum());
            }
            if (scratch == null || scratch.width != out.width || scratch.height != out.height) {
                if (scratch != null)
                    scratch.free(); // deferred (VulkanImage epoch rule): in-flight frames keep their copy source
                scratch = VulkanImage.builder(out.width, out.height).setName("Iroh pack bicubic upscale").setFormat(VK_FORMAT_R8G8B8A8_UNORM)
                        .setUsage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT).setLinearFiltering(false).setClamp(true)
                        .createVulkanImage();
            }
        } catch (RuntimeException e) {
            failed = true;
            FeatureFailures.record("bicubic", e, "shader-pack upscale falls back to a bilinear blit for this session");
            Bilinear.INSTANCE.dispatch(cmd, stack, in);
            return;
        }
        int cs = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
        VulkanImage.transitionLayout(stack, cmd, src, src.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanImage.stagesOfLayout(src.getCurrentLayout()), VulkanImage.writeAccessOfLayout(src.getCurrentLayout()), cs, VK_ACCESS_SHADER_READ_BIT);
        VulkanImage.transitionLayout(stack, cmd, scratch, scratch.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                VulkanImage.stagesOfLayout(scratch.getCurrentLayout()), VulkanImage.writeAccessOfLayout(scratch.getCurrentLayout()), cs, VK_ACCESS_SHADER_WRITE_BIT);
        pass.record(cmd, Renderer.getCurrentFrame(), src.getImageView(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, scratch.getImageView(), src.width, src.height, out.width, out.height);
        VulkanImage.transitionLayout(stack, cmd, scratch, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                cs, VK_ACCESS_SHADER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        out.transitionImageLayout(stack, cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        VkImageCopy.Buffer r = VkImageCopy.calloc(1, stack);
        r.srcSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        r.dstSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1);
        r.extent().set(out.width, out.height, 1);
        vkCmdCopyImage(cmd, scratch.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, r);
    }

    /** mode off / pack off: the pass and the scratch go through deferred frees (frames in flight may still use them) */
    @Override
    public void destroy() {
        if (scratch != null) {
            scratch.free();
            scratch = null;
        }
        BicubicPass p = pass;
        pass = null;
        if (p != null)
            MemoryManager.getInstance().addFrameOp(p::destroy);
    }

    /** shutdown, GPU idle */
    public void destroyNow() {
        if (scratch != null)
            scratch.free();
        scratch = null;
        if (pass != null)
            pass.destroy();
        pass = null;
    }
}
