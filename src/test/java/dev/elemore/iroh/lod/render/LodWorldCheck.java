// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.*;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.Glsl;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;
import dev.elemore.iroh.lod.client.*;
import dev.elemore.iroh.lod.data.BlockClass;
import dev.elemore.iroh.lod.data.SectionKey;
import dev.elemore.iroh.lod.store.LodStore;
import dev.elemore.iroh.memory.MemoryBudget;
import dev.elemore.iroh.memory.MemoryShares;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import static org.lwjgl.vulkan.VK10.*;

/**
 * VL-6 offline end to end on lavapipe (never the GPU): a REAL store (a fresh reflink copy of the owner's test world 5
 * overworld under ~/.cache/iroh-lod-world, never the live instance) drawn by the game's path: {@link LodClient} (residency
 * planning, reads straight into the renderer's mapped staging memory, elastic heap in MemoryShares' LOD account) ->
 * {@link LodDriver} -> {@link LodRenderer}. Two scenes:
 * <ol>
 *   <li>LOD only (the main frame is sky): LODs drawn, the frame identical when rendered again;</li>
 *   <li>near + LOD: a synthetic "real terrain" (a flat ground disc of the render distance) in the main target, with the
 *       main depth as Iroh picks it per vendor: D32F (AMD) and D24S8 (NVIDIA / Intel, forced here). The composite keeps the
 *       near ground where it is nearer, puts LODs under it elsewhere, writes LOD depth into the main depth (FSR, clouds and
 *       particles sort against it), and both formats give the same picture up to the 24-bit depth rounding.</li>
 * </ol>
 * Plus memory: everything under owner iroh-lod inside the LOD share, 0 bytes after close. Last line "# lodworld PASS n/n".
 */
