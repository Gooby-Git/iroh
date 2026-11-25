// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's GpuMeshCheck (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;


import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.PackedSection;
import dev.elemore.iroh.lod.data.Section;


import dev.elemore.iroh.api.ComputePipelineHandle;
import dev.elemore.iroh.api.GpuBuffer;
import dev.elemore.iroh.api.IrohBuffers;
import dev.elemore.iroh.api.IrohCompute;
import dev.elemore.iroh.gpu.GpuCore;
import dev.elemore.iroh.gpu.HeadlessGpuDevice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/**
 * Iroh port M2, offline half: Vista's GPU mesher ({@code mesh.comp}, generated for Vulkan by {@link VkShaderSource})
 * run through Iroh's api 4 on lavapipe (Iroh's HeadlessGpuDevice: CPU Vulkan only, 1 GiB cap) against
 * {@link CpuMesher} on the same sections. Compared per section, direction and kind as SORTED quad lists: the quads
 * must be bit-identical; only their order differs (the shader appends with shared-memory atomics across the 32 slice
 * invocations, so the order is not deterministic; CpuMesher returns sorted lists). {@code ./gradlew gpuMeshTest
 * [-PirohClasses=dir]}; last line "# gpumesh PASS n/n".
 */
public final class LodMeshCheck {
    static int pass, fail, vkErrors;
    static final int SECTION_WORDS = 24, SCRATCH_QUADS = 16384;
    static final int NO_SLOT = -1;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    // block ids: 0 air, 1 stone, 2 dirt (opaque), 3 oak leaves (see-through, tinted), 7 another oak-leaf state (canonical 3),
    // 4 birch leaves (see-through), 5 water (fluid, tinted), 6 flower (no faces)
    static final MeshClasses CLASSES = new MeshClasses() {
        public int meshClass(int b) {
            return switch (b == 7 ? 3 : b) {
                case 1, 2 -> OPAQUE;
                case 3, 4 -> SEE_THROUGH;
                case 5 -> FLUID;
                default -> NONE;
            };
        }
        public int canonical(int b) { return b == 7 ? 3 : b; }
        public boolean tinted(int b) { return b == 3 || b == 5; }
    };

    static int[] randomSection(Random r, int style) {
        int[] c = new int[Section.VOLUME];
        for (int y = 0; y < 32; y++)
            for (int z = 0; z < 32; z++)
                for (int x = 0; x < 32; x++) {
                    int block;
                    int p = r.nextInt(100);
                    if (style == 0) block = y < 12 + (x + z) % 5 ? (p < 70 ? 1 : 2) : y < 16 ? (p < 50 ? 5 : 0) : p < 4 ? (p < 2 ? 3 : 7) : p < 6 ? 6 : 0;
                    else if (style == 1) block = p < 40 ? 0 : p < 60 ? 1 : p < 70 ? 3 : p < 78 ? 7 : p < 85 ? 4 : p < 93 ? 5 : 6;
                    else block = p < 97 ? 1 : 0;
                    int sky = r.nextInt(16), bl = r.nextInt(3), biome = r.nextInt(4);
                    c[Section.index(x, y, z)] = Cell.of(block, sky, bl, biome);
                }
        return c;
    }

