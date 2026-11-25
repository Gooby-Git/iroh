// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's FarPlayers.sample (owner code), relicensed into Iroh (card VL-8).

package dev.elemore.iroh.lod.render;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.resources.ResourceLocation;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Part colours of a far figure (head, body, arms, legs; RGBA8 little endian) from the player's skin: the average of each
 * part's front face. Vista read the skin back from OpenGL; Iroh has no GL, so a skin the resource manager can open (the
 * default skins, any resource-pack skin) is averaged from its PNG, and a downloaded skin (kept as a GPU image only) gets a
 * stable colour set from the player's UUID until a read-back path exists (UNVERIFIED follow-up: HttpTexture's cache file).
 * Render thread.
 */
final class SkinColours {
    private static final Map<ResourceLocation, int[]> CACHE = new HashMap<>();
    private static final Map<UUID, int[]> BY_ID = new HashMap<>();
    private static final int[] SKIN_TONES = {0xFF8DB4E0, 0xFF6A93C8, 0xFF4E78B0, 0xFF93B8E6, 0xFF3D5F94};

    private SkinColours() {}

    static int[] of(UUID id) {
        Minecraft mc = Minecraft.getInstance();
        var conn = mc.getConnection();
        PlayerInfo info = conn == null ? null : conn.getPlayerInfo(id);
        if (info != null) {
            ResourceLocation tex = info.getSkin().texture();
            int[] c = CACHE.get(tex);
            if (c == null && !CACHE.containsKey(tex)) {
                c = sample(mc, tex);
                CACHE.put(tex, c); // null cached too: do not reopen a missing file every frame
            }
            if (c != null) return c;
        }
        return BY_ID.computeIfAbsent(id, SkinColours::palette);
    }

    /** A stable look for a player whose skin cannot be read: a skin tone, a shirt hue and dark legs from the UUID. */
    static int[] palette(UUID id) {
        long h = id.getMostSignificantBits() * 0x9E3779B97F4A7C15L ^ id.getLeastSignificantBits();
        int skin = SKIN_TONES[(int) ((h >>> 7) % SKIN_TONES.length)];
        float hue = ((h >>> 20) & 0xFFFF) / 65536f;
        int shirt = hsb(hue, 0.55f, 0.75f);
        int legs = hsb(((h >>> 40) & 0xFFFF) / 65536f, 0.4f, 0.35f);
        return new int[]{skin, abgr(shirt), skin, abgr(legs)};
    }

    /** HSB to 0xRRGGBB (no AWT in the game). */
    private static int hsb(float hue, float sat, float val) {
        float h6 = (hue - (float) Math.floor(hue)) * 6f, f = h6 - (float) Math.floor(h6);
        float p = val * (1 - sat), q = val * (1 - sat * f), t = val * (1 - sat * (1 - f));
        float r, g, b;
        switch ((int) h6) {
            case 0 -> { r = val; g = t; b = p; }
            case 1 -> { r = q; g = val; b = p; }
            case 2 -> { r = p; g = val; b = t; }
            case 3 -> { r = p; g = q; b = val; }
            case 4 -> { r = t; g = p; b = val; }
            default -> { r = val; g = p; b = q; }
        }
        return (int) (r * 255 + 0.5f) << 16 | (int) (g * 255 + 0.5f) << 8 | (int) (b * 255 + 0.5f);
    }

    private static int abgr(int argb) {
        return 0xFF000000 | (argb & 0xFF) << 16 | (argb >> 8 & 0xFF) << 8 | (argb >> 16 & 0xFF);
    }

    private static int[] sample(Minecraft mc, ResourceLocation tex) {
        try (var in = mc.getResourceManager().getResource(tex).orElseThrow().open(); NativeImage img = NativeImage.read(in)) {
            return average(img);
        } catch (Exception e) {
            return null;
        }
    }

    /** Average of each part's front face on the skin: head, body, right arm, right leg. Null for a texture too small to be a skin. */
    static int[] average(NativeImage img) {
        int w = img.getWidth(), h = img.getHeight();
        if (w < 64 || h < 32) return null;
        int s = w / 64; // HD skins
        return new int[]{part(img, s, 8, 8, 8, 8), part(img, s, 20, 20, 8, 12), part(img, s, 44, 20, 4, 12), part(img, s, 4, 20, 4, 12)};
    }

    private static int part(NativeImage img, int s, int x0, int y0, int bw, int bh) {
        long r = 0, g = 0, b = 0, n = 0;
        for (int y = y0 * s; y < (y0 + bh) * s; y++)
            for (int x = x0 * s; x < (x0 + bw) * s; x++) {
                int c = img.getPixelRGBA(x, y); // ABGR
                if ((c >>> 24) < 128) continue;
                r += c & 0xFF;
                g += c >> 8 & 0xFF;
                b += c >> 16 & 0xFF;
                n++;
            }
        if (n == 0) return 0xFF808080;
        return 0xFF000000 | (int) (b / n) << 16 | (int) (g / n) << 8 | (int) (r / n);
    }
}
