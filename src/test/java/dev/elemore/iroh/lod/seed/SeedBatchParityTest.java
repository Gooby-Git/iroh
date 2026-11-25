// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.seed;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The seed search through Iroh's ported {@link Terrain} (Java path, calling Minecraft's own noise classes) regenerates the
 * recorded Vista seed batch v3 (seed 12345, the two gpuLod poses) identical: every column's ground and fluid tops and every
 * packed section byte, so the same section hashes. The reference is Vista's cached
 * {@code seed-12345-4096-1024-192-62-250244353-v3.vbatch.gz} (read only): {@code -Diroh.lod.vistaBatch=<file>} or, by default,
 * {@code ~/Projects/vista/build/vista-batch/}. Skipped where that file is not.
 */
class SeedBatchParityTest {
    static final SeedBatch.Pose[] POSES = {
            new SeedBatch.Pose("P1", 8, 8, 20f, -9f, 28),
            new SeedBatch.Pose("P2", 900, -700, 205f, -6f, 40)};

    private static String sha(Map<?, byte[]> sections) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (var e : sections.entrySet()) {
            md.update(e.getKey().toString().getBytes());
            md.update(e.getValue());
        }
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    @Test
    void batchV3MatchesVista() throws Exception {
        Path ref = Path.of(System.getProperty("iroh.lod.vistaBatch", System.getProperty("user.home")
                + "/Projects/vista/build/vista-batch/seed-12345-4096-1024-192-62-250244353-v3.vbatch.gz"));
        assumeTrue(Files.isRegularFile(ref), "Vista's recorded batch not on this machine: " + ref);
        SeedBatch recorded = SeedBatch.read(ref);
        // detail 1024, render distance 192, blend 32, wedge 62: the gpuLod check's settings
        SeedBatch made = SeedBatch.make(12345L, POSES, 4096, 1024, 192, 32, 62);
        assertEquals(recorded.minY, made.minY);
        assertEquals(recorded.columns.size(), made.columns.size(), "same columns searched");
        for (var e : recorded.columns.entrySet()) {
            SeedBatch.Column a = e.getValue(), b = made.columns.get(e.getKey());
            assertNotNull(b, "column " + a.level() + " " + a.sx() + "," + a.sz());
            assertArrayEquals(a.top(), b.top(), "ground tops L" + a.level() + " " + a.sx() + "," + a.sz());
            assertArrayEquals(a.water(), b.water(), "fluid tops L" + a.level() + " " + a.sx() + "," + a.sz());
        }
        assertEquals(recorded.sections.size(), made.sections.size(), "same sections");
        for (var e : recorded.sections.entrySet())
            assertArrayEquals(e.getValue(), made.sections.get(e.getKey()), "section " + e.getKey());
        assertEquals(sha(recorded.sections), sha(made.sections));
        System.out.println("[seedbatch] v3 regenerated identical: " + made.columns.size() + " columns, " + made.sections.size()
                + " sections, sha256 " + sha(made.sections).substring(0, 16));
    }
}
