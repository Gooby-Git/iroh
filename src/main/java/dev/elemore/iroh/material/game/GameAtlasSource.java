package dev.elemore.iroh.material.game;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * NR-1: the game's {@link AtlasSource.SpriteView}s: the stitched sprites of the block atlas (frame 0 of animations) and the
 * pack's {@code <ns>:textures/<path>_s.png} / {@code _n.png} sidecars, read from the client resource manager on demand,
 * one sprite at a time (no sidecar is held after its sprite was added). A sidecar smaller than the sprite is ignored; a
 * taller one (an animation strip) contributes its top {@code w x h} texels; a wider one (other resolution) is ignored.
 */
public final class GameAtlasSource {
    private GameAtlasSource() {}

    public static List<AtlasSource.SpriteView> views(SpriteLoader.Preparations p, ResourceManager rm) {
        List<AtlasSource.SpriteView> out = new ArrayList<>(p.regions().size());
        for (var e : p.regions().entrySet()) out.add(new View(e.getKey(), e.getValue(), rm));
        return out;
    }

    private static final class View implements AtlasSource.SpriteView {
        final ResourceLocation id;
        final TextureAtlasSprite sprite;
        final ResourceManager rm;

        View(ResourceLocation id, TextureAtlasSprite sprite, ResourceManager rm) {
            this.id = id; this.sprite = sprite; this.rm = rm;
        }

        @Override public String name() { return id.toString(); }
        @Override public int x() { return sprite.getX(); }
        @Override public int y() { return sprite.getY(); }
        @Override public int w() { return sprite.contents().width(); }
        @Override public int h() { return sprite.contents().height(); }

        @Override public int[] albedo() {
            NativeImage img = sprite.contents().originalImage;
            if (img == null) throw new IllegalStateException("sprite image closed");
            int[] a = topLeft(img, w(), h(), true);
            if (a == null) throw new IllegalStateException("sprite image smaller than the sprite");
            return a;
        }

        @Override public int[] spec() { return sidecar("_s"); }
        @Override public int[] normal() { return sidecar("_n"); }

        private int[] sidecar(String suffix) {
            ResourceLocation loc = ResourceLocation.fromNamespaceAndPath(id.getNamespace(), "textures/" + id.getPath() + suffix + ".png");
            var res = rm.getResource(loc);
            if (res.isEmpty()) return null;
            try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
                return topLeft(img, w(), h(), false);
            } catch (Exception e) {
                return null; // an unreadable sidecar means "none", the heuristics take over
            }
        }
    }

    /** Top-left {@code w x h} of an image as ARGB (NativeImage ints are ABGR); null when the image cannot supply it. */
    static int[] topLeft(NativeImage img, int w, int h, boolean albedo) {
        if (img.getWidth() < w || img.getHeight() < h || (!albedo && img.getWidth() != w)) return null;
        int[] o = new int[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int p = img.getPixelRGBA(x, y);
                o[y * w + x] = (p & 0xFF00FF00) | (p << 16 & 0xFF0000) | (p >>> 16 & 0xFF);
            }
        return o;
    }
}
