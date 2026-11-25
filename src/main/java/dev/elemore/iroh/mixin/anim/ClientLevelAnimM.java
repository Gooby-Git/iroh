package dev.elemore.iroh.mixin.anim;

import dev.elemore.iroh.anim.AnimHooks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** FWA-1: a client-side block-state change starts (or ends) a block animation. Observe-only; AnimHooks returns at once while the layer is off. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelAnimM {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), require = 1)
    private void iroh$anim(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        AnimHooks.onBlockUpdated(pos, oldState, newState);
    }
}
