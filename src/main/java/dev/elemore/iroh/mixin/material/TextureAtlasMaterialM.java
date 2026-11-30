package dev.elemore.iroh.mixin.material;

import dev.elemore.iroh.deferred.MaterialGpu;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * NR-1: after the BLOCK atlas is stitched and uploaded, rebuild the material snapshot and its GPU textures
 * ({@link MaterialGpu#onBlockAtlas}). Read-only observer at TAIL: the atlas is not changed; a failure is logged and the
 * last good materials stay, the reload goes on.
 */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMaterialM {

    @Shadow @Final private ResourceLocation location;

    @Inject(method = "upload", at = @At("TAIL"))
    private void iroh$materials(SpriteLoader.Preparations preparations, CallbackInfo ci) {
        if (!TextureAtlas.LOCATION_BLOCKS.equals(this.location)) return;
        MaterialGpu.onBlockAtlas(preparations);
    }
}
