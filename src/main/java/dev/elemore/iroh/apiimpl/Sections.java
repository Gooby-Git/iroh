package dev.elemore.iroh.apiimpl;

import dev.elemore.iroh.api.FogState;
import dev.elemore.iroh.api.SectionListener;

import java.util.concurrent.CopyOnWriteArrayList;

/** api 4 internals: section built state + listeners, and the terrain fog snapshot. Render thread. */
public final class Sections {
    private static final CopyOnWriteArrayList<SectionListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile FogState fog = new FogState(Float.MAX_VALUE, Float.MAX_VALUE, 0, 0, 0, 0, 0);

    /**
     * Card VL-7: Distant Terrain's hand-off, called DIRECTLY by the section intake (no listener indirection, so no list walk or
     * lambda per section and no one-frame hole: the call runs where the section becomes drawable, before the frame's LOD pass).
     * Set by the LodSession on the render thread, null otherwise. The two call sites that feed {@link #built} / {@link #reset}
     * (TaskDispatcher's upload of a full compile, RenderSection.reset) are the only intake this needs.
     */
    public static volatile dev.elemore.iroh.lod.render.Coverage lodCoverage;

    private Sections() {}

    public static dev.elemore.iroh.api.IrohFrame.Registration add(SectionListener l) {
        if (l == null) throw new IllegalArgumentException("listener");
        LISTENERS.add(l);
        return () -> LISTENERS.remove(l);
    }

    public static boolean any() {
        return lodCoverage != null || !LISTENERS.isEmpty();
    }

    public static void built(int sx, int sy, int sz, boolean empty) {
        dev.elemore.iroh.lod.render.Coverage c = lodCoverage;
        if (c != null) c.section(sx, sy, sz, true, System.currentTimeMillis());
        for (SectionListener l : LISTENERS) {
            try {
                l.sectionBuilt(sx, sy, sz, empty);
            } catch (RuntimeException e) {
                LISTENERS.remove(l);
                net.vulkanmod.Initializer.LOGGER.error("Iroh: section listener {} threw; removed", l.getClass().getName(), e);
            }
        }
    }

    public static void reset(int sx, int sy, int sz) {
        dev.elemore.iroh.lod.render.Coverage c = lodCoverage;
        if (c != null) c.section(sx, sy, sz, false, System.currentTimeMillis());
        for (SectionListener l : LISTENERS) {
            try {
                l.sectionReset(sx, sy, sz);
            } catch (RuntimeException e) {
                LISTENERS.remove(l);
                net.vulkanmod.Initializer.LOGGER.error("Iroh: section listener {} threw; removed", l.getClass().getName(), e);
            }
        }
    }

    public static boolean isBuilt(int sx, int sy, int sz) {
        var wr = net.vulkanmod.render.chunk.WorldRenderer.getInstance();
        if (wr == null || wr.getSectionGrid() == null) return false;
        var s = wr.getSectionGrid().getSectionAtBlockPos(sx << 4, sy << 4, sz << 4);
        if (s == null || s.xOffset != sx << 4 || s.yOffset != sy << 4 || s.zOffset != sz << 4) return false;
        return s.isCompiled();
    }

    /**
     * INT-2 (RQ-INT1-a): the per-frame fog snapshot runs only once a mod has asked for it ({@link #fog}); until then
     * captureFog is one static boolean test (no FogState allocation per frame).
     */
    private static volatile boolean fogWanted;

    /** WorldRenderer.renderSectionLayer (solid): the fog values the terrain shader reads this frame. */
    public static void captureFog() {
        if (!fogWanted)
            return;
        float[] c = com.mojang.blaze3d.systems.RenderSystem.getShaderFogColor();
        fog = new FogState(com.mojang.blaze3d.systems.RenderSystem.getShaderFogStart(), com.mojang.blaze3d.systems.RenderSystem.getShaderFogEnd(),
                com.mojang.blaze3d.systems.RenderSystem.getShaderFogShape().getIndex(), c[0], c[1], c[2], c[3]);
    }

    public static FogState fog() {
        if (!fogWanted) {
            fogWanted = true; // first ask: start capturing (this frame's terrain, or the next, fills it)
            try {
                captureFog(); // render thread (api contract): the fog currently set, so the first answer is not empty
            } catch (Throwable ignored) {
            }
        }
        return fog;
    }

    /** tests: whether the per-frame capture is armed */
    public static boolean fogWanted() {
        return fogWanted;
    }
}
