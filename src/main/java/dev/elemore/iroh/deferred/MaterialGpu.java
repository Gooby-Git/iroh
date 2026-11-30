package dev.elemore.iroh.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.iroh.material.MaterialSettings;
import dev.elemore.iroh.material.MaterialSnapshot;
import dev.elemore.iroh.material.game.AtlasSource;
import dev.elemore.iroh.material.game.GameAtlasSource;
import dev.elemore.iroh.material.game.MaterialHost;
import dev.elemore.iroh.material.game.MaterialPacking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkFormatProperties;

import java.nio.ByteBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-1: the GPU side of the material system (NR-4). One process-wide {@link MaterialHost}; at every block-atlas reload
 * ({@code TextureAtlasMaterialM}) the new snapshot is built, packed and uploaded ONCE, the old textures are freed through
 * {@link VulkanImage#free()} (the epoch-gated deferred free, so frames in flight keep them). Per frame there is no work: the
 * getters return fields; before the first reload, when planes are off, when a format is unusable, or after a failed upload
 * they return 1x1 neutral stand-ins, never null (after {@link #ensureInit}). Render thread only.
 * <p>
 * Textures (all NEAREST except the planes, no per-frame upload, SHADER_READ_ONLY_OPTIMAL after the upload batch):
 * cell map R16_UINT gridW x gridH; table R32G32B32A32_UINT 256 x ceil(count/256); planes R8G8B8A8_UNORM atlas size with
 * {@code preparations.mipLevel() + 1} mip levels (like the block atlas, same repeat sampler), LINEAR filtering. Plane mips:
 * 2x2 box on the data bytes for {@code _s} (metal codes and emission special-cased), renormalised vectors for {@code _n}
 * ({@link MaterialPacking}). Memory: the images are VMA allocations owned "iroh-material", counted by Iroh's guard like every
 * texture; the system's {@code MemoryReport} total (snapshot bytes) is {@code MaterialHost.held()}.
 */
public final class MaterialGpu {
    private MaterialGpu() {}

    static final String OWNER = "iroh-material";
    private static final MaterialHost HOST = new MaterialHost();

    private static VulkanImage standCell, standTable, standSpec, standNormal;
    private static VulkanImage cell, table, spec, normal; // null = stand-in
    private static boolean initDone, formatsOk = true;
    private static volatile int generation;
    private static long gpuBytes;
    private static String last = "no reload yet";

    public static MaterialHost host() { return HOST; }

    /** Creates the 1x1 stand-ins once (needs the Vulkan device). */
    public static void ensureInit() {
        if (initDone) return;
        initDone = true;
        formatsOk = formatUsable(VK_FORMAT_R16_UINT, false) & formatUsable(VK_FORMAT_R32G32B32A32_UINT, false)
                & formatUsable(VK_FORMAT_R8G8B8A8_UNORM, true);
        if (!formatsOk) {
            Initializer.LOGGER.warn("Iroh: materials: R16_UINT / R32G32B32A32_UINT / R8G8B8A8_UNORM not all sampleable on this device; using neutral stand-ins only");
            VulkanImage w = VulkanImage.createWhiteTexture();
            standCell = standTable = standSpec = standNormal = w;
            return;
        }
        standCell = make("material cell stand-in", 1, 1, VK_FORMAT_R16_UINT, 1, false, ByteBuffer.allocateDirect(2).order(java.nio.ByteOrder.LITTLE_ENDIAN));
        standTable = make("material table stand-in", 1, 1, VK_FORMAT_R32G32B32A32_UINT, 1, false,
                MaterialPacking.table(standInRecord(), 1).limit(16));
        standSpec = make("material spec stand-in", 1, 1, VK_FORMAT_R8G8B8A8_UNORM, 1, true, MaterialPacking.solid(MaterialPacking.STAND_IN_SPEC));
        standNormal = make("material normal stand-in", 1, 1, VK_FORMAT_R8G8B8A8_UNORM, 1, true, MaterialPacking.solid(MaterialPacking.STAND_IN_NORMAL));
    }

    private static int[] standInRecord() {
        return MaterialSnapshot.EMPTY.table();
    }

    public static VulkanImage cellMap() { return cell != null ? cell : standCell; }
    public static VulkanImage table() { return table != null ? table : standTable; }
    public static VulkanImage specPlane() { return spec != null ? spec : standSpec; }
    public static VulkanImage normalPlane() { return normal != null ? normal : standNormal; }
    public static int generation() { return generation; }
    public static long gpuBytes() { return gpuBytes; }

    public static String summary() {
        return last + "; gen " + generation + ", gpu " + (gpuBytes >> 10) + " KiB, snapshot " + (HOST.held() >> 10) + " KiB";
    }

    /**
     * Terrain draw: cell map on sampler slot 3 (binding 4); translucent also the table on 4, else the planes on 5 and 6.
     * Render thread, inside the frame; no allocation.
     */
    public static void bindTerrain(boolean translucent) {
        ensureInit();
        VTextureSelector.bindTexture(3, cellMap());
        if (translucent) {
            VTextureSelector.bindTexture(4, table());
        } else {
            VTextureSelector.bindTexture(5, specPlane());
            VTextureSelector.bindTexture(6, normalPlane());
        }
    }

    // ------------------------------------------------------------------------------------------------ reload

    /** Called by the mixin after the block atlas upload. Never throws (an Error such as OOM still propagates). */
    public static void onBlockAtlas(SpriteLoader.Preparations p) {
        long t0 = System.nanoTime();
        try {
            MaterialSettings settings = MaterialSettings.fromSystemProperties();
            AtlasSource.Stats stats = new AtlasSource.Stats();
            var src = AtlasSource.of(GameAtlasSource.views(p, Minecraft.getInstance().getResourceManager()), stats,
                    m -> Initializer.LOGGER.warn("Iroh: materials: {}", m));
            if (!HOST.system().reload(settings, p.width(), p.height(), src)) {
                Initializer.LOGGER.warn("Iroh: materials: reload failed, keeping the last good materials: {}", HOST.system().lastError());
                return;
            }
            MaterialSnapshot snap = HOST.system().snapshot();
            long built = System.nanoTime();
            int mips = p.mipLevel() + 1;
            Runnable up = () -> {
                try {
                    upload(snap, mips);
                    Initializer.LOGGER.info("Iroh: materials: {} ({}), build {} ms, upload {} ms; {}", snap, stats,
                            (built - t0) / 1_000_000, (System.nanoTime() - built) / 1_000_000, summary());
                } catch (Exception e) {
                    Initializer.LOGGER.warn("Iroh: materials: GPU upload failed, keeping the previous textures: {}", e.toString());
                }
            };
            if (RenderSystem.isOnRenderThread()) up.run(); else RenderSystem.recordRenderCall(up::run);
        } catch (Exception e) {
            Initializer.LOGGER.warn("Iroh: materials: reload failed ({}), keeping the last good materials", e.toString());
        }
    }

    private static void upload(MaterialSnapshot s, int mipRequest) {
        ensureInit();
        if (!formatsOk || s.gridW() <= 0) return;
        VulkanImage nCell = null, nTable = null, nSpec = null, nNormal = null;
        try {
            nCell = make("material cell map", s.gridW(), s.gridH(), VK_FORMAT_R16_UINT, 1, false, MaterialPacking.cellMap(s.cellMap(), s.gridW(), s.gridH()));
            nTable = make("material table", MaterialPacking.TABLE_W, MaterialPacking.tableHeight(s.materialCount()), VK_FORMAT_R32G32B32A32_UINT, 1, false,
                    MaterialPacking.table(s.table(), s.materialCount()));
            int w = s.atlasW(), h = s.atlasH();
            int mips = MaterialPacking.mipLevels(w, h, mipRequest);
            if (s.specPlane() != null && s.normalPlane() != null) {
                nSpec = plane("material spec", w, h, mips, s.specPlane(), true);
                nNormal = plane("material normal", w, h, mips, s.normalPlane(), false);
            }
        } catch (RuntimeException e) {
            free(nCell); free(nTable); free(nSpec); free(nNormal);
            throw e;
        }
        VulkanImage oc = cell, ot = table, os = spec, on = normal;
        cell = nCell; table = nTable; spec = nSpec; normal = nNormal;
        gpuBytes = bytes(nCell) + bytes(nTable) + bytes(nSpec) + bytes(nNormal);
        last = "cells " + s.gridW() + "x" + s.gridH() + ", " + s.materialCount() + " materials, planes " + (nSpec != null ? "on" : "off");
        generation++;
        free(oc); free(ot); free(os); free(on);
    }

    private static long bytes(VulkanImage i) {
        return i == null ? 0 : MaterialPacking.chainBytes(i.width, i.height, i.mipLevels) / 4 * i.formatSize;
    }

    private static void free(VulkanImage i) {
        if (i != null) i.free();
    }

    private static VulkanImage plane(String name, int w, int h, int mips, int[] argb, boolean spec) {
        ByteBuffer level = MaterialPacking.planeLevel0(argb, w, h);
        VulkanImage img = newImage(name, w, h, VK_FORMAT_R8G8B8A8_UNORM, mips, true);
        try {
            int lw = w, lh = h;
            for (int l = 0; ; l++) {
                img.uploadSubTextureAsync(l, lw, lh, 0, 0, 0, 0, 0, level);
                if (l + 1 >= mips) break;
                level = spec ? MaterialPacking.nextSpec(level, lw, lh) : MaterialPacking.nextNormal(level, lw, lh);
                lw = MaterialPacking.levelSize(w, l + 1);
                lh = MaterialPacking.levelSize(h, l + 1);
            }
        } catch (RuntimeException e) {
            img.free();
            throw e;
        }
        return img;
    }

    private static VulkanImage make(String name, int w, int h, int format, int mips, boolean linear, ByteBuffer data) {
        VulkanImage img = newImage(name, w, h, format, mips, linear);
        img.uploadSubTextureAsync(0, w, h, 0, 0, 0, 0, 0, data);
        return img;
    }

    private static VulkanImage newImage(String name, int w, int h, int format, int mips, boolean linear) {
        return VulkanImage.builder(w, h).setName(name).setOwner(OWNER).setFormat(format).setMipLevels(mips)
                .setLinearFiltering(linear).createVulkanImage();
    }

    private static boolean formatUsable(int format, boolean linear) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFormatProperties fp = VkFormatProperties.malloc(stack);
            vkGetPhysicalDeviceFormatProperties(DeviceManager.physicalDevice, format, fp);
            return MaterialPacking.usable(fp.optimalTilingFeatures(), linear);
        }
    }
}
