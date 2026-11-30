package dev.elemore.iroh.deferred;

import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-1 PLACEHOLDER (replaced by card/NR-1-mat's real material upload at merge): 1x1 neutral stand-ins only, so the G-buffer
 * variants always have valid integer / unorm textures bound. Same public API as the real class.
 */
public final class MaterialGpu {
    private MaterialGpu() {}

    private static VulkanImage cell, table, spec, normal;

    public static void ensureInit() {
        if (cell != null) return;
        cell = one(VK_FORMAT_R16_UINT, 2, 0L);
        table = one(VK_FORMAT_R32G32B32A32_UINT, 16, 0L);
        spec = one(VK_FORMAT_R8G8B8A8_UNORM, 4, 0xFF000A00L);
        normal = one(VK_FORMAT_R8G8B8A8_UNORM, 4, 0xFFFF8080L);
    }

    private static VulkanImage one(int format, int bytes, long value) {
        VulkanImage img = VulkanImage.builder(1, 1).setName("Iroh material stand-in").setFormat(format)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT).setLinearFiltering(false).setClamp(true)
                .createVulkanImage();
        ByteBuffer b = MemoryUtil.memCalloc(bytes);
        if (bytes == 4) b.putInt(0, (int) value);
        img.uploadSubTextureAsync(0, 1, 1, 0, 0, 0, 0, 0, b);
        MemoryUtil.memFree(b);
        return img;
    }

    public static VulkanImage cellMap() { ensureInit(); return cell; }
    public static VulkanImage table() { ensureInit(); return table; }
    public static VulkanImage specPlane() { ensureInit(); return spec; }
    public static VulkanImage normalPlane() { ensureInit(); return normal; }
    public static int generation() { return 0; }
    public static long gpuBytes() { return 0; }
    public static String summary() { return "materials: stand-ins"; }

    public static void bindTerrain(boolean translucent) {
        ensureInit();
        VTextureSelector.bindTexture(3, cell);
        if (translucent) {
            VTextureSelector.bindTexture(4, table);
        } else {
            VTextureSelector.bindTexture(5, spec);
            VTextureSelector.bindTexture(6, normal);
        }
    }
}
