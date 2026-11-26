package dev.elemore.iroh.vktest;

import net.vulkanmod.render.chunk.cull.HiZPyramid;
import net.vulkanmod.vulkan.device.IndirectDrawCaps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static dev.elemore.iroh.vktest.TerrainWorldReplay.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * RQ-B7-a (td-539923): the Hi-Z pyramid for many odd and even depth sizes. HiZPyramid.layout counted ceil-halved levels (640x360
 * asked for 11 levels, Vulkan allows floor(log2(max))+1 = 10: VUID-VkImageCreateInfo-mipLevels-00958). Offline part 1: the layout
 * (level count within the Vulkan chain, level sizes = the image's floor extents). Part 2, on lavapipe under validation: the pyramid
 * of a pseudo-random D32F depth is built for each size (reduction sampler path and the four-fetch path) and read back; every texel
 * must equal the CPU reduction with the edge rule (a level's last texel in a dimension also covers the odd extra row/column of the
 * level below, so every depth pixel still reaches the conservative maximum). ./gradlew hizSizeRepro ; last line "# hizsize PASS|FAIL".
 */
public final class HiZSizeRepro {
    static int pass, fail;
    static final int[][] SIZES = {{1, 1}, {2, 1}, {1, 2}, {3, 2}, {2, 3}, {3, 3}, {5, 7}, {16, 9}, {17, 9}, {64, 36}, {100, 75}, {255, 129}, {256, 256}, {257, 255},
            {320, 180}, {640, 360}, {854, 480}, {1000, 563}, {1280, 720}, {1707, 960}, {1920, 1080}, {1921, 1081}};

    static void check(String what, boolean ok) {
        if (!ok) System.out.println("FAIL " + what);
        if (ok) pass++; else fail++;
    }

    /** the levels Vulkan allows for a w x h image (floor halving) */
    static int vkMaxLevels(int w, int h) { return 32 - Integer.numberOfLeadingZeros(Math.max(w, h)); }

    static void layoutChecks() {
        for (int[] sz : SIZES) {
            int[] l = HiZPyramid.layout(sz[0], sz[1]);
            int a = Math.max(1, (sz[0] + 1) >> 1), b = Math.max(1, (sz[1] + 1) >> 1);
            String n = sz[0] + "x" + sz[1];
            check(n + ": level 0 = ceil(W/2) x ceil(H/2)", l[0] == a && l[1] == b);
            check(n + ": levels " + l[2] + " <= vulkan max " + vkMaxLevels(a, b), l[2] <= vkMaxLevels(a, b) && l[2] >= 1);
            check(n + ": chain reaches 1x1", l[2] == vkMaxLevels(a, b) || l[2] == HiZPyramid.MAX_LEVELS);
        }
    }

    public static void main(String[] args) throws Exception {
        layoutChecks();
        System.out.println("# hizsize layout " + pass + "/" + (pass + fail));
        String icd = System.getenv("VK_DRIVER_FILES");
        if (icd == null || !icd.toLowerCase().contains("lvp")) throw new IllegalStateException("refusing to run: VK_DRIVER_FILES must point at lavapipe");
        try (MemoryStack s = MemoryStack.stackPush()) {
            Float16Repro.init(s);
            String base = net.vulkanmod.render.shader.ShaderLoadUtil.class.getResource("/assets/vulkanmod").toExternalForm() + "/shaders/basic";
            ByteBuffer[] code = {
                    spirv(base, "terrain", "terrain", net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.VERTEX_SHADER),
                    spirv(base, "terrain_world", "terrain_world", net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.VERTEX_SHADER),
                    spirv(base, "terrain", "terrain", net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.FRAGMENT_SHADER),
                    spirv(base, "terrain_early_z", "terrain_early_z", net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.FRAGMENT_SHADER)};
            TerrainWorldReplay.CULL_MODE = VK_CULL_MODE_BACK_BIT;
            TerrainWorldReplay.FRONT_FACE = VK_FRONT_FACE_CLOCKWISE;
            Dev d = device(s, Float16Repro.phys, code, 0);
            if (d.dev == null) {
                System.out.println("# hizsize SKIP: no INDIRECT tier device");
                System.exit(fail == 0 ? 0 : 1);
            }
            int before = Float16Repro.ERRORS.size();
            boolean mm = IndirectDrawCaps.hiZPath() == IndirectDrawCaps.HiZPath.MINMAX;
            for (int[] sz : SIZES)
                for (int path = 0; path < (mm ? 2 : 1); path++) gpu(s, d, sz[0], sz[1], path == 0 && mm);
            d.close();
            int errs = Float16Repro.ERRORS.size() - before;
            for (String e : Float16Repro.ERRORS.subList(before, Math.min(Float16Repro.ERRORS.size(), before + 6)))
                System.out.println("  ! vk " + e.substring(0, Math.min(260, e.length())).replace("\n", " "));
            check("validation: 0 errors (" + errs + ")", errs == 0);
        }
        System.out.println("# hizsize " + (fail == 0 ? "PASS" : "FAIL") + " " + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static float depthAt(int x, int y, int w) {
        int h = x * 73856093 ^ y * 19349663 ^ w * 83492791;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        h ^= h >>> 15;
        return (h & 0xFFFFFF) / 16777216f;
    }

    static void gpu(MemoryStack outer, Dev d, int w, int h, boolean minmax) {
        String tag = w + "x" + h + (minmax ? " minmax" : " fetch");
        List<Runnable> deferred = new ArrayList<>();
        HiZPyramid hz = null;
        try (MemoryStack s = outer.push()) {
            hz = new HiZPyramid(d.dev, d.mp, 1, minmax, false, deferred::add);
            long[] dimg = image(s, d, w, h, VK_FORMAT_D32_SFLOAT, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_IMAGE_ASPECT_DEPTH_BIT);
            HostBuf up = hostBuf(s, d, (long) w * h * 4, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            float[] depth = new float[w * h];
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    depth[y * w + x] = depthAt(x, y, w);
                    MemoryUtil.memPutFloat(up.ptr() + (y * (long) w + x) * 4, depth[y * w + x]);
                }
            hz.ensure(w, h);
            int levels = hz.levels();
            check(tag + ": levels " + levels + " within vulkan max", levels <= vkMaxLevels(hz.width0(), hz.height0()));
            long total = 0;
            for (int k = 0; k < levels; k++) total += (long) Math.max(1, hz.width0() >> k) * Math.max(1, hz.height0() >> k) * 4;
            HostBuf rd = hostBuf(s, d, total, VK_BUFFER_USAGE_TRANSFER_DST_BIT);

            VkCommandBuffer cmd = beginOnce(s, d);
            imageBarrier(s, cmd, dimg[0], VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy.Buffer r = VkBufferImageCopy.calloc(1, s);
            r.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
            r.get(0).imageExtent().set(w, h, 1);
            vkCmdCopyBufferToImage(cmd, up.buf(), dimg[0], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, r);
            imageBarrier(s, cmd, dimg[0], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            long view = hz.depthView(this_, dimg[0], VK_FORMAT_D32_SFLOAT);
            hz.build(cmd, 0, 1, view, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL, w, h);
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, mb, null, null);
            VkBufferImageCopy.Buffer cp = VkBufferImageCopy.calloc(levels, s);
            long off = 0;
            for (int k = 0; k < levels; k++) {
                int lw = Math.max(1, hz.width0() >> k), lh = Math.max(1, hz.height0() >> k);
                cp.get(k).bufferOffset(off).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(k).layerCount(1);
                cp.get(k).imageExtent().set(lw, lh, 1);
                off += (long) lw * lh * 4;
            }
            vkCmdCopyImageToBuffer(cmd, hz.image(), VK_IMAGE_LAYOUT_GENERAL, rd.buf(), cp);
            submitWait(s, d, cmd);

            float[] src = depth;
            int sw = w, sh = h;
            double worst = 0;
            off = 0;
            for (int k = 0; k < levels; k++) {
                int lw = Math.max(1, hz.width0() >> k), lh = Math.max(1, hz.height0() >> k);
                float[] dst = new float[lw * lh];
                for (int y = 0; y < lh; y++)
                    for (int x = 0; x < lw; x++) {
                        int xe = x == lw - 1 ? sw - 1 : Math.min(2 * x + 1, sw - 1), ye = y == lh - 1 ? sh - 1 : Math.min(2 * y + 1, sh - 1);
                        float m = -1f;
                        for (int yy = 2 * y; yy <= ye; yy++)
                            for (int xx = 2 * x; xx <= xe; xx++) m = Math.max(m, src[yy * sw + xx]);
                        dst[y * lw + x] = m;
                        worst = Math.max(worst, Math.abs(m - MemoryUtil.memGetFloat(rd.ptr() + off + (y * (long) lw + x) * 4)));
                    }
                off += (long) lw * lh * 4;
                src = dst;
                sw = lw;
                sh = lh;
            }
            check(tag + ": pyramid == CPU reduction with the edge rule (max err " + worst + ")", worst == 0);
            hz.destroyNow();
            for (Runnable q : deferred) q.run();
            hz = null;
        } finally {
            if (hz != null) { try { hz.destroyNow(); } catch (RuntimeException ignored) { } }
        }
    }

    static final Object this_ = new Object();

    static void imageBarrier(MemoryStack s, VkCommandBuffer cmd, long img, int from, int to, int srcA, int dstA, int srcS, int dstS) {
        VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(srcA).dstAccessMask(dstA).oldLayout(from).newLayout(to)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(img);
        ib.subresourceRange().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(cmd, srcS, dstS, 0, null, null, ib);
    }
}
