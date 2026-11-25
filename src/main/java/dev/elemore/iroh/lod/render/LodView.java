// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's LodView (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.Levels;
import org.joml.Matrix4f;

/**
 * One frame's view for the LOD renderer, without Minecraft or graphics types: camera position, the frame's projection
 * (Iroh's FrameContext projection: jittered when the upscaler jitters, so far terrain gets the same sub-pixel offsets as
 * near terrain) and camera-relative view rotation, the level windows, the fog the game uses this frame
 * (IrohApi.fogState()), the real render distance, and look options. {@code occlusion = false} draws without the Hi-Z test;
 * {@code prefill = false} skips the depth prefill (an equivalence check: it must not change the image).
 */
public record LodView(double camX, double camY, double camZ, Matrix4f projection, Matrix4f view, Levels levels,
                      float fogStart, float fogEnd, int fogShape, float[] fogColor, int renderDistanceBlocks, float timeSeconds,
                      boolean occlusion, boolean prefill, float brightness, float saturation, boolean nightLights, boolean motion) {
}