public final class LodWorldCheck {
    static int pass, fail, vkErrors;
    static final int W = 480, H = 270, RD = 192;
    static final Path ROOT = Path.of(System.getProperty("iroh.lod.world", System.getProperty("user.home") + "/.cache/iroh-lod-world/test-w5-vista"));
    static Path out;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) throws Exception {
        out = Path.of(System.getProperty("iroh.lod.gpuOut", "build/lodgpu"));
        Files.createDirectories(out);
        if (!Files.isDirectory(ROOT.resolve("minecraft/overworld/L0"))) {
            System.out.println("SKIP no store copy under " + ROOT + " (VL-2 tools/lod-world-check.sh makes it; -Diroh.lod.world=<dir>)");
            System.out.println("# lodworld SKIP (no store copy)");
            System.exit(0);
        }
        Path copy = reflinkCopy("minecraft/overworld");
        try (LodStore store = new LodStore(copy)) {
            int[] tierA = run(store, false);
            // T-B: a device without drawIndirectCount (Iroh's zero-tail compute + fixed-count MDI): the same picture
            int[] tierB = run(store, true);
            check("tier T-B (no drawIndirectCount) draws the LOD-only scene identically to T-A (" + (tierA == null || tierB == null ? -1 : diff(tierA, tierB))
                    + " pixels differ)", tierA != null && tierB != null && Arrays.equals(tierA, tierB));
        } finally {
            delete(copy);
        }
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + vkErrors + " errors", HeadlessGpuDevice.VALIDATION && vkErrors == 0);
        System.out.println("# lodworld " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------------------------------------ scene

    record Cam(double x, double y, double z, Matrix4f proj, Matrix4f view, Vector3f fwd) {}

    /** Top of the ground (first non-air cell from above) at block (x, z) from the store's level-0 sections, or MIN_VALUE. */
    static int groundTop(LodStore store, int minY, int x, int z) {
        int sx = Math.floorDiv(x, 32), sz = Math.floorDiv(z, 32), lx = Math.floorMod(x, 32), lz = Math.floorMod(z, 32);
        for (int sy = 40; sy >= 0; sy--) { // the pack raises the world top (to 831): scan high
            int[] cells = store.get(new SectionKey(0, sx, sy, sz));
            if (cells == null) continue;
            for (int y = 31; y >= 0; y--) {
                int id = cells[(y << 10) | (lz << 5) | lx] & 0xFFFF;
                if (store.blocks.classOf(id) != BlockClass.AIR && store.blocks.classOf(id) != BlockClass.DECOR) return minY + sy * 32 + y + 1;
            }
        }
        return Integer.MIN_VALUE;
    }

    static Cam cam(double x, double y, double z, float yawDeg, float pitchDeg) {
        double yaw = Math.toRadians(yawDeg), pitch = Math.toRadians(pitchDeg);
        Vector3f fwd = new Vector3f((float) (-Math.sin(yaw) * Math.cos(pitch)), (float) Math.sin(pitch), (float) (Math.cos(yaw) * Math.cos(pitch)));
        Matrix4f view = new Matrix4f().lookAlong(fwd, new Vector3f(0, 1, 0));
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70), (float) W / H, 0.05f, Float.POSITIVE_INFINITY, true);
        return new Cam(x, y, z, proj, view, fwd);
    }

    static Vector3f ray(Cam c, int px, int py) {
        Matrix4f inv = new Matrix4f(c.proj).mul(c.view).invert();
        Vector4f p = new Vector4f((px + 0.5f) / W * 2 - 1, (py + 0.5f) / H * 2 - 1, 0.5f, 1f);
        inv.transform(p);
        return new Vector3f(p.x / p.w, p.y / p.w, p.z / p.w).normalize();
    }

    static final float[] SKY = {0.53f, 0.70f, 0.95f};

    static int rgba(float r, float g, float b) {
        return 0xFF000000 | Math.round(b * 255) << 16 | Math.round(g * 255) << 8 | Math.round(r * 255);
    }

    /** Main colour + depth: sky, or (near) a flat ground disc at {@code groundY} out to the render distance. */
    static ByteBuffer[] mainStandIn(Cam c, boolean near, double groundY) {
        ByteBuffer col = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.LITTLE_ENDIAN), dep = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.LITTLE_ENDIAN);
        int sky = rgba(SKY[0], SKY[1], SKY[2]), ground = rgba(0.30f, 0.55f, 0.25f);
        for (int py = 0; py < H; py++)
            for (int px = 0; px < W; px++) {
                Vector3f d = ray(c, px, py);
                double t = near && d.y < -1e-4 ? (groundY - c.y) / d.y : -1;
                if (t > 0 && Math.hypot(d.x * t, d.z * t) <= RD) {
                    col.putInt(ground);
                    dep.putFloat((float) (1 - 0.05 / (t * d.dot(c.fwd)))); // Iroh's main depth: 1 - near / view distance
                } else {
                    col.putInt(sky);
                    dep.putFloat(1f);
                }
            }
        return new ByteBuffer[]{col.flip(), dep.flip()};
    }

    /** Synthetic materials for the store's real ids: a colour per name, water / lava fluids, air and decor drawn as nothing. */
    static int[][] materials(LodStore store) {
        int n = Math.max(1, store.blocks.size());
        int[] m = new int[n * 4], f = new int[n * 6 * 8];
        for (int id = 0; id < n; id++) {
            String name = store.blocks.nameOf(id);
            int cls = store.blocks.classOf(id);
            int h = name.hashCode();
            int c = 0xFF000000 | (64 + (h & 127)) | (64 + ((h >> 8) & 127)) << 8 | (48 + ((h >> 16) & 95)) << 16;
            boolean water = name.contains("water");
            int meshClass = cls == BlockClass.AIR || cls == BlockClass.DECOR ? 0 : cls == BlockClass.FLUID ? (water ? 3 : 1) : 1;
            m[id * 4] = m[id * 4 + 1] = m[id * 4 + 2] = water ? 0xFFE0C080 : c;
            m[id * 4 + 3] = meshClass | (water ? 3 << 2 : 0) | id << 16;
            for (int d = 0; d < 6; d++) {
                int i = (id * 6 + d) * 8;
                int s = Math.floorMod(h, 7), ox = (s % 4) * 16 * 65535 / 64, oy = (s / 4) * 16 * 65535 / 64, sz = 16 * 65535 / 64;
                f[i] = ox | oy << 16;
                f[i + 1] = sz | sz << 15 | (water ? 0x40000000 : 0);
                f[i + 4] = 0xFFFFFFFF;
                f[i + 5] = m[id * 4];
                f[i + 6] = water ? 1 : 0;
            }
        }
        int[] b = new int[256 * 4];
        for (int i = 0; i < 256; i++) {
            b[i * 4] = 0xFF5BB04F;
            b[i * 4 + 1] = 0xFF4F9A3A;
            b[i * 4 + 2] = 0xFFE2763F;
        }
        return new int[][]{m, f, b, {n}};
    }

    // ------------------------------------------------------------------------------------------------ device fixtures

    static HeadlessGpuDevice dev;
    static GpuCore core;

    static final String VS = """
            #version 450
            void main() { vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }
            """;
    static final String FS = """
            #version 450
            layout(set = 0, binding = 0) uniform sampler2D col;
            layout(set = 0, binding = 1) uniform sampler2D dep;
            layout(location = 0) out vec4 o;
            void main() { ivec2 p = ivec2(gl_FragCoord.xy); o = texelFetch(col, p, 0); gl_FragDepth = texelFetch(dep, p, 0).r; }
            """;

    /** The game's main target stand-in in depth format {@code depthVk}: a device image filled by a draw (as Iroh's terrain pass). */
    static final class Main {
        final RenderTargetHandle color, colorSrc, depthSrc;
        final Object depth, fill;
        final int depthVk;

        Main(int depthVk) {
            this.depthVk = depthVk;
            color = core.createTarget("test", "main colour stand-in", IrohTargets.Format.RGBA8, W, H, 0);
            colorSrc = core.createTarget("test", "main colour source", IrohTargets.Format.RGBA8, W, H, 0);
            depthSrc = core.createTarget("test", "main depth source", IrohTargets.Format.DEPTH32F, W, H, 0);
            depth = dev.createImage("main depth stand-in " + depthVk, W, H, depthVk, true);
            dev.setMainStandIn(core.nativeImage(color), depth);
            ByteBuffer vs = Glsl.compile("fill.vert", VS, Glsl.VERTEX), fs = Glsl.compile("fill.frag", FS, Glsl.FRAGMENT);
            try {
                fill = dev.createDrawPipeline("main fill", vs, fs, 0, 2, 0, VK_FORMAT_R8G8B8A8_UNORM, depthVk, VK_COMPARE_OP_ALWAYS, true, 0);
            } finally {
                MemoryUtil.memFree(vs);
                MemoryUtil.memFree(fs);
            }
        }

        /** The frame's opaque terrain up to AFTER_OPAQUE_TERRAIN. */
        void draw(ByteBuffer[] main) {
            core.uploadTarget(colorSrc, main[0]);
            core.uploadTarget(depthSrc, main[1]);
            dev.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            dev.beginRendering(core.nativeImage(color), depth, new float[]{0, 0, 0, 1}, 1f, true);
            dev.draw(fill, new Object[0], new Object[]{core.nativeImage(colorSrc), core.nativeImage(depthSrc)}, null, 3, 1);
            dev.endRendering();
            dev.barrier(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        }

        void close() {
            dev.destroyPipeline(fill);
            dev.destroyImage(depth);
            color.close();
            colorSrc.close();
            depthSrc.close();
        }
    }

    // ------------------------------------------------------------------------------------------------ run

    /** One whole run on a fresh device; returns the LOD-only composite. {@code tierB}: the device lacks drawIndirectCount. */
    static int[] run(LodStore store, boolean tierB) throws Exception {
        int[] lodOnly = null;
        String tag = tierB ? "[T-B] " : "";
        dev = new HeadlessGpuDevice(1L << 30, tierB);
        long baseline = dev.allocatedBytes();
        try {
            core = GpuCore.install(dev);
            core.resize(W, H);
            core.standIn(GpuCore.BLOCK_ATLAS, core.createTexture("test", "block atlas stand-in", 64, 64, 7, LodGpuCheck.atlas(), false));
            core.standIn(GpuCore.LIGHTMAP, core.createTexture("test", "lightmap stand-in", 16, 16, 1, LodGpuCheck.lightmap(), true));
            Main d32 = new Main(VK_FORMAT_D32_SFLOAT);

            // the game's memory picture: a 1 GiB "card" (auto cap 512 MiB), MemoryShares' LOD account (35 %) as the gate
            MemoryBudget mb = new MemoryBudget(0);
            mb.sample(1L << 30, 0, 0, dev.allocatedBytes());
            MemoryShares.Account acc = new MemoryShares.Account(MemoryShares.Owner.LOD, mb::cap, b -> mb.allow(b, false));
            ResidencyHeap.Gate gate = new ResidencyHeap.Gate() {
                @Override public boolean reserve(long b) { return acc.reserve(b); }
                @Override public void release(long b) { acc.release(b); }
            };
            ResidencyBudget budget = new ResidencyBudget();
            long limit = budget.limit(mb, 0, 0);
            int[][] mat = materials(store);
            LodRenderer r = new LodRenderer(core, -64, LodGpuCheck.TEST_LADDER, mat[3][0], limit, gate, 16L << 20);
            r.materials(mat[0], mat[1], mat[2], mat[3][0]);
            ResidencyHeap heap = new ResidencyHeap(r.chunkBytes, r.maxChunks(), core.framesInFlight(), r, gate);
            LodClient client = new LodClient(store, new ResidencySlices(r.slicesMemory()), heap, budget, r, mb, () -> 0, core.framesInFlight(), false, false);
            LodDriver driver = new LodDriver(r, LodDriver.Feed.of(client), LodDriver.CoverageFeed.NONE, LodDriver.MaterialFeed.NONE);
            if (tierB) System.out.println("     [T-B] device without drawIndirectCount");
            System.out.println("     tier: " + (dev.supportsDrawIndirectCount() ? "T-A (vkCmdDrawIndexedIndirectCount)" : "T-B (zero-tail compute + fixed-count MDI)")
                    + ", device " + dev.deviceName);
            System.out.println("     rung " + r.rung.name() + " (limit " + (limit >> 20) + " MiB, chunks " + r.maxChunks() + " x " + (r.chunkBytes >> 20) + " MiB)");
            try {
                // the ground under the camera: the median top of a ring of columns (a single column can be a tower or a cave)
                List<Integer> tops = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    int t = groundTop(store, -64, (int) (96 * Math.cos(i * Math.PI / 8)), (int) (96 * Math.sin(i * Math.PI / 8)));
                    if (t != Integer.MIN_VALUE) tops.add(t);
                }
                Collections.sort(tops);
                int top = tops.isEmpty() ? 80 : tops.get(tops.size() / 2);
                System.out.println("     camera ground " + top + " (median of " + tops.size() + " columns at 96 blocks)");
                Cam c = cam(0.5, top + 60, 0.5, 30f, -12f);
                Levels lv = Levels.of(2048, RD, 800, 10);
                Levels eff = r.effective(lv);
                driver.aim(c.x, c.z, lv);
                client.residency.camX = c.x;
                client.residency.camZ = c.z;
                client.residency.levels = eff;
                // warm-up: residency plans and reads, uploads at 16 MiB a frame, meshing; until nothing is left to load
                long now = 100_000;
                int frames = 0;
                for (; frames < 1500; frames++) {
                    now += 16;
                    core.frameStart();
                    if (frames == 0 || client.residency.candidates > 0 || client.residency.replan) client.residency.plan(eff);
                    driver.beforeMainPass(now, 16L << 20);
                    dev.flush();
                    if (frames > 4 && client.residency.candidates == 0 && !client.residency.replan && client.residency.ready.isEmpty()
                            && r.remeshQueued() == 0) break;
                }
                System.out.println("     warm-up: " + frames + " frames; " + client.stats());
                System.out.println("     " + r.stats());
                check("real store streamed through the residency client into the mapped staging and the GPU copy: " + r.resident()
                        + " sections resident, " + (r.copiedBytes >> 20) + " MiB copied (" + r.copiedInStream + " in-stream)",
                        r.resident() > 500 && r.copiedInStream == r.uploadedTotal && r.uploadedTotal > 0);

                // scene 1: LOD only
                ByteBuffer[] sky = mainStandIn(c, false, 0);
                int[] a = frame(driver, d32, c, lv, sky, now += 16), b = frame(driver, d32, c, lv, sky, now += 16);
                lodOnly = a;
                if (tierB) {
                    driver.close();
                    driver = null;
                    d32.close();
                    core.freeOwner("test");
                    dev.flush();
                    check(tag + "LODs drawn (" + lodPixels0(a) + " composite pixels not sky), device memory back to the baseline ("
                            + (dev.allocatedBytes() - baseline) + " bytes left)", dev.allocatedBytes() - baseline <= 0);
                    return lodOnly;
                }
                int lodPx = lodPixels(r);
                png("world-lod-only", a);
                check("LOD-only scene: LODs drawn (" + lodPx + " of " + W * H + " pixels), sha " + sha(a).substring(0, 12), lodPx > W * H / 20);
                check("LOD-only scene: rendered again bit-identical (" + diff(a, b) + " pixels differ)", Arrays.equals(a, b));

                // scene 2: near + LOD, D32F main depth
                ByteBuffer[] near = mainStandIn(c, true, top);
                int[] n32 = frame(driver, d32, c, lv, near, now += 16);
                float[] lodD = floats(r.targets()[1]);
                float[] main32 = mainDepth(d32);
                int[] lodC = pixels(r.targets()[0]);
                png("world-near-d32f", n32);
                int[] e32 = composeErrors(c, near, lodC, lodD, n32, main32, false);
                check("near + LOD (D32F main depth): near ground kept where nearer, LOD under it elsewhere (" + e32[0] + " colour errors of "
                        + e32[2] + " LOD + " + e32[3] + " near pixels), LOD depth written to the main depth (" + e32[1] + " depth errors)",
                        e32[0] == 0 && e32[1] == 0 && e32[2] > 1000 && e32[3] > 1000);

                // VL-9: a shader pack in full mode. PACK: the pack's LOD programs draw the lists, Iroh composites nothing;
                // LATE (a pack without LOD programs): the composite runs after the pack's picture, identical to NOW
                r.compositeMode(LodRenderer.Composite.PACK);
                int[] pk = frame(driver, d32, c, lv, near, now += 16);
                int untouched = 0;
                for (int i = 0; i < W * H; i++)
                    if (pk[i] == near[0].getInt(i * 4)) untouched++;
                dev.elemore.iroh.shaderpack.runtime.PackLod pl = r.packLists();
                boolean buffersOk = pl != null && pl.buffers().size() == 8 && pl.buffers().values().stream().allMatch(h -> h != 0L) && pl.indexBuffer() != 0L;
                int regions = r.effective(lv).count() * 8;
                check("VL-9 pack mode: no composite (" + untouched + " of " + W * H + " main pixels untouched), lists for the pack: "
                        + (pl == null ? "none" : pl.opaque().size() + " opaque (" + regions + " regions x A/B x early/discard), " + pl.water().size()
                        + " water, " + pl.buffers().size() + " buffers"), untouched == W * H && buffersOk && pl.opaque().size() == regions * 4
                        && pl.water().size() == 1 && pl.opaque().stream().filter(dl -> dl.early()).count() == regions * 2);
                var pf = r.packFrame(new double[]{c.x, c.y, c.z}, new double[16], null, 0.05, RD);
                check("VL-9 pack frame values: LOD near 16, far " + (pf == null ? -1 : pf.far()) + ", distance " + (pf == null ? -1 : pf.renderDistance()),
                        pf != null && pf.near() == 16 && pf.far() > pf.renderDistance() && pf.renderDistance() == r.effective(lv).distance());
                r.compositeMode(LodRenderer.Composite.LATE);
                int[] lt0 = frame(driver, d32, c, lv, near, now += 16);
                r.compositeLate();
                dev.flush();
                int[] lt = pixels(d32.color);
                check("VL-9 late composite (pack without LOD programs): nothing before it (" + diff(lt0, pk) + " px differ from the untouched main), "
                        + "then the NOW picture (" + diff(lt, n32) + " px differ)", diff(lt0, pk) == 0 && Arrays.equals(lt, n32));
                r.compositeMode(LodRenderer.Composite.NOW);

                // scene 2 again, forced D24S8 main depth (NVIDIA / Intel): the composite pipeline follows the real format
                if (!dev.supportsDepthTarget(VK_FORMAT_D24_UNORM_S8_UINT)) {
                    System.out.println("     D24S8: not a depth attachment format on this device (AMD profiles): Iroh's main depth is D32F there; skipped");
                } else {
                Main d24 = new Main(VK_FORMAT_D24_UNORM_S8_UINT);
                int[] n24 = frame(driver, d24, c, lv, near, now += 16);
                float[] main24 = mainDepth(d24);
                png("world-near-d24s8", n24);
                int[] e24 = composeErrors(c, near, pixels(r.targets()[0]), floats(r.targets()[1]), n24, main24, true);
                int dd = diff(n32, n24);
                check("near + LOD (D24S8 main depth, composite rebuilt for it): " + e24[0] + " colour errors, " + e24[1] + " depth errors (24-bit tolerance)",
                        e24[0] <= Math.max(2, e24[2] / 2000) && e24[1] == 0 && e24[2] > 1000);
                check("D24S8 vs D32F main depth: the same picture up to 24-bit depth rounding (" + dd + " of " + W * H + " pixels differ)",
                        dd <= W * H / 1000);
                d24.close();
                }

                long held = core.ownerBytes(LodRenderer.OWNER);
                check("memory: " + (held >> 20) + " MiB under owner iroh-lod, inside the LOD share " + (MemoryShares.Owner.LOD.ceiling(mb.cap()) >> 20)
                        + " MiB; account " + (acc.held() >> 20) + " MiB", held > 0 && held <= MemoryShares.Owner.LOD.ceiling(mb.cap()));
            } finally {
                if (driver != null) driver.close();
            }
            dev.flush();
            check("close: owner iroh-lod holds " + core.ownerBytes(LodRenderer.OWNER) + " bytes, the LOD account " + acc.held() + " bytes",
                    core.ownerBytes(LodRenderer.OWNER) == 0 && acc.held() == 0);
            d32.close();
            core.freeOwner("test");
            dev.flush();
            check("device memory back to the baseline (" + (dev.allocatedBytes() - baseline) + " bytes left)", dev.allocatedBytes() - baseline <= 0);
            return lodOnly;
        } finally {
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }
    }

    static int[] frame(LodDriver d, Main main, Cam c, Levels lv, ByteBuffer[] stand, long now) {
        core.frameStart();
        d.beforeMainPass(now, 16L << 20);
        main.draw(stand);
        LodView v = new LodView(c.x, c.y, c.z, c.proj, c.view, lv, 1e9f, 1e9f, 0, new float[]{0.70f, 0.80f, 0.95f, 1f}, RD, 12.5f,
                true, true, 1f, 1f, false, false);
        d.afterOpaque(v, now, now);
        dev.flush();
        return pixels(main.color);
    }

    /**
     * Per pixel: where the LOD is drawn and nearer than the near ground (or there is none), the composite shows the LOD's
     * colour and the main depth holds the LOD's depth; elsewhere the near ground's colour and depth stay. {errors colour,
     * errors depth, LOD pixels, near pixels}. D24S8: depths compared to 2^-23, the ownership test skips pixels within that
     * tolerance (the composite compares the 24-bit copy).
     */
    static int[] composeErrors(Cam c, ByteBuffer[] main, int[] lodC, float[] lodD, int[] comp, float[] mainAfter, boolean d24) {
        int ce = 0, de = 0, nl = 0, nn = 0;
        float tol = d24 ? 2f / (1 << 23) : 0f;
        for (int i = 0; i < W * H; i++) {
            float md = main[1].getFloat(i * 4);
            int mc = main[0].getInt(i * 4);
            double mainDist = md < 1f ? 0.05 / (1 - md) : 1e30;
            float ld = lodD[i];
            boolean drawn = (lodC[i] >>> 24) != 0 && ld > 0f;
            double lodDist = drawn ? 4.0 / ld : 1e30;
            // borderline ties: float vs double (D32F), and the 24-bit main depth's step at that distance (D24S8)
            if (drawn && md < 1f && Math.abs(lodDist - mainDist) < (d24 ? mainDist * mainDist * 1e-6 + 2 : Math.max(0.01, mainDist * 1e-4))) continue;
            boolean lodWins = drawn && mainDist + 0.0 >= lodDist;
            if (lodWins) {
                nl++;
                if ((comp[i] & 0xFFFFFF) != (lodC[i] & 0xFFFFFF)) ce++;
                double zn = 1.0 - 2.0 * 0.05 / lodDist; // vFar huge: (f + n) / (f - n) -> 1
                float want = (float) Math.min(zn * 0.5 + 0.5, 0.99999994);
                if (Math.abs(mainAfter[i] - want) > Math.max(tol, 1e-6f)) de++;
            } else if (md < 1f) {
                nn++;
                if (comp[i] != mc) ce++;
                if (Math.abs(mainAfter[i] - md) > tol) de++;
            }
        }
        return new int[]{ce, de, nl, nn};
    }

    static float[] mainDepth(Main m) {
        RenderTargetHandle t = core.createTarget("test", "main depth readback", IrohTargets.Format.DEPTH32F, W, H, 0);
        core.runOutsideMainPass(() -> core.mainDepthCopy(t));
        float[] f = floats(t);
        t.close();
        return f;
    }

    static int lodPixels0(int[] composite) {
        int sky = rgba(SKY[0], SKY[1], SKY[2]), n = 0;
        for (int v : composite) if (v != sky) n++;
        return n;
    }

    static int lodPixels(LodRenderer r) {
        int n = 0;
        for (int v : pixels(r.targets()[0])) if ((v >>> 24) != 0) n++;
        return n;
    }

    static int[] pixels(RenderTargetHandle t) {
        ByteBuffer b = core.readback(t).order(ByteOrder.LITTLE_ENDIAN);
        int[] o = new int[W * H];
        for (int i = 0; i < o.length; i++) o[i] = b.getInt(i * 4);
        return o;
    }

    static float[] floats(RenderTargetHandle t) {
        ByteBuffer b = core.readback(t).order(ByteOrder.LITTLE_ENDIAN);
        float[] o = new float[W * H];
        for (int i = 0; i < o.length; i++) o[i] = b.getFloat(i * 4);
        return o;
    }

    static int diff(int[] a, int[] b) {
        int n = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) n++;
        return n;
    }

    static String sha(int[] px) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        ByteBuffer b = ByteBuffer.allocate(px.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : px) b.putInt(v);
        md.update(b.array());
        StringBuilder s = new StringBuilder();
        for (byte x : md.digest()) s.append(String.format("%02x", x));
        return s.toString();
    }

    static void png(String name, int[] px) throws Exception {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                int v = px[(H - 1 - y) * W + x];
                img.setRGB(x, y, (v & 255) << 16 | ((v >> 8) & 255) << 8 | ((v >> 16) & 255));
            }
        ImageIO.write(img, "png", out.resolve(name + ".png").toFile());
    }

    // ------------------------------------------------------------------------------------------------ store copy

    static Path reflinkCopy(String dim) throws Exception {
        Path base = ROOT.getParent().resolve("vl6-tmp");
        Files.createDirectories(base);
        Path dst = Files.createTempDirectory(base, "world-");
        Process p = new ProcessBuilder("cp", "-r", "--reflink=always", ROOT.resolve(dim).toString(), dst.resolve("d").toString())
                .redirectErrorStream(true).start();
        String o = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new java.io.IOException("reflink copy failed: " + o);
        return dst.resolve("d");
    }

    static void delete(Path copy) throws Exception {
        Path top = copy.getParent();
        try (var s = Files.walk(top)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(q);
        }
    }
}
