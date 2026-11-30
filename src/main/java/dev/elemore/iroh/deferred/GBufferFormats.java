package dev.elemore.iroh.deferred;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-1: what the G-buffer needs from the device, queried (never assumed): both formats as optimal-tiling colour
 * attachments that can be sampled (both are in Vulkan's mandatory format table, so a refusal means a broken driver or a
 * profile that strips them), and two colour attachments per subpass. Pure check in {@link #reason}; the device read in
 * {@link #check}. The depth format is whatever the main target uses (D24S8 / D32F per vendor): never chosen here.
 */
public final class GBufferFormats {
    private GBufferFormats() {}

    public static final int NEED = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;

    /** null = fine, else the one-line reason */
    public static String reason(int opaqueFeatures, int translucentFeatures, int maxColorAttachments, int maxFragmentOutputs) {
        if ((opaqueFeatures & NEED) != NEED) return "R32G32B32A32_UINT is not a sampled colour attachment";
        if ((translucentFeatures & NEED) != NEED) return "R32G32_UINT is not a sampled colour attachment";
        if (maxColorAttachments < 2 || maxFragmentOutputs < 2) return "fewer than 2 colour attachments per subpass";
        return null;
    }

    static String check() {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPhysicalDevice pd = net.vulkanmod.vulkan.device.DeviceManager.physicalDevice;
            VkFormatProperties a = VkFormatProperties.calloc(s), b = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(pd, GBufferLayout.OPAQUE_FORMAT, a);
            vkGetPhysicalDeviceFormatProperties(pd, GBufferLayout.TRANSLUCENT_FORMAT, b);
            VkPhysicalDeviceProperties p = VkPhysicalDeviceProperties.calloc(s);
            vkGetPhysicalDeviceProperties(pd, p);
            return reason(a.optimalTilingFeatures(), b.optimalTilingFeatures(), p.limits().maxColorAttachments(), p.limits().maxFragmentOutputAttachments());
        } catch (RuntimeException | LinkageError e) {
            return "format query failed: " + e;
        }
    }
}
