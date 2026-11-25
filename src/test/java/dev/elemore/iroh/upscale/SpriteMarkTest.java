package dev.elemore.iroh.upscale;

import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.VertexBuilder.CompressedVertexBuilder;

import java.util.Random;

/**
 * FSR-Q7b: the CPU pieces of the animated-sprite source (knowledge/fsr.md G.10), no game, no Vulkan.
 * (1) AnimatedSprites grid == brute force over random atlases (odd sizes, sprites sharing 32-texel cells, edges);
 * (2) CompressedVertexBuilder.packLight: the sprite bit lands in bit 0, the bits the default shaders read (4..7, 12..15) are
 * those of the pre-Q7b packing for every light value; (3) VoxelMask terrain alpha / marker round trip and classes;
 * (4) ShaderLoadUtil.withDefine puts the define after #version.
 * {@code ./gradlew spriteMarkTest}; last line "# spritemark PASS n/n".
 */
public final class SpriteMarkTest {
    private static int pass, fail;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] args) {
        // (1) grid vs brute force
        Random r = new Random(7);
        int mism = 0, hits = 0, probes = 0;
        for (int atlas = 0; atlas < 40; atlas++) {
            int w = 64 << r.nextInt(6), h = 64 << r.nextInt(6);
            AnimatedSprites.Rects rects = new AnimatedSprites.Rects();
            int n = 1 + r.nextInt(60);
            int[] all = new int[n * 4];
            for (int i = 0; i < n; i++) {
                int sw = 1 + r.nextInt(48), sh = 1 + r.nextInt(48);
                int x = r.nextInt(Math.max(1, w - sw)), y = r.nextInt(Math.max(1, h - sh));
                rects.add(x, y, sw, sh);
                all[i * 4] = x; all[i * 4 + 1] = y; all[i * 4 + 2] = sw; all[i * 4 + 3] = sh;
            }
            AnimatedSprites.rebuild(w, h, rects.toArray());
            for (int k = 0; k < 4000; k++) {
                // texel centres and exact texel edges
                int px = r.nextInt(w), py = r.nextInt(h);
                float u = (px + (k % 2 == 0 ? 0.5f : 0f)) / w, v = (py + (k % 3 == 0 ? 0.5f : 0f)) / h;
                boolean bf = false;
                int tx = (int) (u * w), ty = (int) (v * h);
                for (int i = 0; i < n && !bf; i++)
                    bf = tx >= all[i * 4] && ty >= all[i * 4 + 1] && tx < all[i * 4] + all[i * 4 + 2] && ty < all[i * 4 + 1] + all[i * 4 + 3];
                if (AnimatedSprites.animated(u, v) != bf) mism++;
                if (bf) hits++;
                probes++;
            }
        }
        check("AnimatedSprites grid == brute force (" + probes + " probes, " + hits + " inside, " + mism + " mismatches)", mism == 0 && hits > 1000);
        AnimatedSprites.rebuild(1024, 1024, new int[]{16, 32, 16, 16, 32, 32, 32, 32});
        check("quad uv centre: a slab-like sub-rect of an animated sprite is animated, its neighbour is not",
                AnimatedSprites.quadAnimated(16.5f / 1024, 31.5f / 1024, 31.5f / 1024, 16.5f / 1024, 40f / 1024, 40f / 1024, 47.9f / 1024, 47.9f / 1024)
                        && !AnimatedSprites.quadAnimated(0f, 16f / 1024, 16f / 1024, 0f, 32f / 1024, 32f / 1024, 48f / 1024, 48f / 1024));
        check("out-of-range uv is not animated", !AnimatedSprites.animated(-0.1f, 0.5f) && !AnimatedSprites.animated(1f, 0.5f) && !AnimatedSprites.animated(Float.NaN, 0f));
        AnimatedSprites.rebuild(1, 1, new int[0]);
        check("empty grid: nothing animated", !AnimatedSprites.animated(0.5f, 0.5f) && AnimatedSprites.count() == 0);

        // (2) light packing: the bits the default shaders read are unchanged, bit 0 carries the sprite flag
        boolean readBitsSame = true, flagOk = true;
        for (int sky = 0; sky < 256; sky++)
            for (int block = 0; block < 256; block++) {
                int light = sky << 16 | block;
                short old = (short) (((light >>> 8) & 0xFF00) | (light & 0xFF));
                short plain = CompressedVertexBuilder.packLight(light);
                short spr = CompressedVertexBuilder.packLight(light | CompressedVertexBuilder.SPRITE_LIGHT_BIT);
                readBitsSame &= (old & 0xF0F0) == (plain & 0xF0F0) && (old & 0xF0F0) == (spr & 0xF0F0) && (old & 0xFEFE) == (plain & 0xFEFE);
                flagOk &= (plain & 1) == 0 && (spr & 1) == 1;
            }
        check("packLight: shader-read bits 4..7 / 12..15 identical to the pre-Q7b packing (with and without the sprite bit)", readBitsSame);
        check("packLight: bit 0 = sprite flag, cleared otherwise (65536 light values)", flagOk);
        check("packLight: vanilla full-bright 0xF000F0 unchanged", CompressedVertexBuilder.packLight(0xF000F0) == (short) 0xF0F0);

        // (3) marker round trip through an 8-bit UNORM alpha
        boolean rt = true;
        for (int a = 0; a < 256; a++) {
            float alpha = a / 255f;
            int stored = Math.round(VoxelMask.terrainAlpha(alpha, false) * 255f);
            rt &= !VoxelMask.marked(stored / 255f) && (a == VoxelMask.SPRITE_ALPHA ? stored == VoxelMask.SPRITE_ALPHA + 1 : stored == a);
            rt &= VoxelMask.marked(Math.round(VoxelMask.terrainAlpha(alpha, true) * 255f) / 255f);
        }
        check("terrain alpha: sprite fragments read back as marked, every natural alpha byte reads back unmarked (1 -> 2, rest kept)", rt);
        VoxelMask.Params p = VoxelMask.Params.DEFAULT;
        check("classes: marked opaque pixel = SPRITE, marked sky = OTHER, marked under water = band A",
                VoxelMask.classify(0.5f, 0.5f, 0.5f, true) == VoxelMask.Cls.SPRITE
                        && VoxelMask.classify(1f, 1f, 1f, true) == VoxelMask.Cls.OTHER
                        && VoxelMask.classify(0.6f, 0.4f, 0.4f, true) == VoxelMask.Cls.BAND_A
                        && VoxelMask.classify(0.5f, 0.5f, 0.5f, false) == VoxelMask.Cls.OTHER);
        check("sprite class values: T&C spriteTc, reactive max(other, spriteReactive)",
                VoxelMask.tc(p, VoxelMask.Cls.SPRITE) == p.spriteTc()
                        && VoxelMask.reactive(p, VoxelMask.Cls.SPRITE, 0f) == p.spriteReactive()
                        && VoxelMask.reactive(p, VoxelMask.Cls.SPRITE, 0.3f) == Math.max(Math.min(0.9f, p.scaleOther() * 0.3f), p.spriteReactive()));
        check("seven-value Params keep the DEFAULT sprite values", new VoxelMask.Params(1, 1, 1, 1, 1, 1, 1).spriteTc() == p.spriteTc()
                && new VoxelMask.Params(1, 1, 1, 1, 1, 1, 1).spriteReactive() == p.spriteReactive());

        // (4) define insertion
        String src = "// header\n#version 460\n\n#include \"light.glsl\"\nvoid main() {}\n";
        String out = ShaderLoadUtil.withDefine(src, "IROH_VOXEL_SPRITES");
        check("withDefine: inserted right after #version, rest unchanged",
                out.equals("// header\n#version 460\n#define IROH_VOXEL_SPRITES\n\n#include \"light.glsl\"\nvoid main() {}\n"));
        check("withDefine: null define returns the source", ShaderLoadUtil.withDefine(src, null) == src);

        System.out.println("# spritemark " + (fail == 0 ? "PASS " : "FAIL ") + pass + "/" + (pass + fail));
        System.exit(fail == 0 ? 0 : 1);
    }
}
