// SPDX-License-Identifier: LGPL-3.0-only

package dev.elemore.iroh.lod.server;

import dev.elemore.iroh.lod.config.LodConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** config/iroh-lod-server.json (VL-3): defaults written on a dedicated server, clamps, landmarks, integrated servers untouched. */
class LodServerConfigTest {
    @TempDir
    Path dir;

    @Test
    void dedicatedWritesDefaultsAndReadsThemBack() throws Exception {
        Path f = dir.resolve("iroh-lod-server.json");
        LodConfig c = new LodConfig();
        LodServerConfig.load(f, true, c);
        assertTrue(Files.isRegularFile(f));
        String json = Files.readString(f);
        assertTrue(json.contains("\"structureRange\": 4096") && json.contains("\"landmarks\": []"), json);
        Files.writeString(f, json.replace("\"structureRange\": 4096", "\"structureRange\": 1234"));
        LodServerConfig.load(f, true, c);
        assertEquals(1234, c.serverStructureRange, "second run reads the file's value back");
    }

    @Test
    void valuesAreClampedAndBadOnesIgnored() throws Exception {
        Path f = dir.resolve("iroh-lod-server.json");
        Files.writeString(f, "{\"enabled\":false,\"structureRange\":99999,\"workerThreads\":50,\"sharePlayerPositions\":\"x\",\"landmarks\":[{\"name\":\"a\",\"x\":1,\"z\":2,\"radius\":5000},{\"name\":\"zero\",\"x\":0,\"z\":0,\"radius\":0},{\"bad\":1}]}");
        LodConfig c = new LodConfig();
        LodServerConfig.load(f, true, c);
        assertFalse(c.enabled);
        assertEquals(LodConfig.STRUCTURE_RANGE_MAX, c.serverStructureRange);
        assertEquals(LodConfig.THREADS_MAX, c.workerThreads);
        assertTrue(c.serverSharePlayerPositions, "an unreadable boolean keeps the default");
        assertEquals(1, LodServerConfig.landmarks().size(), "radius 0 and malformed entries dropped");
        assertEquals(1024, LodServerConfig.landmarks().get(0).radius());
    }

    @Test
    void integratedServerOnlyTakesLandmarks() throws Exception {
        Path f = dir.resolve("iroh-lod-server.json");
        Files.writeString(f, "{\"enabled\":false,\"structureRange\":5,\"landmarks\":[{\"name\":\"spawn\",\"x\":0,\"z\":0,\"radius\":64}]}");
        LodConfig c = new LodConfig();
        c.enabled = true;   // iroh.json owns it in singleplayer (the default is false since VL-6); the file's "enabled":false must not override it
        LodServerConfig.load(f, false, c);
        assertTrue(c.enabled);
        assertEquals(4096, c.serverStructureRange, "iroh.json owns the scalars in singleplayer");
        assertEquals("spawn", LodServerConfig.landmarks().get(0).name());
        assertEquals(1, Landmarks.overworld(1L).size());
        assertEquals("{\"enabled\":false,\"structureRange\":5,\"landmarks\":[{\"name\":\"spawn\",\"x\":0,\"z\":0,\"radius\":64}]}", Files.readString(f), "the file is not rewritten on an integrated server");
    }
}
