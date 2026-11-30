package dev.elemore.iroh.gpu;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * VL-6a (RQ-VDES-a): the main depth format rule in one place, with no Minecraft classes, so the offline harnesses
 * (mainDepthRepro under tools/hw-matrix.sh profiles) run the same pick as the game (DeviceManager.findDepthFormat).
 * {@code use24} (Vulkan.use24BitsDepthFormat, true today): D24S8 first, which every NVIDIA / Intel profile offers and no
 * AMD/RADV one does (there: D32F). {@code use24 = false} is the D32F-first order a reversed-Z main depth (FSR-Q Q9/Q10)
 * would take: nothing downstream may assume either; api-4 consumers read the real format from the main tokens.
 */
public final class DepthFormats {
    private DepthFormats() {}

    public static final int[] ORDER_24 = {VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT};
    public static final int[] ORDER_32 = {VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT};

    /** What the main depth needs: a depth attachment that can also be sampled (it is created with SAMPLED usage). */
    public static final int MAIN_FEATURES = VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;

    /** The first format of the order whose optimal tiling has all of {@code features}. */
    public static int pick(VkPhysicalDevice physicalDevice, boolean use24) {
        for (int f : use24 ? ORDER_24 : ORDER_32)
            if (has(physicalDevice, f, MAIN_FEATURES)) return f;
        throw new RuntimeException("Failed to find supported format");
    }

    public static boolean has(VkPhysicalDevice physicalDevice, int format, int features) {
        try (MemoryStack s = stackPush()) {
            VkFormatProperties p = VkFormatProperties.calloc(s);
            vkGetPhysicalDeviceFormatProperties(physicalDevice, format, p);
            return (p.optimalTilingFeatures() & features) == features;
        }
    }

    /**
     * NR-2: the No-RT shadow cascade format, independent of the main depth (D24S8 on NVIDIA / Intel, D32F on AMD): D32F
     * first (precision over a 400+ block light range), then X8_D24, then D16 (the format Vulkan requires to be both a depth
     * attachment and sampled everywhere). Depth-only formats only: no stencil aspect to carry. 0 = none (shadows off).
     */
    public static final int[] SHADOW_ORDER = {VK_FORMAT_D32_SFLOAT, VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D16_UNORM};

    public static int pickShadow(java.util.function.IntPredicate supported) {
        for (int f : SHADOW_ORDER)
            if (supported.test(f)) return f;
        return 0;
    }

    public static int pickShadow(VkPhysicalDevice physicalDevice) {
        return pickShadow(f -> has(physicalDevice, f, MAIN_FEATURES));
    }

    /** All aspects of a format (layout barriers and attachment views must name both of a depth/stencil format). */
    public static int aspects(int format) {
        return switch (format) {
            case VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D32_SFLOAT_S8_UINT -> VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
            case VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D32_SFLOAT, VK_FORMAT_D16_UNORM -> VK_IMAGE_ASPECT_DEPTH_BIT;
            case VK_FORMAT_S8_UINT -> VK_IMAGE_ASPECT_STENCIL_BIT;
            default -> VK_IMAGE_ASPECT_COLOR_BIT;
        };
    }

    public static String name(int format) {
        return switch (format) {
            case VK_FORMAT_D24_UNORM_S8_UINT -> "D24_UNORM_S8_UINT";
            case VK_FORMAT_X8_D24_UNORM_PACK32 -> "X8_D24_UNORM_PACK32";
            case VK_FORMAT_D32_SFLOAT -> "D32_SFLOAT";
            case VK_FORMAT_D32_SFLOAT_S8_UINT -> "D32_SFLOAT_S8_UINT";
            case VK_FORMAT_D16_UNORM -> "D16_UNORM";
            default -> "format " + format;
        };
    }
}
