// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * VL-5 tests: real LOD stores. Source = the VL-2 reflink copies under ~/.cache/iroh-lod-world (owner's test world 5,
 * Vista format, never the live instance). Each test run reads a FRESH reflink copy of one dimension (PackFile opens
 * read-write), deleted afterwards. {@code -Diroh.lod.world=<dir>} points at another copy root.
 */
final class RealStores {
    static final Path ROOT = Path.of(System.getProperty("iroh.lod.world",
            System.getProperty("user.home") + "/.cache/iroh-lod-world/test-w5-vista"));

    private RealStores() {}

    static boolean available(String dim) {
        return Files.isDirectory(ROOT.resolve(dim).resolve("L0"));
    }

    /** A reflink copy of {@code ROOT/dim} in a new temp directory under ~/.cache/iroh-lod-world (same filesystem). */
    static Path copy(String dim) throws IOException, InterruptedException {
        Path base = ROOT.getParent().resolve("vl5-tmp");
        Files.createDirectories(base);
        Path dst = Files.createTempDirectory(base, dim.replace('/', '-') + "-");
        Process p = new ProcessBuilder("cp", "-r", "--reflink=always", ROOT.resolve(dim).toString(), dst.resolve("d").toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IOException("reflink copy failed: " + out);
        return dst.resolve("d");
    }

    static void delete(Path copy) throws IOException {
        if (copy == null) return;
        Path top = copy.getParent();
        try (var s = Files.walk(top)) {
            for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(q);
        }
    }
}
