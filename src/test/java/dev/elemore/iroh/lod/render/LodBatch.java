// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Reader of Vista's recorded seed batch (owner code: com.vista.seed.SeedBatch, read part).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.data.SectionKey;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * VL-6 tests: Vista's recorded seed batch (v3: seed 12345, two poses, a 4096 window, full detail 1024, render distance 192),
 * the input of Vista's gpuLodTest / gpuLodFrameTest goldens, READ ONLY from where Vista wrote it
 * ({@code ~/Projects/vista/build/vista-batch}, {@code -Diroh.lod.batch=<file>}). Making a batch needs VL-4's seed search
 * (not on this branch); reading it needs nothing but the data model. Columns: ground / fluid tops per level column.
 */
final class LodBatch {
    static final int VERSION = 3;
    static final int AIR = 0, STONE = 1, DIRT = 2, GRASS = 3, SAND = 4, WATER = 5, SNOW = 6;
    static final Path DEFAULT = Path.of(System.getProperty("user.home"),
            "Projects/vista/build/vista-batch/seed-12345-4096-1024-192-62-250244353-v3.vbatch.gz");

    record Column(int level, int sx, int sz, int[] top, int[] water) {}

    /** A camera pose: horizontal position, yaw/pitch in degrees (yaw 0 = +Z, 90 = -X), height above the ground. */
    record Pose(String name, double x, double z, float yaw, float pitch, double above) {}

    final long seed;
    final int minY;
    final Map<Long, Column> columns;
    final LinkedHashMap<SectionKey, byte[]> sections;

    private LodBatch(long seed, int minY, Map<Long, Column> columns, LinkedHashMap<SectionKey, byte[]> sections) {
        this.seed = seed;
        this.minY = minY;
        this.columns = columns;
        this.sections = sections;
    }

    static Path file() {
        return Path.of(System.getProperty("iroh.lod.batch", DEFAULT.toString()));
    }

    static boolean available() {
        return Files.isRegularFile(file());
    }

    static long colKey(int level, int sx, int sz) {
        return ((long) level << 56) ^ ((long) (sx & 0xFFFFFFF) << 28) ^ (sz & 0xFFFFFFF);
    }

    Column column(int level, int sx, int sz) {
        return columns.get(colKey(level, sx, sz));
    }

    int top(int level, double x, double z) {
        int span = 32 << level, s = 1 << level;
        int sx = Math.floorDiv((int) Math.floor(x), span), sz = Math.floorDiv((int) Math.floor(z), span);
        Column c = column(level, sx, sz);
        if (c == null) return Integer.MIN_VALUE;
        int cx = Math.floorMod((int) Math.floor(x), span) / s, cz = Math.floorMod((int) Math.floor(z), span) / s;
        return c.top[cz * 32 + cx];
    }

    int water(int level, double x, double z) {
        int span = 32 << level, s = 1 << level;
        Column c = column(level, Math.floorDiv((int) Math.floor(x), span), Math.floorDiv((int) Math.floor(z), span));
        if (c == null) return Integer.MIN_VALUE;
        return c.water[(Math.floorMod((int) Math.floor(z), span) / s) * 32 + Math.floorMod((int) Math.floor(x), span) / s];
    }

    /** Top of the solid cells of a level-L column at (x, z): the ground top rounded up to the cell grid. */
    int cellTop(int level, double x, double z) {
        int t = top(level, x, z);
        if (t == Integer.MIN_VALUE) return t;
        int s = 1 << level;
        return minY + Math.floorDiv(t - minY + s - 1, s) * s;
    }

    static LodBatch read(Path f) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f))))) {
            if (in.readInt() != 0x56535442 || in.readInt() != VERSION) throw new IOException("not a v" + VERSION + " batch: " + f);
            long seed = in.readLong();
            int minY = in.readInt();
            int nc = in.readInt();
            Map<Long, Column> cols = new HashMap<>();
            for (int i = 0; i < nc; i++) {
                int l = in.readInt(), x = in.readInt(), z = in.readInt();
                int[] t = new int[1024], w = new int[1024];
                for (int k = 0; k < 1024; k++) t[k] = in.readInt();
                for (int k = 0; k < 1024; k++) w[k] = in.readInt();
                cols.put(colKey(l, x, z), new Column(l, x, z, t, w));
            }
            int ns = in.readInt();
            LinkedHashMap<SectionKey, byte[]> secs = new LinkedHashMap<>();
            for (int i = 0; i < ns; i++) {
                SectionKey k = new SectionKey(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                secs.put(k, b);
            }
            return new LodBatch(seed, minY, cols, secs);
        }
    }
}
