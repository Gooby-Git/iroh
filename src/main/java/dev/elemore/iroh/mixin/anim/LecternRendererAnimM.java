package dev.elemore.iroh.mixin.anim;

import dev.elemore.iroh.anim.ber.BerGate;
import net.minecraft.client.renderer.blockentity.LecternRenderer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * FWA-5: lectern page flutter. The head inject decides the second flip argument for this lectern (NaN = vanilla) and the
 * setupAnim argument hook applies it; both run on the render thread, one lectern at a time.
 */
@Mixin(LecternRenderer.class)
public abstract class LecternRendererAnimM {
    @Inject(
        method = "render(Lnet/minecraft/world/level/block/entity/LecternBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
        at = @At("HEAD"), require = 1)
    private void iroh$flutter(LecternBlockEntity be, float partial, com.mojang.blaze3d.vertex.PoseStack ps,
                              net.minecraft.client.renderer.MultiBufferSource buf, int light, int overlay, CallbackInfo ci) {
        Level level = be.getLevel();
        if (level == null) { BerGate.lecternClear(); return; }
        BerGate.lecternPrepare(be.getBlockPos().asLong(), be.getPage(), level.getGameTime() + (double) partial);
    }

    @ModifyArg(
        method = "render(Lnet/minecraft/world/level/block/entity/LecternBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/BookModel;setupAnim(FFFF)V"),
        index = 2, require = 1)
    private float iroh$flip2(float vanilla) {
        return BerGate.lecternFlip(vanilla);
    }
}
