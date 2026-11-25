// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Vista's Quad (owner code), a TEST reference (oracle) for lodMeshTest.

package dev.elemore.iroh.lod.render;

/**
 * One merged face as two 32-bit words (DESIGN.md section 7). Low word: u (5 bits), v (5), slice (5), width - 1 (5),
 * height - 1 (5), direction (3). High word: block id (16), light of the cell in front (8: sky | block << 4), biome (8).
 * The vertex shader decodes exactly this; see shaders/lod.vsh.
 */
final class Quad {
    private Quad() {}

    public static long of(int u, int v, int s, int w, int h, int dir, int key) {
        int lo = u | v << 5 | s << 10 | (w - 1) << 15 | (h - 1) << 20 | dir << 25;
        return (lo & 0xFFFFFFFFL) | (long) key << 32;
    }

    public static int u(long q) { return (int) q & 31; }
    public static int v(long q) { return (int) (q >>> 5) & 31; }
    public static int slice(long q) { return (int) (q >>> 10) & 31; }
    public static int width(long q) { return ((int) (q >>> 15) & 31) + 1; }
    public static int height(long q) { return ((int) (q >>> 20) & 31) + 1; }
    public static int dir(long q) { return (int) (q >>> 25) & 7; }
    public static int block(long q) { return (int) (q >>> 32) & 0xFFFF; }
}
