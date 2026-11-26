package dev.elemore.iroh.mixin.anim;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.elemore.iroh.anim.ber.BerGate;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * FWA-5: shulker lid bob. Vanilla sets the lid y to 24 - progress * 8, so lowering the first progress read by off / 8 moves the
 * lid by off pixels with no extra call (the second read, for the lid's yaw, is left alone).
 */
@Mixin(ShulkerBoxRenderer.class)
public abstract class ShulkerBoxRendererAnimM {
    @ModifyExpressionValue(
        method = "render(Lnet/minecraft/world/level/block/entity/ShulkerBoxBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/entity/ShulkerBoxBlockEntity;getProgress(F)F", ordinal = 0),
        require = 1)
    private float iroh$bob(float progress, ShulkerBoxBlockEntity be, float partial) {
        if (!(progress >= 0.8f)) return progress;
        Level level = be.getLevel();
        if (level == null) return progress;
        BlockPos p = be.getBlockPos();
        return BerGate.shulkerProgress(progress, level.getGameTime() + (double) partial, p.getX(), p.getY(), p.getZ());
    }
}
