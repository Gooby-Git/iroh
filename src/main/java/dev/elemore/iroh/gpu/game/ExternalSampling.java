// SPDX-License-Identifier: LGPL-3.0-only
package dev.elemore.iroh.gpu.game;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

/**
 * RC-FIX1: where the layout change of one of the game's textures (block atlas, lightmap, Tempest's maps) goes before an api 4
 * pipeline samples it ({@link IrohGpuDevice#resolveExternal}). Pure decision, no Vulkan calls, so the lavapipe repro
 * (vktest/ExternalLayoutRepro) runs exactly this rule.
 * <p>
 * Before RC-FIX1 the descriptor took the image's tracked layout as it was, with no transition. A DynamicTexture uploaded this
 * frame is TRANSFER_DST in the not yet submitted upload buffer (VulkanImage uploadOwned), and the upload buffer's submit puts it
 * back to SHADER_READ_ONLY: the descriptor said TRANSFER_DST (invalid for a sampler), the image was SHADER_READ_ONLY when the
 * frame ran. Vanilla's lightmap never showed it because Iroh's LightTexture mixin submits right after the upload; the pack's
 * Alex's Caves replaces updateLightTexture and uploads the lightmap itself, and Tempest's maps are plain DynamicTextures.
 * The rule mirrors VulkanImage.readOnlyLayout, with one difference: while the api 4 device records inside a render pass (its
 * own target pass or the joined main pass) nothing may break that pass, so a change that has to follow this frame's earlier
 * uses of the image cannot be made there.
 */
public final class ExternalSampling {
    private ExternalSampling() {}

    public enum Where {
        /** already SHADER_READ_ONLY: only note the frame use */
        NONE,
        /** record the change in the upload command buffer (executes before the frame command buffer) */
        UPLOAD_BUFFER,
        /** no pass bound anywhere: record in the frame command buffer now */
        FRAME_OUTSIDE_PASS,
        /** the renderer's own pass is bound and the device is not recording in it: VulkanImage.readOnlyLayout's rules (pass break) */
        RENDERER_RULES,
        /** inside the device's pass and the image was already used by this frame: cannot be transitioned without a pass break */
        CANNOT
    }

    /**
     * @param layout             the image's tracked layout now
     * @param uploadOwned        its latest layout change sits in the unsubmitted upload command buffer
     * @param usedThisFrame      the current frame command buffer already recorded a use of it
     * @param deviceInRendering  the api 4 device is between begin/end of a render pass (own targets or joined main pass)
     * @param rendererPassBound  the renderer has a render pass bound
     */
    public static Where plan(int layout, boolean uploadOwned, boolean usedThisFrame, boolean deviceInRendering, boolean rendererPassBound) {
        if (layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) return Where.NONE;
        if (uploadOwned) return Where.UPLOAD_BUFFER;          // the pending change is in the upload buffer: the transition follows it there
        if (deviceInRendering) return usedThisFrame ? Where.CANNOT : Where.UPLOAD_BUFFER;
        return rendererPassBound ? Where.RENDERER_RULES : Where.FRAME_OUTSIDE_PASS;
    }
}
