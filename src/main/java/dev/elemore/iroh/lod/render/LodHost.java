// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.api.FrameContext;
import dev.elemore.iroh.api.FrameStage;
import dev.elemore.iroh.api.IrohFrame;
import dev.elemore.iroh.api.RenderPath;
import net.minecraft.client.Minecraft;

import java.util.EnumSet;

/**
 * VL-6: Distant Terrain's two frame hooks and the session lifecycle. Installed only while the feature is active
 * ({@code LodFeature}); off = no hook at all. BEFORE_MAIN_PASS opens a {@link LodSession} for the current level (inside
 * the frame, as render targets need), closes it on a level change, a disconnect or when Iroh freed its GPU objects (world
 * unload), and runs the session's upload / mesh half; AFTER_OPAQUE_TERRAIN draws and composites. Raster path only (shader
 * packs: VL-9; ray tracing: LODs stay raster behind the RT image, VL-14). Any exception switches the renderer off for
 * the game session with ONE log line (stack with {@code -Diroh.lod.trace=true}); the data side keeps running.
 */
public final class LodHost {
    static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("Iroh");
    static final boolean TRACE = Boolean.getBoolean("iroh.lod.trace");
    private static final long RETRY_MS = 1000;

    private static IrohFrame.Registration before, after;
    private static LodSession session;
    private static String failure;
    private static long nextTry;
    private static boolean reloadListener;

    private LodHost() {}

    /** Render thread / init: registers the hooks (idempotent). */
    public static synchronized void install() {
        if (before != null) return;
        EnumSet<RenderPath> raster = EnumSet.of(RenderPath.RASTER);
        before = IrohFrame.addHook(FrameStage.BEFORE_MAIN_PASS, 0, raster, LodHost::beforeMainPass);
        after = IrohFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 0, raster, LodHost::afterOpaque);
        if (!reloadListener) {
            reloadListener = true;
            try {
                ReloadHook.register();
            } catch (Throwable t) { // no Fabric resource loader: materials are rebuilt at the next level instead
                LOG.debug("Distant Terrain: no resource reload hook ({})", t.toString());
            }
        }
    }

    /** The feature was switched off: hooks removed, the session closed. Render thread. */
    public static synchronized void uninstall() {
        if (before != null) before.close();
        if (after != null) after.close();
        before = after = null;
        closeSession();
    }

    /** One line for debug output: the session's state. */
    public static String status() {
        LodSession s = session;
        if (failure != null) return "off for this session: " + failure;
        return s == null ? "no session" : s.stats();
    }

    public static LodSession session() {
        return session;
    }

    static void reloadMaterials() {
        LodSession s = session;
        if (s != null) s.reloadMaterials();
    }

    private static void closeSession() {
        LodSession s = session;
        session = null;
        if (s == null) return;
        try {
            s.close();
        } catch (RuntimeException e) {
            LOG.warn("Distant Terrain: closing the renderer: {}", e.toString());
        }
    }

    private static void fail(String where, Throwable t) {
        failure = where + ": " + t;
        LOG.error("Distant Terrain: renderer off for this session after an error at {}: {} (data side keeps running)", where, t.toString());
        if (TRACE) LOG.error("Distant Terrain: stack", t);
        closeSession();
    }

    private static void beforeMainPass(FrameContext ctx) {
        if (failure != null) return;
        Minecraft mc = Minecraft.getInstance();
        LodSession s = session;
        if (s != null && (mc.level != s.level || !s.alive())) {
            if (!s.alive()) LOG.info("Distant Terrain: Iroh released the renderer's GPU objects (world unload); renderer closed");
            closeSession();
            s = null;
        }
        if (mc.level == null) return;
        long now = System.currentTimeMillis();
        if (s == null) {
            if (now < nextTry) return;
            nextTry = now + RETRY_MS;
            try {
                s = session = LodSession.open(mc.level);
            } catch (Throwable t) {
                fail("start", t);
                return;
            }
            if (s == null) return;
        }
        try {
            s.beforeMainPass(now);
        } catch (Throwable t) {
            fail("BEFORE_MAIN_PASS", t);
        }
    }

    private static void afterOpaque(FrameContext ctx) {
        LodSession s = session;
        if (s == null || failure != null || !ctx.inWorld() || ctx.isShadowPass()) return;
        if (Minecraft.getInstance().level != s.level) return;
        try {
            s.afterOpaque(ctx, System.currentTimeMillis());
        } catch (Throwable t) {
            fail("AFTER_OPAQUE_TERRAIN", t);
        }
    }

    /** Fabric's client resource reload: every material entry is rebuilt (atlas coordinates move). */
    static final class ReloadHook {
        static void register() {
            net.fabricmc.fabric.api.resource.ResourceManagerHelper.get(net.minecraft.server.packs.PackType.CLIENT_RESOURCES)
                    .registerReloadListener(new net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener() {
                        @Override
                        public net.minecraft.resources.ResourceLocation getFabricId() {
                            return net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("iroh", "lod_materials");
                        }

                        @Override
                        public void onResourceManagerReload(net.minecraft.server.packs.resources.ResourceManager manager) {
                            Minecraft.getInstance().execute(LodHost::reloadMaterials);
                        }
                    });
        }
    }
}
