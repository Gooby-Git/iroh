package dev.elemore.iroh.mixin.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.vulkanmod.gl.VkGlFramebuffer;
import net.vulkanmod.gl.VkGlRenderbuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * WIN-GL (2026-11-25): the vanilla framebuffer / renderbuffer delete and blit entry points that still called LWJGL's
 * GL30 and so depended on the GL safety net's per-thread table (the Windows crash was
 * RenderTarget.destroyBuffers -> _glDeleteFramebuffers -> nglDeleteFramebuffers through a 0 table). They now go to
 * Iroh's GL objects directly, exactly what the net's handlers do on the render thread ({@code GlState}
 * "glDeleteFramebuffers" / "glDeleteRenderbuffers" / "glBlitFramebuffer"). The other framebuffer entry points are
 * {@code @Overwrite}s in {@code GlStateManagerM}. HEAD + cancellable at priority 1500 so pack injectors at the
 * default priority run first; vanilla's render-thread assert is kept.
 */
@Mixin(value = GlStateManager.class, priority = 1500, remap = false)
public class GlStateManagerFboM {

    @Inject(method = "_glDeleteFramebuffers(I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void irohDeleteFramebuffers(int id, CallbackInfo ci) {
        RenderSystem.assertOnRenderThreadOrInit();
        if (dev.elemore.iroh.diag.EmuStats.ON) dev.elemore.iroh.diag.EmuStats.hit("GlStateManager._glDeleteFramebuffers");
        VkGlFramebuffer.deleteFramebuffer(id);
        ci.cancel();
    }

    @Inject(method = "_glDeleteRenderbuffers(I)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void irohDeleteRenderbuffers(int id, CallbackInfo ci) {
        RenderSystem.assertOnRenderThreadOrInit();
        if (dev.elemore.iroh.diag.EmuStats.ON) dev.elemore.iroh.diag.EmuStats.hit("GlStateManager._glDeleteRenderbuffers");
        VkGlRenderbuffer.deleteRenderbuffer(id);
        ci.cancel();
    }

    @Inject(method = "_glBlitFrameBuffer(IIIIIIIIII)V", at = @At("HEAD"), cancellable = true, remap = false)
    private static void irohBlitFramebuffer(int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0,
                                            int dstX1, int dstY1, int mask, int filter, CallbackInfo ci) {
        RenderSystem.assertOnRenderThreadOrInit();
        if (dev.elemore.iroh.diag.EmuStats.ON) dev.elemore.iroh.diag.EmuStats.hit("GlStateManager._glBlitFrameBuffer");
        VkGlFramebuffer.glBlitFramebuffer(srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask, filter);
        ci.cancel();
    }
}
