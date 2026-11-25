// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's FarPlayers / Pins / VistaClient.farNames (owner code), relicensed
// into Iroh (card VL-8).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.client.LodPins;
import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.net.LodPackets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.PlayerInfo;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.UUID;

/**
 * Client half of far players and landmarks (card VL-8): the S2C receivers, the game side of {@link FarFigures}, and the
 * name tags over far figures. Client-only; {@link LodHost#install} registers it once, inside a try (no Fabric client
 * networking = no figures, nothing else changes).
 * <p>Name tags are drawn by the HUD from the last frame's view and projection (a figure is a speck: a world-space text
 * quad would be too small to read), only within {@code lod.nameTagDistance}.</p>
 */
public final class LodClientNet {
    /** The one set of figures this client knows (positions come from the server, the renderer reads them). */
    public static final FarFigures FIGURES = new FarFigures(new FarFigures.World() {
        @Override
        public boolean tracked(UUID id) {
            var level = Minecraft.getInstance().level;
            return level != null && level.getPlayerByUUID(id) != null;
        }

        @Override
        public int[] colours(UUID id) {
            return SkinColours.of(id);
        }

        @Override
        public String name(UUID id) {
            var conn = Minecraft.getInstance().getConnection();
            PlayerInfo info = conn == null ? null : conn.getPlayerInfo(id);
            return info == null ? null : info.getProfile().getName();
        }
    });

    private static boolean registered;
    private static volatile Matrix4f viewProj;
    private static volatile double camX, camY, camZ;

    private LodClientNet() {}

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(LodPackets.FarPlayers.TYPE,
                (p, ctx) -> FIGURES.accept(p.players()));
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(LodPackets.Landmarks.TYPE,
                (p, ctx) -> LodPins.setRemote(p.landmarks()));
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> {
            FIGURES.clear();
            LodPins.clearRemote();
            viewProj = null;
        });
        net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback.EVENT.register((g, tick) -> nameTags(g));
    }

    /** The session, once a frame: what the tags project with (the unjittered view-projection and the camera). */
    static void aim(Matrix4f vp, double x, double y, double z) {
        viewProj = vp;
        camX = x;
        camY = y;
        camZ = z;
    }

    static void nameTags(GuiGraphics g) {
        Matrix4f vp = viewProj;
        int tag = LodConfig.INSTANCE.nameTagDistance;
        var figs = FIGURES.visible();
        if (vp == null || tag <= 0 || figs.isEmpty() || !LodConfig.INSTANCE.farPlayers) return;
        Minecraft mc = Minecraft.getInstance();
        int w = mc.getWindow().getGuiScaledWidth(), h = mc.getWindow().getGuiScaledHeight();
        for (FarFigures.Visible v : figs) {
            double dx = v.x() - camX, dy = v.y() + 2.05 * v.scale() - camY, dz = v.z() - camZ;
            if (dx * dx + dy * dy + dz * dz > (double) tag * tag) continue;
            String name = FIGURES.worldName(v.id());
            if (name == null) continue;
            Vector4f c = vp.transform(new Vector4f((float) dx, (float) dy, (float) dz, 1f));
            if (c.w <= 0.05f) continue; // behind the camera
            float sx = (c.x / c.w * 0.5f + 0.5f) * w, sy = (0.5f - c.y / c.w * 0.5f) * h;
            if (sx < -64 || sx > w + 64 || sy < -16 || sy > h + 16) continue;
            int tw = mc.font.width(name);
            g.fill((int) sx - tw / 2 - 2, (int) sy - 2, (int) sx + tw / 2 + 2, (int) sy + 9, 0x60000000);
            g.drawString(mc.font, name, (int) sx - tw / 2, (int) sy, 0xFFFFFFFF, false);
        }
    }
}
