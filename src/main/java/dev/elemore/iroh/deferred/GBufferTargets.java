package dev.elemore.iroh.deferred;

import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SceneTarget;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-1: the No-RT G-buffer images and the two nested phases of the main pass ({@link DefaultMainPass.ExtraPhase},
 * contract rule 2): OPAQUE (scene colour + depth + the RGBA32UI opaque G-buffer, cleared on the phase's first begin) around
 * the opaque terrain layers, TRANSLUCENT (+ the RG32UI front-surface texel, cleared too) around the translucent layer.
 * Images follow the main target's size at begin (render size inside the render-scale phase). Framebuffers are made at
 * begin for the CURRENT colour / depth / G-buffer views and cached until one of them changes (no per-frame allocation in
 * the steady state). Created lazily on the first No-RT frame, freed by {@link #free} (tier change, world unload, resize).
 */
public final class GBufferTargets {
    private VulkanImage opaque, translucent;
    private int width, height;
    private RenderPass opaqueClear, opaqueLoad, transClear, transLoad;
    private SceneTarget passOwner;
    /** cached framebuffers: [pass index] -> (colour view, depth view, extra view, id) */
    private final long[][] fbCache = new long[4][4];

    public final Phase opaquePhase = new Phase(0);
    public final Phase translucentPhase = new Phase(1);

    public VulkanImage opaque() {
        return opaque;
    }

    public VulkanImage translucent() {
        return translucent;
    }

    public long bytes() {
        return opaque == null ? 0 : GBufferLayout.bytes(width, height);
    }

    /** The phase objects DefaultMainPass opens; {@code first} = this frame's first begin of the phase (clears its texel). */
    public final class Phase implements DefaultMainPass.ExtraPhase {
        final int kind;

        Phase(int kind) {
            this.kind = kind;
        }

        @Override
        public void begin(VkCommandBuffer cb, MemoryStack stack, SceneTarget target, boolean first) {
            ensure(target);
            VulkanImage img = kind == 0 ? opaque : translucent;
            if (first)
                img.setCurrentLayout(VK_IMAGE_LAYOUT_UNDEFINED); // cleared by the pass: old contents are dead
            img.transitionImageLayout(stack, cb, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            img.markAttachmentUse();
            int idx = kind * 2 + (first ? 0 : 1);
            RenderPass rp = kind == 0 ? (first ? opaqueClear : opaqueLoad) : (first ? transClear : transLoad);
            target.beginRenderPass(cb, rp, framebuffer(idx, rp, target, img), stack);
            vkCmdSetViewport(cb, 0, target.viewport(stack));
            vkCmdSetScissor(cb, 0, target.scissor(stack));
            dev.elemore.iroh.glshim.GlState.reapplyViewportAndScissor();
        }

        @Override
        public boolean owns(RenderPass pass) {
            return kind == 0 ? pass == opaqueClear || pass == opaqueLoad : pass == transClear || pass == transLoad;
        }

        /** the pass whose subpass the terrain variant pipelines are compatible with (clear and load are compatible) */
        public RenderPass pass() {
            return kind == 0 ? opaqueLoad : transLoad;
        }
    }

    private void ensure(SceneTarget target) {
        int w = target.getWidth(), h = target.getHeight();
        if (passOwner != target || opaqueClear == null)
            createPasses(target);
        if (opaque != null && w == width && h == height)
            return;
        releaseImages();
        width = w;
        height = h;
        opaque = VulkanImage.builder(w, h).setName("Iroh No-RT G-buffer (opaque)").setFormat(GBufferLayout.OPAQUE_FORMAT)
                .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                .setLinearFiltering(false).setClamp(true).createVulkanImage();
        translucent = VulkanImage.builder(w, h).setName("Iroh No-RT G-buffer (translucent front)").setFormat(GBufferLayout.TRANSLUCENT_FORMAT)
                .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                .setLinearFiltering(false).setClamp(true).createVulkanImage();
    }

    private void createPasses(SceneTarget target) {
        destroyPasses();
        passOwner = target;
        int cf = target.getFormat(), df = target.getDepthFormat();
        opaqueClear = pass(target, cf, df, GBufferLayout.OPAQUE_FORMAT, VK_ATTACHMENT_LOAD_OP_CLEAR);
        opaqueLoad = pass(target, cf, df, GBufferLayout.OPAQUE_FORMAT, VK_ATTACHMENT_LOAD_OP_LOAD);
        transClear = pass(target, cf, df, GBufferLayout.TRANSLUCENT_FORMAT, VK_ATTACHMENT_LOAD_OP_CLEAR);
        transLoad = pass(target, cf, df, GBufferLayout.TRANSLUCENT_FORMAT, VK_ATTACHMENT_LOAD_OP_LOAD);
    }

    /** colour + depth load/store exactly like DefaultMainPass's aux pass (same final layouts: compatible attachments) */
    private static RenderPass pass(SceneTarget target, int colorFormat, int depthFormat, int extraFormat, int extraLoad) {
        RenderPass.AttachmentInfo c = new RenderPass.AttachmentInfo(RenderPass.AttachmentInfo.Type.COLOR, colorFormat)
                .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE).setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        RenderPass.AttachmentInfo d = new RenderPass.AttachmentInfo(RenderPass.AttachmentInfo.Type.DEPTH, depthFormat)
                .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE);
        return RenderPass.withExtraColor(target, c, d, new int[]{extraFormat}, new int[]{extraLoad});
    }

    private long framebuffer(int idx, RenderPass rp, SceneTarget target, VulkanImage extra) {
        long cv = target.getColorAttachment().getImageView(), dv = target.getDepthAttachment().getImageView(), ev = extra.getImageView();
        long[] e = fbCache[idx];
        if (e[3] != 0L && e[0] == cv && e[1] == dv && e[2] == ev)
            return e[3];
        destroyLater(e[3]);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // attachment order = RenderPass.withExtraColor: colour 0, depth 1, extras 2..
            LongBuffer views = stack.longs(cv, dv, ev);
            LongBuffer p = stack.mallocLong(1);
            VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack).sType$Default().renderPass(rp.getId())
                    .width(target.getWidth()).height(target.getHeight()).layers(1).pAttachments(views);
            if (dev.elemore.iroh.memory.MemoryGuard.check(vkCreateFramebuffer(Vulkan.getVkDevice(), info, null, p), "vkCreateFramebuffer No-RT G-buffer") != VK_SUCCESS)
                throw new IllegalStateException("No-RT G-buffer framebuffer refused");
            e[0] = cv;
            e[1] = dv;
            e[2] = ev;
            return e[3] = p.get(0);
        }
    }

    private static void destroyLater(long fb) {
        if (fb == 0L) return;
        final VkDevice device = Vulkan.getVkDevice();
        MemoryManager.getInstance().addFrameOp(() -> vkDestroyFramebuffer(device, fb, null));
    }

    private void releaseImages() {
        if (opaque != null) opaque.free();
        if (translucent != null) translucent.free();
        opaque = translucent = null;
        width = height = 0;
        for (long[] e : fbCache) {
            destroyLater(e[3]);
            e[0] = e[1] = e[2] = e[3] = 0L;
        }
    }

    private void destroyPasses() {
        for (RenderPass rp : new RenderPass[]{opaqueClear, opaqueLoad, transClear, transLoad})
            if (rp != null) {
                final RenderPass r = rp;
                MemoryManager.getInstance().addFrameOp(r::cleanUp);
            }
        opaqueClear = opaqueLoad = transClear = transLoad = null;
        passOwner = null;
    }

    /**
     * Images and framebuffers back to nothing (deferred frees); the next begin recreates them. The four render passes stay
     * for the session (tiny; pipelines are cached per pass object, so recreating passes would orphan their pipelines).
     * Never inside an open phase.
     */
    public void free() {
        releaseImages();
    }
}