    public static void main(String[] args) throws Exception {
        if (HeadlessGpuDevice.VALIDATION) System.out.println("     validation layer on");
        Random r = new Random(11);
        int n = 9; // a 3x1x3 neighbourhood: the centre row has all neighbours, the edges some missing
        int[][] sections = new int[n][];
        for (int i = 0; i < n; i++) sections[i] = randomSection(r, i % 3);
        sections[4] = Section.filled(Cell.of(1, 0, 0, 0)); // fully solid
        int[] slotOfXZ = new int[9];
        for (int i = 0; i < 9; i++) slotOfXZ[i] = i; // slot = x + 3 * z
        // neighbours per slot: -X +X -Y +Y -Z +Z
        int[][] nb = new int[n][6];
        for (int i = 0; i < n; i++) {
            int x = i % 3, z = i / 3;
            nb[i][0] = x > 0 ? i - 1 : NO_SLOT;
            nb[i][1] = x < 2 ? i + 1 : NO_SLOT;
            nb[i][2] = NO_SLOT;
            nb[i][3] = NO_SLOT;
            nb[i][4] = z > 0 ? i - 3 : NO_SLOT;
            nb[i][5] = z < 2 ? i + 3 : NO_SLOT;
        }

        // ---- buffers in mesh.comp's layout (shaders/common.glsl). VL-6: the voxel heap is chunked; section i lives in chunk
        // i % 3 (chunks 0, 1, 2 of the 8 bindings; the rest bound to a stand-in), its address = chunk << 29 | word
        int chunksUsed = 3;
        ByteBuffer[] vox = new ByteBuffer[chunksUsed];
        for (int c = 0; c < chunksUsed; c++) vox[c] = ByteBuffer.allocateDirect(2 * 1024 * 1024).order(ByteOrder.LITTLE_ENDIAN);
        int[] voxOffset = new int[n];
        for (int i = 0; i < n; i++) {
            ByteBuffer v = vox[i % chunksUsed];
            voxOffset[i] = (i % chunksUsed) << LodRenderer.CHUNK_SHIFT | v.position() / 4;
            v.put(PackedSection.encode(sections[i]));
            while (v.position() % 4 != 0) v.put((byte) 0);
        }
        for (ByteBuffer v : vox) v.flip();
        ByteBuffer sec = ByteBuffer.allocateDirect(n * SECTION_WORDS * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            int b = i * SECTION_WORDS * 4;
            sec.putInt(b + 4 * 4, voxOffset[i]);
            for (int d = 0; d < 6; d++) sec.putInt(b + (6 + d) * 4, nb[i][d]);
        }
        ByteBuffer jobs = ByteBuffer.allocateDirect(4 + n * 4).order(ByteOrder.LITTLE_ENDIAN);
        jobs.putInt(n);
        for (int i = 0; i < n; i++) jobs.putInt(i);
        jobs.flip();
        ByteBuffer mats = ByteBuffer.allocateDirect(8 * 16).order(ByteOrder.LITTLE_ENDIAN);
        for (int b = 0; b < 8; b++) {
            int tint = CLASSES.tinted(CLASSES.canonical(b)) ? (b == 5 ? 3 : 2) << 2 : 0;
            mats.putInt(0).putInt(0).putInt(0).putInt(CLASSES.meshClass(b) | tint | CLASSES.canonical(b) << 16);
        }
        mats.flip();

        HeadlessGpuDevice dev = new HeadlessGpuDevice(1L << 30, false);
        GpuCore core = GpuCore.install(dev);
        try {
            String owner = "iroh-lod";
            GpuBuffer[] bVox = new GpuBuffer[LodPrograms.VOXEL_CHUNKS];
            for (int c = 0; c < bVox.length; c++) {
                bVox[c] = IrohBuffers.create(owner, "voxel chunk " + c, c < chunksUsed ? vox[c].capacity() : 16, IrohBuffers.STORAGE);
                IrohBuffers.upload(bVox[c], 0, c < chunksUsed ? vox[c] : ByteBuffer.allocateDirect(16));
            }
            GpuBuffer bSec = IrohBuffers.create(owner, "sections", sec.capacity(), IrohBuffers.STORAGE);
            GpuBuffer bJobs = IrohBuffers.create(owner, "jobs", jobs.capacity(), IrohBuffers.STORAGE);
            GpuBuffer bScratch = IrohBuffers.create(owner, "scratch", (long) n * 6 * SCRATCH_QUADS * 8, IrohBuffers.STORAGE);
            GpuBuffer bCounts = IrohBuffers.create(owner, "counts", n * 6 * 4 * 4, IrohBuffers.STORAGE);
            GpuBuffer bMats = IrohBuffers.create(owner, "materials", mats.capacity(), IrohBuffers.STORAGE);
            IrohBuffers.upload(bSec, 0, sec);
            IrohBuffers.upload(bJobs, 0, jobs);
            IrohBuffers.upload(bCounts, 0, ByteBuffer.allocateDirect(n * 6 * 16));
            IrohBuffers.upload(bMats, 0, mats);
            LodShaderSource.Program prog = LodShaderSource.meshProgram();
            ComputePipelineHandle mesh = IrohCompute.pipeline(owner, "mesh", prog.stages[0], prog.storage, 0);
            check("mesh.comp compiles for Vulkan (GLSL 450, " + prog.storage + " storage buffers, " + LodPrograms.VOXEL_CHUNKS
                    + " voxel chunks) through Iroh's gpu layer", mesh != null);
            IrohCompute.Binding[] mb = new IrohCompute.Binding[prog.storage];
            mb[0] = IrohCompute.Binding.read(bVox[0]);
            mb[1] = IrohCompute.Binding.readWrite(bSec);
            mb[2] = IrohCompute.Binding.read(bJobs);
            mb[3] = IrohCompute.Binding.write(bScratch);
            mb[4] = IrohCompute.Binding.readWrite(bCounts);
            mb[5] = IrohCompute.Binding.read(bMats);
            for (int c = 1; c < LodPrograms.VOXEL_CHUNKS; c++) mb[5 + c] = IrohCompute.Binding.read(bVox[c]);
            IrohCompute.dispatch(mesh, mb, null, n * 6, 1, 1);
            ByteBuffer counts = dev.readBuffer(core.nativeBuffer(bCounts), 0, n * 6 * 16);
            ByteBuffer scratch = dev.readBuffer(core.nativeBuffer(bScratch), 0, n * 6 * SCRATCH_QUADS * 8);

            CpuMesher cpu = new CpuMesher(CLASSES);
            int sectionsOk = 0, quadsTotal = 0;
            String firstBad = null;
            for (int i = 0; i < n; i++) {
                int[][] nbCells = new int[6][];
                for (int d = 0; d < 6; d++) nbCells[d] = nb[i][d] == NO_SLOT ? null : sections[nb[i][d]];
                CpuMesher.Mesh m = cpu.mesh(sections[i], nbCells);
                boolean same = true;
                for (int d = 0; d < 6 && same; d++) {
                    int g = i * 6 + d;
                    int cO = counts.getInt(g * 16), cT = counts.getInt(g * 16 + 4);
                    long region = (long) g * SCRATCH_QUADS;
                    long[] o = new long[cO], t = new long[cT];
                    for (int k = 0; k < cO; k++) o[k] = quad(scratch, region + k);
                    for (int k = 0; k < cT; k++) t[k] = quad(scratch, region + SCRATCH_QUADS - 1 - k);
                    Arrays.sort(o);
                    Arrays.sort(t);
                    quadsTotal += cO + cT;
                    if (!Arrays.equals(o, m.opaque()[d]) || !Arrays.equals(t, m.translucent()[d])) {
                        same = false;
                        if (firstBad == null) firstBad = "section " + i + " dir " + d + ": gpu " + cO + "/" + cT + " cpu " + m.opaque()[d].length + "/" + m.translucent()[d].length;
                    }
                }
                if (same) sectionsOk++;
            }
            check("GPU mesh == CpuMesher (sorted quad lists, bit-exact): " + sectionsOk + "/" + n + " sections, " + quadsTotal + " quads"
                    + (firstBad == null ? "" : "; first mismatch " + firstBad), sectionsOk == n && quadsTotal > 0);
            int freed = core.freeOwner(owner);
            dev.flush();
            check("owner freed (" + freed + " objects), device memory back to " + dev.allocatedBytes() + " bytes", dev.allocatedBytes() == 0);
        } finally {
            GpuCore.uninstall();
            vkErrors += dev.validationErrors.size();
            dev.close();
        }
        check("validation layer " + (HeadlessGpuDevice.VALIDATION ? "on" : "OFF") + ": " + vkErrors + " errors", HeadlessGpuDevice.VALIDATION && vkErrors == 0);
        System.out.println("# lodmesh " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }

    static long quad(ByteBuffer b, long index) {
        int off = (int) (index * 8);
        return (b.getInt(off) & 0xFFFFFFFFL) | (long) b.getInt(off + 4) << 32;
    }
}
