// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
package dev.elemore.iroh.shaderpack.runtime;

import java.util.List;
import java.util.Map;

/**
 * VL-9: Iroh's LODs as a shader pack's LOD programs draw them (the {@code dh_*} set packs written for Distant Horizons
 * under Iris use, or Navidson's {@code vista_*} contract). The LOD renderer culls as without a pack (its own Hi-Z) and
 * hands the pack executor its finished draw lists and buffers; the executor draws them with the pack's programs into the
 * pack's gbuffers and the LOD depth ({@code dhDepthTex0} / {@code vistaDepthTex0}). Every buffer here is the LOD
 * renderer's: it orders its writes before the pack's reads and keeps them alive while frames in flight read them. In
 * game that ordering comes from the LOD renderer's own draws of the same lists earlier in the frame (GpuCore's barrier
 * before them covers DRAW_INDIRECT / VERTEX_INPUT / VERTEX / FRAGMENT reads, so later pack draws at those stages too; the
 * next frame's cull writes wait on the same read stages): keep those draws, or add an explicit barrier, if they go.
 * <p>
 * Frame values (the {@code dh*} / {@code vista*} uniforms and the pull's {@code iroh_Lod*}) are NOT carried here: the
 * frame inputs put them into {@link PackFrameInputs#uniforms()} with {@link #frameUniforms} (deferred and composite
 * passes read them too).
 */
public interface PackLod {

    /** set 1 storage buffers by binding ({@code LodPull} SECTIONS..FADE): VkBuffer handles */
    Map<Integer, Long> buffers();

    /** uint32 index buffer: 6 indices per quad, {@code 4q + (0 1 2 2 3 0)} */
    long indexBuffer();

    /**
     * One indirect list of 20-byte VkDrawIndexedIndirectCommand (firstInstance = section slot, read by the vertex stage as
     * gl_InstanceIndex / gl_BaseInstance). {@code countBuffer} 0 = exactly {@code maxDraws} commands (zero-tailed on
     * devices without drawIndirectCount). {@code early}: a list whose sections need no fragment discard (Navidson's
     * {@code vista_terrain_early} draws it when the pack has one).
     */
    record DrawList(long buffer, long offset, long countBuffer, long countOffset, int maxDraws, int stride, boolean early) {}

    /** opaque lists in draw order (nearest region first) */
    List<DrawList> opaque();

    /** water, sorted back to front */
    List<DrawList> water();

    /** casters for {@code dh_shadow}; empty = LODs cast no shadow this frame */
    default List<DrawList> shadow() {
        return List.of();
    }

    /**
     * In game: Iroh's LOD renderer while a session runs (set and cleared by lod.render.LodHost on the render thread). The
     * pack inputs ask it each frame; null = no LODs.
     */
    interface Source {
        /** this frame's lists (after the LOD cull ran this frame), null = none this frame */
        PackLod current();

        /** this frame's LOD values for {@link #frameUniforms}: camera, the pack's projections and real near / far */
        Frame frame(double[] camera, double[] projection, double[] previousProjection, double realNear, double realFar);

        /**
         * IRIS-3 (RQ-LODGAPS-a): the per-column fallback (LodColumns) is on: a pack's level choice may hand a column to
         * another level. UNVERIFIED nuance: the renderer also turns it off while zoomed; packs follow the start-up switch.
         */
        default boolean fallback() {
            return dev.elemore.iroh.lod.render.LodRenderer.FALLBACK;
        }
    }

    final class Hub {
        public static volatile Source source;

        private Hub() {}
    }

    /** The values one frame needs ({@link #frameUniforms}). */
    record Frame(double camX, double camY, double camZ, int minY, double near, double far, int renderDistance, double[] projection,
                 double[] previousProjection, float[] levelStart, float[] levelEnd, int levelCount, float band, int loadedRadius,
                 int camChunkX, int camChunkZ, float realRadius, int fadeNow, float fadeMs, double realNear, double realFar) {}

