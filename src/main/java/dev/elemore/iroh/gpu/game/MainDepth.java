package dev.elemore.iroh.gpu.game;

import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.VkGpuDevice;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;

import static org.lwjgl.vulkan.VK10.*;

/**
 * api 4 {@link IrohTargets#mainDepthCopy}: ends the main pass, copies the scene depth into the mod's DEPTH32F target
 * (GENERAL), restores the depth layout and resumes the main pass (its LOAD render pass). COMPILED, NOT RUN IN GAME YET.
 * Iroh's depth: standard Z, clear 1.0, LEQUAL, infinite far plane (GameRenderer.getDepthFar).
 * <p>
 * VL-6a (RQ-VDES-a): the main depth is D24_UNORM_S8_UINT on NVIDIA / Intel (DepthFormats), D32F on AMD. A D32F main depth
 * is copied (TRANSFER_SRC); any other format is sampled through a depth-only view of the main depth (its own view names
 * DEPTH|STENCIL and cannot be sampled) in SHADER_READ_ONLY_OPTIMAL by {@link VkGpuDevice#resolveDepth}, a full-screen pass
 * writing gl_FragDepth into the target. Offline twin: HeadlessGpuDevice.copyMainDepth (./gradlew mainDepthRepro).
 */
public final class MainDepth {
    private MainDepth() {}

    /** The depth-only view of the main depth image {@link #viewOf} (render thread only). */
    private static long viewOf = VK_NULL_HANDLE, view = VK_NULL_HANDLE;

    public static void copy(IrohGpuDevice dev, VkGpuDevice.VkImg target) {
        VulkanImage depth = IrohGpuDevice.mainDepth();
        if (depth == null) throw new IllegalStateException("no main depth");
        if (depth.width != target.width || depth.height != target.height)
            throw new IllegalArgumentException("target " + target.width + "x" + target.height + " != main depth " + depth.width + "x" + depth.height
                    + " (use IrohTargets.createScaled(..., 1))");
        VkCommandBuffer cmd = Renderer.recordingCommandBuffer("mainDepthCopy");
        if (cmd == null) throw new IllegalStateException("mainDepthCopy outside a frame");
        boolean wasInMainPass = Renderer.getInstance().getBoundRenderPass() != null;
        Renderer.getInstance().endRenderPass(cmd);
        try (MemoryStack s = MemoryStack.stackPush()) {
            int old = depth.getCurrentLayout();
            if (depth.format == target.format) {
                depth.transitionImageLayout(s, cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                // P2-12 (RQ-APP1-a): the target was last used as an attachment / sampled texture / copy target, not by ALL_COMMANDS
                dev.barrier(GpuCore.TARGET_STAGES, GpuCore.TARGET_ACCESS,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
                VkImageCopy.Buffer r = VkImageCopy.calloc(1, s);
                r.srcSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.dstSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
                r.extent().width(depth.width).height(depth.height).depth(1);
                vkCmdCopyImage(cmd, depth.getId(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target.image, VK_IMAGE_LAYOUT_GENERAL, r);
                dev.barrier(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, GpuCore.TARGET_STAGES,
                        GpuCore.TARGET_ACCESS);
            } else {
                // the layout barrier names DEPTH|STENCIL (VulkanImage.aspect); the descriptor names the depth-only view
                depth.transitionImageLayout(s, cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                VkGpuDevice.VkImg src = new VkGpuDevice.VkImg(depth.getId(), depth.getImageView(), depth.format, depth.width, depth.height,
                        depth.aspect, 1, false, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, depth);
                src.sampleView = depthOnlyView(dev, s, depth);
                dev.resolveDepth(src, target);
            }
            if (old != VK_IMAGE_LAYOUT_UNDEFINED) depth.transitionImageLayout(s, cmd, old);
        }
        if (wasInMainPass) Renderer.getInstance().getMainPass().rebindMainTarget();
    }

    /** Cached per main depth image; a new image (resize) frees the old view after the GPU is done with it (rc12 epoch rule). */
    private static long depthOnlyView(IrohGpuDevice dev, MemoryStack s, VulkanImage depth) {
        if (viewOf == depth.getId() && view != VK_NULL_HANDLE) return view;
        release();
        view = dev.createView(s, depth.getId(), depth.format, VK_IMAGE_ASPECT_DEPTH_BIT);
        viewOf = depth.getId();
        return view;
    }

    /** Device teardown / main depth change: the cached view goes after the frames that used it. */
    static void release() {
        long v = view;
        view = VK_NULL_HANDLE;
        viewOf = VK_NULL_HANDLE;
        if (v != VK_NULL_HANDLE) MemoryManager.getInstance().addEpochOp(() -> vkDestroyImageView(Vulkan.getVkDevice(), v, null));
    }
}
