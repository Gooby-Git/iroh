package dev.elemore.iroh.mixin.anim;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.elemore.iroh.anim.ber.BerGate;
import net.minecraft.world.level.block.entity.ChestLidController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** FWA-5: chest lid easing. Cancels the renderer's cubic and applies the chosen curve; vanilla value when the gate is off. */
@Mixin(ChestLidController.class)
public abstract class ChestLidControllerAnimM {
    @Shadow private boolean shouldBeOpen;

    @ModifyReturnValue(method = "getOpenness(F)F", at = @At("RETURN"), require = 1)
    private float iroh$ease(float original) {
        return BerGate.chestOpenness(original, shouldBeOpen);
    }
}