    /**
     * The frame's LOD uniforms into {@code out}: Distant Horizons-style ({@code dhNearPlane}, {@code dhFarPlane},
     * {@code dhRenderDistance}, {@code dhProjection}, {@code dhProjectionInverse}, {@code dhPreviousProjection}), the
     * Vista contract's 21 names (Navidson) and the pull's camera ({@code iroh_LodCamBlock}, {@code iroh_LodCamFrac},
     * {@code iroh_LodMinY}). The LOD projections are the game's with the LOD near / far planes (ordinary GL depth).
     */
    static void frameUniforms(Map<String, double[]> out, Frame f) {
        double[] p = withPlanes(f.projection(), f.near(), f.far());
        double[] pp = withPlanes(f.previousProjection() != null ? f.previousProjection() : f.projection(), f.near(), f.far());
        double[] pi = Mat.invert(p);
        out.put("dhNearPlane", new double[]{f.near()});
        out.put("dhFarPlane", new double[]{f.far()});
        out.put("dhRenderDistance", new double[]{f.renderDistance()});
        out.put("dhProjection", p);
        out.put("dhProjectionInverse", pi);
        out.put("dhPreviousProjection", pp);
        out.put("vistaNearPlane", new double[]{f.near()});
        out.put("vistaFarPlane", new double[]{f.far()});
        out.put("vistaRenderDistance", new double[]{f.renderDistance()});
        out.put("vistaProjection", p);
        out.put("vistaProjectionInverse", pi);
        out.put("vistaPreviousProjection", pp);
        int bx = (int) Math.floor(f.camX()), by = (int) Math.floor(f.camY()), bz = (int) Math.floor(f.camZ());
        double[] block = {bx, by, bz}, frac = {f.camX() - bx, f.camY() - by, f.camZ() - bz};
        out.put("vistaCamBlock", block);
        out.put("vistaCamFrac", frac);
        out.put("vistaMinY", new double[]{f.minY()});
        out.put("iroh_LodCamBlock", block);
        out.put("iroh_LodCamFrac", frac);
        out.put("iroh_LodMinY", new double[]{f.minY()});
        double[] ls = new double[5], le = new double[5];
        for (int i = 0; i < 5; i++) {
            ls[i] = f.levelStart() != null && i < f.levelStart().length ? f.levelStart()[i] : 0;
            le[i] = f.levelEnd() != null && i < f.levelEnd().length ? f.levelEnd()[i] : 0;
        }
        out.put("vistaLevelStart", ls);
        out.put("vistaLevelEnd", le);
        out.put("vistaLevelCount", new double[]{f.levelCount()});
        out.put("vistaBand", new double[]{f.band()});
        out.put(dev.elemore.iroh.shaderpack.LodPull.LEVEL_END, le); // IRIS-3: dh_* fragment level choice (LodPull.applyFragment)
        out.put(dev.elemore.iroh.shaderpack.LodPull.LEVEL_COUNT, new double[]{f.levelCount()});
        out.put(dev.elemore.iroh.shaderpack.LodPull.BAND, new double[]{f.band()});
        out.put("vistaLoadedRadius", new double[]{f.loadedRadius()});
        out.put("vistaCamChunk", new double[]{f.camChunkX(), f.camChunkZ()});
        out.put("vistaRealRadius", new double[]{f.realRadius()});
        out.put("vistaFadeNow", new double[]{f.fadeNow() & 0xFFFF});
        out.put("vistaFadeMs", new double[]{f.fadeMs()});
        out.put("vistaRealDepthOn", new double[]{1});
        out.put("vistaRealNearFar", new double[]{f.realNear(), f.realFar()});
        out.put("vistaLodNearFar", new double[]{f.near(), f.far()});
    }

    /** a GL perspective projection (column-major) with other near / far planes; x, y and any jitter terms kept */
    static double[] withPlanes(double[] proj, double near, double far) {
        double[] p = proj.clone();
        p[10] = -(far + near) / (far - near);
        p[14] = -2 * far * near / (far - near);
        return p;
    }

    /** near / far planes of a GL perspective projection (column-major) */
    static double[] planes(double[] proj) {
        double a = proj[10], b = proj[14];
        return new double[]{b / (a - 1), b / (a + 1)};
    }
}
