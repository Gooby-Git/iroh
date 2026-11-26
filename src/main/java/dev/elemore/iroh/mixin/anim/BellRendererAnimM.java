package dev.elemore.iroh.mixin.anim;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.elemore.iroh.anim.ber.BerGate;
import net.minecraft.client.renderer.blockentity.BellRenderer;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** FWA-5: bell sway. Fades vanilla's swing amplitude to 0 over ticks 40..50 so its hard stop lands on a still bell. */
@Mixin(BellRenderer.class)
public abstract class BellRendererAnimM {
    @ModifyExpressionValue(
        method = "render(Lnet/minecraft/world/level/block/entity/BellBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;sin(F)F"),
        require = 1)
    private float iroh$sway(float sin, BellBlockEntity be, float partial) {
        return BerGate.bellSin(sin, be.ticks + partial);
    }
}
