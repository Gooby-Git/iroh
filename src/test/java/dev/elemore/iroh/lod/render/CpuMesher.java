// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Vista's CpuMesher (owner code), a TEST reference (oracle) for lodMeshTest.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.data.Cell;
import dev.elemore.iroh.lod.data.Section;

import java.util.Arrays;

/**
 * The reference for the GPU mesher (shaders/mesh.comp): the same face rules and the same greedy merge, slice by slice,
 * keyed on what a face looks like (canonical block id, light in front, biome only for tinted blocks),
 * so the two produce the same set of quads per (direction, opaque/translucent). The GPU writes them in whatever order
 * its invocations finish; compare sorted. Not used for rendering.
 */
final class CpuMesher {
    private static final int OPEN_AIR = Cell.OPEN_AIR;

    private final MeshClasses classes;

    public CpuMesher(MeshClasses classes) {
        this.classes = classes;
    }

    /** Result: quads per direction 0-5 (-X +X -Y +Y -Z +Z) for opaque [0] and translucent [1] faces. */
    public record Mesh(long[][] opaque, long[][] translucent) {
        public int total() {
            int n = 0;
            for (long[] q : opaque) n += q.length;
            for (long[] q : translucent) n += q.length;
            return n;
        }
    }

    /**
     * @param cells the section
     * @param neighbours the six neighbours by direction, {@code null} = missing (open air)
     */
    public Mesh mesh(int[] cells, int[][] neighbours) {
        long[][] opaque = new long[6][], translucent = new long[6][];
        for (int dir = 0; dir < 6; dir++) {
            Builder o = new Builder(), t = new Builder();
            for (int s = 0; s < 32; s++) {
                slice(cells, neighbours, dir, s, 1, o);
                slice(cells, neighbours, dir, s, 2, t);
            }
            opaque[dir] = o.sorted();
            translucent[dir] = t.sorted();
        }
        return new Mesh(opaque, translucent);
    }

    private void slice(int[] cells, int[][] nb, int dir, int s, int kind, Builder out) {
        int[] rows = new int[32];
        int[] keys = new int[1024];
        for (int v = 0; v < 32; v++)
            for (int u = 0; u < 32; u++) {
                long f = face(cells, nb, dir, s, u, v);
                if ((int) (f >>> 32) == kind) {
                    rows[v] |= 1 << u;
                    keys[v << 5 | u] = (int) f;
                }
            }
        for (int v = 0; v < 32; v++) {
            while (rows[v] != 0) {
                int u0 = Integer.numberOfTrailingZeros(rows[v]);
                int key = keys[v << 5 | u0];
                int u1 = u0 + 1;
                while (u1 < 32 && (rows[v] & 1 << u1) != 0 && keys[v << 5 | u1] == key) u1++;
                int w = u1 - u0;
                int m = (w == 32 ? -1 : (1 << w) - 1) << u0;
                int h = 1;
                grow:
                while (v + h < 32 && (rows[v + h] & m) == m) {
                    for (int u = u0; u < u1; u++) if (keys[(v + h) << 5 | u] != key) break grow;
                    h++;
                }
                for (int i = 0; i < h; i++) rows[v + i] &= ~m;
                out.add(Quad.of(u0, v, s, w, h, dir, key));
            }
        }
    }

    /** Face kind (0, 1 opaque, 2 translucent) in the high word, key in the low word. */
    private long face(int[] cells, int[][] nb, int dir, int s, int u, int v) {
        int axis = dir >> 1;
        boolean pos = (dir & 1) == 1;
        int a = cell(cells, nb, axis, s, u, v);
        int ca = classes.meshClass(Cell.block(a));
        if (ca == MeshClasses.NONE) return 0;
        int b = cell(cells, nb, axis, s + (pos ? 1 : -1), u, v);
        int cb = classes.meshClass(Cell.block(b));
        int ka = classes.canonical(Cell.block(a));
        boolean visible = switch (ca) {
            case MeshClasses.OPAQUE -> cb != MeshClasses.OPAQUE;
            case MeshClasses.SEE_THROUGH -> cb == MeshClasses.NONE || cb == MeshClasses.FLUID
                    || cb == MeshClasses.SEE_THROUGH && classes.canonical(Cell.block(b)) != ka;
            default -> cb == MeshClasses.NONE;
        };
        if (!visible) return 0;
        int key = ka | (b >>> 16 & 0xFF) << 16 | (classes.tinted(ka) ? a & 0xFF000000 : 0);
        return (long) (ca == MeshClasses.FLUID ? 2 : 1) << 32 | (key & 0xFFFFFFFFL);
    }

    private static int cell(int[] cells, int[][] nb, int axis, int s, int u, int v) {
        int[] src = cells;
        if (s < 0 || s > 31) {
            src = nb[axis * 2 + (s > 31 ? 1 : 0)];
            if (src == null) return OPEN_AIR;
            s = s < 0 ? 31 : 0;
        }
        return switch (axis) {
            case 0 -> src[Section.index(s, v, u)];
            case 1 -> src[Section.index(u, s, v)];
            default -> src[Section.index(u, v, s)];
        };
    }

    private static final class Builder {
        long[] q = new long[64];
        int n;

        void add(long v) {
            if (n == q.length) q = Arrays.copyOf(q, n * 2);
            q[n++] = v;
        }

        long[] sorted() {
            long[] out = Arrays.copyOf(q, n);
            Arrays.sort(out);
            return out;
        }
    }
}
