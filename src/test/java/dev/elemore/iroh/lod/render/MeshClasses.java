// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Vista's MeshClasses (owner code), a TEST reference (oracle) for lodMeshTest.

package dev.elemore.iroh.lod.render;

/** Mesh class of a block id: 0 no faces, 1 opaque cube, 2 see-through solid, 3 translucent fluid (shaders/common.glsl). */
@FunctionalInterface
interface MeshClasses {
    int NONE = 0, OPAQUE = 1, SEE_THROUGH = 2, FLUID = 3;

    int meshClass(int block);

    /** Lowest block id that looks exactly the same; faces of equal canonical ids merge and hide each other. */
    default int canonical(int block) {
        return block;
    }

    /** Whether the block takes a biome tint (so the biome belongs in its merge key). */
    default boolean tinted(int block) {
        return false;
    }
}
