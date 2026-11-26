package net.vulkanmod.mixin.texture.update;

import dev.elemore.iroh.upscale.AnimatedSprites;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Iroh FSR-Q7b: after the BLOCK atlas is stitched, record where its animated sprites lie (two or more unique frames,
 * {@code SpriteContents.getUniqueFrames()} is {@code IntStream.of(1)} for a still sprite), so the chunk meshers can mark
 * animated-sprite quads in the compressed vertex ({@link AnimatedSprites}, knowledge/fsr.md G.10). Read-only observer at
 * TAIL: the atlas itself is not changed. Resource reloads rebuild every chunk after the atlas upload.
 */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasAnimatedM {

    @Shadow @Final private ResourceLocation location;

    @Inject(method = "upload", at = @At("TAIL"))
    private void iroh$animatedSprites(SpriteLoader.Preparations preparations, CallbackInfo ci) {
        if (!TextureAtlas.LOCATION_BLOCKS.equals(this.location))
            return;
        try {
            AnimatedSprites.Rects rects = new AnimatedSprites.Rects();
            for (TextureAtlasSprite sprite : preparations.regions().values())
                if (sprite.contents().getUniqueFrames().limit(2).count() >= 2)
                    rects.add(sprite.getX(), sprite.getY(), sprite.contents().width(), sprite.contents().height());
            AnimatedSprites.rebuild(preparations.width(), preparations.height(), rects.toArray());
            net.vulkanmod.Initializer.LOGGER.info("Iroh: block atlas {}x{}: {} animated sprites (voxel reactive mask source)",
                    preparations.width(), preparations.height(), AnimatedSprites.count());
        } catch (RuntimeException e) {
            AnimatedSprites.rebuild(1, 1, new int[0]); // never break a resource reload: no sprite marks
            net.vulkanmod.Initializer.LOGGER.warn("Iroh: animated sprite grid failed ({}); voxel reactive mask has no sprite class", e.toString());
        }
    }
}
